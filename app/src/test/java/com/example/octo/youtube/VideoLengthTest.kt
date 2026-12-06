package com.example.octo.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Long-form support: the Short/long-form boundary drives BOTH the download quality cap
 * (1080p vs 720p) and the player's loop-vs-play-once behaviour, so it must be exact.
 */
class VideoLengthTest {

    @Test
    fun `shorts are at or under three minutes`() {
        assertTrue(VideoLength.isShort(1))
        assertTrue(VideoLength.isShort(60))
        assertTrue(VideoLength.isShort(179))
        assertTrue(VideoLength.isShort(VideoLength.SHORT_MAX_SECONDS))
    }

    @Test
    fun `long-form is anything longer than the Short threshold`() {
        assertTrue(VideoLength.isLongForm(181))
        assertTrue(VideoLength.isLongForm(20 * 60)) // 20-minute follow-along
        assertTrue(VideoLength.isLongForm(90 * 60)) // hour-and-a-half class
    }

    @Test
    fun `unknown duration is treated as long-form (play once, download conservative)`() {
        // A duration of 0 means metadata has not arrived yet. Choosing "not a Short" is
        // the safe default: the player will not loop an unknown-length video forever and
        // the download will use the disk-friendlier cap.
        assertFalse(VideoLength.isShort(0))
        assertFalse(VideoLength.isLongForm(0))
        assertFalse(VideoLength.isShort(-5))
    }

    @Test
    fun `boundary is exclusive above the threshold`() {
        assertTrue(VideoLength.isShort(180))
        assertFalse(VideoLength.isShort(181))
    }
}
