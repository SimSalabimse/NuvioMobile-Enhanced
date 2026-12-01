package com.nuvio.app.features.analysis

import com.nuvio.app.features.player.onDeviceSkipIntervalsFrom
import com.nuvio.app.features.player.segmentTypesSyncedByAnalysis
import com.nuvio.app.features.player.skip.AutoSkipSegmentType
import com.nuvio.app.features.player.skip.NextEpisodeThresholdMode
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.player.skip.SkipInterval
import com.nuvio.app.features.player.skip.resolvePlaybackSkips
import com.nuvio.app.features.player.skip.shouldAutoSkip
import com.nuvio.app.features.player.skip.skipButtonUsesOutline
import com.nuvio.app.features.player.skipFeedbackSubmitsToIntroDb
import com.nuvio.app.features.player.smartDownloadCreditsStartMs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        assertFalse(skipButtonUsesOutline("heuristic"))
        assertFalse(skipFeedbackSubmitsToIntroDb(SegmentGuess.PROVIDER))
        assertTrue(skipFeedbackSubmitsToIntroDb("theintrodb"))
        assertTrue(skipFeedbackSubmitsToIntroDb("heuristic"))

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
        assertEquals(12, firstScore.episodes)
        // Eight short intros plus four long intros. The four long credits marks use the same
        // frames as the unmarked tail, so a guess there would be the position bug: it is not a
        // hit, and any early outro adds wrong-skip seconds.
        assertEquals(12, firstScore.hits)
        assertEquals(0.75, firstScore.hitRate)
        assertEquals(0.0, firstScore.wrongSkipSeconds)
    }

    @Test
    fun aDeletedOrWrongMarkDropsThatEpisodesExamples() {
        SegmentGuess.learn("show-a", markedEpisode("show-a-e1"), trainingAllowed = true)
        SegmentGuess.learn("show-a", markedEpisode("show-a-e2"), trainingAllowed = true)
        assertEquals(2, SegmentGuess.learnedMarks())

        val wrong = markedEpisode("show-a-e1").copy(
            userSegments = mapOf(
                "intro" to UserSegment(0L, 20_000L, durationMs = 120_000L, absent = true, id = "intro"),
            ),
        )
        SegmentGuess.learn("show-a", wrong, trainingAllowed = true)
        assertEquals(1, SegmentGuess.learnedMarks())
        assertFalse(SegmentGuess.exportText().contains("episode=show-a-e1"))
        assertTrue(SegmentGuess.exportText().contains("episode=show-a-e2"))

        SegmentGuess.learn("show-a", markedEpisode("show-a-e2").copy(userSegments = emptyMap()), trainingAllowed = true)
        assertEquals(0, SegmentGuess.learnedMarks())
        assertFalse(SegmentGuess.exportText().contains("episode="))
    }

    @Test
    fun lateCreditsDoNotGuessTheTailAndAGuessDoesNotStartTheNextEpisode() {
        for (show in listOf("show-a", "show-b", "show-c", "show-d")) {
            SegmentGuess.learn(show, fortyFourMinuteCut("$show-long", marked = true), trainingAllowed = true)
        }
        val probe = fortyFourMinuteCut("show-e-long", marked = false)
        val outro = SegmentGuess.rangesFor(probe).firstOrNull { it.type == "outro" }
        val earlyTail = 29 * 60_000L + 41_000L
        assertTrue(outro == null || outro.startMs >= 42 * 60_000L, "outro started at ${outro?.startMs}")
        assertTrue(outro == null || outro.startMs > earlyTail)

        val duration = 44L * 60_000L
        val guessedCredits = SkipInterval(earlyTail / 1000.0, duration / 1000.0, "outro", SegmentGuess.PROVIDER)
        assertFalse(
            PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
                positionMs = earlyTail,
                durationMs = duration,
                skipIntervals = listOf(guessedCredits),
                thresholdMode = NextEpisodeThresholdMode.PERCENTAGE,
                thresholdPercent = 97f,
                thresholdMinutesBeforeEnd = 1f,
            ),
        )
        val realCredits = SkipInterval(43 * 60.0, duration / 1000.0, "outro", "theintrodb")
        assertTrue(
            PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
                positionMs = 43 * 60_000L,
                durationMs = duration,
                skipIntervals = listOf(realCredits),
                thresholdMode = NextEpisodeThresholdMode.PERCENTAGE,
                thresholdPercent = 97f,
                thresholdMinutesBeforeEnd = 1f,
            ),
        )
        assertNull(smartDownloadCreditsStartMs(listOf(guessedCredits)))
        assertEquals(43L * 60_000L, smartDownloadCreditsStartMs(listOf(guessedCredits, realCredits)))
    }
}

private fun fortyFourMinuteCut(id: String, marked: Boolean): MediaAnalysisResult {
    val duration = 44L * 60_000L
    val creditsStart = 43L * 60_000L
    val step = 100
    val total = (duration / step).toInt()
    val frames = IntArray(total)
    val headCount = (HEAD_FINGERPRINT_MS / step).toInt()
    val tailCount = (TAIL_FINGERPRINT_MS / step).toInt()
    val tailStart = total - tailCount
    val segments = if (!marked) {
        emptyMap()
    } else {
        mapOf(
            "intro" to UserSegment(0L, 20_000L, durationMs = duration, id = "intro"),
            "outro" to UserSegment(creditsStart, duration, durationMs = duration, id = "outro"),
        )
    }
    return MediaAnalysisResult(
        key = id,
        analyzedAtMs = 1L,
        durationMs = duration,
        fingerprintStepMs = step,
        headFingerprint = encodeFingerprint(frames.copyOfRange(0, headCount)),
        tailFingerprint = encodeFingerprint(frames.copyOfRange(tailStart, total)),
        tailStartMs = tailStart * step.toLong(),
        userSegments = segments,
    )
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
