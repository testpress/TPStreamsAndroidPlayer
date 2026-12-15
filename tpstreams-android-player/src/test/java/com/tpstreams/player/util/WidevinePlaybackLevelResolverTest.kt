package com.tpstreams.player.util

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidevinePlaybackLevelResolverTest {

    @Test
    fun `isDrmPermanentFailure detects PROVISIONING_FAILED and DEVICE_REVOKED`() {
        val provisioningFailed = PlaybackException(
            "Provisioning failed",
            null,
            PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED
        )
        val deviceRevoked = PlaybackException(
            "Device revoked",
            null,
            PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED
        )
        val systemError = PlaybackException(
            "System error",
            null,
            PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR
        )

        assertTrue(WidevinePlaybackLevelResolver.isDrmPermanentFailure(provisioningFailed))
        assertTrue(WidevinePlaybackLevelResolver.isDrmPermanentFailure(deviceRevoked))
        assertFalse(WidevinePlaybackLevelResolver.isDrmPermanentFailure(systemError))
    }

    @Test
    fun `isDrmFallbackError identifies fallback-eligible DRM error codes`() {
        val eligibleCodes = listOf(
            PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
            PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED,
            PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
            PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        )

        for (code in eligibleCodes) {
            val error = PlaybackException("Error $code", null, code)
            assertTrue("Expected code $code to be eligible for DRM fallback", WidevinePlaybackLevelResolver.isDrmFallbackError(error))
        }

        val nonDrmError = PlaybackException("IO error", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertFalse(WidevinePlaybackLevelResolver.isDrmFallbackError(nonDrmError))

        val genericLicenseError = PlaybackException(
            "License acquisition failed",
            null,
            PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
        )
        assertFalse(WidevinePlaybackLevelResolver.isDrmFallbackError(genericLicenseError))
    }

    @Test
    fun `isDrmFallbackError detects secure decoder ERROR_CODE_DECODING_FAILED`() {
        val secureDecoderCause = RuntimeException(
            "Decoder failed: OMX.Exynos.avc.dec.secure",
            IllegalStateException(),
        )
        val secureDecodingError = PlaybackException(
            "Playback: ExoPlayer: 4003 - ERROR_CODE_DECODING_FAILED",
            secureDecoderCause,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        assertTrue(WidevinePlaybackLevelResolver.isDrmFallbackError(secureDecodingError))

        val nonSecureDecoderCause = RuntimeException(
            "Decoder failed: OMX.qcom.video.decoder.avc",
            IllegalStateException(),
        )
        val nonSecureDecodingError = PlaybackException(
            "Playback: ExoPlayer: 4003 - ERROR_CODE_DECODING_FAILED",
            nonSecureDecoderCause,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        assertFalse(WidevinePlaybackLevelResolver.isDrmFallbackError(nonSecureDecodingError))

        val urlWithSecureSubdomainCause = RuntimeException("Failed on https://cdn.secure.example.com")
        val urlError = PlaybackException(
            "Playback: ExoPlayer: 4003 - ERROR_CODE_DECODING_FAILED",
            urlWithSecureSubdomainCause,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        assertFalse(WidevinePlaybackLevelResolver.isDrmFallbackError(urlError))
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `isDrmFallbackError detects MediaCodecDecoderException with secure codecInfo`() {
        val secureCodecInfo = MediaCodecInfo.newInstance(
            "OMX.Exynos.avc.dec.secure",
            "video/avc",
            "video/avc",
            null,
            false,
            false,
            false,
            false,
            true,
        )
        val secureDecoderException = MediaCodecDecoderException(IllegalStateException(), secureCodecInfo)
        val secureError = PlaybackException(
            "Playback: ExoPlayer: 4003 - ERROR_CODE_DECODING_FAILED",
            secureDecoderException,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        assertTrue(WidevinePlaybackLevelResolver.isDrmFallbackError(secureError))

        val nonSecureCodecInfo = MediaCodecInfo.newInstance(
            "OMX.qcom.video.decoder.avc",
            "video/avc",
            "video/avc",
            null,
            false,
            false,
            false,
            false,
            false,
        )
        val nonSecureDecoderException = MediaCodecDecoderException(IllegalStateException(), nonSecureCodecInfo)
        val nonSecureError = PlaybackException(
            "Playback: ExoPlayer: 4003 - ERROR_CODE_DECODING_FAILED",
            nonSecureDecoderException,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        assertFalse(WidevinePlaybackLevelResolver.isDrmFallbackError(nonSecureError))
    }
}
