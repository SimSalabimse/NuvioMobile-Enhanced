package com.nuvio.app.features.analysis

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A Wrong or deleted mark has to leave the saved model, not only the in-memory one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SegmentGuessPersistTest {
    @Before
    fun setUp() {
        MediaAnalysisFiles.retainForTests = true
        MediaAnalysisFiles.clearForTests()
        SegmentGuess.resetForTests()
    }

    @After
    fun tearDown() {
        SegmentGuess.resetForTests()
        MediaAnalysisFiles.clearForTests()
        MediaAnalysisFiles.retainForTests = false
    }

    @Test
    fun wrongAndDeletedMarksAreRemovedFromTheSavedFile() {
        val cut = 120_000L
        val step = 100
        val frames = IntArray((cut / step).toInt())
        for (index in 0 until 200) frames[index] = if (index % 2 == 0) 0 else -1
        fun episode(id: String, absent: Boolean = false, keep: Boolean = true) = MediaAnalysisResult(
            key = id,
            analyzedAtMs = 1L,
            durationMs = cut,
            fingerprintStepMs = step,
            headFingerprint = encodeFingerprint(frames),
            userSegments = if (!keep) {
                emptyMap()
            } else {
                mapOf("intro" to UserSegment(0L, 20_000L, durationMs = cut, id = "intro", absent = absent))
            },
        )

        SegmentGuess.learn("show-a", episode("show-a-e1"), trainingAllowed = true)
        SegmentGuess.learn("show-a", episode("show-a-e2"), trainingAllowed = true)
        val saved = MediaAnalysisFiles.read("segment-guess-v1").orEmpty()
        assertTrue(saved.contains("episode=show-a-e1"))
        assertTrue(saved.contains("episode=show-a-e2"))

        SegmentGuess.learn("show-a", episode("show-a-e1", absent = true), trainingAllowed = true)
        val afterWrong = MediaAnalysisFiles.read("segment-guess-v1").orEmpty()
        assertFalse(afterWrong.contains("episode=show-a-e1"))
        assertTrue(afterWrong.contains("episode=show-a-e2"))
        assertEquals(1, SegmentGuess.learnedMarks())

        SegmentGuess.learn("show-a", episode("show-a-e2", keep = false), trainingAllowed = true)
        assertFalse(MediaAnalysisFiles.read("segment-guess-v1").orEmpty().contains("episode="))
        assertEquals(0, SegmentGuess.learnedMarks())
    }
}
