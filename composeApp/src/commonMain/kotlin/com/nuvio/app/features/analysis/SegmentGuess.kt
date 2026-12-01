package com.nuvio.app.features.analysis

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Stage 2. A small on-device labeller over the same 100 ms fingerprint frames stage 1 stores.
 *
 * Core ML's updatable model (`MLUpdateTask`) is iOS-only, so the Android host tests and the
 * phone would not share one learner. This is a nearest-mean classifier in common Kotlin:
 * each saved mark becomes one feature vector, each class keeps its mean, and a frame is
 * labelled by the nearest mean. Updating it is replacing that mark's vector and recomputing
 * the mean. Nothing is uploaded. TheIntroDB's public times are not examples.
 *
 * Results are provider [PROVIDER] ("Guess"). They are not auto-skipped and not auto-submitted.
 * The post-credits scene uses "heuristic" and is not a Guess.
 */
internal object SegmentGuess {
    const val PROVIDER = "guess"
    const val MIN_MARKS = 4

    /**
     * Stage 1's print teach loop stays as it is. Guesses are attached beside it, not by
     * turning that loop on for a show that has no prints.
     */
    const val ENABLED = false
    const val EXPORT_VERSION = 1
    private const val FILE = "segment-guess-v1"
    private const val MAX_EXAMPLES = 400

    private val lock = SynchronizedObject()
    private val learnedState = MutableStateFlow(0)
    private var examples = listOf<GuessExample>()
    private var loaded = false

    val learnedCount: StateFlow<Int> = learnedState.asStateFlow()

    fun learnedMarks(): Int = learnedState.value

    fun statusLine(count: Int = learnedMarks()): String =
        if (count < MIN_MARKS) {
            "Too few marks to guess ($count learned)"
        } else {
            "Guess from your marks ($count learned)"
        }

    /**
     * Learn from this episode's own marks. A closed analysis gate passes
     * [trainingAllowed] false and leaves the model as it was.
     */
    fun learn(showId: String, episode: MediaAnalysisResult, trainingAllowed: Boolean) {
        if (!trainingAllowed || showId.isBlank()) return
        ensureLoaded()
        val fresh = examplesFor(showId, episode)
        synchronized(lock) {
            val kept = examples.filterNot { it.showId == showId && it.episodeId == episode.key }
            examples = (kept + fresh).takeLast(MAX_EXAMPLES)
            learnedState.value = examples.count { it.type != "content" }
            persistLocked()
        }
    }

    fun rangesFor(episode: MediaAnalysisResult): List<LearnedRange> {
        ensureLoaded()
        val snapshot = synchronized(lock) { examples }
        return rangesForExamples(snapshot, episode)
    }

    fun exportText(): String {
        ensureLoaded()
        val snapshot = synchronized(lock) { examples }
        return render(snapshot)
    }

    /** Replace the on-device examples with a file in this format. Returns false if it is not version 1. */
    fun installExport(text: String): Boolean {
        val parsed = parseExport(text) ?: return false
        synchronized(lock) {
            examples = parsed
            loaded = true
            learnedState.value = examples.count { it.type != "content" }
            persistLocked()
        }
        return true
    }

    fun resetForTests() {
        synchronized(lock) {
            examples = emptyList()
            loaded = true
            learnedState.value = 0
        }
        runCatching { MediaAnalysisFiles.delete(FILE) }
    }

    private fun ensureLoaded() {
        if (loaded) return
        val text = runCatching { MediaAnalysisFiles.read(FILE) }.getOrNull()
        synchronized(lock) {
            if (loaded) return
            examples = text?.let(::parseExport) ?: emptyList()
            learnedState.value = examples.count { it.type != "content" }
            loaded = true
        }
    }

    private fun persistLocked() {
        val text = render(examples)
        runCatching { MediaAnalysisFiles.write(FILE, text) }
    }
}

internal data class GuessExample(
    val showId: String,
    val episodeId: String,
    val cutLengthMs: Long,
    val markId: String,
    val type: String,
    val startMs: Long,
    val endMs: Long,
    val features: DoubleArray,
)

