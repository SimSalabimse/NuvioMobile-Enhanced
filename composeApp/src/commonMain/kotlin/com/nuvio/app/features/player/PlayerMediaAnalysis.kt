package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.isIos
import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.analysis.MediaAnalysisResult
import com.nuvio.app.features.analysis.SEGMENT_AGREE_MS
import com.nuvio.app.features.analysis.MediaAnalysisSettings
import com.nuvio.app.features.analysis.MediaAnalysisStore
import com.nuvio.app.features.analysis.decodeEnergy
import com.nuvio.app.features.analysis.loudnessGainDb
import com.nuvio.app.features.downloads.DownloadSubtitles
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.downloadOpenedBySource
import com.nuvio.app.features.player.skip.OwnTheIntroDbLedger
import com.nuvio.app.features.player.skip.SkipInterval
import com.nuvio.app.features.player.skip.TheIntroDb
import com.nuvio.app.features.player.skip.canonicalFlagSegmentType
import com.nuvio.app.features.player.skip.currentTheIntroDbAccountScope
import com.nuvio.app.features.player.skip.flagSubmitContentKey
import com.nuvio.app.features.player.skip.ownSentTypes
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext

/**
 * Uses the on-device analysis (see features/analysis). Loudness gain, subtitle-to-audio sync and
 * scrub previews apply only when the file on screen is the one that was analysed. Intro, recap and
 * credits are kept per episode, so they also apply to a stream of it ([episodeSkipAnalysis]).
 */
internal fun PlayerScreenRuntime.currentLocalAnalysis(): MediaAnalysisResult? {
    val url = activeSourceUrl.trim()
    if (url.isEmpty()) return null
    val item = downloadOpenedBySource(url, DownloadsRepository.uiState.value.items) ?: return null
    val result = MediaAnalysisStore.load(MediaAnalysisStore.keyFor(item)) ?: return null
    return result.takeIf { it.fileName == item.fileName }
}

/**
 * The analysis to take skip times from: the downloaded file on screen, else what is stored for the
 * episode (kept after its download is deleted), unless the stream's length shows another cut.
 */
private fun PlayerScreenRuntime.episodeSkipAnalysis(): MediaAnalysisResult? {
    currentLocalAnalysis()?.let { return it }
    if (parentMetaId.isBlank()) return null
    val stored = MediaAnalysisStore.load(MediaAnalysisStore.keyFor(parentMetaId, activeSeasonNumber, activeEpisodeNumber))
    return stored?.takeIf { sameCut(it.durationMs, playbackSnapshot.durationMs) }
}

/** True unless both lengths are known and differ by more than 30 s (another cut of the episode). */
internal fun sameCut(analysedMs: Long, playingMs: Long): Boolean =
    analysedMs <= 0L || playingMs <= 0L || abs(analysedMs - playingMs) <= SAME_CUT_TOLERANCE_MS

private const val SAME_CUT_TOLERANCE_MS = 30_000L

/** Skip sources the user allows: everything, or TheIntroDB only (Settings > Playback). */
internal fun filterSkipSources(intervals: List<SkipInterval>): List<SkipInterval> =
    if (MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.TheIntroDbOnly)) {
        intervals.filter { it.provider == TheIntroDb.PROVIDER }
    } else {
        intervals
    }

internal const val ON_DEVICE_SKIP_PROVIDER = "on-device"

/** Skip times read from chapter markers in the file. Below user marks and external databases. */
internal const val CHAPTER_SKIP_PROVIDER = "chapters"

/**
 * Intro, recap and credits found on this phone (when the fallback is on). Intro and credits need
 * intro detection, the recap needs recap detection.
 */
internal fun PlayerScreenRuntime.onDeviceSkipIntervals(): List<SkipInterval> {
    if (!MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.OnDeviceSkipFallback)) return emptyList()
    val analysis = episodeSkipAnalysis() ?: return emptyList()
    return onDeviceSkipIntervalsFrom(
        analysis,
        recapDetection = MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.RecapDetection),
        introDetection = MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.IntroDetection),
    )
}

