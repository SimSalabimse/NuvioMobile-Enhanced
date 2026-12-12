package com.nuvio.app.features.diagnostics

import com.nuvio.app.features.profiles.ProfilePinCrypto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val BEHAVIOUR_LOG_MAX_BYTES = 4 * 1024 * 1024
internal const val BEHAVIOUR_FLUSH_EVENTS = 64
internal const val BEHAVIOUR_UPLOAD_INTERVAL_MS = 6L * 60L * 60L * 1000L
internal const val TELEMETRY_MAX_GZIP_BYTES = 512 * 1024
internal const val TELEMETRY_PRUNE_AFTER_MS = 30L * 24L * 60L * 60L * 1000L

internal fun telemetryPruneBefore(nowMs: Long): Long = nowMs - TELEMETRY_PRUNE_AFTER_MS

/** Two chunks, together at most [maxBytes]. The older chunk is dropped when the newer one fills. */
internal class BehaviourRing(private val maxBytes: Int = BEHAVIOUR_LOG_MAX_BYTES) {
    var previous: String = ""
        private set
    var active: String = ""
        private set

    fun append(line: String) {
        val next = if (line.endsWith("\n")) line else line + "\n"
        if (next.encodeToByteArray().size > maxBytes) return
        val half = (maxBytes / 2).coerceAtLeast(1)
        if (active.encodeToByteArray().size + next.encodeToByteArray().size > half) {
            previous = active
            active = ""
        }
        active += next
        if (previous.encodeToByteArray().size + active.encodeToByteArray().size > maxBytes) {
            previous = ""
        }
    }

    /**
     * Keep what is already on disk. A log inside the cap is kept as stored.
     * A larger one keeps its newest bytes, starting on a whole line.
     * Returns true when bytes were dropped, so the caller can write the tail back.
     * Re-appending every line encodes the growing text each time and stalls launch.
     */
    fun restore(previous: String, active: String): Boolean {
        val older = previous.encodeToByteArray()
        val newer = active.encodeToByteArray()
        if (older.size + newer.size <= maxBytes) {
            this.previous = previous
            this.active = active
            return false
        }
        val kept = tailWithin(older, newer, maxBytes)
        val (prev, act) = splitChunks(kept, maxBytes)
        this.previous = prev
        this.active = act
        return true
    }

    fun bytes(): Int = previous.encodeToByteArray().size + active.encodeToByteArray().size

    fun clear() {
        previous = ""
        active = ""
    }
}

/** Newest [maxBytes], dropping the older chunk first and skipping a line sliced in half. */
private fun tailWithin(older: ByteArray, newer: ByteArray, maxBytes: Int): ByteArray {
    if (maxBytes <= 0) return ByteArray(0)
    val tail = if (newer.size >= maxBytes) {
        dropPartialFirstLine(newer, maxBytes)
    } else {
        val room = maxBytes - newer.size
        val head = if (older.size <= room) older else dropPartialFirstLine(older, room)
        if (head.isEmpty()) newer else head + newer
    }
    return if (tail.size <= maxBytes) tail else dropPartialFirstLine(tail, maxBytes)
}

private fun dropPartialFirstLine(bytes: ByteArray, maxBytes: Int): ByteArray {
    if (maxBytes <= 0 || bytes.isEmpty()) return ByteArray(0)
    if (bytes.size <= maxBytes) return bytes
    var start = bytes.size - maxBytes
    if (bytes[start - 1] != '\n'.code.toByte()) {
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        if (start >= bytes.size) return ByteArray(0)
        start++
    }
    if (start >= bytes.size) return ByteArray(0)
    return bytes.copyOfRange(start, bytes.size)
}

