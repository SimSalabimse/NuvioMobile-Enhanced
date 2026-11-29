package com.nuvio.app.features.player

import com.nuvio.app.core.serialization.LenientDefaultsJson
import com.nuvio.app.features.analysis.MediaAnalysisFiles
import com.nuvio.app.features.analysis.MediaAnalysisResult
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * A source is the show, provider, language, and release name.
 * Anything that looks like an address is dropped so a remembered fit cannot store one.
 * [show] is omitted only for the address check. A remembered fit always includes it.
 */
internal fun subtitleSourceKey(
    provider: String?,
    language: String?,
    release: String?,
    show: String? = null,
): String {
    fun token(raw: String?): String {
        val trimmed = raw?.trim()?.lowercase().orEmpty()
        if (
            trimmed.isEmpty() ||
            trimmed.contains("://") ||
            trimmed.contains('/') ||
            trimmed.contains('\\') ||
            trimmed.contains('?') ||
            trimmed.contains('@') ||
            trimmed.length > 80
        ) {
            return "-"
        }
        return trimmed.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }.ifEmpty { "-" }
    }
    val source = "${token(provider)}|${token(language)}|${token(release)}"
    if (show == null) return source
    return "${token(show)}|$source"
}

/** A remembered fit is `show|provider|language|release`. A 3-part key has no title and is not used. */
internal fun String.isShowScopedSubtitleKey(): Boolean {
    val parts = split('|')
    if (parts.size != 4) return false
    val title = parts[0]
    return title.isNotBlank() && title != "-"
}

@Serializable
internal data class RememberedSubtitleFit(
    val subSpeed: Double,
    val subDelayMs: Long,
)

/** Speed and delay last measured for one subtitle source, kept across episodes. */
internal object SubtitleSourceMemory {
    private const val FILE = "subtitle-source-fits"
    private val json = LenientDefaultsJson
    private val cache = mutableMapOf<String, RememberedSubtitleFit>()
    private val lock = SynchronizedObject()
    private var loaded = false

    fun remember(sourceKey: String, subSpeed: Double, subDelayMs: Long) {
        if (!sourceKey.isShowScopedSubtitleKey() || !subSpeed.isFinite() || subSpeed <= 0.5 || subSpeed >= 1.5) return
        synchronized(lock) {
            loadLocked()
            cache[sourceKey] = RememberedSubtitleFit(subSpeed, subDelayMs)
            MediaAnalysisFiles.write(FILE, json.encodeToString(cache))
        }
    }

    fun recall(sourceKey: String): RememberedSubtitleFit? {
        if (!sourceKey.isShowScopedSubtitleKey()) return null
        return synchronized(lock) {
            loadLocked()
            cache[sourceKey]
        }
    }

    fun clearForTests() {
        synchronized(lock) {
            cache.clear()
            loaded = false
            MediaAnalysisFiles.delete("$FILE.json")
        }
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        val text = MediaAnalysisFiles.read(FILE) ?: return
        val stored = runCatching {
            json.decodeFromString<Map<String, RememberedSubtitleFit>>(text)
        }.getOrNull() ?: return
        cache.putAll(stored)
    }
}

internal fun subtitleSyncIdentity(subtitle: AddonSubtitle): Triple<String?, String?, String?> {
    val provider = subtitle.addonName?.takeIf { it.isNotBlank() } ?: "addon"
    val release = subtitle.label ?: subtitle.display
    return Triple(provider, subtitle.language, release)
}

/**
 * The subtitle whose cues should be measured.
 * An add-on row is measured only while that row is showing.
 * A downloaded sidecar is measured only while the showing mpv track is that same file.
 */
internal fun subtitleSyncCandidate(
    selected: AddonSubtitle?,
    useCustomSubtitles: Boolean,
    external: List<StreamSubtitle>,
    sourceUrl: String,
    showing: SubtitleTrack?,
): AddonSubtitle? {
    if (useCustomSubtitles) {
        if (showing != null) return null
        return selected
    }
    if (!sourceUrl.startsWith("file:")) return null
    val track = showing ?: return null
    return external
        .filter { track.matchesLocalSidecar(it) }
        .distinctBy { it.url }
        .singleOrNull()
        ?.toAddonSubtitle()
}

/**
 * Key for [BindMediaAnalysisEffects]. Changes when the showing subtitle changes,
 * including from Off to a track and from one sidecar to another.
 */
internal fun subtitleShowingIdentity(
    useCustomSubtitles: Boolean,
    selectedSubtitleIndex: Int,
    selectedAddonSubtitleId: String?,
    tracks: List<SubtitleTrack>,
): String {
    if (useCustomSubtitles) return "addon:${selectedAddonSubtitleId.orEmpty()}"
    if (selectedSubtitleIndex < 0) return "off"
    val track = tracks.firstOrNull { it.index == selectedSubtitleIndex }
        ?: return "pending:$selectedSubtitleIndex"
    return "mpv:${track.index}|${track.id}|${track.language.orEmpty()}|${track.label}"
}

