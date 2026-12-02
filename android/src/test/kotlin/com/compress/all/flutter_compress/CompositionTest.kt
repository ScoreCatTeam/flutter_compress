package com.compress.all.flutter_compress

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins how the engine hands its one item to Media3 ([singleItemComposition]).
 *
 * This cannot catch the crash that motivated it (a JVM test runs against the
 * Media3 it was compiled with, while the app may resolve a newer one), but it
 * does fail if the sequence is "modernised" to a builder that forces track
 * types, which would add a silent audio track to every `removeAudio` export and
 * to every source that has no audio.
 */
class CompositionTest {

    private fun item(removeAudio: Boolean) =
        EditedMediaItem.Builder(MediaItem.Builder().setMediaId("clip").build())
            .setRemoveAudio(removeAudio)
            .build()

    @Test
    fun `the sequence keeps the source's own tracks`() {
        val editedItem = item(removeAudio = false)
        val sequence = singleItemComposition(editedItem).sequences.single()
        assertEquals(listOf(editedItem), sequence.editedMediaItems)
        // TRACK_TYPE_NONE is Media3's marker for "no forced track types".
        assertEquals(setOf(C.TRACK_TYPE_NONE), sequence.trackTypes)
    }

    @Test
    fun `removeAudio does not ask Media3 for a silent audio track`() {
        val sequence = singleItemComposition(item(removeAudio = true)).sequences.single()
        assertEquals(setOf(C.TRACK_TYPE_NONE), sequence.trackTypes)
    }

    @Test
    fun `HDR input is tone-mapped to SDR in OpenGL`() {
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            singleItemComposition(item(removeAudio = false)).hdrMode,
        )
    }
}