/** Older half, then newer half, split on a newline so each chunk stays a whole line. */
private fun splitChunks(bytes: ByteArray, maxBytes: Int): Pair<String, String> {
    if (bytes.isEmpty()) return "" to ""
    val half = (maxBytes / 2).coerceAtLeast(1)
    if (bytes.size <= half) return "" to bytes.decodeToString()
    var split = minOf(half, bytes.size)
    while (split > 0 && bytes[split - 1] != '\n'.code.toByte()) split--
    if (split == 0) {
        split = minOf(half, bytes.size)
        while (split < bytes.size && bytes[split - 1] != '\n'.code.toByte()) split++
        if (split >= bytes.size) return "" to bytes.decodeToString()
    }
    return bytes.copyOfRange(0, split).decodeToString() to bytes.copyOfRange(split, bytes.size).decodeToString()
}

/** SHA-256 of the per-install salt and the id, first 12 hex characters. The plain id is not returned. */
internal fun behaviourContentId(salt: String, id: String): String {
    val digest = ProfilePinCrypto.sha256Hex(salt + "\u0000" + id)
    return digest.take(12)
}

internal const val BEHAVIOUR_POSITION_BUCKET_MS = 30_000L
internal const val BEHAVIOUR_METRIC_MAX_BYTES = 32 * 1024

private val behaviourJson = Json { encodeDefaults = true }

/** One event. Empty fields stay valid JSON. [t] is epoch milliseconds, [seq] restarts each launch. */
internal fun behaviourEventLine(
    kind: String,
    fields: Map<String, String>,
    t: Long,
    seq: Long,
    launch: String,
): String {
    val obj = buildJsonObject {
        put("t", t)
        put("seq", seq)
        put("launch", launch.take(32))
        put("kind", kind.take(32))
        fields.forEach { (key, value) ->
            val name = jsonToken(key).take(32)
            if (name.isEmpty()) return@forEach
            val limit = if (name == "payload") BEHAVIOUR_METRIC_MAX_BYTES else 80
            put(name, value.take(limit))
        }
    }
    return behaviourJson.encodeToString(JsonObject.serializer(), obj)
}

internal fun behaviourPositionBucket(positionMs: Long): Long {
    if (positionMs < 0L) return -1L
    return positionMs / BEHAVIOUR_POSITION_BUCKET_MS
}

internal fun behaviourLaunchId(): String =
    ProfilePinCrypto.secureRandomBytes(8).joinToString(separator = "") { byte ->
        (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }

private val behaviourUrl = Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s"'<>]+""")
private val behaviourPath = Regex("""[^\s"'<>]*[/\\][^\s"'<>]*""")
private val behaviourAddress = Regex("""[^\s"'<>@]+@[^\s"'<>@]+""")

/**
 * One MetricKit payload. Paths become `<path>`, URLs `<url>`, addresses `<addr>`.
 * The rest of the payload stays. Nothing over 32 KB is kept.
 */
internal fun behaviourRawLine(line: String): String? {
    if (line.encodeToByteArray().size > BEHAVIOUR_METRIC_MAX_BYTES) return null
    val one = line.replace("\n", " ").replace("\r", " ").trim()
    if (one.isEmpty()) return null
    val redacted = behaviourAddress.replace(
        behaviourPath.replace(behaviourUrl.replace(one, "<url>"), "<path>"),
        "<addr>",
    )
    return redacted.take(BEHAVIOUR_METRIC_MAX_BYTES).ifEmpty { null }
}

internal data class FeltOffMarker(
    val label: String,
    val value: String,
    val hint: String,
    val motionMillis: Int,
)

/** The marker keeps its name for VoiceOver. Reduce Motion snaps the state change. */
internal fun feltOffMarker(marked: Boolean, reduceMotion: Boolean) = FeltOffMarker(
    label = "Something felt off",
    value = if (marked) "Marked" else "Not marked",
    hint = "Saves a marker on this phone",
    motionMillis = if (reduceMotion) 0 else 160,
)

/** A note is one short line. A URL, address, or path is dropped. */
internal fun behaviourNote(raw: String?): String {
    val line = raw?.lineSequence()?.firstOrNull()?.trim().orEmpty().take(80)
    if (line.isEmpty()) return ""
    val lower = line.lowercase()
    if (lower.contains("http") || lower.contains("@") || line.contains("/") || line.contains("\\")) return ""
    return line
}

