package com.nuvio.app.features.player

import com.nuvio.app.features.home.MetaPreview
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.nuvio.app.features.addons.AddonPlayerAction
import com.nuvio.app.features.addons.AddonPlayerEventTarget
import com.nuvio.app.features.addons.AddonsUiState
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsUiState
import com.nuvio.app.features.details.MetaScreenSettingsUiState
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.livetv.LiveTvUiState
import com.nuvio.app.features.p2p.P2pSettingsUiState
import com.nuvio.app.features.p2p.P2pStreamingState
import com.nuvio.app.features.player.skip.EMPTY_SKIP_TIMESTAMP
import com.nuvio.app.features.player.skip.NextEpisodeInfo
import com.nuvio.app.features.player.skip.SkipInterval
import com.nuvio.app.features.player.skip.SkipUndoState
import com.nuvio.app.features.streams.StreamsUiState
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.watched.WatchedUiState
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import kotlinx.coroutines.CoroutineScope
import com.nuvio.app.features.usenet.UsenetFallbackSession
import kotlinx.coroutines.Job
import kotlin.time.TimeMark

/**
 * Audio/subtitle selection captured right before the playback engine changes, together with the
 * engine expected to take over. Re-applied as soon as the new engine exposes its track list.
 */
internal data class PendingEngineSwitchTrackPreference(
    val sourceIdentity: String,
    val capturedController: PlayerEngineController?,
    val targetEngine: AndroidPlaybackEngine,
    val preference: PersistedPlayerTrackPreference,
    val hasAudioSelection: Boolean,
    val hasSubtitleSelection: Boolean,
    val audioApplied: Boolean = false,
    val subtitleApplied: Boolean = false,
)

