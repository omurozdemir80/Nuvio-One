package com.nuvio.tv.ui.screens.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerRuntimeControllerErrorRecoveryTest {

    @Test
    fun decodingResourcesReclaimedIsRetryable() {
        val error = PlaybackException(
            "decoder reclaimed",
            null,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
        )
        assertTrue(isRetryablePlaybackError(error))
    }

    @Test
    fun resourceReclaimCanUseTheSoftwareDecoderFallback() {
        assertTrue(
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED in VIDEO_DECODER_ERROR_CODES
        )
    }

    private fun tunnelingRetry(
        errorCode: Int = PlaybackException.ERROR_CODE_DECODING_FAILED,
        decoderName: String? = "OMX.amlogic.avc.decoder.awesome",
        engineIsExoplayer: Boolean = true,
        tunnelingAlreadyActive: Boolean = false,
        tunnelingBlocked: Boolean = false,
        tunnelingCompatible: Boolean = true,
        softwareForced: Boolean = false,
        tunnelingAlreadyTried: Boolean = false
    ) = shouldRetryWithTunneling(
        errorCode = errorCode,
        decoderName = decoderName,
        engineIsExoplayer = engineIsExoplayer,
        tunnelingAlreadyActive = tunnelingAlreadyActive,
        tunnelingBlocked = tunnelingBlocked,
        tunnelingCompatible = tunnelingCompatible,
        softwareForced = softwareForced,
        tunnelingAlreadyTried = tunnelingAlreadyTried
    )

    @Test
    fun amlogicAvcDecodingFailureEarnsOneTunnelingRetry() {
        assertTrue(tunnelingRetry())
        assertTrue(tunnelingRetry(errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertTrue(tunnelingRetry(decoderName = "c2.amlogic.avc.decoder"))
    }

    @Test
    fun tunnelingRetryStaysOffForOtherDecodersAndErrors() {
        // DV/HEVC Amlogic decoders, other vendors, missing decoder, and non-decoder errors
        // keep today's path (software rescue / engine failover) untouched.
        assertFalse(tunnelingRetry(decoderName = "OMX.amlogic.dolby-vision.decoder.awesome"))
        assertFalse(tunnelingRetry(decoderName = "c2.amlogic.hevc.decoder"))
        assertFalse(tunnelingRetry(decoderName = "OMX.google.h264.decoder"))
        assertFalse(tunnelingRetry(decoderName = null))
        assertFalse(tunnelingRetry(errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        assertFalse(tunnelingRetry(errorCode = PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED))
    }

    @Test
    fun tunnelingRetryStaysOffWhenAlreadyTunneledBlockedOrTried() {
        assertFalse(tunnelingRetry(engineIsExoplayer = false))
        assertFalse(tunnelingRetry(tunnelingAlreadyActive = true))
        assertFalse(tunnelingRetry(tunnelingBlocked = true))
        assertFalse(tunnelingRetry(tunnelingCompatible = false))
        assertFalse(tunnelingRetry(softwareForced = true))
        assertFalse(tunnelingRetry(tunnelingAlreadyTried = true))
    }
}