internal fun telemetryMayUpload(
    enrolled: Boolean,
    shareEnabled: Boolean,
    onWifi: Boolean,
    expensive: Boolean,
    constrained: Boolean,
    lowPowerMode: Boolean,
    lastUploadMs: Long,
    nowMs: Long,
): Boolean {
    if (!enrolled || !shareEnabled || !onWifi || expensive || constrained || lowPowerMode) return false
    return lastUploadMs <= 0L || nowMs - lastUploadMs >= BEHAVIOUR_UPLOAD_INTERVAL_MS
}

/** Local batches stay until the server answers 2xx. */
internal fun telemetryDeleteLocalBatch(statusCode: Int): Boolean = statusCode in 200..299

private fun jsonToken(value: String): String =
    value.replace("\\", "").replace("\"", "").replace("\n", " ").take(80)

internal interface BehaviourDisk {
    fun read(): Pair<String, String>
    fun write(active: String, previous: String)
    fun readSnapshot(): String
    fun writeSnapshot(text: String)
    fun deleteSnapshot()
}

internal class MemoryBehaviourDisk : BehaviourDisk {
    var previous: String = ""
    var active: String = ""
    var snapshot: String = ""

    override fun read(): Pair<String, String> = previous to active
    override fun write(active: String, previous: String) {
        this.active = active
        this.previous = previous
    }
    override fun readSnapshot(): String = snapshot
    override fun writeSnapshot(text: String) { snapshot = text }
    override fun deleteSnapshot() { snapshot = "" }
}

/**
 * One launch. The ring is loaded from [disk] first, so a later launch appends.
 * [beginUpload] rotates the current text into a snapshot and leaves the live ring for newer events.
 */
internal class BehaviourLogSession(
    private val disk: BehaviourDisk,
    private val nowMs: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    val launchId: String = behaviourLaunchId(),
    maxBytes: Int = BEHAVIOUR_LOG_MAX_BYTES,
) {
    private val ring = BehaviourRing(maxBytes)
    private var seq = 0L
    private var pending = 0

    init {
        val (previous, active) = disk.read()
        if (ring.restore(previous, active)) {
            disk.write(ring.active, ring.previous)
        }
    }

    fun text(): String = ring.previous + ring.active

    fun record(kind: String, fields: Map<String, String> = emptyMap()) {
        seq += 1
        ring.append(behaviourEventLine(kind, fields, nowMs(), seq, launchId))
        pending += 1
        if (pending >= BEHAVIOUR_FLUSH_EVENTS) flush()
    }

    fun mark(note: String?) {
        val clean = behaviourNote(note)
        val fields = if (clean.isEmpty()) emptyMap() else mapOf("note" to clean)
        seq += 1
        ring.append(behaviourEventLine("marker", fields, nowMs(), seq, launchId))
        flush()
    }

    fun appendPayload(kind: String, payload: String) {
        record(kind, mapOf("payload" to payload))
    }

    fun flush() {
        pending = 0
        disk.write(ring.active, ring.previous)
    }

    private var pendingBatch = false

    /** The batch already waiting, or the live ring rotated out of the way. */
    fun beginUpload(): String {
        val waiting = disk.readSnapshot()
        if (waiting.isNotBlank()) {
            pendingBatch = true
            return waiting
        }
        pendingBatch = false
        flush()
        val batch = text()
        if (batch.isBlank()) return ""
        disk.writeSnapshot(batch)
        ring.clear()
        pending = 0
        disk.write("", "")
        return batch
    }

    /** True when [beginUpload] returned a snapshot left by an earlier attempt. */
    fun lastUploadWasPending(): Boolean = pendingBatch

    /** A 2xx drops the snapshot only. Events written after [beginUpload] stay. */
    fun completeUpload(status: Int) {
        if (status in 200..299) disk.deleteSnapshot()
    }
}

