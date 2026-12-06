package com.example.octo.downloader

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Duration-aware quality cap: Shorts may use 1080p; long-form videos are held at 720p so
 * an hour-long class stays a few hundred MB. Pure companion-object logic — no Android or
 * extractor needed.
 */
class VideoDownloadQualityTest {

    @Test
    fun `shorts are allowed up to 1080p`() {
        assertEquals(1080, VideoDownloadManager.maxHeightFor(60))
        assertEquals(1080, VideoDownloadManager.maxHeightFor(180))
    }

    @Test
    fun `long-form videos are capped at 720p`() {
        assertEquals(720, VideoDownloadManager.maxHeightFor(181))
        assertEquals(720, VideoDownloadManager.maxHeightFor(20 * 60))
        assertEquals(720, VideoDownloadManager.maxHeightFor(90 * 60))
    }

    @Test
    fun `unknown duration uses the conservative long-form cap`() {
        assertEquals(720, VideoDownloadManager.maxHeightFor(0))
    }
}
