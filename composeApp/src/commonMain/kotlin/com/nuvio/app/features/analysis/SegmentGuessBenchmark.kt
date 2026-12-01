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

internal val FROZEN_GUESS_BENCHMARK: List<GuessBenchmarkMark> = listOf(
    GuessBenchmarkMark("show-a", "show-a-e1", 120_000L, "mark-a1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-a", "show-a-e2", 120_000L, "mark-a2", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-b", "show-b-e1", 120_000L, "mark-b1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-b", "show-b-e2", 120_000L, "mark-b2", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-c", "show-c-e1", 120_000L, "mark-c1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-c", "show-c-e2", 120_000L, "mark-c2", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-d", "show-d-e1", 120_000L, "mark-d1", "intro", 0L, 20_000L),
    GuessBenchmarkMark("show-d", "show-d-e2", 120_000L, "mark-d2", "intro", 0L, 20_000L),
)

/**
 * Hold out one show at a time so a test show is never in that fold's training.
 * [synthetic] is true: the frames are made from the mark times, not from a file.
 */
internal fun scoreGuessBenchmark(
    marks: List<GuessBenchmarkMark> = FROZEN_GUESS_BENCHMARK,
): GuessBenchmarkReport {
    val shows = marks.map { it.showId }.distinct()
    var episodes = 0
    var hits = 0
    var wrongMs = 0L
    for (heldOut in shows) {
        val training = marks.filter { it.showId != heldOut }.flatMap { mark ->
            examplesFor(mark.showId, benchmarkEpisode(mark, marked = true))
        }
        for (mark in marks.filter { it.showId == heldOut }) {
            val guess = rangesForExamples(training, benchmarkEpisode(mark, marked = false))
                .firstOrNull { it.type == mark.type }
            episodes += 1
            val overlap = if (guess == null) 0L else overlapMs(guess.startMs, guess.endMs, mark.startMs, mark.endMs)
            val markLength = (mark.endMs - mark.startMs).coerceAtLeast(1L)
            if (overlap * 2 >= markLength) hits += 1
            if (guess != null) wrongMs += (guess.endMs - guess.startMs - overlap).coerceAtLeast(0L)
        }
    }
    return GuessBenchmarkReport(
        synthetic = true,
        episodes = episodes,
        hits = hits,
        hitRate = if (episodes == 0) 0.0 else hits.toDouble() / episodes,
        wrongSkipSeconds = wrongMs / 1000.0,
    )
}

private fun benchmarkEpisode(mark: GuessBenchmarkMark, marked: Boolean): MediaAnalysisResult {
    val step = 100
    val total = (mark.cutLengthMs / step).toInt()
    val frames = IntArray(total)
    val from = (mark.startMs / step).toInt().coerceIn(0, total)
    val to = (mark.endMs / step).toInt().coerceIn(from, total)
    for (index in from until to) {
        frames[index] = if ((index - from) % 2 == 0) 0 else -1
    }
    val segment = if (marked) {
        mapOf(mark.type to UserSegment(mark.startMs, mark.endMs, durationMs = mark.cutLengthMs, id = mark.markId))
    } else {
        emptyMap()
    }
    return MediaAnalysisResult(
        key = mark.episodeId,
        analyzedAtMs = 1L,
        durationMs = mark.cutLengthMs,
        fingerprintStepMs = step,
        headFingerprint = encodeFingerprint(frames),
        userSegments = segment,
    )
}

private fun overlapMs(start: Long, end: Long, markStart: Long, markEnd: Long): Long {
    val from = maxOf(start, markStart)
    val to = minOf(end, markEnd)
    return (to - from).coerceAtLeast(0L)
}