internal fun examplesFor(showId: String, episode: MediaAnalysisResult): List<GuessExample> {
    val marks = episode.storedUserMarks().mapNotNull { mark ->
        if (mark.type !in setOf("intro", "recap", "outro", "preview")) return@mapNotNull null
        val segment = episode.userSegments.entries.firstOrNull { (key, stored) ->
            stored.id.ifBlank { key } == mark.id
        }?.value ?: return@mapNotNull null
        if (!segment.canTeach) return@mapNotNull null
        mark
    }
    if (marks.isEmpty()) return emptyList()
    val out = ArrayList<GuessExample>(marks.size + 1)
    for (mark in marks) {
        val features = meanFeatures(episode, mark.type, mark.startMs, mark.endMs) ?: continue
        out += GuessExample(
            showId = showId,
            episodeId = episode.key,
            cutLengthMs = episode.durationMs,
            markId = mark.id,
            type = mark.type,
            startMs = mark.startMs,
            endMs = mark.endMs,
            features = features,
        )
    }
    if (out.isEmpty()) return emptyList()
    contentFeatures(episode, marks)?.let { features ->
        out += GuessExample(
            showId = showId,
            episodeId = episode.key,
            cutLengthMs = episode.durationMs,
            markId = "content",
            type = "content",
            startMs = 0L,
            endMs = 0L,
            features = features,
        )
    }
    return out
}

internal fun rangesForExamples(examples: List<GuessExample>, episode: MediaAnalysisResult): List<LearnedRange> {
    val marks = examples.count { it.type != "content" }
    if (marks < SegmentGuess.MIN_MARKS) return emptyList()
    val means = classMeans(examples)
    val content = means["content"] ?: return emptyList()
    val usable = means.filter { (type, mean) ->
        type != "content" && distance(mean, content) >= 0.75
    }
    if (usable.isEmpty()) return emptyList()
    val guesses = ArrayList<LearnedRange>(usable.size)
    for (type in listOf("intro", "recap")) {
        bestRun(episode, type, head = true, usable, content)?.let { guesses += it }
    }
    for (type in listOf("outro", "preview")) {
        bestRun(episode, type, head = false, usable, content)?.let { guesses += it }
    }
    return guesses
}

/**
 * A guess is shown only when this episode has no mark, chapter, scored detection, or stage 1
 * print for that type. His marks, TheIntroDB, and Detected stay in front of it.
 */
internal fun guessesThatMayShow(
    episode: MediaAnalysisResult,
    guesses: List<LearnedRange>,
): List<LearnedRange> = guesses.filter { range ->
    range.type !in episode.userSegments &&
        range.type !in episode.chapterTypes &&
        episode.learnedRanges.none { it.type == range.type } &&
        !episodeOwnsDetected(episode, range.type)
}

internal fun episodeOwnsDetected(episode: MediaAnalysisResult, type: String): Boolean {
    if (type in episode.userSegments || type in episode.chapterTypes) return true
    val primary = when (type) {
        "intro" -> episode.introStartMs != null && episode.introEndMs != null
        "outro" -> episode.creditsStartMs != null && episode.creditsEndMs != null
        "recap" -> episode.recapStartMs != null && episode.recapEndMs != null
        "preview" -> episode.previewStartMs != null && episode.previewEndMs != null
        else -> false
    }
    if (!primary) return false
    val printed = episode.learnedRanges.any { it.type == type }
    if (printed) return false
    return when (type) {
        "intro" -> episode.introConfidence != null
        "outro" -> episode.creditsConfidence != null
        else -> true
    }
}

private fun bestRun(
    episode: MediaAnalysisResult,
    type: String,
    head: Boolean,
    means: Map<String, DoubleArray>,
    content: DoubleArray,
): LearnedRange? {
    if (type !in means) return null
    val window = framesOf(episode, head) ?: return null
    val labels = Array(window.frames.size) { index ->
        classify(frameFeatures(index, window, episode), means, content)
    }
    closeGaps(labels)
    var best: LearnedRange? = null
    var bestLength = 0L
    var index = 0
    while (index < labels.size) {
        if (labels[index] != type) {
            index++
            continue
        }
        var end = index + 1
        while (end < labels.size && labels[end] == type) end++
        val startMs = window.originMs + index * window.stepMs
        val endMs = window.originMs + end * window.stepMs
        val length = endMs - startMs
        if (lengthAllowed(type, startMs, endMs) && length > bestLength) {
            bestLength = length
            best = LearnedRange(type, startMs, endMs, "guess/$type")
        }
        index = end
    }
    return best
}