/** Stored intro, recap, credits and preview. Chapter-backed kinds use the chapters provider. */
internal fun onDeviceSkipIntervalsFrom(
    analysis: MediaAnalysisResult,
    recapDetection: Boolean,
    introDetection: Boolean,
): List<SkipInterval> {
    val out = mutableListOf<SkipInterval>()
    if (recapDetection) {
        val recapStart = analysis.recapStartMs
        val recapEnd = analysis.recapEndMs
        if (recapStart != null && recapEnd != null && recapEnd > recapStart) {
            out += SkipInterval(recapStart / 1000.0, recapEnd / 1000.0, "recap", analysis.skipProviderFor("recap"))
        }
    }
    if (introDetection) {
        val introStart = analysis.introStartMs
        val introEnd = analysis.introEndMs
        if (introStart != null && introEnd != null && introEnd > introStart) {
            out += SkipInterval(introStart / 1000.0, introEnd / 1000.0, "intro", analysis.skipProviderFor("intro"))
        }
        val creditsStart = analysis.creditsStartMs
        val creditsEnd = analysis.creditsEndMs
        if (creditsStart != null && creditsEnd != null && creditsEnd > creditsStart) {
            out += SkipInterval(creditsStart / 1000.0, creditsEnd / 1000.0, "outro", analysis.skipProviderFor("outro"))
        }
        val previewStart = analysis.previewStartMs
        val previewEnd = analysis.previewEndMs
        if (previewStart != null && previewEnd != null && previewEnd > previewStart) {
            out += SkipInterval(previewStart / 1000.0, previewEnd / 1000.0, "preview", analysis.skipProviderFor("preview"))
        }
    }
    for (range in analysis.learnedRanges) {
        val allowed = when (range.type) {
            "recap" -> recapDetection
            "intro", "outro", "preview" -> introDetection
            else -> false
        }
        if (!allowed || range.endMs <= range.startMs) continue
        val duplicate = out.any { existing ->
            existing.type == range.type && abs(existing.startTime * 1000.0 - range.startMs) <= SEGMENT_AGREE_MS
        }
        if (duplicate) continue
        out += SkipInterval(range.startMs / 1000.0, range.endMs / 1000.0, range.type, ON_DEVICE_SKIP_PROVIDER)
    }
    if (MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.SegmentGuess)) {
        for (range in analysis.guessedRanges) {
            val allowed = when (range.type) {
                "recap" -> recapDetection
                "intro", "outro", "preview" -> introDetection
                else -> false
            }
            if (!allowed || range.endMs <= range.startMs) continue
            if (out.any { it.type == range.type }) continue
            out += SkipInterval(
                range.startMs / 1000.0,
                range.endMs / 1000.0,
                range.type,
                com.nuvio.app.features.analysis.SegmentGuess.PROVIDER,
            )
        }
    }
    return out
}

internal fun MediaAnalysisResult.skipProviderFor(kind: String): String =
    if (kind in chapterTypes) CHAPTER_SKIP_PROVIDER else ON_DEVICE_SKIP_PROVIDER

/**
 * Segment ids whose times come from this app's own analysis: intro, recap, credits, or preview
 * (including a time learned from another episode). A type the person marked is left out,
 * because that mark is theirs to submit. Empty when there is no stored analysis.
 */
internal fun segmentTypesSyncedByAnalysis(result: MediaAnalysisResult?): Set<String> {
    if (result == null) return emptySet()
    val marked = result.userSegments.keys
    return buildSet {
        if ("intro" !in marked && !result.printMatched("intro") && result.hasAnalysedRange(result.introStartMs, result.introEndMs)) add("intro")
        if ("recap" !in marked && !result.printMatched("recap") && result.hasAnalysedRange(result.recapStartMs, result.recapEndMs)) add("recap")
        if ("outro" !in marked && !result.printMatched("outro") && result.hasAnalysedRange(result.creditsStartMs, result.creditsEndMs)) add("outro")
        if ("preview" !in marked && !result.printMatched("preview") && result.hasAnalysedRange(result.previewStartMs, result.previewEndMs)) add("preview")
    }
}

