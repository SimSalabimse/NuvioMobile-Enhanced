package com.nuvio.app.features.analysis

import com.nuvio.app.features.player.onDeviceSkipIntervalsFrom
import com.nuvio.app.features.player.segmentTypesSyncedByAnalysis
import com.nuvio.app.features.player.skip.AutoSkipSegmentType
import com.nuvio.app.features.player.skip.SkipInterval
import com.nuvio.app.features.player.skip.resolvePlaybackSkips
import com.nuvio.app.features.player.skip.shouldAutoSkip
import com.nuvio.app.features.player.skip.skipButtonUsesOutline
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SegmentGuessTest {
    @BeforeTest
    fun setUp() {
        SegmentGuess.resetForTests()
    }

    @AfterTest
    fun tearDown() {
        SegmentGuess.resetForTests()
    }

    @Test
    fun learnsFromMarksAndGuessesAnUnmarkedShow() {
        assertEquals("Too few marks to guess (0 learned)", SegmentGuess.statusLine())
        val shows = listOf("show-a", "show-b")
        for (show in shows) {
            for (episode in 1..2) {
                SegmentGuess.learn(show, markedEpisode("$show-e$episode"), trainingAllowed = true)
            }
        }
        assertEquals(4, SegmentGuess.learnedMarks())
        assertEquals("Guess from your marks (4 learned)", SegmentGuess.statusLine())
        val beforeGate = SegmentGuess.learnedMarks()
        SegmentGuess.learn("show-c", markedEpisode("show-c-e1"), trainingAllowed = false)
        assertEquals(beforeGate, SegmentGuess.learnedMarks())

        val unmarked = markedEpisode("show-d-e1").copy(userSegments = emptyMap())
        val guesses = SegmentGuess.rangesFor(unmarked)
        val intro = guesses.single { it.type == "intro" }
        assertEquals(0L, intro.startMs)
        assertEquals(20_000L, intro.endMs)
        assertTrue(guessesThatMayShow(unmarked, guesses).any { it.type == "intro" })
    }

    @Test
    fun aGuessNeverOverridesAHigherSourceOrSkipsOrSubmits() {
        val guess = LearnedRange("intro", 1_000L, 21_000L, "guess/intro")
        val episode = markedEpisode("show-a-e9").copy(userSegments = emptyMap())
        val marked = episode.copy(
            userSegments = mapOf("intro" to UserSegment(0L, 20_000L, durationMs = 120_000L)),
        )
        assertTrue(guessesThatMayShow(marked, listOf(guess)).isEmpty())
        val detected = episode.copy(
            introStartMs = 0L,
            introEndMs = 20_000L,
            introConfidence = SegmentConfidence(agreeingSiblings = 2, avgBitErrors = 1.0),
        )
        assertTrue(guessesThatMayShow(detected, listOf(guess)).isEmpty())
        val printed = episode.copy(learnedRanges = listOf(LearnedRange("intro", 0L, 20_000L, "s1e1/intro/intro")))
        assertTrue(guessesThatMayShow(printed, listOf(guess)).isEmpty())
        val chapter = episode.copy(
            introStartMs = 0L,
            introEndMs = 20_000L,
            chapterTypes = setOf("intro"),
        )
        assertTrue(guessesThatMayShow(chapter, listOf(guess)).isEmpty())

        val online = resolvePlaybackSkips(
            online = listOf(SkipInterval(0.0, 20.0, "intro", "theintrodb")),
            own = emptyList(),
            onDevice = listOf(SkipInterval(1.0, 21.0, "intro", SegmentGuess.PROVIDER)),
        )
        assertEquals("theintrodb", online.first { it.type == "intro" }.provider)

        val own = resolvePlaybackSkips(
            online = emptyList(),
            own = listOf(SkipInterval(0.0, 20.0, "intro", SkipLearning.PROVIDER)),
            onDevice = listOf(SkipInterval(1.0, 21.0, "intro", SegmentGuess.PROVIDER)),
        )
        assertEquals(SkipLearning.PROVIDER, own.first { it.type == "intro" }.provider)

        val onlyGuess = SkipInterval(0.0, 20.0, "intro", SegmentGuess.PROVIDER)
        assertFalse(onlyGuess.shouldAutoSkip(setOf(AutoSkipSegmentType.INTRO)))
        assertTrue(skipButtonUsesOutline(SegmentGuess.PROVIDER))
        assertFalse(skipButtonUsesOutline("on-device"))

        val stored = episode.copy(guessedRanges = listOf(guess))
        assertFalse("intro" in segmentTypesSyncedByAnalysis(stored))
        val offered = onDeviceSkipIntervalsFrom(stored, recapDetection = true, introDetection = true)
        assertEquals(SegmentGuess.PROVIDER, offered.single { it.type == "intro" }.provider)
        assertEquals(1.0, offered.single { it.type == "intro" }.startTime)
    }

    @Test
    fun exportRoundTripAndBenchmarkStayPut() {
        SegmentGuess.learn("show-a", markedEpisode("show-a-e1"), trainingAllowed = true)
        val first = SegmentGuess.exportText()
        assertTrue(first.startsWith("guess-export 1\n"))
        SegmentGuess.resetForTests()
        assertEquals(0, SegmentGuess.learnedMarks())
        assertTrue(SegmentGuess.installExport(first))
        assertEquals(first, SegmentGuess.exportText())
        assertFalse(SegmentGuess.installExport("guess-export 2\n"))

        val firstScore = scoreGuessBenchmark()
        val secondScore = scoreGuessBenchmark()
        assertEquals(firstScore, secondScore)
        assertTrue(firstScore.synthetic)
        assertEquals(8, firstScore.episodes)
        assertEquals(1.0, firstScore.hitRate)
        assertEquals(0.0, firstScore.wrongSkipSeconds)
    }
}

private fun markedEpisode(id: String): MediaAnalysisResult {
    val cut = 120_000L
    val step = 100
    val frames = IntArray((cut / step).toInt())
    for (index in 0 until 200) {
        frames[index] = if (index % 2 == 0) 0 else -1
    }
    return MediaAnalysisResult(
        key = id,
        analyzedAtMs = 1L,
        durationMs = cut,
        fingerprintStepMs = step,
        headFingerprint = encodeFingerprint(frames),
        userSegments = mapOf("intro" to UserSegment(0L, 20_000L, durationMs = cut, id = "intro")),
    )
}