private fun closeGaps(labels: Array<String>) {
    var index = 0
    while (index < labels.size) {
        val type = labels[index]
        if (type == "content") {
            index++
            continue
        }
        var end = index + 1
        while (end < labels.size) {
            if (labels[end] == type) {
                end++
                continue
            }
            var look = end
            var found = -1
            while (look < labels.size && look - end <= 20) {
                if (labels[look] == type) {
                    found = look
                    break
                }
                if (labels[look] != "content") break
                look++
            }
            if (found < 0) break
            for (fill in end until found) labels[fill] = type
            end = found
        }
        index = end.coerceAtLeast(index + 1)
    }
}

private fun classify(
    features: DoubleArray,
    means: Map<String, DoubleArray>,
    content: DoubleArray,
): String {
    val contentDistance = distance(features, content)
    var bestType = "content"
    var bestDistance = contentDistance
    for ((type, mean) in means) {
        val candidate = distance(features, mean)
        if (candidate < bestDistance) {
            bestDistance = candidate
            bestType = type
        }
    }
    if (bestType == "content") return "content"
    if (bestDistance + 0.25 >= contentDistance) return "content"
    return bestType
}

private fun classMeans(examples: List<GuessExample>): Map<String, DoubleArray> {
    val sums = HashMap<String, DoubleArray>()
    val counts = HashMap<String, Int>()
    for (example in examples) {
        val sum = sums.getOrPut(example.type) { DoubleArray(6) }
        for (index in example.features.indices) sum[index] += example.features[index]
        counts[example.type] = (counts[example.type] ?: 0) + 1
    }
    return sums.mapValues { (type, sum) ->
        val count = (counts[type] ?: 1).toDouble()
        DoubleArray(sum.size) { sum[it] / count }
    }
}

private data class FrameWindow(val frames: IntArray, val originMs: Long, val stepMs: Int)

private fun framesOf(episode: MediaAnalysisResult, head: Boolean): FrameWindow? {
    val encoded = if (head) episode.headFingerprint else episode.tailFingerprint
    val frames = decodeFingerprint(encoded)
    if (frames.size < 20) return null
    val step = episode.fingerprintStepMs.coerceAtLeast(1)
    val origin = if (head) 0L else episode.tailStartMs
    return FrameWindow(frames, origin, step)
}

private fun meanFeatures(
    episode: MediaAnalysisResult,
    type: String,
    startMs: Long,
    endMs: Long,
): DoubleArray? {
    val head = type == "intro" || type == "recap"
    val window = framesOf(episode, head) ?: return null
    val from = ((startMs - window.originMs) / window.stepMs).toInt()
    val to = ((endMs - window.originMs) / window.stepMs).toInt()
    if (from < 0 || to > window.frames.size || to - from < 20) return null
    return average(from until to) { frameFeatures(it, window, episode) }
}

private fun contentFeatures(
    episode: MediaAnalysisResult,
    marks: List<StoredUserMark>,
): DoubleArray? {
    val head = framesOf(episode, head = true)
    val tail = framesOf(episode, head = false)
    if (head == null && tail == null) return null
    val headEnd = head?.let { it.originMs + it.frames.size.toLong() * it.stepMs } ?: Long.MIN_VALUE
    val sum = DoubleArray(6)
    var count = 0
    for (window in listOfNotNull(head, tail)) {
        val overlapsHead = window !== head && head != null
        for (index in window.frames.indices) {
            val time = window.originMs + index * window.stepMs.toLong()
            if (overlapsHead && time < headEnd) continue
            if (marks.any { time >= it.startMs && time < it.endMs }) continue
            val row = frameFeatures(index, window, episode)
            for (column in row.indices) sum[column] += row[column]
            count++
        }
    }
    if (count < 20) return null
    return DoubleArray(sum.size) { sum[it] / count }
}