private fun MediaAnalysisResult.hasAnalysedRange(startMs: Long?, endMs: Long?): Boolean =
    startMs != null && endMs != null && endMs > startMs

/** A print match is not an analysed range and is not offered for submission. */
private fun MediaAnalysisResult.printMatched(type: String): Boolean =
    learnedRanges.any { it.type == type }

/**
 * Types the submit bar may mark Auto synced. Android only: iOS keeps the bar as it is.
 */
internal fun PlayerScreenRuntime.autoSyncedSubmitTypes(): Set<String> =
    if (isIos) emptySet() else segmentTypesSyncedByAnalysis(episodeSkipAnalysis())

/** Segments the user marked or confirmed for the episode on screen (streamed or downloaded). */
internal fun PlayerScreenRuntime.userMarkedSkipIntervals(): List<SkipInterval> {
    val season = activeSeasonNumber
    val episode = activeEpisodeNumber
    val contentKey = if (season != null && episode != null) {
        flagSubmitContentKey(parentMetaId, season, episode, isMovie = false)
    } else {
        flagSubmitContentKey(parentMetaId, 0, 0, isMovie = true)
    }
    val own = ownSentTypes(OwnTheIntroDbLedger.load(currentTheIntroDbAccountScope()), contentKey)
    return com.nuvio.app.features.analysis.SkipLearning.userMarks(parentMetaId, season, episode)
        .filter { (type, mark) ->
            val category = canonicalFlagSegmentType(mark.type.ifBlank { type })
            val ownSubmission = !mark.imported || (category != null && category in own)
            ownSubmission && mark.endMs > mark.startMs && sameCut(mark.durationMs, playbackSnapshot.durationMs)
        }
        .map { (type, mark) ->
            SkipInterval(
                mark.startMs / 1000.0,
                mark.endMs / 1000.0,
                mark.type.ifBlank { type },
                if (mark.imported) {
                    com.nuvio.app.features.analysis.SkipLearning.PROVIDER_IMPORTED
                } else {
                    com.nuvio.app.features.analysis.SkipLearning.PROVIDER
                },
            )
        }
}

/**
 * The allowed online segments, plus on-device ones for each kind (intro, recap, credits) the
 * online sources did not cover. A detected range for the open segment fills Submit Timestamps.
 * A user's mark replaces a TheIntroDB segment only where the ranges overlap.
 */
internal fun PlayerScreenRuntime.withOnDeviceSkips(online: List<SkipInterval>): List<SkipInterval> =
    mergeOnDeviceSkips(online).also { used ->
        // Downloads cards show where each segment's times came from.
        com.nuvio.app.features.analysis.SkipSourceLedger.record(parentMetaId, activeSeasonNumber, activeEpisodeNumber, used)
        refreshSegmentClocks(used)
    }

private fun PlayerScreenRuntime.mergeOnDeviceSkips(online: List<SkipInterval>): List<SkipInterval> {
    val device = onDeviceSkipIntervals()
    val resolved = com.nuvio.app.features.player.skip.resolvePlaybackSkips(online, userMarkedSkipIntervals(), device)
    val added = device.filter { interval ->
        resolved.any { it.provider == interval.provider && it.type == interval.type && it.startTime == interval.startTime } &&
            online.none { it.provider == interval.provider && it.type == interval.type && it.startTime == interval.startTime }
    }
    if (added.isNotEmpty()) {
        InAppLogger.info("Analysis", "on-device skip intervals ${added.joinToString { "${it.type} ${it.startTime}-${it.endTime}" }}")
    }
    return resolved
}

