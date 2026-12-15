package com.tpstreams.player.shield

import com.tpstreams.player.download.ManifestShieldDownloadRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class ManifestShieldCryptoTest {

    @Test
    fun `rewriteSegmentUrl keeps rendition directory and query params and hashes only filename`() {
        var capturedFilename: String? = null
        val rewritten = ManifestShieldDashDataSourceFactory.rewriteSegmentUrl(
            "https://cdn.example/transcoded/asset/720p_h264_dash/video_720p_h264_1.mp4?token=abc&v=2"
        ) { filename ->
            capturedFilename = filename
            "0123456789abcdef0123456789abcdef.mp4"
        }

        assertEquals("video_720p_h264_1.mp4", capturedFilename)
        assertEquals(
            "https://cdn.example/transcoded/asset/720p_h264_dash/0123456789abcdef0123456789abcdef.mp4?token=abc&v=2",
            rewritten
        )
    }

    @Test
    fun `rewriteSegmentUrl leaves non-mp4 urls unchanged`() {
        val url = "https://cdn.example/transcoded/asset/720p_h264_dash/segment_1.m4s?token=abc"
        val rewritten = ManifestShieldDashDataSourceFactory.rewriteSegmentUrl(url) {
            error("Should not hash non-mp4 URL")
        }
        assertEquals(url, rewritten)
    }

    @Test
    fun `extractBaseUrl preserves directory path without manifest filename or query`() {
        assertEquals(
            "https://cdn.example/transcoded/asset/",
            ManifestShieldDownloadRegistry.extractBaseUrl("https://cdn.example/transcoded/asset/manifest.bin?v=1")
        )
        assertEquals(
            "",
            ManifestShieldDownloadRegistry.extractBaseUrl("https://cdn.example/manifest.bin")
        )
    }
}