internal fun SubtitleTrack.matchesLocalSidecar(sidecar: StreamSubtitle): Boolean {
    if (!sidecar.url.isLocalSubtitleUri()) return false
    if (!languagesCompatible(language, sidecar.language)) return false
    val name = sidecar.name?.trim()?.takeIf { it.isNotBlank() && !isBareLanguageName(it, sidecar.language) }
    if (name != null && labelMatchesIdentity(label, name)) return true
    val fileName = localSubtitleFileName(sidecar.url) ?: return false
    return labelMatchesIdentity(label, fileName)
}

private fun languagesCompatible(trackLanguage: String?, sidecarLanguage: String): Boolean {
    val track = normalizeLanguageCode(trackLanguage)
    val sidecar = normalizeLanguageCode(sidecarLanguage)
    if (track == null || sidecar == null) return true
    return track == sidecar
}

private fun isBareLanguageName(identity: String, language: String?): Boolean {
    val named = normalizeLanguageCode(identity) ?: return false
    val track = normalizeLanguageCode(language) ?: return false
    return named == track
}

private fun localSubtitleFileName(url: String): String? {
    if (!url.isLocalSubtitleUri()) return null
    val path = url.substringBefore('?').substringBefore('#')
    val name = path.substringAfterLast('/').substringAfterLast('\\').trim()
    if (name.isEmpty() || !name.contains('.')) return null
    return name
}

private val subtitleCodecSuffix = Regex("""\s*\([^)]*\)\s*$""")

private fun labelMatchesIdentity(label: String, identity: String): Boolean {
    val normalizedLabel = label.trim().lowercase()
    val normalizedIdentity = identity.trim().lowercase()
    if (normalizedLabel.isEmpty() || normalizedIdentity.isEmpty()) return false
    if (
        normalizedIdentity.contains("://") ||
        normalizedIdentity.contains('/') ||
        normalizedIdentity.contains('\\')
    ) {
        return false
    }
    val base = normalizedLabel.replace(subtitleCodecSuffix, "").trim()
    if (base == normalizedIdentity || normalizedLabel == normalizedIdentity) return true
    return Regex("""(?:^|[^a-z0-9.])${Regex.escape(normalizedIdentity)}(?:[^a-z0-9.]|$)""")
        .containsMatchIn(normalizedLabel)
}

/**
 * Measures this file when it has speech energy and cues. A remembered fit is applied only
 * when there is nothing to measure, as one absolute speed and delay.
 * A restored per-video delay does not cancel the measurement. A nudge after the ticket does.
 */
internal fun correctSubtitleDrift(
    analysis: MediaAnalysisResult?,
    cues: List<SubtitleSyncCue>,
    correction: SubtitleDriftCorrection,
    ticket: Long,
    provider: String?,
    language: String?,
    release: String?,
    show: String? = null,
    cancelled: () -> Boolean = { false },
): SubtitleDriftOutcome {
    if (cancelled() || !correction.isCurrent(ticket) || correction.nudgedSince(ticket)) {
        return SubtitleDriftOutcome.Cancelled
    }
    val key = subtitleSourceKey(provider, language, release, show)
    val remembered = if (key.isShowScopedSubtitleKey()) SubtitleSourceMemory.recall(key) else null
    val canMeasure = !analysis?.energy.isNullOrEmpty() && cues.isNotEmpty()
    if (!canMeasure) {
        // No speech to measure against. A remembered fit is the only correction, and it is one
        // absolute speed and delay, not a second scale on top of a fit already on the player.
        if (remembered != null && correction.applyKnown(remembered.subSpeed, remembered.subDelayMs, ticket)) {
            return SubtitleDriftOutcome.Applied
        }
        return SubtitleDriftOutcome.LowConfidence
    }
    val outcome = correction.correct(
        source = SubtitleObservationSource { energySubtitleObservations(analysis, cues) },
        ticket = ticket,
        provider = provider,
        release = release,
        automatic = true,
        cancelled = cancelled,
    )
    if (outcome == SubtitleDriftOutcome.Applied && correction.isCurrent(ticket) && key.isShowScopedSubtitleKey()) {
        correction.rememberableFit()?.let { (speed, delay) ->
            SubtitleSourceMemory.remember(key, speed, delay)
        }
    }
    return outcome
}

/** A measured fit tells the viewer. A remembered fit, and a cleared track, do not. */
internal fun subtitleSyncAnnouncesMeasurement(
    outcome: SubtitleDriftOutcome,
    analysis: MediaAnalysisResult?,
    cues: List<SubtitleSyncCue>,
): Boolean = outcome == SubtitleDriftOutcome.Applied &&
    !analysis?.energy.isNullOrEmpty() &&
    cues.isNotEmpty()