/** Seek preview from the thumbnail sheets of the downloaded file on screen, when there are any. */
internal fun PlayerScreenRuntime.localThumbnailSource(): com.nuvio.app.features.player.seekpreview.SeekPreviewFrameSource? {
    if (!MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.ScrubPreviews)) return null
    val analysis = currentLocalAnalysis()?.takeIf { it.thumbnails != null } ?: return null
    return com.nuvio.app.features.player.seekpreview.ThumbnailSheetFrameSource(analysis)
}

private const val SYNC_WINDOW_BEFORE_MS = 20_000L
private const val SYNC_WINDOW_AFTER_MS = 40_000L

/** Stored speech energy around [centerMs], in the shape the live capture produces. */
private fun storedEnergyWindow(levels: DoubleArray, stepMs: Int, centerMs: Long): List<AudioEnergySample> {
    val step = stepMs.coerceAtLeast(1)
    val from = ((centerMs - SYNC_WINDOW_BEFORE_MS).coerceAtLeast(0L) / step).toInt()
    val to = ((centerMs + SYNC_WINDOW_AFTER_MS) / step).toInt().coerceAtMost(levels.size)
    if (to - from < 100) return emptyList()
    return (from until to).map { AudioEnergySample(timestampMs = it.toLong() * step, energy = levels[it]) }
}

/**
 * Matches from the stored speech energy at several points of the episode.
 * Each point uses [SubtitleAutoSyncEngine]. A frame-rate candidate is used only to bring a
 * growing lag into that matcher's window. The fit still comes from the measured anchors.
 */
internal fun energySubtitleObservations(
    analysis: MediaAnalysisResult,
    cues: List<SubtitleSyncCue>,
): List<SubtitleMatchObservation> {
    val levels = decodeEnergy(analysis.energy)
    if (levels.isEmpty() || cues.isEmpty()) return emptyList()
    val step = analysis.energyStepMs.coerceAtLeast(1)
    val duration = levels.size.toLong() * step
    val centers = listOf(0.2, 0.4, 0.6, 0.8).map { fraction -> (duration * fraction).toLong() }
    return observeSubtitleWindows(centers, { center -> storedEnergyWindow(levels, step, center) }, cues)
}

/**
 * The fit for [cues] against stored energy.
 * A short track can make a steady delay look like a frame-rate scale. When the identity
 * matcher agrees at two points, that delay is kept and the scale is not.
 */
internal fun fitSubtitleEnergy(analysis: MediaAnalysisResult, cues: List<SubtitleSyncCue>): MpvSubtitleProperties {
    val fitted = fitObservations(energySubtitleObservations(analysis, cues).mapNotNull { it.toAnchor() })
    val steady = steadyIdentityDelayMs(analysis, cues)
    if (steady != null && abs(fitted.subSpeed - 1.0) > 0.01) {
        return MpvSubtitleProperties(1.0, steady, confident = true)
    }
    return fitted
}

private fun steadyIdentityDelayMs(analysis: MediaAnalysisResult, cues: List<SubtitleSyncCue>): Long? {
    val levels = decodeEnergy(analysis.energy)
    if (levels.isEmpty() || cues.isEmpty()) return null
    val step = analysis.energyStepMs.coerceAtLeast(1)
    val duration = levels.size.toLong() * step
    val centers = listOf(0.2, 0.6).map { fraction -> (duration * fraction).toLong() }
    val offsets = centers.mapNotNull { center ->
        val observed = observeSubtitleScale(
            videoMs = center,
            samples = storedEnergyWindow(levels, step, center),
            cues = cues,
            scales = listOf(1.0),
        ) ?: return@mapNotNull null
        if (!observed.confident || offsetSitsOnSearchWall(observed.offsetMs)) null else observed.offsetMs
    }
    if (offsets.size < 2 || abs(offsets[0] - offsets[1]) > 1_500L) return null
    return (offsets[0] + offsets[1]) / 2
}

