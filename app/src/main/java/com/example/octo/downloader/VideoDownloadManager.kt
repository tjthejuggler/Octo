package com.example.octo.downloader

import android.content.Context
import android.util.Log
import com.example.octo.youtube.VideoLength
import com.example.octo.youtube.YoutubeMetaFetcher
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Downloads a YouTube video to app-private storage (docs/ARCHITECTURE.md §4.2).
 *
 * Works for ANY YouTube video length — Shorts, regular videos and hour-long classes
 * alike (the app originally assumed Shorts only; see the long-form notes below).
 *
 * Strategy:
 *  1. **Muxed first** — progressive MP4 (itag 22 720p / itag 18 360p preferred, anything
 *     MP4 ≤ the height cap accepted) → `filesDir/videos/<id>.mp4`, plays directly in Media3.
 *  2. **Dual fallback** — best video-only MP4 ≤ the height cap → `<id>.video`, best
 *     m4a → `<id>.audio`; merged at playback with Media3 MergingMediaSource (Phase 4).
 *  3. Thumbnail → `filesDir/thumbs/<id>.jpg`; failure here is non-fatal (UI falls back
 *     to the remote i.ytimg.com URL).
 *
 * Long-form support:
 *  - **Duration-aware height cap** — Shorts (≤ [SHORT_VIDEO_SECONDS]) get up to
 *    [MAX_HEIGHT_SHORT] (1080p); longer videos are capped at [MAX_HEIGHT_LONG] (720p) so an
 *    hour-long class stays a few hundred MB instead of ~2 GB. The cap is per video,
 *    derived from the extractor's duration, never a rejection of long videos.
 *  - **Resumable transfers** — every track downloads with HTTP Range resume + automatic
 *    retries ([downloadTo]); a dropped connection or a WorkManager stop mid-download
 *    resumes from the already-written bytes instead of restarting from zero.
 *
 * Audio path is derivable from the video path: `videos/<id>.video` → `videos/<id>.audio`
 * (see [audioPathFor]).
 *
 * All functions must run off the main thread; every network read is wrapped in Dispatchers.IO.
 * Downloads write to `<name>.part` and atomically rename on success, so a killed process can
 * never leave a half-written file that looks complete. A leftover `.part` is NOT discarded
 * on failure — it is the resume point for the next attempt and is only removed on success
 * (or when [deleteFiles] runs).
 */
