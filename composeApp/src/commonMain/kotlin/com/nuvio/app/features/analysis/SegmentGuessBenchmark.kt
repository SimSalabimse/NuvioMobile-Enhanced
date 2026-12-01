package com.nuvio.app.features.analysis

/**
 * Frozen mark list for the stage 2 scorer. Ids and cut length only. No picture and no audio.
 * The scorer builds synthetic frames from the mark times, so the report says synthetic.
 */
internal data class GuessBenchmarkMark(
    val showId: String,
    val episodeId: String,
    val cutLengthMs: Long,
    val markId: String,
    val type: String,
    val startMs: Long,
    val endMs: Long,
)

internal data class GuessBenchmarkReport(
    val synthetic: Boolean,
    val episodes: Int,
    val hits: Int,
    val hitRate: Double,
    val wrongSkipSeconds: Double,
)

private const val LONG_CUT_MS = 44L * 60_000L
private const val LONG_CREDITS_START_MS = 43L * 60_000L

internal val FROZEN_GUESS_BENCHMARK: List<GuessBenchmarkMark> = listOf(
    GuessBenchmarkMark("show-a", "show-a-e1", 120_000L, "mark-a1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-a", "show-a-e2", 120_000L, "mark-a2", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-b", "show-b-e1", 120_000L, "mark-b1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-b", "show-b-e2", 120_000L, "mark-b2", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-c", "show-c-e1", 120_000L, "mark-c1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-c", "show-c-e2", 120_000L, "mark-c2", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-d", "show-d-e1", 120_000L, "mark-d1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-d", "show-d-e2", 120_000L, "mark-d2", "intro", 0L, 20_000L),
) + listOf("show-a", "show-b", "show-c", "show-d").flatMap { show ->
    listOf(
        GuessBenchmarkMark(show, "$show-long", LONG_CUT_MS, "$show-long-intro", "intro", 0L, 20_000L),
        GuessBenchmarkMark(
            show,
            "$show-long",
            LONG_CUT_MS,
            "$show-long-outro",
            "outro",
            LONG_CREDITS_START_MS,
            LONG_CUT_MS,
        ),
    )
}

/**
 * Hold out one show at a time so a test show is never in that fold's training.
 * [synthetic] is true: the frames are made from the mark times, not from a file.
 */
internal fun scoreGuessBenchmark(
    marks: List<GuessBenchmarkMark> = FROZEN_GUESS_BENCHMARK,
): GuessBenchmarkReport {
    val shows = marks.map { it.showId }.distinct()
    val episodesByKey = marks.groupBy { it.showId to it.episodeId }
    var episodes = 0
    var hits = 0
    var scored = 0
    var wrongMs = 0L
    for (heldOut in shows) {
        val training = episodesByKey
            .filter { (key, _) -> key.first != heldOut }
            .flatMap { (key, episodeMarks) ->
                examplesFor(key.first, benchmarkEpisode(episodeMarks, marked = true))
            }
        for ((_, episodeMarks) in episodesByKey.filter { it.key.first == heldOut }) {
            val guesses = rangesForExamples(training, benchmarkEpisode(episodeMarks, marked = false))
            episodes += 1
            for (mark in episodeMarks) {
                scored += 1
                val guess = guesses.firstOrNull { it.type == mark.type }
                val overlap = if (guess == null) 0L else overlapMs(guess.startMs, guess.endMs, mark.startMs, mark.endMs)
                val markLength = (mark.endMs - mark.startMs).coerceAtLeast(1L)
                if (overlap * 2 >= markLength) hits += 1
                if (guess != null) wrongMs += (guess.endMs - guess.startMs - overlap).coerceAtLeast(0L)
            }
        }
    }
    return GuessBenchmarkReport(
        synthetic = true,
        episodes = episodes,
        hits = hits,
        hitRate = if (scored == 0) 0.0 else hits.toDouble() / scored,
        wrongSkipSeconds = wrongMs / 1000.0,
    )
}

private fun benchmarkEpisode(marks: List<GuessBenchmarkMark>, marked: Boolean): MediaAnalysisResult {
    val sample = marks.first()
    val step = 100
    val total = (sample.cutLengthMs / step).toInt()
    val frames = IntArray(total)
    for (mark in marks) {
        // Credits on a long cut use the same frames as the unmarked tail. Position is then
        // the only difference, which is what used to start an outro at the tail window.
        if (sample.cutLengthMs > HEAD_FINGERPRINT_MS && (mark.type == "outro" || mark.type == "preview")) continue
        val from = (mark.startMs / step).toInt().coerceIn(0, total)
        val to = (mark.endMs / step).toInt().coerceIn(from, total)
        for (index in from until to) {
            frames[index] = if ((index - from) % 2 == 0) 0 else -1
        }
    }
    val headCount = minOf(total, (HEAD_FINGERPRINT_MS / step).toInt())
    val tailCount = minOf(total, (TAIL_FINGERPRINT_MS / step).toInt())
    val tailStartIndex = (total - tailCount).coerceAtLeast(0)
    val splitTail = sample.cutLengthMs > HEAD_FINGERPRINT_MS
    val segment = if (marked) {
        marks.associate { mark ->
            mark.type to UserSegment(mark.startMs, mark.endMs, durationMs = sample.cutLengthMs, id = mark.markId)
        }
    } else {
        emptyMap()
    }
    return MediaAnalysisResult(
        key = sample.episodeId,
        analyzedAtMs = 1L,
        durationMs = sample.cutLengthMs,
        fingerprintStepMs = step,
        headFingerprint = encodeFingerprint(frames.copyOfRange(0, headCount)),
        tailFingerprint = if (splitTail) encodeFingerprint(frames.copyOfRange(tailStartIndex, total)) else null,
        tailStartMs = if (splitTail) tailStartIndex * step.toLong() else 0L,
        userSegments = segment,
    )
}

private fun overlapMs(start: Long, end: Long, markStart: Long, markEnd: Long): Long {
    val from = maxOf(start, markStart)
    val to = minOf(end, markEnd)
    return (to - from).coerceAtLeast(0L)
}