private fun frameFeatures(index: Int, window: FrameWindow, episode: MediaAnalysisResult): DoubleArray {
    val time = window.originMs + index * window.stepMs.toLong()
    val position = if (episode.durationMs > 0L) {
        (time.toDouble() / episode.durationMs).coerceIn(0.0, 1.0)
    } else {
        0.0
    }
    val neighbor = if (index + 1 < window.frames.size) window.frames[index + 1] else window.frames[index]
    val change = (window.frames[index] xor neighbor).countOneBits() / 32.0
    val busy = if (change > 0.25) 1.0 else 0.0
    val silent = if (episode.silentRanges.any { time >= it.startMs && time < it.endMs }) 1.0 else 0.0
    val black = if (episode.blackRanges.any { time >= it.startMs && time < it.endMs }) 1.0 else 0.0
    val head = if (position < 0.25) 1.0 else 0.0
    return doubleArrayOf(position, change, busy, silent, black, head)
}

private fun average(indexes: Iterable<Int>, feature: (Int) -> DoubleArray): DoubleArray {
    val sum = DoubleArray(6)
    var count = 0
    for (index in indexes) {
        val row = feature(index)
        for (column in row.indices) sum[column] += row[column]
        count++
    }
    if (count == 0) return sum
    return DoubleArray(sum.size) { sum[it] / count }
}

private fun distance(left: DoubleArray, right: DoubleArray): Double {
    var sum = 0.0
    val limit = minOf(left.size, right.size)
    for (index in 0 until limit) {
        val delta = left[index] - right[index]
        sum += delta * delta
    }
    return sqrt(sum)
}

private fun render(examples: List<GuessExample>): String = buildString {
    append("guess-export ")
    append(SegmentGuess.EXPORT_VERSION)
    append('\n')
    for (example in examples) {
        append("show=").append(example.showId).append('\n')
        append("episode=").append(example.episodeId).append('\n')
        append("cutMs=").append(example.cutLengthMs).append('\n')
        append("mark=").append(example.markId).append('\n')
        append("type=").append(example.type).append('\n')
        append("startMs=").append(example.startMs).append('\n')
        append("endMs=").append(example.endMs).append('\n')
        append("features=")
        append(example.features.joinToString(",") { formatFeature(it) })
        append("\n\n")
    }
}

internal fun parseExport(text: String): List<GuessExample>? {
    val lines = text.trim().lineSequence().toList()
    if (lines.isEmpty() || lines.first() != "guess-export ${SegmentGuess.EXPORT_VERSION}") return null
    val out = ArrayList<GuessExample>()
    val fields = HashMap<String, String>()
    fun flush(): Boolean {
        if (fields.isEmpty()) return true
        val features = fields["features"]?.split(",")?.mapNotNull { it.toDoubleOrNull() } ?: return false
        if (features.size != 6) return false
        val type = fields["type"] ?: return false
        out += GuessExample(
            showId = fields["show"] ?: return false,
            episodeId = fields["episode"] ?: return false,
            cutLengthMs = fields["cutMs"]?.toLongOrNull() ?: return false,
            markId = fields["mark"] ?: return false,
            type = type,
            startMs = fields["startMs"]?.toLongOrNull() ?: return false,
            endMs = fields["endMs"]?.toLongOrNull() ?: return false,
            features = features.toDoubleArray(),
        )
        fields.clear()
        return true
    }
    for (line in lines.drop(1)) {
        if (line.isBlank()) {
            if (!flush()) return null
            continue
        }
        val key = line.substringBefore('=')
        val value = line.substringAfter('=', "")
        if (key.isBlank() || !line.contains('=')) return null
        fields[key] = value
    }
    if (!flush()) return null
    return out
}

private fun formatFeature(value: Double): String {
    val negative = value < 0.0
    val scaled = round(kotlin.math.abs(value) * 10_000.0).toLong()
    val whole = scaled / 10_000
    val fraction = (scaled % 10_000).toString().padStart(4, '0')
    return (if (negative) "-" else "") + "$whole.$fraction"
}