class VideoDownloadManager(
    context: Context,
    private val okHttpClient: OkHttpClient,
    private val metaFetcher: YoutubeMetaFetcher,
) {
    private val videosDir = File(context.filesDir, "videos").apply { mkdirs() }
    private val thumbsDir = File(context.filesDir, "thumbs").apply { mkdirs() }

    sealed interface Outcome {
        /** Single progressive MP4 — [file] is the playable file. */
        data class Muxed(val file: File, val thumbnailFile: File?) : Outcome

        /** Video-only track + side-loaded audio; merged at playback time. */
        data class Dual(
            val videoFile: File,
            val audioFile: File,
            val thumbnailFile: File?,
        ) : Outcome
    }

    /** Download artifacts plus the metadata fetched on the way (worker persists both). */
    data class Result(val outcome: Outcome, val meta: YoutubeMetaFetcher.VideoMeta)

    /** Byte-level progress; `contentLength` may be -1 when the server omits it. */
    fun interface ProgressListener {
        fun onProgress(bytesRead: Long, contentLength: Long)
    }

    /** Derivable audio path for a [VideoEntity.localFilePath] pointing at the video track. */
    fun audioPathFor(videoPath: String): String =
        videoPath.replaceAfterLast('.', "audio")

    fun thumbnailPathFor(videoId: String): File = File(thumbsDir, "$videoId.jpg")

    fun muxedPathFor(videoId: String): File = File(videosDir, "$videoId.mp4")

    /**
     * Full pipeline: fetch streams → pick best → download video (+audio) → thumbnail.
     * The video track is downloaded first so a mid-flight cancellation leaves the more
     * expensive file in the `.part` temp state, never as a completed path.
     */
    @Throws(IOException::class)
    suspend fun download(
        videoId: String,
        progress: ProgressListener? = null,
    ): Result = withContext(Dispatchers.IO) {
        val full = metaFetcher.fetchFull(videoId)
        val info = full.streamInfo

        // Duration drives the quality cap: long-form videos get 720p (disk sanity),
        // Shorts keep up to 1080p. Derived per video — long videos are never rejected.
        val maxHeight = maxHeightFor(full.meta.durationSeconds)

        val muxed = pickMuxedStream(info, maxHeight)
        val outcome = if (muxed != null) {
            val file = File(videosDir, "$videoId.mp4")
            downloadTo(file, muxed.content, streamKey(muxed.itag), progress)
            Outcome.Muxed(file, thumbnailFile = null)
        } else {
            val videoOnly = pickVideoOnlyStream(info, maxHeight)
                ?: throw IOException("No usable MP4 video stream (muxed or video-only) for $videoId")
            val audio = pickAudioStream(info)
                ?: throw IOException("No m4a audio stream for dual-track download of $videoId")
            val videoFile = File(videosDir, "$videoId.video")
            val audioFile = File(videosDir, "$videoId.audio")
            downloadTo(videoFile, videoOnly.content, streamKey(videoOnly.itag), progress)
            downloadTo(audioFile, audio.content, streamKey(audio.itag), progress)
            Outcome.Dual(videoFile, audioFile, thumbnailFile = null)
        }

        val thumb = downloadThumbnail(videoId, full.meta.thumbnailUrl)
        val withThumb = when (outcome) {
            is Outcome.Muxed -> outcome.copy(thumbnailFile = thumb)
            is Outcome.Dual -> outcome.copy(thumbnailFile = thumb)
        }
        Result(withThumb, full.meta)
    }

    /**
     * Best muxed MP4: itag 22 (720p) → itag 18 (360p) → tallest MP4 ≤ [maxHeight].
     * Best muxed MP4: itag 22 (720p) → itag 18 (360p) → tallest MP4 ≤ [maxHeight].
     * Itag 22/18 are preferred unconditionally when present: they are the only
     * progressive streams YouTube still serves, and both fit under the long cap anyway.
     */
    private fun pickMuxedStream(info: StreamInfo, maxHeight: Int): VideoStream? {
        val mp4 = info.videoStreams.filter { it.format == MediaFormat.MPEG_4 && !it.content.isNullOrBlank() }
        return mp4.firstOrNull { it.itag == 22 }
            ?: mp4.firstOrNull { it.itag == 18 }
            ?: mp4.filter { it.height in 1..maxHeight }.maxByOrNull { it.height }
            ?: mp4.minByOrNull { it.height } // nothing under the cap — lowest is better than failing
    }

    /**
     * Tallest video-only MP4 ≤ [maxHeight]; falls back to the shortest available stream
     * when every track is above the cap (4K-only uploads) so the download still works.
     */
    private fun pickVideoOnlyStream(info: StreamInfo, maxHeight: Int): VideoStream? =
        info.videoOnlyStreams
            .filter { it.format == MediaFormat.MPEG_4 && !it.content.isNullOrBlank() && it.height <= maxHeight }
            .maxByOrNull { it.height }
            ?: info.videoOnlyStreams
                .filter { it.format == MediaFormat.MPEG_4 && !it.content.isNullOrBlank() }
                .minByOrNull { it.height }

    /** Highest-bitrate m4a. */
    private fun pickAudioStream(info: StreamInfo): AudioStream? =
        info.audioStreams
            .filter { it.format == MediaFormat.M4A && !it.content.isNullOrBlank() }
            .maxByOrNull { it.averageBitrate }

    /**
     * Streams `url` into [target] with **HTTP Range resume + automatic retries** —
     * the long-form safety net (pattern borrowed from OffTube's `VideoDownloader`).
     *
     * - Bytes accumulate in `<target>.part`; an interrupted transfer (dropped connection,
     *   WorkManager stop, process death) resumes from the existing length on the next
     *   attempt via `Range: bytes=<len>-`. A server that ignores Range (200 instead of
     *   206) restarts the file from scratch.
     * - [streamKey] identifies the exact track (itag) and is stored in a sidecar next to
     *   the `.part`. A retry may legitimately pick a different quality, and appending new
     *   bytes to a mismatched partial would silently corrupt the file — so a `.part` from
     *   another stream is discarded instead of resumed.
     * - Retries up to [DOWNLOAD_ATTEMPTS] with linear backoff. Cancellation is NOT a
     *   failure: it is rethrown so the worker's own stop propagates.
     * - On success the `.part` is atomically renamed onto [target]; on failure the
     *   partial bytes are KEPT as the resume point.
     */
    private suspend fun downloadTo(
        target: File,
        url: String,
        streamKey: String,
        progress: ProgressListener?,
    ) = withContext(Dispatchers.IO) {
        val temp = File(target.parentFile, target.name + PART_SUFFIX)
        val marker = File(temp.parentFile, temp.name + PART_MARKER_SUFFIX)

        if (temp.exists()) {
            val belongsToSameStream = marker.exists() && marker.readText() == streamKey
            if (!belongsToSameStream) {
                temp.delete()
                marker.delete()
            }
        }
        if (!temp.exists()) {
            marker.writeText(streamKey)
        }

        var attempt = 0
        while (true) {
            try {
                downloadOnce(temp, url, progress)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive() // a cancelled job is NOT a retry
                attempt++
                if (attempt >= DOWNLOAD_ATTEMPTS) {
                    throw IOException(
                        "Download failed after $attempt attempts for ${target.name}: ${e.message}",
                        e,
                    )
                }
                Log.w(TAG, "download ${target.name} attempt $attempt failed — retrying", e)
                delay(RETRY_DELAY_MS * attempt)
            }
        }

        if (target.exists() && !target.delete()) {
            throw IOException("Could not replace existing ${target.name}")
        }
        if (!temp.renameTo(target)) {
            throw IOException("Rename ${temp.name} → ${target.name} failed")
        }
        marker.delete() // resume bookkeeping no longer needed
    }

    /** One resume-aware pass over [url] into [temp]; throws [IOException] on failure. */
    private suspend fun downloadOnce(temp: File, url: String, progress: ProgressListener?) {
        val existing = if (temp.exists()) temp.length() else 0L
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
        if (existing > 0) builder.header("Range", "bytes=$existing-")

        // runInterruptible: cancelling the coroutine interrupts the blocking socket read
        // immediately instead of waiting out the read timeout; the .part stays as resume point.
        runInterruptible(Dispatchers.IO) {
            okHttpClient.newCall(builder.build()).execute().use { response ->
                when {
                    response.code == 416 -> return@runInterruptible // already complete
                    !response.isSuccessful -> throw IOException("Download HTTP ${response.code} for ${temp.name}")
                }
                val body = response.body ?: throw IOException("Empty body for ${temp.name}")
                // A proxy error page can come back as HTML with HTTP 200 — never save it as video.
                val contentType = response.header("Content-Type").orEmpty()
                if (contentType.contains("text/html", ignoreCase = true)) {
                    throw IOException("Server returned an error page instead of media for ${temp.name}")
                }

                val resumed = response.code == 206
                if (!resumed && existing > 0) temp.delete() // server ignored Range: start over
                val alreadyWritten = if (resumed) existing else 0L
                val contentLength = body.contentLength()
                val total = if (contentLength > 0) alreadyWritten + contentLength else -1L

                body.byteStream().use { input ->
                    FileOutputStream(temp, resumed).use { output ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        var written = alreadyWritten
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            written += read
                            progress?.onProgress(written, total)
                        }
                        output.flush()
                    }
                }
            }
        }
    }

    /** Fetches the thumbnail; returns null (never throws) so thumbnails can't fail a download. */
    private suspend fun downloadThumbnail(videoId: String, remoteUrl: String?): File? =
        withContext(Dispatchers.IO) {
            val target = thumbnailPathFor(videoId)
            val candidates = listOfNotNull(
                remoteUrl,
                "https://i.ytimg.com/vi/$videoId/hqdefault.jpg", // stable fallback (§4.2)
            )
            for (url in candidates) {
                try {
                    val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
                    okHttpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@use
                        val bytes = response.body?.bytes() ?: return@use
                        if (bytes.isEmpty()) return@use
                        if (!target.exists() || target.delete()) {
                            target.writeBytes(bytes)
                            return@withContext target
                        }
                    }
                } catch (_: IOException) {
                    // try next candidate
                }
            }
            null
        }

    /**
     * Removes every local artifact for [videoId]: finished tracks, the thumbnail, and any
     * leftover `.part` / resume-marker files from an interrupted download. (DB row cleanup
     * is the repository's job.) Matches `videos/<videoId>.*` — ids are exactly 11 chars,
     * so the `.` separator prevents ever matching a different video's files.
     */
    fun deleteFiles(videoId: String) {
        videosDir.listFiles { f -> f.name.startsWith("$videoId.") }?.forEach { it.delete() }
        thumbnailPathFor(videoId).delete()
    }

    private fun streamKey(itag: Int): String = "itag-$itag"

    companion object {
        /** Tallest resolution for Shorts (see [VideoLength]). */
        const val MAX_HEIGHT_SHORT = 1080

        /** Tallest resolution for long-form videos — keeps hour-long classes disk-friendly. */
        const val MAX_HEIGHT_LONG = 720

        /**
         * Height cap for a video of [durationSeconds]: Shorts ([VideoLength.isShort]) may
         * use up to [MAX_HEIGHT_SHORT]; anything longer is capped at [MAX_HEIGHT_LONG] so
         * long-form downloads stay disk-friendly. The stream pickers fall back to the
         * lowest available stream when nothing is at or under the cap (a 4K-only upload
         * still downloads). Pure function — unit-tested without Android.
         */
        fun maxHeightFor(durationSeconds: Int): Int =
            if (VideoLength.isShort(durationSeconds)) MAX_HEIGHT_SHORT else MAX_HEIGHT_LONG

        private const val TAG = "VideoDownloadManager"
        private const val PART_SUFFIX = ".part"
        private const val PART_MARKER_SUFFIX = ".part.meta"
        private const val BUFFER_BYTES = 64 * 1024
        private const val DOWNLOAD_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 2_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    }
}