internal class PlayerScreenRuntime(
    args: PlayerScreenArgs,
) {
    var args by mutableStateOf(args)

    val title: String get() = args.title
    val profileId: Int get() = args.profileId
    val sourceUrl: String get() = args.sourceUrl
    val sourceAudioUrl: String? get() = args.sourceAudioUrl
    val sourceHeaders: Map<String, String> get() = args.sourceHeaders
    val sourceResponseHeaders: Map<String, String> get() = args.sourceResponseHeaders
    val streamType: String? get() = args.streamType
    val providerName: String get() = args.providerName
    val streamTitle: String get() = args.streamTitle
    val streamSubtitle: String? get() = args.streamSubtitle
    val initialBingeGroup: String? get() = args.initialBingeGroup
    val pauseDescription: String? get() = args.pauseDescription
    val logo: String? get() = args.logo
    val poster: String? get() = args.poster
    val background: String? get() = args.background
    val seasonNumber: Int? get() = args.seasonNumber
    val episodeNumber: Int? get() = args.episodeNumber
    val episodeTitle: String? get() = args.episodeTitle
    val episodeThumbnail: String? get() = args.episodeThumbnail
    val contentType: String? get() = args.contentType
    val videoId: String? get() = args.videoId
    val parentMetaId: String get() = args.parentMetaId
    val parentMetaType: String get() = args.parentMetaType
    val providerAddonId: String? get() = args.providerAddonId
    val torrentInfoHash: String? get() = args.torrentInfoHash
    val torrentFileIdx: Int? get() = args.torrentFileIdx
    val torrentFilename: String? get() = args.torrentFilename
    val torrentTrackers: List<String> get() = args.torrentTrackers
    val initialPositionMs: Long get() = args.initialPositionMs
    val initialProgressFraction: Float? get() = args.initialProgressFraction
    var externalSubtitles by mutableStateOf(args.externalSubtitles)
    val isSeries: Boolean get() = parentMetaType == "series"
    val isLiveTvPlayback: Boolean get() = contentType == "live"

    lateinit var scope: CoroutineScope
    lateinit var hapticFeedback: HapticFeedback

    var playerSettingsUiState by mutableStateOf(PlayerSettingsUiState())
    var p2pSettingsUiState by mutableStateOf(P2pSettingsUiState())
    var p2pStreamingState by mutableStateOf<P2pStreamingState>(P2pStreamingState.Idle)
    var metaScreenSettingsUiState: MetaScreenSettingsUiState = MetaScreenSettingsUiState()
    var watchedUiState: WatchedUiState = WatchedUiState()
    var watchProgressUiState: WatchProgressUiState = WatchProgressUiState()
    var liveTvUiState: LiveTvUiState = LiveTvUiState()
    var sourceStreamsState by mutableStateOf(StreamsUiState())
    var episodeStreamsRepoState by mutableStateOf(StreamsUiState())
    var metaUiState: MetaDetailsUiState = MetaDetailsUiState()
    var addonsUiState by mutableStateOf(AddonsUiState())
    var addonSubtitles by mutableStateOf<List<AddonSubtitle>>(emptyList())
    var isLoadingAddonSubtitles by mutableStateOf(false)

    var horizontalSafePadding: Dp = 0.dp
    var metrics: PlayerLayoutMetrics = PlayerLayoutMetrics.fromWidth(0.dp)
    var sliderEdgePadding: Dp = 0.dp
    var overlayBottomPadding: Dp = 0.dp
    var sideGestureSystemEdgeExclusionPx: Float = 0f
    var horizontalSeekSystemEdgeExclusionPx: Float = 0f
    var resizeModeFitLabel: String = ""
    var resizeModeFillLabel: String = ""
    var resizeModeZoomLabel: String = ""
    var downloadedLabel: String = ""
    var airsPrefix: String = ""
    var tbaLabel: String = ""
    var genericUnknownLabel: String = ""
    var parentalGuideLabels: ParentalGuideLabels = ParentalGuideLabels("", "", "", "", "", "", "", "")

    var gestureController: PlayerGestureController? = null

    var controlsActivityTick by mutableStateOf(0)
    var controlsVisible by mutableStateOf(false)
    var showRemainingTime by mutableStateOf(false)
    var playerControlsLocked by mutableStateOf(false)
    // Live TV plays an HLS master as it is, so ExoPlayer can switch quality with the connection.
    private val shouldResolveInitialPlayerQuality: Boolean
        get() = !isLiveTvPlayback &&
            torrentInfoHash == null &&
            sourceAudioUrl == null &&
            sourceUrl.contains(".m3u8", ignoreCase = true)

    var activeSourceUrl by mutableStateOf(sourceUrl)
    var selectedPlayerQualityId by mutableStateOf<String?>(null)
    var activeSourceAudioUrl by mutableStateOf(sourceAudioUrl)

    var activePlaybackSourceUrl by mutableStateOf<String?>(
        if (shouldResolveInitialPlayerQuality) null else sourceUrl,
    )
    var playerQualityState by mutableStateOf(
        PlayerQualitySelectionState(isLoading = shouldResolveInitialPlayerQuality, sourceUrl = sourceUrl),
    )

    var activeSourceHeaders by mutableStateOf(sanitizePlaybackHeaders(sourceHeaders))
    var activeSourceResponseHeaders by mutableStateOf(sanitizePlaybackResponseHeaders(sourceResponseHeaders))
    var activeStreamType by mutableStateOf(streamType)
    var activeTorrentInfoHash by mutableStateOf(torrentInfoHash)
    var activeTorrentFileIdx by mutableStateOf(torrentFileIdx)
    var activeTorrentFilename by mutableStateOf(torrentFilename)
    var activeSourceFilename by mutableStateOf(args.sourceFilename ?: torrentFilename)
    var activeTorrentTrackers by mutableStateOf(torrentTrackers)
    var p2pResolvedSourceUrl by mutableStateOf<String?>(null)
    var activeSourceIdentityKey by mutableStateOf(
        torrentInfoHash?.trim()?.lowercase()?.takeIf { it.isNotBlank() }?.let { hash ->
            "torrent:$hash:${torrentFileIdx ?: -1}"
        } ?: sourceUrl.trim().takeIf { it.isNotBlank() }?.let { url -> "url:$url" },
    )
    var activeStreamTitle by mutableStateOf(streamTitle)
    var activeStreamSubtitle by mutableStateOf(streamSubtitle)
    // behaviorHints filename (or URL basename) for the auto engine resolver's HDR/DV detection.
    var activeStreamFilename by mutableStateOf(sourceFilenameFromUrl(sourceUrl))
    var activeProviderName by mutableStateOf(providerName)
    var activeProviderAddonId by mutableStateOf(providerAddonId)
    var activeLogo by mutableStateOf(logo)
    var activeStream by mutableStateOf(args.stream)
    var currentStreamBingeGroup by mutableStateOf(initialBingeGroup)
    var currentStreamFilename by mutableStateOf(args.stream?.behaviorHints?.filename)
    var currentStreamInfoHash by mutableStateOf(args.stream?.infoHash)
    var activeSeasonNumber by mutableStateOf(seasonNumber)
    var activeEpisodeNumber by mutableStateOf(episodeNumber)
    var activeEpisodeTitle by mutableStateOf(episodeTitle)
    var activeEpisodeThumbnail by mutableStateOf(episodeThumbnail)
    var activePauseDescription by mutableStateOf(pauseDescription)
    var activeVideoId by mutableStateOf(videoId)
    var activeSubtitleExtras by mutableStateOf(args.subtitleExtras)
    var activeInitialPositionMs by mutableStateOf(initialPositionMs)
    var activeInitialProgressFraction by mutableStateOf(initialProgressFraction)
    var shouldPlay by mutableStateOf(true)
    var resizeMode by mutableStateOf(playerSettingsUiState.resizeMode)
    var videoZoom by mutableStateOf(1f)
    var rawVideoZoom: Float = 1f
    var layoutSize by mutableStateOf(IntSize.Zero)
    var playbackSnapshot by mutableStateOf(PlayerPlaybackSnapshot())
    val playbackClock = PlayerPlaybackClock()
    var playbackSnapshotKey by mutableStateOf<PlaybackKey?>(null)
    var playerController by mutableStateOf<PlayerEngineController?>(null)
    var playerControllerSourceUrl by mutableStateOf<String?>(null)
    val subtitleDrift: SubtitleDriftCorrection = SubtitleDriftCorrection(
        transport = object : SubtitleSyncTransport {
            override val supportsSubtitleRate: Boolean
                get() = playerController?.supportsSubtitleRate() ?: true

            override fun applyFit(speed: Double, fitDelayMs: Long) {
                playerController?.applyFittedSubtitleSync(speed, fitDelayMs)
            }

            override fun applyUserDelay(delayMs: Long) {
                playerController?.setSubtitleDelayMs(
                    delayMs.toInt().coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS),
                )
            }

            override fun resetFit() {
                playerController?.applyFittedSubtitleSync(1.0, 0L)
            }
        },
    )
    var errorMessage by mutableStateOf<String?>(null)
    var isScrubbingTimeline by mutableStateOf(false)
    var isTouchingTimeline by mutableStateOf(false)
    var scrubbingPositionMs by mutableStateOf<Long?>(null)
    var pausedOverlayVisible by mutableStateOf(false)
    var gestureFeedback by mutableStateOf<GestureFeedbackState?>(null)
    var liveGestureFeedback by mutableStateOf<GestureFeedbackState?>(null)
    var renderedGestureFeedback by mutableStateOf<GestureFeedbackState?>(null)
    var lockedOverlayVisible by mutableStateOf(false)
    var gestureMessageJob by mutableStateOf<Job?>(null)
    var accumulatedSeekResetJob by mutableStateOf<Job?>(null)
    var seekProgressSyncJob by mutableStateOf<Job?>(null)
    var accumulatedSeekState by mutableStateOf<PlayerAccumulatedSeekState?>(null)
    var initialLoadCompleted by mutableStateOf(false)
    var isMiniPresentation by mutableStateOf(false)
    var speedBoostRestoreSpeed by mutableStateOf<Float?>(null)
    /** Base speed to put back after a hold-to-speed was cancelled by a swap/reopen/reload. */
    var holdSpeedPendingBase: Pair<Float, kotlin.time.TimeMark>? = null
    var isHoldToSpeedGestureActive by mutableStateOf(false)
    var initialSeekApplied by mutableStateOf(
        initialPositionMs <= 0L && ((initialProgressFraction ?: 0f) <= 0f),
    )
    var lastProgressPersistEpochMs by mutableStateOf(0L)
    var previousIsPlaying by mutableStateOf(false)
    var hasRequestedScrobbleStartForCurrentItem by mutableStateOf(false)
    var scrobbleStartRequestGeneration by mutableStateOf(0L)
    var pendingSeekScrobbleRestart by mutableStateOf(false)
    var hasSentCompletionScrobbleForCurrentItem by mutableStateOf(false)
    var currentTrackingMedia by mutableStateOf<TrackingMediaReference?>(null)
    var activeAddonPlayerEventTarget: AddonPlayerEventTarget? = null
    var lastAddonPlayerAction: AddonPlayerAction? = null

    var showSourcesPanel by mutableStateOf(false)
    var showQualityPanel by mutableStateOf(false)
    var showSpeedPanel by mutableStateOf(false)
    var showEpisodesPanel by mutableStateOf(false)
    var showChaptersPanel by mutableStateOf(false)
    var showDiscTitlesPanel by mutableStateOf(false)
    var showLiveChannelsPanel by mutableStateOf(false)
    /** The file's chapters, sorted; empty when it has fewer than two. */
    var chapters by mutableStateOf<List<PlayerChapter>>(emptyList())
    /** The source whose chapters [chapters] holds, so a rebuffer does not read them again. */
    var chaptersLoadedForSourceUrl: String? = null
    var showSubmitIntroModal by mutableStateOf(false)
    var showSwitchEngineConfirm by mutableStateOf(false)
    var submitIntroSegmentType by mutableStateOf("intro")
    var submitIntroStartTimeStr by mutableStateOf(EMPTY_SKIP_TIMESTAMP)
    var submitIntroEndTimeStr by mutableStateOf(EMPTY_SKIP_TIMESTAMP)
    /** Start/end typed per segment type in Submit Timestamps, so switching type keeps each apart. */
    val submitIntroDrafts = mutableMapOf<String, Pair<String, String>>()
    /** Whether each draft's clocks are showing a tenth after a 0.1 s nudge. */
    val submitIntroTenthDrafts = mutableMapOf<String, Pair<Boolean, Boolean>>()
    /**
     * Segment ids whose Start or End the viewer edited on the episode in
     * [submitIntroDraftEpisodeKey]. A tab stays untouched until then, which
     * hides "End must be after the start" without enabling Submit.
     */
    val submitIntroUserEdited = mutableSetOf<String>()
    /** videoId:season:episode. Drafts belong to this episode until it changes. */
    var submitIntroDraftEpisodeKey: String = ""
    val submittedSegmentTypesByVideoId = mutableMapOf<String, MutableSet<String>>()
    var episodeStreamsPanelState by mutableStateOf(EpisodeStreamsPanelState())
    var playerMetaVideos by mutableStateOf<List<MetaVideo>>(emptyList())
    var episodesLoading by mutableStateOf(false)
    var episodesLoadFailed by mutableStateOf(false)
    var episodesEmptyNeedsRetry by mutableStateOf(false)
    var episodesComplete by mutableStateOf(true)
    var episodesLoadJob: Job? = null
    var episodesLoadGeneration: Int = 0
    var playerMeta by mutableStateOf<MetaDetails?>(null)
    var playerMoreLikeThis by mutableStateOf<List<MetaPreview>?>(null)
    val isAnimePlayback: Boolean
        get() {
            val genres = playerMeta?.genres.orEmpty()
            val country = playerMeta?.country
            return isAnimeContent(activeVideoId, genres, country) || isAnimeContent(parentMetaId, genres, country)
        }
    var skipIntervals by mutableStateOf<List<SkipInterval>>(emptyList())
    var chapterSkipIntervals: List<SkipInterval> = emptyList()
    var apiSkipIntervals: List<SkipInterval> = emptyList()
    var skipDetectionChapters: List<PlayerChapter> = emptyList()
    var skipChaptersComputedForDuration: Long = 0L
    val autoSkippedIntervals = mutableSetOf<SkipInterval>()
    var lastManualSkipSeekPositions by mutableStateOf<Pair<Long, Long>?>(null)
    var activeSkipInterval by mutableStateOf<SkipInterval?>(null)
    var skipIntervalDismissed by mutableStateOf(false)
    var skipUndo by mutableStateOf<SkipUndoState>(SkipUndoState.Hidden)
    /** Segment just skipped, asked about in the Good / Wrong prompt. */
    var skipFeedbackInterval by mutableStateOf<SkipInterval?>(null)
    var skipFeedbackNudging by mutableStateOf(false)
    /** Waits a few seconds after a skip lands before asking Good / Wrong. */
    var skipFeedbackDelayJob: Job? = null
    var parentalWarnings by mutableStateOf<List<ParentalWarning>>(emptyList())
    var showParentalGuide by mutableStateOf(false)
    var parentalGuideHasShown by mutableStateOf(false)
    var playbackStartedForParentalGuide by mutableStateOf(false)
    var nextEpisodeInfo by mutableStateOf<NextEpisodeInfo?>(null)
    var showNextEpisodeCard by mutableStateOf(false)
    var nextEpisodeCardDismissed by mutableStateOf(false)
    var showMovieRecommendationCard by mutableStateOf(false)
    var movieRecommendationDismissedStage by mutableStateOf(0)
    var movieRecommendationStage by mutableStateOf(0)
    val isMoviePlayback: Boolean get() = parentMetaType == "movie" && !isLiveTvPlayback
    var nextEpisodeAutoPlaySearching by mutableStateOf(false)
    var nextEpisodeAutoPlaySourceName by mutableStateOf<String?>(null)
    var nextEpisodeAutoPlayCountdown by mutableStateOf<Int?>(null)
    var nextEpisodeAutoPlayJob by mutableStateOf<Job?>(null)
    var nextEpisodeAutoPlayAutomatic by mutableStateOf(false)
    var nextEpisodePreloadJob by mutableStateOf<Job?>(null)
    var nextEpisodePreloadTriggered by mutableStateOf(false)
    var pendingP2pSwitch by mutableStateOf<PendingPlayerP2pSwitch?>(null)
    var credentialRefreshJob by mutableStateOf<Job?>(null)
    var credentialRefreshAttemptedSourceUrl by mutableStateOf<String?>(null)
    /** URL opened from the reuse-last-link cache; it is refreshed after a playback error even without a token. */
    var linkCacheSourceUrl: String? = args.sourceUrl.takeIf { args.sourceFromLinkCache && it.isNotBlank() }
    /** URL picked by auto source selection; only this source falls back to the next match on failure. */
    var autoSelectedSourceUrl: String? = args.sourceUrl.takeIf { args.sourceAutoSelected && it.isNotBlank() }
    var sourceFallbackAttempts = 0
    val sourceFallbackTriedKeys = mutableSetOf<String>()
    var sourceFallbackJob: Job? = null
    /** Automatic Usenet fallback of the release playing now, from the stream screen or a source switch. */
    var usenetFallbackSession: UsenetFallbackSession? = null
    var usenetFallbackJob: Job? = null

    var showAudioModal by mutableStateOf(false)
    var showSubtitleModal by mutableStateOf(false)
    var showVideoSettingsModal by mutableStateOf(false)
    var showToolbarCustomizer by mutableStateOf(false)
    var showStreamInfoModal by mutableStateOf(false)
    var showUserRatingSheet by mutableStateOf(false)
    var showStreamInfo by mutableStateOf(false)
    var showPartyPanel by mutableStateOf(false)
    var showPartyChat by mutableStateOf(false)
    val isPanelOpen: Boolean
        get() = showAudioModal || showSubtitleModal || showVideoSettingsModal || showToolbarCustomizer ||
            showStreamInfo || showPartyPanel || showSourcesPanel || showEpisodesPanel || showSubmitIntroModal ||
            // Fork panels
            showChaptersPanel || showQualityPanel || showSpeedPanel || showLiveChannelsPanel ||
            showDiscTitlesPanel || showStreamInfoModal || showUserRatingSheet
    var partyBehind by mutableStateOf(false)
    var partyBehindMs by mutableStateOf<Long?>(null)
    var partyRateNudge: Float? = null
    var partyPreviousKey: String? = null
    var partyAppInBackground = false
    var playbackSnapshotMark: TimeMark? = null
    var pendingSeekTarget: Pair<Long, TimeMark>? = null
    /** When the app last asked the player to seek (see PlayerDamagedDownload). */
    var lastSeekMark: TimeMark? = null
    /** Last time playback at the end of an in-progress download's bytes was started again. */
    var partialEndResumeMark: TimeMark? = null
    var partialDownloadWaiting = false
    var partialWaitReason by mutableStateOf<String?>(null)
    var partialWaitBytes: Long? = null
    var partialFinishedResumeDone = false
    var streamMediaInfo by mutableStateOf(PlayerMediaInfo())
    var playbackEngineOverride by mutableStateOf<AndroidPlaybackEngine?>(null)
    var engineFailoverTriggered by mutableStateOf(false)
    var engineFailoverDisarmed by mutableStateOf(false)
    var engineFailoverSourceIdentity: String? = null
    var pendingEngineSwitchTrackPreference by mutableStateOf<PendingEngineSwitchTrackPreference?>(null)
    var audioTracks by mutableStateOf<List<AudioTrack>>(emptyList())
    var serverAudioTracks by mutableStateOf<List<AudioTrack>>(emptyList())
    var serverSubtitleTracks by mutableStateOf<List<SubtitleTrack>>(emptyList())
    var serverTrackSwitchJob by mutableStateOf<Job?>(null)
    var serverAudioPreferenceKey: String? = null
    var subtitleTracks by mutableStateOf<List<SubtitleTrack>>(emptyList())
    var selectedAudioIndex by mutableStateOf(-1)
    var selectedSubtitleIndex by mutableStateOf(-1)
    var selectedAddonSubtitleId by mutableStateOf<String?>(null)
    var useCustomSubtitles by mutableStateOf(false)
    var preferredAudioSelectionApplied by mutableStateOf(false)
    var appliedAudioPreferences: AppliedAudioPreferences? = null
    var preferredSubtitleSelectionApplied by mutableStateOf(false)
    var observedSubtitleTrackStructure: String? = null
    var subtitleOffRequested = false
    var isUserExplicitAudioSelection by mutableStateOf(false)
    var isUserExplicitSubtitleSelection by mutableStateOf(false)
    var hasScannedTextTracksOnce by mutableStateOf(false)
    var autoFetchedAddonSubtitlesForKey by mutableStateOf<String?>(null)
    var trackPreferenceRestoreApplied by mutableStateOf(false)
    var subtitleDelayMs by mutableStateOf(0)
    var downloadSwap by mutableStateOf<PlayerDownloadSwap?>(null)
    var downloadSwapGaveUpVideoIds: Set<String> = emptySet()
    var downloadSwapPartialFallbacks: Int = 0
    /**
     * Key of the mpv instance already on screen. The next downloaded episode keeps it so the
     * player is not destroyed at the end of the file and created again.
     */
    var retainedLocalSurfaceKey by mutableStateOf<PlaybackKey?>(null)
    /** True until the next local file has opened. Ended snapshots from the previous file are ignored. */
    var localEpisodeHandoff by mutableStateOf(false)
    /** Resume point applied when the next local file is loaded into the current player. */
    var localHandoffStartMs by mutableStateOf<Long?>(null)
    var audioDelayMs by mutableStateOf(0)
    /** Output the audio delay is remembered for; null while that setting is off. */
    var audioOutputKey: String? = null
    var audioAmplificationDb by mutableStateOf(0)
    var centerMixLevelDb by mutableStateOf(0)
    var centerMixAvailable by mutableStateOf(false)
    var subtitleAutoSyncState by mutableStateOf(SubtitleAutoSyncUiState())
    var showSubtitleSyncByEar by mutableStateOf(false)
    var playerToolTab by mutableStateOf(PlayerToolTab.Subs)
    var playerStyleOpen by mutableStateOf(false)
    var markPreviewEndMs by mutableStateOf<Long?>(null)
    var markPreviewArmed by mutableStateOf(false)
    var markSent by mutableStateOf(false)
    var markAbsent by mutableStateOf(false)
    /** Tenth digit on Mark start / Mark end, after a 0.1 s nudge. */
    var markStartShowsTenth by mutableStateOf(false)
    var markEndShowsTenth by mutableStateOf(false)
    var markSubmitError by mutableStateOf<String?>(null)
    var markSubmitGeneration by mutableStateOf(0)
    var markingPendingSeekMs by mutableStateOf<Long?>(null)
    var markPreviewRestore by mutableStateOf<MarkPreviewRestore?>(null)
    var subtitleSyncHeardPositionMs by mutableStateOf<Long?>(null)
    var subtitleSyncSawPositionMs by mutableStateOf<Long?>(null)
    var isAutoSubtitleShowing by mutableStateOf(false)
    var autoSubtitleRewindWatermarkMs by mutableStateOf<Long?>(null)
    var isAutoSubtitleMuteActive by mutableStateOf(false)
    var wasAutoSubtitleVolumeMuted by mutableStateOf(false)
    var autoSubtitleMuteActivationJob by mutableStateOf<Job?>(null)

    val isAnyOverlayVisible: Boolean
        get() = showAudioModal ||
            showSubtitleModal ||
            showVideoSettingsModal ||
            showToolbarCustomizer ||
            showStreamInfoModal ||
            showStreamInfo ||
            showUserRatingSheet ||
            showSourcesPanel ||
            showQualityPanel ||
            showSpeedPanel ||
            showEpisodesPanel ||
            showChaptersPanel ||
            showDiscTitlesPanel ||
            showLiveChannelsPanel ||
            showSubmitIntroModal ||
            showSubtitleSyncByEar ||
            showParentalGuide ||
            episodeStreamsPanelState.showStreams

    var lastSyncedSettingsResizeMode: PlayerResizeMode? = null
    var lastResetPlaybackIdentity: PlaybackKey? = null
    var lastResetSourcePlaybackIdentity: PlaybackKey? = null
    var lastAddonSubtitleSourceIdentity: PlaybackKey? = null
    var lastResetVideoIdentity: String? = null
}
