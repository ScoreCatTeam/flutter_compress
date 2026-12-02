package com.compress.all.flutter_compress

import android.media.MediaCodecInfo
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.EncoderUtil
import com.google.common.collect.ImmutableList
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [supportsCbr] must ask the encoders Media3 will use: the hardware ones, when the phone has any.
 *
 * On the Galaxy A14, A15 and A16 5G and the Moto G (2025) the hardware H.264 encoder has no CBR,
 * and since Android 15 the software encoder does. Counting the software one made every compress
 * ask for CBR, and Media3 refused it with code 4003.
 */
class SupportsCbrTest {

    private class Encoder(val hardware: Boolean, val cbr: Boolean)

    private fun ask(vararg encoders: Encoder): Boolean {
        val phone = encoders.associateBy { mock(MediaCodecInfo::class.java) }
        val mime = MimeTypes.VIDEO_H264
        val cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        mockStatic(EncoderUtil::class.java).use { util ->
            util.`when`<Any> { EncoderUtil.getSupportedEncoders(mime) }
                .thenReturn(ImmutableList.copyOf(phone.keys))
            for ((info, encoder) in phone) {
                util.`when`<Any> { EncoderUtil.isHardwareAccelerated(info, mime) }
                    .thenReturn(encoder.hardware)
                util.`when`<Any> { EncoderUtil.isBitrateModeSupported(info, mime, cbr) }
                    .thenReturn(encoder.cbr)
            }
            return supportsCbr(mime)
        }
    }

    @Test
    fun `a software encoder's CBR does not count when there is a hardware encoder`() {
        assertFalse(ask(Encoder(hardware = true, cbr = false), Encoder(hardware = false, cbr = true)))
    }

    @Test
    fun `a hardware encoder's CBR counts`() {
        assertTrue(ask(Encoder(hardware = true, cbr = true), Encoder(hardware = false, cbr = false)))
    }

    @Test
    fun `with no hardware encoder, the software one decides`() {
        assertTrue(ask(Encoder(hardware = false, cbr = true)))
        assertFalse(ask(Encoder(hardware = false, cbr = false)))
    }
}