internal expect object BehaviourLogFiles {
    fun read(): Pair<String, String>
    fun write(active: String, previous: String)
    fun readSnapshot(): String
    fun writeSnapshot(text: String)
    fun deleteSnapshot()
    fun bearerToken(): String?
    fun installSalt(): String
}

internal expect class BehaviourLock() {
    fun <T> withLock(block: () -> T): T
}

/** iOS hops to a background queue. The caller only enqueues. */
internal expect fun behaviourEnqueue(block: () -> Unit)

/**
 * Runs [block] on `tv.nuvio.behaviour.append` and waits until it returns.
 * The main thread may wait. Calling this from that same queue deadlocks.
 */
internal expect fun behaviourSync(block: () -> Unit)

/**
 * Launch reads the log on the append queue and returns before that read runs.
 * Waiting with [behaviourSync] holds `application(_:didFinishLaunchingWithOptions:)`
 * on `tv.nuvio.behaviour.append` until the scene watchdog kills the process.
 */
internal fun launchBehaviourOpen(enqueue: (() -> Unit) -> Unit, load: () -> Unit) {
    enqueue(load)
}

private object AppBehaviourDisk : BehaviourDisk {
    override fun read(): Pair<String, String> = BehaviourLogFiles.read()
    override fun write(active: String, previous: String) = BehaviourLogFiles.write(active, previous)
    override fun readSnapshot(): String = BehaviourLogFiles.readSnapshot()
    override fun writeSnapshot(text: String) = BehaviourLogFiles.writeSnapshot(text)
    override fun deleteSnapshot() = BehaviourLogFiles.deleteSnapshot()
}

internal object BehaviourEvents {
    private val lock = BehaviourLock()
    private var session: BehaviourLogSession? = null

    /** Load the previous launch off the caller, then append. Call this before the first event. */
    fun open() {
        launchBehaviourOpen(::behaviourEnqueue) {
            lock.withLock {
                session = BehaviourLogSession(AppBehaviourDisk)
            }
        }
    }

    private fun live(): BehaviourLogSession {
        session?.let { return it }
        val created = BehaviourLogSession(AppBehaviourDisk)
        session = created
        return created
    }

    fun appendRaw(line: String) {
        behaviourEnqueue { lock.withLock { live().appendPayload("metric", line) } }
    }

    fun record(kind: String, fields: Map<String, String> = emptyMap()) {
        behaviourEnqueue { lock.withLock { live().record(kind, fields) } }
    }

    /** Background and foreground. The line is on disk before the call returns. */
    fun recordNow(kind: String, fields: Map<String, String> = emptyMap()) {
        behaviourSync {
            lock.withLock {
                val current = live()
                current.record(kind, fields)
                current.flush()
            }
        }
    }

    fun mark(note: String?) {
        behaviourSync { lock.withLock { live().mark(note) } }
    }

    fun flush() {
        behaviourSync { lock.withLock { live().flush() } }
    }

    fun snapshot(): String {
        var value = ""
        behaviourSync { value = lock.withLock { live().text() } }
        return value
    }

    fun beginUpload(): String {
        var value = ""
        behaviourSync { value = lock.withLock { live().beginUpload() } }
        return value
    }

    fun lastUploadWasPending(): Boolean {
        var value = false
        behaviourSync { value = lock.withLock { live().lastUploadWasPending() } }
        return value
    }

    fun completeUpload(status: Int) {
        behaviourSync { lock.withLock { live().completeUpload(status) } }
    }

    fun clear() {
        behaviourSync {
            lock.withLock {
                val launchId = session?.launchId ?: behaviourLaunchId()
                BehaviourLogFiles.write("", "")
                BehaviourLogFiles.deleteSnapshot()
                session = BehaviourLogSession(AppBehaviourDisk, launchId = launchId)
            }
        }
    }
}
