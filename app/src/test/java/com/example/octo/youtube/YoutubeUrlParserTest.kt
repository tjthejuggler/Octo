package com.example.octo.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * URL-shape coverage for sharing ANY kind of YouTube video — Shorts, regular videos,
 * long-form classes, lives, embeds and the mobile app's share forms.
 */
class YoutubeUrlParserTest {

    private fun idOf(text: String): String? = YoutubeUrlParser.parse(text)?.videoId

    @Test
    fun `watch url`() {
        assertEquals("dQw4w9WgXcQ", idOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", idOf("https://youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", idOf("http://m.youtube.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun `long-form watch url with timestamp and list params keeps the video id`() {
        // A long video shared from a timestamp: the `v=` param must be found among others.
        assertEquals("abcDEF12345", idOf("https://www.youtube.com/watch?v=abcDEF12345&t=1253s"))
        assertEquals(
            "abcDEF12345",
            idOf("https://www.youtube.com/watch?list=PLxyz&v=abcDEF12345&index=2"),
        )
        assertEquals("abcDEF12345", idOf("https://youtu.be/abcDEF12345?t=600"))
    }

    @Test
    fun `shorts url`() {
        assertEquals("kOJHBwW8qXk", idOf("https://www.youtube.com/shorts/kOJHBwW8qXk"))
        assertEquals("kOJHBwW8qXk", idOf("https://youtube.com/shorts/kOJHBwW8qXk?feature=share"))
    }

    @Test
    fun `embed and live urls`() {
        assertEquals("5qap5aO4i9A", idOf("https://www.youtube.com/embed/5qap5aO4i9A"))
        assertEquals("5qap5aO4i9A", idOf("https://www.youtube.com/live/5qap5aO4i9A"))
    }

    @Test
    fun `youtu_be with query`() {
        assertEquals("dQw4w9WgXcQ", idOf("https://youtu.be/dQw4w9WgXcQ?si=abcDEF"))
    }

    @Test
    fun `share text with surrounding prose`() {
        val shared = "Check this 30-minute hip mobility class\nhttps://www.youtube.com/watch?v=Xbgh2SwFK8M\nSent from YouTube"
        assertEquals("Xbgh2SwFK8M", idOf(shared))
    }

    @Test
    fun `trailing punctuation is stripped`() {
        assertEquals("dQw4w9WgXcQ", idOf("Watch https://youtu.be/dQw4w9WgXcQ."))
        assertEquals("dQw4w9WgXcQ", idOf("(video: https://youtu.be/dQw4w9WgXcQ)"))
    }

    @Test
    fun `non-youtube urls are rejected`() {
        assertNull(YoutubeUrlParser.parse("https://vimeo.com/123456789"))
        assertNull(YoutubeUrlParser.parse("https://www.google.com/search?q=youtube.com/watch?v=x"))
        assertNull(YoutubeUrlParser.parse("no link here at all"))
    }

    @Test
    fun `canonical watch url is the id-based restore key`() {
        val parsed = YoutubeUrlParser.parse("https://youtu.be/Xbgh2SwFK8M?t=42")
        assertNotNull(parsed)
        assertEquals("https://www.youtube.com/watch?v=Xbgh2SwFK8M", parsed!!.canonicalUrl)
    }
}
