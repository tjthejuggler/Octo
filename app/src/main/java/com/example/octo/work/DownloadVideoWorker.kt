package com.example.octo.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.octo.OctoApplication
import com.example.octo.data.local.DownloadState
import com.example.octo.youtube.VideoLength
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException

/**
 * Fetches metadata → downloads video (+audio) + thumbnail → COMPLETED.
 *
 * Handles every video length. WorkManager stops a background worker after ~10 minutes,
 * which is ample for a Short but not for an hour-long class — so when the row's known
 * duration is long-form ([VideoLength.isLongForm]) the worker promotes itself with
 * [setForeground] (status-bar progress notification, no time cap). The duration is
 * unknown on the very first attempt (metadata is fetched inside the download), in which
 * case the worker runs in the background and a WorkManager stop simply reschedules it:
 * the downloader's Range-resume then continues from the already-written bytes, so no
 * progress is lost. Once metadata has been persisted, later attempts go foreground.
 *
 * Any failure after [MAX_ATTEMPTS] runs leaves the row FAILED **but keeps the URL row** so the
 * library still shows the video (docs/ARCHITECTURE.md §4.2 hard requirement).
 */
class DownloadVideoWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private var foregroundShown = false

    override suspend fun doWork(): Result {
        val videoId = inputData.requireVideoId()
        val app = applicationContext.applicationContext as OctoApplication
        val container = app.appContainer
        val dao = container.database.videoDao()
        val existing = dao.getById(videoId) ?: return Result.failure() // deleted mid-flight

        dao.updateDownloadState(videoId, DownloadState.DOWNLOADING)
        notificationTitle = existing.title.ifBlank { applicationContext.getString(com.example.octo.R.string.download_notification_text) }

        // Promote to a foreground service so the ~10-minute background limit cannot
        // kill a long transfer mid-flight. The request is enqueued as EXPEDITED work
        // (see [enqueue]), which on Android 12+ carries a foreground-service exemption —
        // a plain background worker would be denied (ForegroundServiceStartNotAllowedException).
        // Long-form and previously-interrupted (retry) downloads always try; Shorts usually
        // finish before it matters, but a Short that needs a second pass gets it too.
        if (VideoLength.isLongForm(existing.durationSeconds) || runAttemptCount > 0) {
            try {
                setForeground(foregroundInfo())
                foregroundShown = true
            } catch (t: Throwable) {
                // Not fatal: the download continues in the background and is resumable.
                Log.w(TAG, "setForeground failed — continuing in background", t)
            }
        }

        try {
            val result = container.videoDownloadManager.download(videoId) { read, total ->
                reportProgress(read, total)
            }

            // Re-read: user could have deleted the row while bytes were flowing.
            val current = dao.getById(videoId)
            if (current == null) {
                DownloadNotifications.cancel(applicationContext)
                return Result.failure()
            }

            val localPath: String
            val thumbPath: String?
            when (val outcome = result.outcome) {
                is com.example.octo.downloader.VideoDownloadManager.Outcome.Muxed -> {
                    localPath = outcome.file.absolutePath
                    thumbPath = outcome.thumbnailFile?.absolutePath ?: current.thumbnailPath
                }

                is com.example.octo.downloader.VideoDownloadManager.Outcome.Dual -> {
                    localPath = outcome.videoFile.absolutePath // audio derivable (§4.2)
                    thumbPath = outcome.thumbnailFile?.absolutePath ?: current.thumbnailPath
                }
            }

            dao.update(
                current.copy(
                    title = result.meta.title.ifBlank { current.title },
                    channel = result.meta.channel.ifBlank { current.channel },
                    durationSeconds = result.meta.durationSeconds,
                    localFilePath = localPath,
                    thumbnailPath = thumbPath,
                    downloadState = DownloadState.COMPLETED,
                    downloadedAt = System.currentTimeMillis(),
                ),
            )

            if (foregroundShown) {
                DownloadNotifications.showDone(applicationContext, result.meta.title.ifBlank { current.title })
            }

            // Phase 5 hook: transcript + body-part extraction run right after a successful
            // download. Fire-and-forget — never fails the download result; ensureAnalyzed
            // collapses all errors into AnalysisState.FAILED on the row.
            try {
                container.videoRepository.analyzeVideo(videoId)
            } catch (t: Throwable) {
                Log.w(TAG, "Post-download analysis trigger failed", t)
            }
            return Result.success()
        } catch (t: Throwable) {
            Log.w(TAG, "download attempt ${runAttemptCount + 1} failed for $videoId", t)
            if (t is CancellationException) {
                // WorkManager stop / constraint change: keep the row re-runnable and let the
                // .part survive as the resume point. The library's process-death recovery
                // (resumePendingDownloads) re-enqueues PENDING rows on next launch.
                dao.updateDownloadState(videoId, DownloadState.PENDING)
                if (foregroundShown) DownloadNotifications.cancel(applicationContext)
                throw t
            }

            // Row must survive regardless of outcome — reset via getById so we never clobber
            // metadata updated by a concurrent retry.
            val row = dao.getById(videoId)
            if (row != null) {
                dao.update(
                    row.copy(
                        downloadState = DownloadState.FAILED,
                        // keep localFilePath only if a previous download succeeded
                        localFilePath = row.downloadedAt?.let { row.localFilePath },
                    ),
                )
            }
            if (foregroundShown) DownloadNotifications.cancel(applicationContext)

            if (t is ContentNotAvailableException) {
                // Deterministic: private / removed / region-locked / age-gated video.
                // Retrying can never succeed and only burns the backoff budget, so fail
                // fast. The URL row stays (FAILED) per §4.2 — the user can Retry from the
                // Library later (e.g. after a VPN/region change) or delete it.
                Log.w(TAG, "video $videoId is unavailable — not retrying", t)
                return Result.failure()
            }

            return if (runAttemptCount < MAX_ATTEMPTS - 1) {
                // The .part file stays on disk; the next attempt resumes from it.
                Result.retry()
            } else {
                // STREAM_ONLY is the acceptable degraded state (§4.2): URL row persists,
                // nothing local to play.
                Result.failure()
            }
        }
    }

    /**
     * Byte progress → WorkManager (Library UI) + status bar when foreground.
     * Non-suspending on purpose: it runs inside [VideoDownloadManager.ProgressListener],
     * a plain (non-suspend) callback invoked from the downloader's IO loop.
     * `setProgressAsync` is fire-and-forget so this never blocks the byte stream.
     */
    private fun reportProgress(read: Long, total: Long) {
        setProgressAsync(
            workDataOf(
                PROGRESS_BYTES to read,
                PROGRESS_TOTAL to total,
            ),
        )
        if (foregroundShown) {
            val fraction = if (total > 0) (read.toDouble() / total).toFloat() else -1f
            DownloadNotifications.postProgress(applicationContext, notificationTitle, fraction)
        }
    }

    private var notificationTitle: String = ""

    /**
     * Required for expedited work on Android 12+: WorkManager calls this to promote the
     * job to a foreground service (the expedited exemption makes that start permissible).
     */
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun foregroundInfo(): ForegroundInfo {
        val notification = DownloadNotifications.progress(applicationContext, notificationTitle, -1f)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                DownloadNotifications.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(DownloadNotifications.NOTIFICATION_ID, notification)
        }
    }

    private fun Data.requireVideoId(): String =
        getString(KEY_VIDEO_ID) ?: error("DownloadVideoWorker requires $KEY_VIDEO_ID")

    companion object {
        private const val TAG = "DownloadVideoWorker"
        const val KEY_VIDEO_ID = "videoId"
        const val PROGRESS_BYTES = "progressBytes"
        const val PROGRESS_TOTAL = "progressTotal"

        /**
         * Generous retry budget. Long-form downloads are resumable, so an attempt that is
         * cut short (WorkManager stop, network drop) makes real progress each time; the
         * old budget of 3 could strand a long video that needs several passes.
         */
        const val MAX_ATTEMPTS = 10

        /** Unique-work name prefix; full name is "$UNIQUE_WORK_NAME_PREFIX:$videoId". */
        const val UNIQUE_WORK_NAME_PREFIX = "download_video"

        fun uniqueWorkName(videoId: String) = "$UNIQUE_WORK_NAME_PREFIX:$videoId"

        /**
         * Enqueue helper — unique per videoId, KEEP so re-shares don't restart running work.
         *
         * EXPEDITED: on Android 12+ expedited jobs are allowed to run as a foreground
         * service even when the app is in the background (a plain worker is not), which is
         * what lets a long-form download outlive the 10-minute background cap. When the
         * expedited quota is exhausted the request degrades to normal work
         * ([OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST]) — still correct, just
         * without the foreground promotion (the resumable download covers that case).
         */
        fun enqueue(context: Context, videoId: String) {
            val request = OneTimeWorkRequestBuilder<DownloadVideoWorker>()
                .setInputData(workDataOf(KEY_VIDEO_ID to videoId))
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .addTag(UNIQUE_WORK_NAME_PREFIX)
                .addTag(videoId) // lets UI match WorkInfos to rows without inputData
                .build()

            androidx.work.WorkManager.getInstance(context).enqueueUniqueWork(
                uniqueWorkName(videoId),
                ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}
