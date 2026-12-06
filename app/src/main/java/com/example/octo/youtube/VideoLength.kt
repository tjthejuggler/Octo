package com.example.octo.youtube

/**
 * Duration-based video classification, shared by the downloader (quality cap) and the
 * player (loop vs. play-once behaviour). A video at or under [SHORT_MAX_SECONDS] is
 * treated as a Short; anything longer — or of unknown length — is long-form.
 *
 * Long-form videos are fully supported: they are never rejected, only handled with
 * disk-friendlier quality and non-looping playback.
 */
object VideoLength {

    /** At or under this (seconds) a video counts as a Short. */
    const val SHORT_MAX_SECONDS = 180

    /** True when [durationSeconds] is a known duration ≤ [SHORT_MAX_SECONDS]. */
    fun isShort(durationSeconds: Int): Boolean = durationSeconds in 1..SHORT_MAX_SECONDS

    /** True for a known duration above the Short threshold. */
    fun isLongForm(durationSeconds: Int): Boolean = durationSeconds > SHORT_MAX_SECONDS
}