@Composable
internal fun PlayerScreenRuntime.BindMediaAnalysisEffects() {
    val flags by MediaAnalysisSettings.flags.collectAsStateWithLifecycle()
    val loudnessOn = flags[MediaAnalysisSettings.Flag.Loudness] ?: MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.Loudness)
    val syncOn = flags[MediaAnalysisSettings.Flag.SubtitleSync] ?: MediaAnalysisSettings.isEnabled(MediaAnalysisSettings.Flag.SubtitleSync)

    // Loudness: gain for the analysed file, 0 dB for anything else.
    LaunchedEffect(playerController, activeSourceUrl, loudnessOn) {
        val controller = playerController ?: return@LaunchedEffect
        val gain = if (loudnessOn) currentLocalAnalysis()?.loudnessGainDb() ?: 0.0 else 0.0
        controller.setLoudnessGainDb(gain)
    }

    // Subtitle sync only for the row on screen. A downloaded sidecar is not applied to Off or to another track.
    val showingIdentity = subtitleShowingIdentity(
        useCustomSubtitles = useCustomSubtitles,
        selectedSubtitleIndex = selectedSubtitleIndex,
        selectedAddonSubtitleId = selectedAddonSubtitleId,
        tracks = subtitleTracks,
    )
    LaunchedEffect(
        showingIdentity,
        selectedSubtitleIndex,
        selectedAddonSubtitleId,
        useCustomSubtitles,
        activeSourceUrl,
        syncOn,
        externalSubtitles,
        parentMetaId,
    ) {
        if (!syncOn) {
            subtitleDrift.releaseUnownedFit()
            return@LaunchedEffect
        }
        val showing = if (!useCustomSubtitles && selectedSubtitleIndex >= 0) {
            subtitleTracks.firstOrNull { it.index == selectedSubtitleIndex }
        } else {
            null
        }
        val subtitle = subtitleSyncCandidate(
            selected = selectedAddonSubtitle,
            useCustomSubtitles = useCustomSubtitles,
            external = externalSubtitles,
            sourceUrl = activeSourceUrl,
            showing = showing,
        )
        // A track change must not leave the previous sidecar's speed and delay on the new track.
        subtitleDrift.releaseUnownedFit()
        if (subtitle == null) return@LaunchedEffect
        val analysis = currentLocalAnalysis()
        val show = MediaAnalysisStore.showIdentity(parentMetaId)
        delay(1_500)
        val ticket = subtitleDrift.begin()
        val job = coroutineContext[Job]
        val cueText = loadSubtitleCueText(activeSourceUrl, subtitle.url)
        val cues = if (cueText.isNullOrEmpty()) {
            emptyList()
        } else {
            PlayerSubtitleCueParser.parse(cueText, subtitle.url)
        }
        if (job?.isActive == false || !subtitleDrift.isCurrent(ticket)) return@LaunchedEffect
        val (provider, language, release) = subtitleSyncIdentity(subtitle)
        val outcome = correctSubtitleDrift(
            analysis = analysis,
            cues = cues,
            correction = subtitleDrift,
            ticket = ticket,
            provider = provider,
            language = language,
            release = release,
            show = show,
            cancelled = { job?.isActive == false || !subtitleDrift.isCurrent(ticket) },
        )
        if (!subtitleSyncAnnouncesMeasurement(outcome, analysis, cues)) return@LaunchedEffect
        NuvioToastController.show("Subtitles synced to audio")
        InAppLogger.info("Analysis", "subtitle sync applied")
    }
}

internal suspend fun loadSubtitleCueText(videoUri: String, subtitleUrl: String): String? {
    if (subtitleUrl.isLocalSubtitleUri()) {
        if (!videoUri.startsWith("file:")) return null
        return DownloadSubtitles.textFor(videoUri, subtitleUrl)
    }
    return try {
        httpGetTextWithHeaders(url = subtitleUrl, headers = emptyMap())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }
}
