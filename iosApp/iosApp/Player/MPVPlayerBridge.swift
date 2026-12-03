import Foundation
import os
import UIKit
import AVFoundation
import Metal
import Libmpv
import Libavfilter
import ComposeApp

// MARK: - Player Bridge Implementation (Kotlin protocol conformance)

final class MPVPlayerBridgeImpl: NSObject, NuvioPlayerBridge {

    private var playerVC: MPVPlayerViewController?
    private var hostVC: PlayerHostViewController?
    private var experimentalSinglePrimaryPictureInPictureEnabled = false
    private var keyboardShortcutsEnabled = true
    private var keyboardShortcutHandler: ((String) -> Void)?

    func createPlayerViewController() -> UIViewController {
        if let hostVC { return hostVC }
        let host = PlayerHostViewController(player: ensurePlayerViewController())
        hostVC = host
        return host
    }

    private func ensurePlayerViewController() -> MPVPlayerViewController {
        if let playerVC { return playerVC }
        let vc = MPVPlayerViewController()
        vc.setKeyboardShortcutsEnabled(keyboardShortcutsEnabled)
        vc.setKeyboardShortcutHandler(keyboardShortcutHandler)
        self.playerVC = vc
        return vc
    }

    func loadFile(url: String) { ensurePlayerViewController().loadFile(url) }
    func setDemuxerLavfOptions(options: String) { ensurePlayerViewController().demuxerLavfOptions = options }
    func loadFileWithAudio(videoUrl: String, audioUrl: String?, headersJson: String?, subtitlesJson: String?) {
        ensurePlayerViewController().loadFile(
            videoUrl,
            audioUrl: audioUrl,
            requestHeaders: parseRequestHeaders(headersJson),
            subtitles: parseSubtitles(subtitlesJson)
        )
    }

    func loadFileAtPosition(videoUrl: String, headersJson: String?, subtitlesJson: String?, startMs: Int64) {
        ensurePlayerViewController().loadFile(
            videoUrl,
            audioUrl: nil,
            requestHeaders: parseRequestHeaders(headersJson),
            subtitles: parseSubtitles(subtitlesJson),
            startMs: startMs,
            keepLastFrame: true
        )
    }

    private func parseSubtitles(_ json: String?) -> [PluginSubtitle] {
        guard
            let json,
            let data = json.data(using: .utf8),
            let raw = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]]
        else {
            return []
        }
        return raw.compactMap { dict in
            guard let url = dict["url"] as? String else { return nil }
            return PluginSubtitle(
                url: url,
                language: dict["language"] as? String ?? "Unknown",
                name: dict["name"] as? String,
                headers: dict["headers"] as? [String: String]
            )
        }
    }

    func play() { playerVC?.playPlayback() }
    func pause() { playerVC?.pausePlayback() }
    func seekTo(positionMs: Int64) { playerVC?.seekToMs(positionMs) }
    func seekBy(offsetMs: Int64) { playerVC?.seekByMs(offsetMs) }
    func setSystemControlHandler(handler: PlayerSystemControlHandler?) {
        if let handler {
            ensurePlayerViewController().systemControlHandler = handler
        } else {
            playerVC?.systemControlHandler = nil
        }
    }
    func getKeepsPlaybackInBackground() -> Bool {
        playerVC?.keepsPlaybackInBackground ?? false
    }
    func retry() { playerVC?.retryPlayback() }
    func isPictureInPictureSupported() -> Bool { playerVC?.isPictureInPictureSupported() ?? false }
    func startPictureInPicture() { playerVC?.startPictureInPicture() }
    func setVideoZoom(scale: Double) { playerVC?.setVideoZoom(scale) }
    func setExperimentalSinglePrimaryPictureInPictureEnabled(enabled: Bool) {
        experimentalSinglePrimaryPictureInPictureEnabled = enabled
    }
    func updateNowPlayingMetadata(
        title: String,
        subtitle: String?,
        artworkUrl: String?
    ) {
        ensurePlayerViewController().updateNowPlayingMetadata(
            title: title,
            subtitle: subtitle,
            artworkUrl: artworkUrl
        )
    }
    func clearNowPlayingInfo() { playerVC?.clearNowPlayingInfo() }
    func setKeyboardShortcutsEnabled(enabled: Bool) {
        keyboardShortcutsEnabled = enabled
        playerVC?.setKeyboardShortcutsEnabled(enabled)
    }
    func setKeyboardShortcutHandler(handler: ((String) -> Void)?) {
        keyboardShortcutHandler = handler
        playerVC?.setKeyboardShortcutHandler(handler)
    }
    func configureVideoOutput(
        hardwareDecoder: String,
        targetColorspaceHint: Bool,
        toneMapping: String,
        hdrComputePeak: Bool,
        targetPrimaries: String,
        targetTransfer: String,
        extendedDynamicRange: Bool,
        deband: Bool,
        interpolation: Bool,
        brightness: Int32,
        contrast: Int32,
        saturation: Int32,
        gamma: Int32
    ) {
        ensurePlayerViewController().configureVideoOutput(
            hardwareDecoder: hardwareDecoder,
            targetColorspaceHint: targetColorspaceHint,
            toneMapping: toneMapping,
            hdrComputePeak: hdrComputePeak,
            targetPrimaries: targetPrimaries,
            targetTransfer: targetTransfer,
            extendedDynamicRange: extendedDynamicRange,
            deband: deband,
            interpolation: interpolation,
            brightness: Int(brightness),
            contrast: Int(contrast),
            saturation: Int(saturation),
            gamma: Int(gamma)
        )
    }
    func configureAudioOutput(audioOutput: String) {
        ensurePlayerViewController().configureAudioOutput(audioOutput: audioOutput)
    }
    func isNightModeSupported() -> Bool { MPVPlayerViewController.nightModeSupported }
    func setNightMode(enabled: Bool, filter: String, label: String) {
        ensurePlayerViewController().setNightMode(enabled, filter: (filter: filter, label: label))
    }

    func applyAudioLanguagePreferences(languages: [String]) {
        ensurePlayerViewController().applyAudioLanguagePreferences(languages)
    }
    func setPlaybackSpeed(speed: Float) { playerVC?.setSpeed(speed) }
    func getVolume() -> Float { playerVC?.getVolume() ?? 1.0 }
    func setVolume(volume: Float) { playerVC?.setVolume(volume) }
    func setMuted(muted: Bool) { playerVC?.setMuted(muted) }
    func setLoudnessGainDb(gainDb: Double) { ensurePlayerViewController().setLoudnessGainDb(gainDb) }
    func setEmbeddedPreviewMode(enabled: Bool) { ensurePlayerViewController().setEmbeddedPreviewMode(enabled) }
    func setResizeMode(mode: Int32) { playerVC?.setResize(Int(mode)) }
    func syncVideoSurfaceLayout(width: Double, height: Double) {
        playerVC?.syncVideoSurfaceLayout(size: CGSize(width: width, height: height))
    }

    // Audio tracks
    func getTracksGeneration() -> Int64 { playerVC?.tracksGeneration ?? -1 }
    func getAudioTrackCount() -> Int32 { Int32(playerVC?.audioTracks.count ?? 0) }
    func getAudioTrackIndex(at: Int32) -> Int32 {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return 0 }
        return Int32(t[Int(at)].index)
    }
    func getAudioTrackId(at: Int32) -> String {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return "0" }
        return "\(t[Int(at)].id)"
    }
    func getAudioTrackLabel(at: Int32) -> String {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].title
    }
    func getAudioTrackLang(at: Int32) -> String {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].lang
    }
    func isAudioTrackSelected(at: Int32) -> Bool {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return false }
        return t[Int(at)].selected
    }

    // Subtitle tracks
    func getSubtitleTrackCount() -> Int32 { Int32(playerVC?.subtitleTracks.count ?? 0) }
    func getSubtitleTrackIndex(at: Int32) -> Int32 {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return 0 }
        return Int32(t[Int(at)].index)
    }
    func getSubtitleTrackId(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "0" }
        return "\(t[Int(at)].id)"
    }
    func getSubtitleTrackLabel(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].title
    }
    func getSubtitleTrackLang(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].lang
    }
    func isSubtitleTrackSelected(at: Int32) -> Bool {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return false }
        return t[Int(at)].selected
    }
    func getSubtitleTrackCodec(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].codec
    }

    func selectAudioTrack(trackId: Int32) { playerVC?.selectAudio(Int(trackId)) }
    func selectSubtitleTrack(trackId: Int32) { playerVC?.selectSubtitle(Int(trackId)) }
    func setSubtitleUrl(url: String) { playerVC?.addSubtitleUrl(url) }
    func replaceExternalSubtitle(replacedUrl: String, path: String) {
        playerVC?.replaceExternalSubtitle(replacedUrl, path: path)
    }
    func clearExternalSubtitle() { playerVC?.removeExternalSubtitles() }
    func clearExternalSubtitleAndSelect(trackId: Int32) { playerVC?.removeExternalSubtitlesAndSelect(Int(trackId)) }
    func setSubtitleDelayMs(delayMs: Int32) { playerVC?.setSubtitleDelayMs(Int(delayMs)) }
    func setFittedSubtitleSync(speed: Double, delayMs: Int64) {
        playerVC?.setFittedSubtitleSync(speed: speed, delayMs: delayMs)
    }
    func setAudioDelayMs(delayMs: Int32) { playerVC?.setAudioDelayMs(Int(delayMs)) }
    func setAudioAmplificationDb(db: Int32) { playerVC?.setAudioAmplificationDb(Int(db)) }
    func setStereoDownmix(enabled: Bool) { playerVC?.setStereoDownmix(enabled) }
    func startAudioEnergyCapture(startTimeMs: Int64) {
        playerVC?.startAudioEnergyCapture(startTimeMs: startTimeMs)
    }

    func stopAudioEnergyCapture() -> [ComposeApp.AudioEnergySample] {
        return playerVC?.stopAudioEnergyCapture() ?? []
    }

    func getAudioCaptureDuration() -> Int64 {
        return playerVC?.getAudioCaptureDuration() ?? 0
    }

    func getAudioCaptureFailureReason() -> String {
        return playerVC?.audioCaptureFailureReason() ?? ""
    }

    func setSubtitleFontPath(path: String) { playerVC?.setSubtitleFontPath(path) }

    func setSubtitleTextHandler(handler: SubtitleTextHandler?) {
        ensurePlayerViewController().subtitleTextHandler = handler
    }
    func applySubtitleStyle(
        textColor: String,
        backgroundColor: String,
        outlineColor: String,
        outlineSize: Float,
        bold: Bool,
        fontSize: Float,
        subPos: Int32,
        stripSdh: Bool,
        styledOverlay: Bool,
        outlineBlur: Int32,
        customizeAss: Bool,
        assScale: Double
    ) {
        playerVC?.applySubtitleStyle(
            textColor: textColor,
            backgroundColor: backgroundColor,
            outlineColor: outlineColor,
            outlineSize: outlineSize,
            bold: bold,
            fontSize: fontSize,
            subPos: Int(subPos),
            stripSdh: stripSdh,
            styledOverlay: styledOverlay,
            outlineBlur: Int(outlineBlur),
            customizeAss: customizeAss,
            assScale: assScale
        )
    }

    // State - refreshes position from mpv on each call (polled from Kotlin every 250ms)
    func getIsLoading() -> Bool { playerVC?.refreshPlaybackState(); return playerVC?.isPlayerLoading ?? true }
    func getIsOpening() -> Bool { !(playerVC?.isFileLoaded ?? false) }
    func getIsPlaying() -> Bool { return playerVC?.isPlayerPlaying ?? false }
    func getIsEnded() -> Bool { return playerVC?.isPlayerEnded ?? false }
    func getDurationMs() -> Int64 { return playerVC?.durationMs ?? 0 }
    func getPositionMs() -> Int64 { return playerVC?.positionMs ?? 0 }
    func getTimePosValid() -> Bool { return playerVC?.timePosValid ?? false }
    func networkSpeedBytesPerSecond() -> Int64 { return playerVC?.networkSpeedBytesPerSecond ?? -1 }
    func getBufferedMs() -> Int64 { return playerVC?.bufferedMs ?? 0 }
    func getPlaybackSpeed() -> Float { playerVC?.currentSpeed ?? 1.0 }
    func getIncomingBytesPerSec() -> Int64 { playerVC?.incomingBytesPerSec ?? -1 }
    func getMediaBitrateBps() -> Int64 { playerVC?.mediaBitrateBps ?? 0 }
    func getVideoWidth() -> Int32 { Int32(playerVC?.currentVideoWidth ?? 0) }
    func getVideoHeight() -> Int32 { Int32(playerVC?.currentVideoHeight ?? 0) }
    func getErrorMessage() -> String { playerVC?.currentErrorMessage ?? "" }
    func getMediaInfoJson() -> String { playerVC?.getMediaInfoJson() ?? "{}" }
    func getProperty(name: String) -> String { playerVC?.getString(name) ?? "" }

    func destroy() {
        playerVC?.systemControlHandler = nil
        playerVC?.destroyPlayer()
        hostVC?.detachPlayer()
        hostVC = nil
        playerVC = nil
    }

    private func parseRequestHeaders(_ headersJson: String?) -> [String: String] {
        guard
            let headersJson,
            !headersJson.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
            let data = headersJson.data(using: .utf8),
            let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else {
            return [:]
        }

        var headers: [String: String] = [:]
        headers.reserveCapacity(raw.count)
        raw.forEach { key, value in
            guard let headerValue = value as? String else { return }
            headers[key] = headerValue
        }
        return headers
    }
}

struct PluginSubtitle {
    let url: String
    let language: String
    let name: String?
    let headers: [String: String]?
}

// MARK: - Track Info

struct TrackInfo: Equatable {
    let index: Int
    let id: Int
    let type: String
    let title: String
    let lang: String
    let codec: String
    let selected: Bool
}

private struct PendingLoadRequest {
    let urlString: String
    let audioUrl: String?
    let requestHeaders: [String: String]
    let subtitles: [PluginSubtitle]
    let demuxerLavfOptions: String
    let queuedAtUptime: TimeInterval
    var startMs: Int64? = nil
    var keepLastFrame: Bool = false
}

struct AudioCaptureSource {
    let mediaURLString: String?
    let externalAudioURLString: String?
    let headers: [String: String]
    let audioTrackId: Int
}

struct CachedPlaybackDump {
    let fileURL: URL
    let originMs: Int64
    let durationMs: Int64
}

// MARK: - MPV Player View Controller

final class MPVPlayerViewController: UIViewController {

    static let defaultAudioOutput = "audiounit"

    private struct CachedNowPlayingMetadata {
        let title: String
        let subtitle: String?
        let artworkUrl: String?
    }

    private let errorStateLock = NSLock()
    let metalLayer = MetalLayer()
    var subtitleTextHandler: SubtitleTextHandler?
    private var usesStyledSubtitles = false
    private var styledSubtitleVisible = false
    private var lastSubtitleText = ""
    private var currentCustomizeAss = false
    private var currentAssScale = 1.0
    private var currentSubtitleBold = false
    private var currentSubtitlePos = 100
    private var appliedAssOverride: String?
    private var appliedAssScale = 1.0
    private var appliedAssBold: Bool?
    private var appliedSubPos: Int?
    private var pictureInPictureController: PlayerPictureInPictureController?
    var systemControlHandler: PlayerSystemControlHandler?
    var keepsPlaybackInBackground: Bool { pictureInPictureController?.keepsPlaybackAlive == true }

    private var isDolbyVisionColorspace = false

    private func setVideoColorMatrix(_ matrix: String?) {
        let dolbyVision = matrix?.lowercased() == "dolbyvision"
        guard dolbyVision != isDolbyVisionColorspace else { return }
        isDolbyVisionColorspace = dolbyVision
        pictureInPictureController?.setDolbyVisionColorspace(dolbyVision)
    }
    private var lastAppliedDrawableSize: CGSize = .zero
    private var externallyManagedViewSize: CGSize?
    private var pendingSurfaceLayoutWorkItems: [DispatchWorkItem] = []
    private var pendingLoadRequest: PendingLoadRequest?
    private var startupSubtitles: [PluginSubtitle] = []
    /// mpv's sub-add needs a loaded file. An add-on subtitle selected before that (Nuvio restores
    /// the remembered one as soon as add-ons answer, often while the stream still opens) waits here.
    private var pendingSubtitleUrl: String?
    private(set) var isFileLoaded = false
    private var pendingLoadRetryWorkItem: DispatchWorkItem?
    var mpv: OpaquePointer?
    /// Passed to `mpv_set_wakeup_callback`. Owned by `MPVWakeupBox` until the core is destroyed.
    private var wakeupContext: UnsafeMutableRawPointer?
    private var cachedNowPlayingMetadata: CachedNowPlayingMetadata?
    private lazy var nowPlayingController = PlayerNowPlayingController(owner: self)
    private lazy var audioSessionController: PlayerAudioSessionController = {
        let controller = PlayerAudioSessionController()
        controller.onConfigurationChanged = { [weak self] in
            guard let self, self.mpv != nil else { return }
            self.publishCachedNowPlayingInfoIfNeeded()
            self.syncNowPlayingPlaybackState(isPlaying: self.isPlayerPlaying)
        }
        controller.onRouteChanged = { [weak self] lostHeadphones in
            guard let self, self.mpv != nil else { return }
            if lostHeadphones {
                if self.isPlayerPlaying { self.pausePlayback() }
            }
            self.audioHardwareChanged()
        }
        return controller
    }()
    private let eventQueue = DispatchQueue(label: "mpv-events", qos: .userInitiated)
    private let mpvQueue: DispatchQueue = {
        let queue = DispatchQueue(label: "mpv-properties", qos: .userInitiated)
        queue.setSpecific(key: MPVPlayerViewController.mpvQueueKey, value: ())
        return queue
    }()
    private static let mpvQueueKey = DispatchSpecificKey<Void>()

    private func onMpvQueue(_ work: @escaping () -> Void) {
        if DispatchQueue.getSpecific(key: Self.mpvQueueKey) != nil {
            work()
        } else {
            mpvQueue.async(execute: work)
        }
    }

    private var teardownWaiters: [() -> Void] = []
    private var teardownFinished = false
    private let mpvLifecycleLock = NSLock()
    private var storedMpvGeneration: UInt64 = 0
    private var mpvGeneration: UInt64 {
        mpvLifecycleLock.lock()
        defer { mpvLifecycleLock.unlock() }
        return storedMpvGeneration
    }
    private func bumpMpvGeneration() {
        mpvLifecycleLock.lock()
        storedMpvGeneration &+= 1
        mpvLifecycleLock.unlock()
    }

    private func withMpvOnQueue(_ work: @escaping (OpaquePointer) -> Void) {
        guard mpv != nil else { return }
        let generation = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == generation, let ctx = self.mpv else { return }
            work(ctx)
        }
    }
    private let stateRefreshLock = NSLock()
    private var isPlaybackStateRefreshInFlight = false
    private var isTrackRefreshInFlight = false
    private var playbackStateGeneration: UInt64 = 0

    private let positionSampleLock = NSLock()
    private var positionSampleMs: Int64 = 0
    private var positionSampleTime: CFTimeInterval = 0
    private var positionSampleRate: Double = 0

    private static let mediaInfoRefreshInterval: CFTimeInterval = 1.0
    private let mediaInfoLock = NSLock()
    private var cachedMediaInfoJson = "{}"
    private var cachedVideoWidth = 0
    private var cachedVideoHeight = 0
    private var cachedFrameRate: Double = 30.0
    private var isMediaInfoRefreshInFlight = false
    private var lastMediaInfoRefreshTime: CFTimeInterval = 0
    private var mediaInfoGeneration: UInt64 = 0
    private var recentPlaybackLogs: [String] = []
    private var activeRequestHeaders: [String: String] = [:]
    private var keyboardShortcutsEnabled: Bool = true
    private var keyboardShortcutHandler: ((String) -> Void)?

    struct VideoOutputSettings {
        let hardwareDecoder: String
        let targetColorspaceHint: Bool
        let toneMapping: String
        let hdrComputePeak: Bool
        let targetPrimaries: String
        let targetTransfer: String
        let extendedDynamicRange: Bool
        let deband: Bool
        let interpolation: Bool
        let brightness: Int
        let contrast: Int
        let saturation: Int
        let gamma: Int
    }

    struct SubtitleStyleSettings {
        let textColor: String
        let backgroundColor: String
        let outlineColor: String
        let outlineSize: Float
        let bold: Bool
        let fontSize: Float
        let subPos: Int
        let stripSdh: Bool
        let styledOverlay: Bool
        let outlineBlur: Int
        let customizeAss: Bool
        let assScale: Double
    }

    private var lastLoadRequest: PendingLoadRequest?
    private var lastVideoOutputSettings: VideoOutputSettings?
    private var lastSubtitleStyle: SubtitleStyleSettings?
    private var lastAudioOutput: String?
    private var nightModeEnabled = false
    private var nightModeFilter: (filter: String, label: String)?
    private var isNightModeFilterAttached = false
    private var lastResizeMode: Int?
    private var lastVideoZoom: Double?
    private let subtitleTiming = SubtitleTimingGate()
    private var lastVolume: Float?
    private var lastMuted: Bool?
    private var lastSelectedAudioTrackId: Int?
    private var lastSelectedSubtitleTrackId: Int?
    private var isRecoveringFromDeviceLoss = false
    private var isDeviceLossRecoveryPending = false
    private var hasGivenUpOnDeviceLossRecovery = false
    private var isPlayerDestroyed = false
    private var deviceLossRecoveryAttempts = 0
    private var lastDeviceLossRecoveryTime: CFTimeInterval = 0
    private var deviceLossDetectedAt: CFTimeInterval = 0
    private var deviceLossResumeSeconds: Double = 0
    private var deviceLossResumePlayback = false
    private var deviceLossRecoveryProbeWorkItem: DispatchWorkItem?
    private var isDeviceLossResumePending = false
    private var deviceLossResumeGeneration: UInt64 = 0
    private var deviceLossDetectedPositionSeconds: Double = 0
    private var deviceLossResumeTimeoutWorkItem: DispatchWorkItem?
    private var gpuProbeCommandQueue: MTLCommandQueue?
    private var gpuProbeBuffer: MTLBuffer?
    private var sawDeviceLossInLog = false

    private struct ThrottledLogEntry {
        let prefix: String
        let level: String
        let text: String
        var count: Int
        var lastEmitTime: CFTimeInterval
    }

    private static let logCoalesceInterval: CFTimeInterval = 2.0
    private let logCoalesceLock = NSLock()
    private var throttledLogEntries: [String: ThrottledLogEntry] = [:]

    var audioTracks: [TrackInfo] = []
    static let baseDemuxerLavfOptions = "protocol_whitelist=[file,crypto,data,http,https,tcp,tls]"
    var demuxerLavfOptions = MPVPlayerViewController.baseDemuxerLavfOptions
    private(set) var tracksGeneration: Int64 = 0
    var subtitleTracks: [TrackInfo] = []
    
    // Audio capture for subtitle Auto Sync
    private lazy var audioCaptureProcessor = MPVAudioCaptureProcessor(playerViewController: self)
    // Latin uses an imported face when one is set; CJK stays on the bundled face.
    private lazy var subtitleFonts = MPVSubtitleFontController(player: self)

    // State (polled from Kotlin every 250ms)
    var isPlayerLoading: Bool = true
    var isPlayerPlaying: Bool = false
    var isPlayerEnded: Bool = false
    var durationMs: Int64 = 0
    var positionMs: Int64 = 0
    var timePosValid: Bool = false
    var networkSpeedBytesPerSecond: Int64 = -1
    var bufferedMs: Int64 = 0
    var currentSpeed: Float = 1.0
    var incomingBytesPerSec: Int64 = -1
    var mediaBitrateBps: Int64 = 0
    var currentErrorMessage: String {
        errorStateLock.lock()
        defer { errorStateLock.unlock() }
        return _currentErrorMessage ?? ""
    }
    private var _currentErrorMessage: String?
    private var isEmbeddedPreviewMode = false

    init() {
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
    }

    deinit {
        #if DEBUG
        Self.notePlayerDeinit()
        if mpv != nil {
            Self.noteDeinitWithLiveMpv()
            let text = "NUVIO_MPV player view controller deallocated with a live mpv core\n"
            NSLog("%@", text as NSString)
            InAppLogBridge.shared.error(
                tag: "MPV/iOS",
                message: "Player view controller deallocated with a live mpv core"
            )
        }
        #endif
        // A leftover core is not destroyed here. deinit can run off the main
        // thread, and disarm reads the view.
    }

    override var canBecomeFirstResponder: Bool {
        !isEmbeddedPreviewMode
    }

    override var prefersHomeIndicatorAutoHidden: Bool {
        !isEmbeddedPreviewMode
    }

    override var preferredScreenEdgesDeferringSystemGestures: UIRectEdge {
        isEmbeddedPreviewMode ? [] : [.bottom, .left, .right]
    }

    override var prefersStatusBarHidden: Bool {
        !isEmbeddedPreviewMode
    }

    override var preferredStatusBarUpdateAnimation: UIStatusBarAnimation {
        .fade
    }

    // MARK: - Lifecycle

    private final class WeakPlayer {
        weak var value: MPVPlayerViewController?
        init(_ value: MPVPlayerViewController) { self.value = value }
    }

    private static var livePlayers: [WeakPlayer] = []

    /// The next player must not attach until the previous mpv core, including
    /// its `vo` thread, has finished. A downloaded next episode starts at once,
    /// so the old thread used to exit while the new view was already up.
    private func retireOtherPlayers(then start: @escaping () -> Void) {
        guard !isEmbeddedPreviewMode else {
            start()
            return
        }
        let others = Self.livePlayers.compactMap(\.value).filter { other in
            other !== self &&
                !other.teardownFinished &&
                !other.isEmbeddedPreviewMode &&
                !PlayerPictureInPictureParking.shared.isParked(player: other)
        }
        Self.livePlayers.removeAll { $0.value == nil }
        Self.livePlayers.append(WeakPlayer(self))
        if PlayerPictureInPictureParking.shared.hasParkedPlayer {
            PlayerPictureInPictureParking.shared.closeParked()
        }
        guard !others.isEmpty else {
            start()
            return
        }
        let group = DispatchGroup()
        for other in others {
            group.enter()
            other.destroyPlayer {
                group.leave()
            }
        }
        group.notify(queue: .main) { [weak self] in
            guard let self, !self.isPlayerDestroyed else { return }
            start()
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        view.layer.masksToBounds = true

        metalLayer.contentsGravity = .resize
        metalLayer.contentsScale = renderScale()
        metalLayer.framebufferOnly = true
        metalLayer.backgroundColor = UIColor.black.cgColor
        metalLayer.wantsExtendedDynamicRangeContent = lastVideoOutputSettings?.extendedDynamicRange ?? true
        metalLayer.anchorPoint = CGPoint(x: 0, y: 0)
        metalLayer.position = .zero
        metalLayer.onPreferredDrawableSizeRestored = { requested, preferred in
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "Drawable size \(Int(requested.width))x\(Int(requested.height)) below the view's " +
                    "\(Int(preferred.width))x\(Int(preferred.height)); keeping the native size"
            )
        }
        metalLayer.onRenderingSuspensionChanged = { suspended, reason in
            if suspended {
                InAppLogBridge.shared.warn(
                    tag: "MPV/iOS",
                    message: "Drawable acquisition suspended (\(reason)); iOS is likely denying " +
                        "background GPU work. Rendering will resume when the app is visible again."
                )
            } else {
                InAppLogBridge.shared.info(
                    tag: "MPV/iOS",
                    message: "Drawable acquisition resumed (\(reason))"
                )
            }
        }
        let pip = PlayerPictureInPictureController(owner: self, metalLayer: metalLayer)
        pictureInPictureController = pip
        pip.setDolbyVisionColorspace(isDolbyVisionColorspace)
        if mpv != nil {
            pip.setSubtitleText(getString("sub-text") ?? "", bold: lastSubtitleStyle?.bold ?? false)
        }
        view.layer.addSublayer(pip.displayLayer)
        // Standalone Metal layer. It is not the view's backing layer, and its
        // delegate must not be the UIView. mpv renders on the `vo` thread.
        // Implicit actions would schedule work that the vo-thread flush then
        // commits. The flush must not animate or lay this view out.
        metalLayer.delegate = nil
        metalLayer.actions = [
            "contents": NSNull(),
            "bounds": NSNull(),
            "position": NSNull(),
            "frame": NSNull(),
            "contentsScale": NSNull(),
            "onOrderIn": NSNull(),
            "onOrderOut": NSNull(),
            "sublayers": NSNull(),
        ]
        view.layer.addSublayer(metalLayer)
        layoutPlayerSurfaces()

        setupNotifications()
        refreshImmersiveSystemUI()
        retireOtherPlayers { [weak self] in
            guard let self, !self.isPlayerDestroyed else { return }
            self.setupMpv()
            if let settings = self.lastVideoOutputSettings {
                self.configureVideoOutput(
                    hardwareDecoder: settings.hardwareDecoder,
                    targetColorspaceHint: settings.targetColorspaceHint,
                    toneMapping: settings.toneMapping,
                    hdrComputePeak: settings.hdrComputePeak,
                    targetPrimaries: settings.targetPrimaries,
                    targetTransfer: settings.targetTransfer,
                    extendedDynamicRange: settings.extendedDynamicRange,
                    deband: settings.deband,
                    interpolation: settings.interpolation,
                    brightness: settings.brightness,
                    contrast: settings.contrast,
                    saturation: settings.saturation,
                    gamma: settings.gamma
                )
            }
            if let audioOutput = self.lastAudioOutput { self.setStringProperty("ao", audioOutput) }
            if !self.isEmbeddedPreviewMode {
                self.activateAudioSessionForPlayback()
            }
            self.attemptStartPendingLoad()
        }
    }

    func setPictureInPicturePlaceholderVisible(_ visible: Bool) {
        SystemUI.shared.setPictureInPicturePlaceholder(self, visible: visible)
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        refreshImmersiveSystemUI()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        layoutPlayerSurfaces()
        attemptStartPendingLoad()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if !isEmbeddedPreviewMode {
            publishImmersiveSystemUIVisibility(isVisible: true)
            refreshImmersiveSystemUI()
            becomeFirstResponder()
            UIApplication.shared.beginReceivingRemoteControlEvents()
            publishCachedNowPlayingInfoIfNeeded()
        }
        syncVideoSurfaceLayout()
        attemptStartPendingLoad()
    }

    override func viewWillDisappear(_ animated: Bool) {
        if !isEmbeddedPreviewMode {
            publishImmersiveSystemUIVisibility(isVisible: false)
        }
        super.viewWillDisappear(animated)
    }

    override func didMove(toParent parent: UIViewController?) {
        super.didMove(toParent: parent)
        if parent == nil {
            publishImmersiveSystemUIVisibility(isVisible: false)
        }
    }

    func hostDidLeaveParent() {
        publishImmersiveSystemUIVisibility(isVisible: false)
    }

    override func viewSafeAreaInsetsDidChange() {
        super.viewSafeAreaInsetsDidChange()
        syncVideoSurfaceLayout()
        refreshImmersiveSystemUI()
        attemptStartPendingLoad()
    }

    override func viewWillTransition(to size: CGSize, with coordinator: UIViewControllerTransitionCoordinator) {
        super.viewWillTransition(to: size, with: coordinator)

        syncVideoSurfaceLayoutNow(scheduleDeferredPasses: false)
        coordinator.animate(alongsideTransition: { [weak self] _ in
            self?.syncVideoSurfaceLayoutNow(scheduleDeferredPasses: false)
        }, completion: { [weak self] _ in
            self?.syncVideoSurfaceLayout()
            self?.attemptStartPendingLoad()
        })
    }

    func syncVideoSurfaceLayout(size: CGSize) {
        if Thread.isMainThread {
            syncVideoSurfaceLayoutNow(size: size, scheduleDeferredPasses: true)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.syncVideoSurfaceLayoutNow(size: size, scheduleDeferredPasses: true)
            }
        }
    }

    private func syncVideoSurfaceLayout() {
        if Thread.isMainThread {
            syncVideoSurfaceLayoutNow(size: nil, scheduleDeferredPasses: true)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.syncVideoSurfaceLayoutNow(size: nil, scheduleDeferredPasses: true)
            }
        }
    }

    private func syncVideoSurfaceLayoutNow(size: CGSize? = nil, scheduleDeferredPasses: Bool) {
        guard isViewLoaded else { return }
        if let size, size.width > 1, size.height > 1 {
            externallyManagedViewSize = size
            applyExternallyManagedViewSize(size)
        }
        view.setNeedsLayout()
        view.layoutIfNeeded()
        layoutPlayerSurfaces()

        if scheduleDeferredPasses {
            scheduleDeferredSurfaceLayoutPasses()
        }
    }

    private func scheduleDeferredSurfaceLayoutPasses() {
        pendingSurfaceLayoutWorkItems.forEach { $0.cancel() }
        pendingSurfaceLayoutWorkItems.removeAll(keepingCapacity: true)

        [0.0, 0.05, 0.15, 0.35].forEach { delay in
            let workItem = DispatchWorkItem { [weak self] in
                self?.syncVideoSurfaceLayoutNow(scheduleDeferredPasses: false)
            }
            pendingSurfaceLayoutWorkItems.append(workItem)
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: workItem)
        }
    }

    private func applyExternallyManagedViewSize(_ size: CGSize) {
        PlayerSurfaceThreading.assertMainThread()
        let targetBounds = CGRect(origin: .zero, size: size)
        if view.bounds != targetBounds {
            view.bounds = targetBounds
        }

        var targetFrame = view.frame
        if targetFrame.size != size {
            targetFrame.size = size
            view.frame = targetFrame
        }
    }

    private var audioReloadWorkItem: DispatchWorkItem?
    private var lastAudioReloadLatency: TimeInterval = 0

    private func audioHardwareChanged() {
        audioReloadWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.mpv != nil, !self.isPlayerDestroyed else { return }
            self.reopenAudioOutput()
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
                guard let self, self.mpv != nil, !self.isPlayerDestroyed,
                      abs(AVAudioSession.sharedInstance().outputLatency - self.lastAudioReloadLatency) > 0.03 else { return }
                self.reopenAudioOutput()
            }
        }
        audioReloadWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6, execute: item)
    }

    private func reopenAudioOutput() {
        let session = AVAudioSession.sharedInstance()
        lastAudioReloadLatency = session.outputLatency
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: "Audio output reopened: \(session.currentRoute.outputs.map(\.portType.rawValue).joined(separator: ",")) latency=\(Int(session.outputLatency * 1000))ms"
        )
        command("ao-reload", checkForErrors: false)
        let generation = mpvGeneration
        mpvQueue.asyncAfter(deadline: .now() + 0.8) { [weak self] in
            guard let self, self.mpvGeneration == generation, self.mpv != nil, !self.getFlag("pause") else { return }
            let before = self.getDouble("time-pos")
            self.mpvQueue.asyncAfter(deadline: .now() + 1.2) { [weak self] in
                guard let self, self.mpvGeneration == generation, self.mpv != nil,
                      !self.getFlag("pause"), !self.getFlag("seeking"),
                      !self.getFlag("paused-for-cache"), !self.getFlag("eof-reached"),
                      self.getDouble("time-pos") <= before + 0.05 else { return }
                InAppLogBridge.shared.warn(tag: "MPV/iOS", message: "Playback stood still after a sound change; restarting it")
                self.setFlag("pause", true)
                self.setFlag("pause", false)
            }
        }
    }

    private func renderScale() -> CGFloat {
        let screen = view.window?.screen ?? UIScreen.main
        return max(screen.scale, screen.nativeScale)
    }

    private func layoutPlayerSurfaces() {
        PlayerSurfaceThreading.assertMainThread()
        let bounds = CGRect(origin: .zero, size: externallyManagedViewSize ?? view.bounds.size)
        guard bounds.width > 1, bounds.height > 1 else { return }

        let scale = renderScale()
        let drawableSize = CGSize(
            width: (bounds.width * scale).rounded(.toNearestOrAwayFromZero),
            height: (bounds.height * scale).rounded(.toNearestOrAwayFromZero)
        )

        CATransaction.begin()
        CATransaction.setDisableActions(true)
        metalLayer.contentsScale = scale
        metalLayer.position = .zero
        metalLayer.bounds = CGRect(origin: .zero, size: bounds.size)
        pictureInPictureController?.displayLayer.frame = bounds
        metalLayer.preferredDrawableSize = drawableSize
        let drawableSizeChanged = drawableSize != lastAppliedDrawableSize || metalLayer.drawableSize != drawableSize
        if drawableSizeChanged {
            // mpv's moltenvk context polls drawableSize and resizes its swapchain.
            metalLayer.drawableSize = drawableSize
            lastAppliedDrawableSize = drawableSize
        }
        CATransaction.commit()
        if drawableSizeChanged {
            command("osd-overlay", args: ["1", "ass-events", ""], checkForErrors: false)
        }
    }

    // MARK: - MPV Setup

    private func setupMpv() {
        mpv = mpv_create()
        guard mpv != nil else {
            print("[MPV] Failed to create mpv instance")
            InAppLogBridge.shared.error(tag: "MPV/iOS", message: "Failed to create mpv instance")
            return
        }
        #if DEBUG
        Self.noteMpvCoreCreated()
        #endif

        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Initializing mpv vo=gpu-next gpu-api=vulkan gpu-context=moltenvk hwdec=videotoolbox")
        checkError(mpv_request_log_messages(mpv, "warn"))

        var layerPointer = Int64(Int(bitPattern: Unmanaged.passUnretained(metalLayer).toOpaque()))
        checkError(mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &layerPointer))
        setSetupOption("vo", "gpu-next")
        setSetupOption("gpu-api", "vulkan")
        setSetupOption("gpu-context", "moltenvk")
        setSetupOption("hwdec", "videotoolbox")
        // Audio clock, not display-resample. Display sync redraws at the panel rate, including
        // 120 Hz, and keeps the GPU busy while the picture is paused.
        setSetupOption("video-sync", "audio")
        // Precise seeks must decode reference frames. Dropping them leaves VideoToolbox on a blocky recovery picture.
        setSetupOption("hr-seek-framedrop", "no")
        // After repeated VideoToolbox failures, fall back to software decoding instead of a frozen picture.
        setSetupOption("hwdec-software-fallback", "300")
        setSetupOption("hwdec-extra-frames", Self.isMemoryConstrained ? "1" : "3")
        setSetupOption("ao", Self.defaultAudioOutput)
        setSetupOption("audio-exclusive", "yes")
        setSetupOption("audio-channels", "auto")
        setSetupOption("audio-fallback-to-null", "yes")
        setSetupOption("volume-max", "200")
        setSetupOption("volume", "100")
        setSetupOption("volume-gain-max", "22")
        setSetupOption("volume-gain", "0")
        setSetupOption("vulkan-swap-mode", "fifo")
        setSetupOption("vulkan-queue-count", "1")
        setSetupOption("vulkan-async-compute", "no")
        setSetupOption("vulkan-async-transfer", "no")
        setSetupOption("video-rotate", "no")
        setSetupOption("subs-match-os-language", "yes")
        // "yes" picks an arbitrary subtitle when no language was requested, often the
        // container default. The app selects the track, and Off must stay off.
        setSetupOption("subs-fallback", "no")
        setSetupOption("subs-fallback", "yes")
        setSetupOption("sub-ass-override", "no")
        configureBundledSubtitleFont()
        subtitleFonts.applySetupOptions(setSetupOption)
        setSetupOption("keep-open", "yes")
        setSetupOption("target-colorspace-hint", "yes")
        setSetupOption("tone-mapping", "auto")
        setSetupOption("hdr-compute-peak", "yes")
        setSetupOption("demuxer-max-bytes", "\(Self.isMemoryConstrained ? Self.constrainedDemuxerMaxBytes : Self.demuxerMaxBytes)")
        setSetupOption("demuxer-max-back-bytes", "\(Self.isMemoryConstrained ? Self.constrainedDemuxerMaxBackBytes : Self.demuxerMaxBackBytes)")
        if Self.isMemoryConstrained {
            setSetupOption("linear-downscaling", "no")
            setSetupOption("correct-downscaling", "no")
            setSetupOption("dscale", "bilinear")
        }
        setSetupOption("demuxer-lavf-o", Self.baseDemuxerLavfOptions)

        checkError(mpv_initialize(mpv))
        isNightModeFilterAttached = false
        applyNightModeFilter()

        mpv_observe_property(mpv, 0, "pause", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "paused-for-cache", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "core-idle", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "eof-reached", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "seeking", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "track-list/count", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, 0, "current-tracks/sub/id", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, 0, "sub-text", MPV_FORMAT_STRING)
        mpv_observe_property(mpv, 0, "video-params/colormatrix", MPV_FORMAT_STRING)

        let generation = mpvGeneration
        let box = MPVWakeupBox(controller: self, generation: generation)
        let pointer = Unmanaged.passRetained(box).toOpaque()
        wakeupContext = pointer
        MPVWakeupBox.store(pointer, box)
        mpv_set_wakeup_callback(mpv, { ctx in
            MPVWakeupBox.deliver(ctx)
        }, pointer)
        #if DEBUG
        Self.noteWakeupArmed()
        Self.lastWakeupContextForTests = pointer
        #endif
    }

    /// Wakeup context for one mpv handle.
    ///
    /// FFmpeg's `av_log` callback is process-wide and stays on the first mpv
    /// instance. The old callback unretained this controller, so a log from
    /// the next player called into a freed one. The box keeps a weak
    /// controller and the generation from setup. `live` is the only set of
    /// pointers `deliver` may dereference: disarm removes the pointer before
    /// the controller can go away, and the allocation itself is released
    /// after `mpv_terminate_destroy`. An in-flight call retains the box under
    /// the lock, so that release cannot free it early. The C callback cannot
    /// hop to an actor; the lock is the same pattern as `mpvLifecycleLock`.
    private final class MPVWakeupBox {
        weak var controller: MPVPlayerViewController?
        let generation: UInt64

        init(controller: MPVPlayerViewController, generation: UInt64) {
            self.controller = controller
            self.generation = generation
        }

        private static let lock = NSLock()
        private static var live: [UnsafeMutableRawPointer: MPVWakeupBox] = [:]

        static func store(_ pointer: UnsafeMutableRawPointer, _ box: MPVWakeupBox) {
            lock.lock()
            live[pointer] = box
            lock.unlock()
        }

        static func deliver(_ ctx: UnsafeMutableRawPointer?) {
            guard let ctx else { return }
            lock.lock()
            let box = live[ctx]
            lock.unlock()
            guard let box, let controller = box.controller,
                  controller.mpvGeneration == box.generation else { return }
            #if DEBUG
            MPVPlayerViewController.noteWakeupDelivered()
            #endif
            controller.readEvents()
        }

        static func retire(_ pointer: UnsafeMutableRawPointer) {
            lock.lock()
            live.removeValue(forKey: pointer)
            lock.unlock()
        }

        static func release(_ pointer: UnsafeMutableRawPointer) {
            retire(pointer)
            Unmanaged<MPVWakeupBox>.fromOpaque(pointer).release()
        }
    }

    /// Network streams. Local files override this in applyDemuxerCache.
    private static let demuxerMaxBytes = 64 * 1024 * 1024

    private static let demuxerMaxBackBytes = 32 * 1024 * 1024

    private static let constrainedDemuxerMaxBytes = 32 * 1024 * 1024

    private static let constrainedDemuxerMaxBackBytes = 8 * 1024 * 1024

    private static var isMemoryConstrained: Bool {
        os_proc_available_memory() < 2 * 1024 * 1024 * 1024
    }

    /// file:// and downloaded paths: cache=no, 8 MiB forward, 2 MiB back.
    /// Streams stay at cache=auto, 64 MiB forward, 32 MiB back.
    /// Matches demuxerCacheOptions in PlaybackMemory.kt.
    private func applyDemuxerCache(for urlString: String) {
        let trimmed = urlString.trimmingCharacters(in: .whitespacesAndNewlines)
        let local = trimmed.hasPrefix("file:") || trimmed.hasPrefix("/") || trimmed.hasPrefix("content:")
        let cache = local ? "no" : "auto"
        let maxBytes = local ? 8 * 1024 * 1024 : (Self.isMemoryConstrained ? Self.constrainedDemuxerMaxBytes : Self.demuxerMaxBytes)
        let maxBackBytes = local ? 2 * 1024 * 1024 : (Self.isMemoryConstrained ? Self.constrainedDemuxerMaxBackBytes : Self.demuxerMaxBackBytes)
        setStringProperty("cache", cache)
        setStringProperty("demuxer-max-bytes", "\(maxBytes)")
        setStringProperty("demuxer-max-back-bytes", "\(maxBackBytes)")
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: "demuxer cache=\(cache) maxBytes=\(maxBytes) maxBackBytes=\(maxBackBytes) local=\(local)"
        )
    }

    /// `auto` becomes `auto-safe` so mpv only enables a hardware decoder it considers safe.
    /// An empty value stays on VideoToolbox. `no` is the explicit software choice.
    private func resolvedHardwareDecoder(_ value: String) -> String {
        switch value {
        case "", "auto":
            return "auto-safe"
        default:
            return value
        }
    }

    /// One line per file. If a common file is on the software decoder and the user did not turn
    /// hardware decoding off, put VideoToolbox back. The line has the codec name, not the URL.
    private func logHardwareDecoderOnce() {
        let generation = mpvGeneration
        mpvQueue.asyncAfter(deadline: .now() + 0.6) { [weak self] in
            guard let self, self.mpvGeneration == generation, self.mpv != nil else { return }
            let current = self.getString("hwdec-current") ?? ""
            let codec = self.hardwareDecoderLogToken(self.getString("video-codec"))
            let configured = self.resolvedHardwareDecoder(self.lastVideoOutputSettings?.hardwareDecoder ?? "videotoolbox")
            let software = current.isEmpty || current == "no"
            var active = current.isEmpty ? "unset" : current
            if software && configured != "no" {
                self.setStringProperty("hwdec", "videotoolbox")
                active = "videotoolbox"
                InAppLogBridge.shared.warn(
                    tag: "MPV/iOS",
                    message: "hwdec-current was \(current.isEmpty ? "unset" : current) codec=\(codec); set videotoolbox"
                )
            }
            let line = "hwdec-current=\(active) codec=\(codec) configured=\(configured)"
            InAppLogBridge.shared.info(tag: "MPV/iOS", message: line)
            DiagnosticsManager.shared.log(category: .playback, message: line)
        }
    }

    private func hardwareDecoderLogToken(_ raw: String?) -> String {
        let value = (raw ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !value.isEmpty, value.count <= 32,
              value.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "." || $0 == "-" || $0 == "_" }) else {
            return "unknown"
        }
        return value
    }

    private func setSetupOption(_ name: String, _ value: String) {
        guard let ctx = mpv else { return }
        let status = mpv_set_option_string(ctx, name, value)
        if status < 0 {
            let reason = String(cString: mpv_error_string(status))
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "Ignoring mpv option \(name)=\(value): \(reason)"
            )
        }
    }

    private func configureBundledSubtitleFont() {
        guard let fontURL = Bundle.main.url(
            forResource: "NotoSans-Regular",
            withExtension: "ttf"
        ) else {
            print("[MPV] Bundled subtitle font is missing")
            return
        }

        let configDirectory = fontURL.deletingLastPathComponent().path
        let fontsDirectory = Self.dedicatedSubtitleFontsDirectory(copying: fontURL) ?? configDirectory
        checkError(mpv_set_option_string(mpv, "config", "yes"))
        configDirectory.withCString { path in
            checkError(mpv_set_option_string(mpv, "config-dir", path))
        }
        fontsDirectory.withCString { path in
            checkError(mpv_set_option_string(mpv, "sub-fonts-dir", path))
        }
        checkError(mpv_set_option_string(mpv, "sub-font", "Noto Sans"))
        print("[MPV] Using bundled subtitle font: \(fontURL.lastPathComponent)")
    }

    private static func dedicatedSubtitleFontsDirectory(copying fontURL: URL) -> String? {
        let manager = FileManager.default
        guard let caches = manager.urls(for: .cachesDirectory, in: .userDomainMask).first else { return nil }
        let directory = caches.appendingPathComponent("mpv-subtitle-fonts", isDirectory: true)
        let target = directory.appendingPathComponent(fontURL.lastPathComponent)
        do {
            try manager.createDirectory(at: directory, withIntermediateDirectories: true)
            let sourceSize = (try? manager.attributesOfItem(atPath: fontURL.path)[.size] as? NSNumber)?.int64Value
            let targetSize = (try? manager.attributesOfItem(atPath: target.path)[.size] as? NSNumber)?.int64Value
            if sourceSize == nil || sourceSize != targetSize {
                if manager.fileExists(atPath: target.path) {
                    try manager.removeItem(at: target)
                }
                try manager.copyItem(at: fontURL, to: target)
            }
            return directory.path
        } catch {
            InAppLogBridge.shared.info(tag: "MPV/Fonts", message: "dedicated subtitle font folder unavailable: \(error.localizedDescription)")
            return nil
        }
    }

    private func setupNotifications() {
        NotificationCenter.default.addObserver(self, selector: #selector(enterBackground),
                                               name: UIApplication.didEnterBackgroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(enterForeground),
                                               name: UIApplication.willEnterForegroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(didBecomeActive),
                                               name: UIApplication.didBecomeActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(releaseHeldFile(_:)),
                                               name: HeldFileRegistry.releaseNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(willResignActive),
                                               name: UIApplication.willResignActiveNotification, object: nil)
    }

    /// A download is being deleted: stop the audio capture and close the file if this player has it open.
    @objc private func releaseHeldFile(_ notification: Notification) {
        guard let path = notification.userInfo?["path"] as? String,
              let request = lastLoadRequest,
              HeldFileRegistry.samePath(request.urlString, path) else { return }
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Releasing deleted file")
        _ = audioCaptureProcessor.stopCapture()
        if mpv != nil { command("stop", checkForErrors: false) }
    }

    @objc private func willResignActive() {
        guard mpv != nil else { return }
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            if self.hwdecBeforeBackground == nil {
                self.hwdecBeforeBackground = self.getString("hwdec-current")
            }
        }
    }

    private var hwdecBeforeBackground: String?

    @objc private func enterBackground() {
        metalLayer.releasePendingDrawable()
        guard mpv != nil else { return }
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            self.hwdecBeforeBackground = self.getString("hwdec-current")
        }
        let keptInPicture = pictureInPictureController?.enteredBackground() == true
        MediaAnalysisBackground.shared.playerEnteredBackground(pictureInPicture: keptInPicture)
        if keptInPicture { return }
        beginBackgroundGracePeriod()
    }

    private static let backgroundGraceInterval: TimeInterval = 10
    private var backgroundGraceWorkItem: DispatchWorkItem?

    func beginBackgroundGracePeriod() {
        cancelBackgroundGracePeriod()
        setStringProperty("vid", "no")
        guard isPlayerPlaying else { return }
        let item = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.backgroundGraceWorkItem = nil
            guard self.mpv != nil,
                  UIApplication.shared.applicationState == .background,
                  self.pictureInPictureController?.keepsPlaybackAlive != true else { return }
            InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Background grace period ended; pausing playback")
            self.pausePlayback()
        }
        backgroundGraceWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.backgroundGraceInterval, execute: item)
    }

    private func cancelBackgroundGracePeriod() {
        backgroundGraceWorkItem?.cancel()
        backgroundGraceWorkItem = nil
    }

    func pauseBackgroundPlayback() {
        pausePlayback()
        setStringProperty("vid", "no")
    }

    func restoreBackgroundVideo() {
        setStringProperty("vid", "auto")
    }

    @objc private func enterForeground() {
        MediaAnalysisBackground.shared.playerEnteredForeground()
        cancelBackgroundGracePeriod()
        resumeRenderingAfterDeviceLossIfPossible(reason: "enter-foreground")
        guard mpv != nil else { return }
        let wasInPictureInPicture = pictureInPictureController?.enteredForeground() == true
        if wasInPictureInPicture { return }
        restoreBackgroundVideo()
        playPlayback()
    }

    @objc private func didBecomeActive() {
        layoutPlayerSurfaces()
        resumeRenderingAfterDeviceLossIfPossible(reason: "did-become-active")
        restoreHardwareDecodingIfLost()
    }

    private func restoreHardwareDecodingIfLost() {
        guard mpv != nil else { return }
        let configured = resolvedHardwareDecoder(lastVideoOutputSettings?.hardwareDecoder ?? "videotoolbox")
        guard configured != "no" else { return }
        if pictureInPictureController?.isPictureInPictureActive == true {
            mpvQueue.async { [weak self] in self?.hwdecBeforeBackground = nil }
            return
        }
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            let before = self.hwdecBeforeBackground ?? ""
            self.hwdecBeforeBackground = nil
            guard !before.isEmpty, before != "no" else { return }
            let current = self.getString("hwdec-current") ?? ""
            if current.isEmpty || current == "no" {
                self.reinitialiseHardwareDecoding(configured, reason: "lost (was \(before), now none)")
                return
            }
            self.pendingDecoderStallCheck = configured
            self.checkDecoderStallIfPending(generation: coreGeneration)
        }
    }

    private var pendingDecoderStallCheck: String?

    private func checkDecoderStallIfPending(generation: UInt64) {
        guard mpvGeneration == generation, mpv != nil, let configured = pendingDecoderStallCheck else { return }
        guard !getFlag("pause") else { return }
        let startFrame = getInt("estimated-frame-number")
        mpvQueue.asyncAfter(deadline: .now() + 1.2) { [weak self] in
            guard let self, self.mpvGeneration == generation, self.mpv != nil,
                  self.pendingDecoderStallCheck != nil else { return }
            if self.getFlag("pause") { return }
            if self.getFlag("seeking") || self.getFlag("paused-for-cache") || self.getFlag("eof-reached") {
                self.pendingDecoderStallCheck = nil
                return
            }
            self.pendingDecoderStallCheck = nil
            let endFrame = self.getInt("estimated-frame-number")
            guard endFrame <= startFrame else { return }
            self.reinitialiseHardwareDecoding(configured, reason: "frames stalled at \(endFrame) after interruption")
        }
    }

    private func reinitialiseHardwareDecoding(_ configured: String, reason: String) {
        InAppLogBridge.shared.warn(tag: "MPV/iOS", message: "Reinitialising hwdec=\(configured): \(reason)")
        setStringProperty("hwdec", "no")
        setStringProperty("hwdec", configured)
    }

    private func resumeRenderingAfterDeviceLossIfPossible(reason: String) {
        retryDeviceLossRecoveryNow()
        if !isAwaitingDeviceLossRecovery {
            metalLayer.setRenderingSuspended(false, reason: reason)
        }
    }

    // MARK: - Picture in Picture

    func isPictureInPictureSupported() -> Bool {
        pictureInPictureController?.isSupported ?? false
    }

    func startPictureInPicture() {
        pictureInPictureController?.start()
    }

    func isPictureInPictureActive() -> Bool {
        pictureInPictureController?.isActive ?? false
    }

    func setParkedInPictureInPicture(_ parked: Bool) {
        guard !isEmbeddedPreviewMode else { return }
        publishImmersiveSystemUIVisibility(isVisible: !parked)
        if parked {
            resignFirstResponder()
        } else {
            becomeFirstResponder()
        }
    }

    func endPictureInPictureSession() {
        pictureInPictureController?.invalidate()
        pictureInPictureController = nil
    }

    // MARK: - Playback API

    func loadFile(
        _ urlString: String,
        audioUrl: String? = nil,
        requestHeaders: [String: String] = [:],
        subtitles: [PluginSubtitle] = [],
        startMs: Int64? = nil,
        keepLastFrame: Bool = false
    ) {
        let request = PendingLoadRequest(
            urlString: urlString,
            audioUrl: audioUrl,
            requestHeaders: requestHeaders,
            subtitles: subtitles,
            demuxerLavfOptions: demuxerLavfOptions,
            queuedAtUptime: ProcessInfo.processInfo.systemUptime,
            startMs: startMs,
            keepLastFrame: keepLastFrame
        )

        if Thread.isMainThread {
            queueLoad(request)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.queueLoad(request)
            }
        }
    }

    private func queueLoad(_ request: PendingLoadRequest) {
        pendingLoadRequest = request
        attemptStartPendingLoad()
    }

    private func attemptStartPendingLoad() {
        guard let request = pendingLoadRequest else { return }
        guard mpv != nil else { return }
        layoutPlayerSurfaces()
        guard isViewportReadyForPlayback(queuedAtUptime: request.queuedAtUptime) else {
            schedulePendingLoadRetry()
            return
        }

        pendingLoadRequest = nil
        pendingLoadRetryWorkItem?.cancel()
        pendingLoadRetryWorkItem = nil
        lastLoadRequest = request
        cancelPendingDeviceLossResume()
        hasGivenUpOnDeviceLossRecovery = false
        deviceLossRecoveryAttempts = 0
        startLoad(request)
    }

    private var loadStartOptionSet = false

    private func startLoad(_ request: PendingLoadRequest) {
        guard mpv != nil else { return }
        layoutPlayerSurfaces()
        clearPlaybackError()
        let sanitizedHeaders = sanitizeRequestHeaders(request.requestHeaders)
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: "loadfile url=\(redactedPlaybackUrlForLogs(request.urlString)) audio=\(!(request.audioUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) subtitles=\(request.subtitles.count) headers=\(sanitizedHeaders.keys.sorted().joined(separator: ","))"
        )
        activeRequestHeaders = sanitizedHeaders
        applyRequestHeaders(sanitizedHeaders)
        setStringProperty("demuxer-lavf-o", request.demuxerLavfOptions)
        isPlayerLoading = true
        isPlayerEnded = false
        timePosValid = false
        playbackStateGeneration &+= 1
        invalidateMediaInfoCache()
        // `start` is a per-file option; every load sets it so a swap position never leaks into
        // the next file.
        if let startMs = request.startMs, startMs > 0 {
            setStringProperty("start", String(format: "%.3f", Double(startMs) / 1000.0))
            loadStartOptionSet = true
        } else if loadStartOptionSet {
            setStringProperty("start", "none")
            loadStartOptionSet = false
        }
        isFileLoaded = false
        startupSubtitles = request.subtitles
        applyDemuxerCache(for: request.urlString)
        command("loadfile", args: [request.urlString, "replace"])
        if let audioUrl = request.audioUrl, !audioUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                self?.command("audio-add", args: [audioUrl, "select"], checkForErrors: false)
            }
        }
    }

    private func isViewportReadyForPlayback(queuedAtUptime: TimeInterval) -> Bool {
        guard isViewLoaded, view.window != nil else { return false }
        let bounds = view.bounds
        guard bounds.width > 1, bounds.height > 1 else { return false }
        if bounds.width >= bounds.height { return true }

        let age = ProcessInfo.processInfo.systemUptime - queuedAtUptime
        return age >= 0.9
    }

    private func schedulePendingLoadRetry() {
        guard pendingLoadRetryWorkItem == nil else { return }

        let workItem = DispatchWorkItem { [weak self] in
            self?.pendingLoadRetryWorkItem = nil
            self?.attemptStartPendingLoad()
        }
        pendingLoadRetryWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05, execute: workItem)
    }

    // Requests from PiP and Now Playing go to the session controller when one handles them.
    func requestSystemPlaying(_ playing: Bool) {
        if systemControlHandler?.handleSetPlaying(playing: playing) == true { return }
        if playing { playPlayback() } else { pausePlayback() }
    }

    func requestSystemSeekTo(_ positionMs: Int64) {
        if systemControlHandler?.handleSeekTo(positionMs: positionMs) == true { return }
        seekToMs(positionMs)
    }

    func requestSystemSeekBy(_ offsetMs: Int64, exact: Bool = false) {
        if systemControlHandler?.handleSeekBy(offsetMs: offsetMs) == true { return }
        seekByMs(offsetMs, exact: exact)
    }

    func playPlayback() {
        guard mpv != nil else { return }
        if !isEmbeddedPreviewMode {
            publishNowPlayingForPlaybackSession()
        }
        setFlag("pause", false)
        if lastVideoOutputSettings?.interpolation == true {
            setStringProperty("interpolation", "yes")
        }
        isPlayerPlaying = true
        playbackStateGeneration &+= 1
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in self?.checkDecoderStallIfPending(generation: coreGeneration) }
        if !isEmbeddedPreviewMode {
            syncNowPlayingPlaybackState(isPlaying: true)
        }
    }

    func pausePlayback() {
        guard mpv != nil else { return }
        setFlag("pause", true)
        // Interpolation synthesizes frames at the display rate. Leave it off while paused
        // so a 120 Hz panel does not keep redrawing a still picture.
        if lastVideoOutputSettings?.interpolation == true {
            setStringProperty("interpolation", "no")
        }
        isPlayerPlaying = false
        playbackStateGeneration &+= 1
        if !isEmbeddedPreviewMode {
            syncNowPlayingPlaybackState(isPlaying: false)
        }
    }

    func seekToMs(_ ms: Int64) {
        guard mpv != nil else { return }
        let seconds = Double(ms) / 1000.0
        if isRecoveringFromDeviceLoss { deviceLossResumeSeconds = max(0, seconds) }
        let mode = seekTargetIsBehind(seconds) ? "absolute+exact" : "absolute"
        command("seek", args: [String(format: "%.3f", seconds), mode])
    }

    /// True when the absolute target is behind `time-pos`, or the position cannot be read.
    /// An unknown position uses an exact seek. Exact seeks are safe: the timeline seeks once on release.
    private func seekTargetIsBehind(_ seconds: Double) -> Bool {
        guard let ctx = mpv else { return true }
        var data = Double.nan
        let status = mpv_get_property(ctx, "time-pos", MPV_FORMAT_DOUBLE, &data)
        guard status >= 0, data.isFinite else { return true }
        return seconds < data
    }

    func seekByMs(_ ms: Int64, exact: Bool = false) {
        guard mpv != nil else { return }
        let seconds = Double(ms) / 1000.0
        if isRecoveringFromDeviceLoss {
            deviceLossResumeSeconds = max(0, deviceLossResumeSeconds + seconds)
        }
        let mode = exact || ms < 0 ? "relative+exact" : "relative"
        command("seek", args: [String(format: "%.3f", seconds), mode])
    }

    // MARK: - GPU device-loss recovery

    private static let deviceLossRecoveryCooldown: CFTimeInterval = 10.0
    private static let maxDeviceLossRecoveryAttempts = 3
    private static let deviceLossProbeInterval: CFTimeInterval = 0.75
    private static let deviceLossRecoveryDeadline: CFTimeInterval = 60.0
    private static let deviceLossResumeTimeout: CFTimeInterval = 15.0

    func handleVideoOutputDeviceLost() {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            guard self.mpv != nil,
                  !self.hasGivenUpOnDeviceLossRecovery,
                  !self.isRecoveringFromDeviceLoss,
                  !self.isDeviceLossRecoveryPending
            else {
                self.clearDeviceLossLogLatch()
                return
            }

            self.isDeviceLossRecoveryPending = true
            self.deviceLossDetectedAt = CACurrentMediaTime()
            self.deviceLossDetectedPositionSeconds = max(0, Double(self.positionMs) / 1000.0)
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "GPU device lost; waiting for GPU access to rebuild mpv core " +
                    "positionMs=\(self.positionMs)"
            )
            self.metalLayer.setRenderingSuspended(true, reason: "device-lost")
            self.scheduleDeviceLossRecoveryProbe(delay: 0)
        }
    }

    var isAwaitingDeviceLossRecovery: Bool {
        isDeviceLossRecoveryPending || isRecoveringFromDeviceLoss
    }

    private func clearDeviceLossLogLatch() {
        eventQueue.async { [weak self] in self?.sawDeviceLossInLog = false }
    }

    func retryDeviceLossRecoveryNow() {
        guard isDeviceLossRecoveryPending else { return }
        scheduleDeviceLossRecoveryProbe(delay: 0)
    }

    private func scheduleDeviceLossRecoveryProbe(delay: CFTimeInterval) {
        deviceLossRecoveryProbeWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            self?.deviceLossRecoveryProbeWorkItem = nil
            self?.attemptDeviceLossRecovery()
        }
        deviceLossRecoveryProbeWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + max(0, delay), execute: workItem)
    }

    private func attemptDeviceLossRecovery() {
        guard isDeviceLossRecoveryPending, !isRecoveringFromDeviceLoss, mpv != nil else { return }

        if CACurrentMediaTime() - deviceLossDetectedAt > Self.deviceLossRecoveryDeadline {
            giveUpOnDeviceLossRecovery(reason: "GPU never became available again")
            return
        }

        scheduleDeviceLossRecoveryProbe(delay: Self.deviceLossProbeInterval)

        probeGpuAvailability { [weak self] permitted in
            guard let self, permitted else { return }
            guard self.isDeviceLossRecoveryPending, !self.isRecoveringFromDeviceLoss else { return }
            self.deviceLossRecoveryProbeWorkItem?.cancel()
            self.deviceLossRecoveryProbeWorkItem = nil
            self.beginDeviceLossRebuild()
        }
    }

    private func beginDeviceLossRebuild() {
        let now = CACurrentMediaTime()
        if now - lastDeviceLossRecoveryTime > Self.deviceLossRecoveryCooldown {
            deviceLossRecoveryAttempts = 0
        }
        guard deviceLossRecoveryAttempts < Self.maxDeviceLossRecoveryAttempts else {
            giveUpOnDeviceLossRecovery(
                reason: "rebuilt \(deviceLossRecoveryAttempts) times without recovering"
            )
            return
        }

        deviceLossRecoveryAttempts += 1
        lastDeviceLossRecoveryTime = now
        isDeviceLossRecoveryPending = false
        isRecoveringFromDeviceLoss = true
        let polledPosition = max(0, Double(positionMs) / 1000.0)
        deviceLossResumeSeconds = polledPosition > 0 ? polledPosition : deviceLossDetectedPositionSeconds
        deviceLossResumePlayback = isPlayerPlaying

        InAppLogBridge.shared.warn(
            tag: "MPV/iOS",
            message: "GPU available again; rebuilding mpv core " +
                "attempt=\(deviceLossRecoveryAttempts) resumeAt=\(deviceLossResumeSeconds)s"
        )
        rebuildMpvCoreAfterDeviceLoss()
    }

    private func giveUpOnDeviceLossRecovery(reason: String) {
        deviceLossRecoveryProbeWorkItem?.cancel()
        deviceLossRecoveryProbeWorkItem = nil
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        isDeviceLossResumePending = false
        isDeviceLossRecoveryPending = false
        isRecoveringFromDeviceLoss = false
        hasGivenUpOnDeviceLossRecovery = true
        metalLayer.setRenderingSuspended(false, reason: "device-loss-gave-up")
        InAppLogBridge.shared.error(
            tag: "MPV/iOS",
            message: "GPU device-loss recovery abandoned — \(reason)"
        )
        setPlaybackError("Video output was lost and could not be restarted.")
    }

    private func probeGpuAvailability(completion: @escaping (Bool) -> Void) {
        guard
            let queue = makeGpuProbeQueueIfNeeded(),
            let buffer = gpuProbeBuffer,
            let commandBuffer = queue.makeCommandBuffer(),
            let blit = commandBuffer.makeBlitCommandEncoder()
        else {
            completion(false)
            return
        }

        blit.fill(buffer: buffer, range: 0..<4, value: 0)
        blit.endEncoding()
        commandBuffer.addCompletedHandler { finished in
            let permitted = finished.status == .completed && finished.error == nil
            DispatchQueue.main.async { completion(permitted) }
        }
        commandBuffer.commit()
    }

    private func makeGpuProbeQueueIfNeeded() -> MTLCommandQueue? {
        if let existing = gpuProbeCommandQueue { return existing }
        guard let device = metalLayer.device ?? MTLCreateSystemDefaultDevice() else { return nil }
        guard let queue = device.makeCommandQueue() else { return nil }
        guard let buffer = device.makeBuffer(length: 4, options: .storageModePrivate) else { return nil }
        gpuProbeCommandQueue = queue
        gpuProbeBuffer = buffer
        return queue
    }

    private func releaseGpuProbeResources() {
        gpuProbeCommandQueue = nil
        gpuProbeBuffer = nil
    }

    private func rebuildMpvCoreAfterDeviceLoss() {
        teardownMpvCore { [weak self] in
            guard let self, !self.isPlayerDestroyed else { return }

            self.metalLayer.setRenderingSuspended(false, reason: "device-loss-recovery")
            self.metalLayer.releasePendingDrawable()
            self.reattachMetalLayerIfNeeded()

            self.setupMpv()
            guard self.mpv != nil else {
                self.giveUpOnDeviceLossRecovery(reason: "could not create a new mpv core")
                return
            }

            self.resetAppliedSubtitleOverrides()
            self.reapplyRememberedSettings()

            guard let request = self.lastLoadRequest else {
                self.isRecoveringFromDeviceLoss = false
                return
            }

            self.startLoad(request)
            self.scheduleDeviceLossResume()
        }
    }

    private func scheduleDeviceLossResume() {
        isDeviceLossResumePending = true
        deviceLossResumeGeneration = mpvGeneration
        deviceLossResumeTimeoutWorkItem?.cancel()
        let timeout = DispatchWorkItem { [weak self] in
            guard let self, self.isDeviceLossResumePending else { return }
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "File did not load within \(Int(Self.deviceLossResumeTimeout))s after rebuild; " +
                    "resuming anyway"
            )
            self.performDeviceLossResume()
        }
        deviceLossResumeTimeoutWorkItem = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.deviceLossResumeTimeout, execute: timeout)
    }

    private func cancelPendingDeviceLossResume() {
        isDeviceLossResumePending = false
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        deviceLossRecoveryProbeWorkItem?.cancel()
        deviceLossRecoveryProbeWorkItem = nil
        isDeviceLossRecoveryPending = false
        isRecoveringFromDeviceLoss = false
    }

    private func performDeviceLossResume() {
        guard isDeviceLossResumePending else { return }
        guard mpvGeneration == deviceLossResumeGeneration else {
            cancelPendingDeviceLossResume()
            return
        }
        isDeviceLossResumePending = false
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        defer { isRecoveringFromDeviceLoss = false }
        guard mpv != nil else { return }

        command("seek", args: [String(format: "%.3f", deviceLossResumeSeconds), "absolute"])
        if deviceLossResumePlayback {
            playPlayback()
        } else {
            pausePlayback()
        }
        clearDeviceLossLogLatch()
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: "mpv core rebuilt after device loss; resumed at \(deviceLossResumeSeconds)s"
        )
    }

    private struct DisarmedMpvCore {
        let ctx: OpaquePointer
        let queue: DispatchQueue
        let eventQueue: DispatchQueue
        let metalLayer: MetalLayer
        /// `passRetained` from disarm. Released on the main queue after the
        /// core is destroyed. A strong `UIView` here would be the last retain
        /// inside blocks that end on `mpvQueue` or the audio queue.
        let hostView: Unmanaged<UIView>
        let wakeup: UnsafeMutableRawPointer?
    }

    /// Clears the wakeup on the caller, which is the main thread, and hands
    /// back everything `mpv_terminate_destroy` needs. Safe to call when no
    /// core is running.
    private func disarmMpvForTeardown() -> DisarmedMpvCore? {
        PlayerSurfaceThreading.assertMainThread()
        guard let ctx = mpv else { return nil }
        let wakeup = wakeupContext
        let hostView = Unmanaged.passRetained(view)
        let queue = mpvQueue
        let events = eventQueue
        let layer = metalLayer
        mpv = nil
        wakeupContext = nil
        bumpMpvGeneration()
        mpv_set_wakeup_callback(ctx, nil, nil)
        if let wakeup {
            MPVWakeupBox.retire(wakeup)
            #if DEBUG
            Self.noteWakeupDisarmed()
            #endif
        }
        pendingLoadRetryWorkItem?.cancel()
        pendingLoadRetryWorkItem = nil
        pendingLoadRequest = nil
        return DisarmedMpvCore(
            ctx: ctx,
            queue: queue,
            eventQueue: events,
            metalLayer: layer,
            hostView: hostView,
            wakeup: wakeup
        )
    }

    /// `stop`, then seal the layer, then `mpv_terminate_destroy`. The block
    /// retains `ctx`, `queue`, `eventQueue`, and `metalLayer`. It does not
    /// retain the controller or the host view. The view's retain from disarm
    /// is released on main after terminate, including when `owner` is gone.
    /// Sealing stays after `stop`. Sealing first makes `nextDrawable` return
    /// nil, MoltenVK retries that nil, and `stop` never gets back to mpv.
    private static func destroyDisarmedMpvCore(
        _ core: DisarmedMpvCore,
        owner: MPVPlayerViewController?,
        completion: @escaping () -> Void
    ) {
        #if DEBUG
        notePlayerTeardownStarted()
        #endif
        let ctx = core.ctx
        let queue = core.queue
        let eventQueue = core.eventQueue
        let metalLayer = core.metalLayer
        let wakeup = core.wakeup
        let releaseHostView = { core.hostView.release() }
        logTeardown("stop-queued")
        queue.async { [weak owner] in
            logTeardown("stop-begin")
            let argv: [String?] = ["stop", nil]
            var cargs = argv.map { $0.flatMap { UnsafePointer<CChar>(strdup($0)) } }
            defer {
                for ptr in cargs where ptr != nil {
                    free(UnsafeMutablePointer(mutating: ptr!))
                }
            }
            mpv_command(ctx, &cargs)
            mpv_set_property_string(ctx, "vid", "no")
            logTeardown("stop-end")
            let destroyCore = { [weak owner] in
                queue.async { [weak owner] in
                    logTeardown("event-sync-begin")
                    eventQueue.sync {}
                    logTeardown("event-sync-end")
                    // Joins the vo thread. The layer is already off the UIView.
                    // A late present still runs, inside a disabled transaction.
                    logTeardown("terminate-begin")
                    mpv_terminate_destroy(ctx)
                    logTeardown("terminate-end")
                    if let wakeup {
                        MPVWakeupBox.release(wakeup)
                    }
                    #if DEBUG
                    noteMpvCoreDestroyed()
                    #endif
                    eventQueue.async { [weak owner] in
                        owner?.sawDeviceLossInLog = false
                    }
                    DispatchQueue.main.async {
                        releaseHostView()
                        withExtendedLifetime(metalLayer) {}
                        completion()
                    }
                }
            }
            let detach = { [weak owner] in
                if let owner {
                    owner.detachMetalLayerBeforeTeardown()
                } else {
                    detachMetalLayerBeforeTeardown(metalLayer)
                }
                destroyCore()
            }
            if Thread.isMainThread {
                detach()
            } else {
                DispatchQueue.main.async(execute: detach)
            }
        }
    }

    private func teardownMpvCore(completion: (() -> Void)? = nil) {
        let finish: () -> Void = {
            #if DEBUG
            Self.markPlayerTeardownFinished()
            #endif
            completion?()
        }
        guard let disarmed = disarmMpvForTeardown() else {
            if Thread.isMainThread {
                finish()
            } else {
                DispatchQueue.main.async(execute: finish)
            }
            return
        }
        Self.destroyDisarmedMpvCore(disarmed, owner: self, completion: finish)
    }

    private static let teardownLogLock = NSLock()

    static func logTeardown(_ step: String) {
        #if DEBUG
        // `%@` on NSLog is an object. A Swift String's CVarArg is a UTF-8
        // pointer, so the line has to be an NSString. xcodebuild does not
        // show that line. The ui-sim test reads it from the gate view's label.
        let text = "NUVIO_TEARDOWN \(String(format: "%.3f", Date().timeIntervalSince1970)) \(step) main=\(Thread.isMainThread ? 1 : 0)\n"
        NSLog("%@", text as NSString)
        guard uiTestReadsTeardown() else { return }
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("nuvio-teardown.log")
        let payload = Data(text.utf8)
        teardownLogLock.lock()
        if step != "audio-deactivate-begin",
           let handle = FileHandle(forWritingAtPath: url.path) {
            handle.seekToEndOfFile()
            handle.write(payload)
            handle.synchronizeFile()
            handle.closeFile()
        } else {
            FileManager.default.createFile(atPath: url.path, contents: payload)
        }
        teardownLogLock.unlock()
        publishTeardownStage(text)
        #endif
    }

    #if DEBUG
    /// The Compose host hides a marker added under its view. A direct subview
    /// of the window stays in the accessibility tree the ui-sim test reads.
    private static var teardownStageMarker: UIView?

    private static func publishTeardownStage(_ text: String) {
        let apply = {
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            let windows = scenes.flatMap(\.windows)
            let window = windows.first { $0.isKeyWindow } ?? windows.first
            guard let window else { return }
            let marker = teardownStageMarker ?? UIView(frame: CGRect(x: 0, y: 0, width: 44, height: 44))
            teardownStageMarker = marker
            marker.isAccessibilityElement = true
            marker.accessibilityIdentifier = "nuvio-teardown-stage"
            marker.accessibilityLabel = text
            marker.accessibilityValue = text
            marker.isUserInteractionEnabled = false
            marker.backgroundColor = .clear
            if marker.superview !== window {
                window.addSubview(marker)
            }
            // The window subview is not an accessibility element XCUITest
            // can see. The gate view is. Its identifier stays put.
            Self.applyTeardownStage(text, to: window)
        }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }

    private static func applyTeardownStage(_ text: String, to view: UIView) {
        if view.accessibilityIdentifier == "nuvio-app-gate" {
            view.accessibilityLabel = text
            view.accessibilityValue = text
        }
        for subview in view.subviews {
            applyTeardownStage(text, to: subview)
        }
    }
    #endif

    #if DEBUG
    private static let mpvLifetimeLock = NSLock()
    private static var liveMpvCoreCountStorage = 0
    private static var destroyedMpvCoreCountStorage = 0
    private static var armedWakeupCountStorage = 0
    private static var wakeupDeliveryCountStorage = 0
    private static var playerDeinitCountStorage = 0
    private static var deinitWithLiveMpvCountStorage = 0
    static var lastWakeupContextForTests: UnsafeMutableRawPointer?

    static var liveMpvCoreCountForTests: Int {
        mpvLifetimeLock.lock()
        defer { mpvLifetimeLock.unlock() }
        return liveMpvCoreCountStorage
    }

    static var destroyedMpvCoreCountForTests: Int {
        mpvLifetimeLock.lock()
        defer { mpvLifetimeLock.unlock() }
        return destroyedMpvCoreCountStorage
    }

    static var armedWakeupCountForTests: Int {
        mpvLifetimeLock.lock()
        defer { mpvLifetimeLock.unlock() }
        return armedWakeupCountStorage
    }

    static var wakeupDeliveryCountForTests: Int {
        mpvLifetimeLock.lock()
        defer { mpvLifetimeLock.unlock() }
        return wakeupDeliveryCountStorage
    }

    static var playerDeinitCountForTests: Int {
        mpvLifetimeLock.lock()
        defer { mpvLifetimeLock.unlock() }
        return playerDeinitCountStorage
    }

    static var deinitWithLiveMpvCountForTests: Int {
        mpvLifetimeLock.lock()
        defer { mpvLifetimeLock.unlock() }
        return deinitWithLiveMpvCountStorage
    }

    static func invokeWakeupForTests(_ ctx: UnsafeMutableRawPointer?) {
        MPVWakeupBox.deliver(ctx)
    }

    fileprivate static func noteMpvCoreCreated() {
        mpvLifetimeLock.lock()
        liveMpvCoreCountStorage += 1
        mpvLifetimeLock.unlock()
    }

    fileprivate static func noteMpvCoreDestroyed() {
        mpvLifetimeLock.lock()
        liveMpvCoreCountStorage -= 1
        destroyedMpvCoreCountStorage += 1
        mpvLifetimeLock.unlock()
    }

    fileprivate static func noteWakeupArmed() {
        mpvLifetimeLock.lock()
        armedWakeupCountStorage += 1
        mpvLifetimeLock.unlock()
    }

    fileprivate static func noteWakeupDisarmed() {
        mpvLifetimeLock.lock()
        armedWakeupCountStorage -= 1
        mpvLifetimeLock.unlock()
    }

    fileprivate static func noteWakeupDelivered() {
        mpvLifetimeLock.lock()
        wakeupDeliveryCountStorage += 1
        mpvLifetimeLock.unlock()
    }

    fileprivate static func notePlayerDeinit() {
        mpvLifetimeLock.lock()
        playerDeinitCountStorage += 1
        mpvLifetimeLock.unlock()
    }

    fileprivate static func noteDeinitWithLiveMpv() {
        mpvLifetimeLock.lock()
        deinitWithLiveMpvCountStorage += 1
        mpvLifetimeLock.unlock()
    }

    private static var playerTeardownFinishCount = 0
    private static var playerTeardownStartedAt: TimeInterval = 0

    /// Only the ui-sim launch reads this. An accessibility node was not
    /// visible to that test within a second, and a one-second query on this
    /// runner is shorter than one snapshot. The pasteboard is shared with
    /// the test process. The two times are the start of teardown and the
    /// moment `vo` has been joined.
    private static func uiTestReadsTeardown() -> Bool {
        ProcessInfo.processInfo.arguments.contains("-uiTestSkipOnboarding")
    }

    private static func notePlayerTeardownStarted() {
        guard uiTestReadsTeardown() else { return }
        playerTeardownStartedAt = Date().timeIntervalSince1970
    }

    private static func markPlayerTeardownFinished() {
        playerTeardownFinishCount += 1
        guard uiTestReadsTeardown() else { return }
        Self.logTeardown("finish")
        let finishedAt = Date().timeIntervalSince1970
        CFNotificationCenterPostNotification(
            CFNotificationCenterGetDarwinNotifyCenter(),
            CFNotificationName("com.nuvio.player.teardown.finished" as CFString),
            nil,
            nil,
            true
        )
        let token = String(
            format: "player-teardown|%d|%.3f|%.3f",
            playerTeardownFinishCount,
            playerTeardownStartedAt,
            finishedAt
        )
        UIPasteboard.general.string = token
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let window = scenes.flatMap(\.windows).first { $0.isKeyWindow } ?? scenes.flatMap(\.windows).first
        guard let window else { return }
        let host = window.rootViewController?.view ?? window
        let marker = UIView(frame: CGRect(x: 0, y: 0, width: 44, height: 44))
        marker.isAccessibilityElement = true
        marker.accessibilityTraits = .staticText
        marker.accessibilityIdentifier = token
        marker.accessibilityLabel = token
        marker.isUserInteractionEnabled = false
        marker.backgroundColor = .clear
        host.addSubview(marker)
        host.bringSubviewToFront(marker)
        UIAccessibility.post(notification: .layoutChanged, argument: marker)
    }
    #endif

    private func detachMetalLayerBeforeTeardown() {
        Self.detachMetalLayerBeforeTeardown(metalLayer)
    }

    private static func detachMetalLayerBeforeTeardown(_ metalLayer: MetalLayer) {
        PlayerSurfaceThreading.assertMainThread()
        // Seal before the layer leaves the view. An in-flight `nextDrawable`
        // still flushes when it returns. The next one does not call through
        // to Core Animation. Handoff never reaches here: a downloaded episode
        // that replaces another file on disk keeps this layer and uses
        // `loadfile`. A stream switching to a download does.
        metalLayer.sealForVoThreadExit()
        metalLayer.delegate = nil
        if metalLayer.superlayer != nil {
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            metalLayer.removeFromSuperlayer()
            CATransaction.commit()
        }
        metalLayer.markDetachedFromView()
        // Do not flush here. `CATransaction.flush` waits for every thread
        // that is inside a commit, including `vo` in `present`, so the main
        // thread blocks and the join never runs. This commit is the main
        // thread's. `vo` flushes its own transaction before it returns.
        logTeardown("layer-detached")
    }

    private func reattachMetalLayerIfNeeded() {
        metalLayer.resumeVoThreadLayerWork()
        guard metalLayer.superlayer == nil, isViewLoaded else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if let displayLayer = pictureInPictureController?.displayLayer, displayLayer.superlayer === view.layer {
            view.layer.insertSublayer(metalLayer, above: displayLayer)
        } else {
            view.layer.addSublayer(metalLayer)
        }
        CATransaction.commit()
        layoutPlayerSurfaces()
    }

    private func reapplyRememberedSettings() {
        if let settings = lastVideoOutputSettings {
            configureVideoOutput(
                hardwareDecoder: settings.hardwareDecoder,
                targetColorspaceHint: settings.targetColorspaceHint,
                toneMapping: settings.toneMapping,
                hdrComputePeak: settings.hdrComputePeak,
                targetPrimaries: settings.targetPrimaries,
                targetTransfer: settings.targetTransfer,
                extendedDynamicRange: settings.extendedDynamicRange,
                deband: settings.deband,
                interpolation: settings.interpolation,
                brightness: settings.brightness,
                contrast: settings.contrast,
                saturation: settings.saturation,
                gamma: settings.gamma
            )
        }
        if let audioOutput = lastAudioOutput { setStringProperty("ao", audioOutput) }
        if let mode = lastResizeMode { setResize(mode) }
        if let zoom = lastVideoZoom { setVideoZoom(zoom) }
        if subtitleTiming.hasUserDelay { setSubtitleDelayMs(subtitleTiming.rememberedUserDelay) }
        if let style = lastSubtitleStyle {
            applySubtitleStyle(
                textColor: style.textColor,
                backgroundColor: style.backgroundColor,
                outlineColor: style.outlineColor,
                outlineSize: style.outlineSize,
                bold: style.bold,
                fontSize: style.fontSize,
                subPos: style.subPos,
                stripSdh: style.stripSdh,
                styledOverlay: style.styledOverlay,
                outlineBlur: style.outlineBlur,
                customizeAss: style.customizeAss,
                assScale: style.assScale
            )
        }
        setSpeed(currentSpeed)
        if let volume = lastVolume { setVolume(volume) }
        if let muted = lastMuted { setMuted(muted) }
        if let audioTrack = lastSelectedAudioTrackId { selectAudio(audioTrack) }
        if let subtitleTrack = lastSelectedSubtitleTrackId { selectSubtitle(subtitleTrack) }
    }

    func retryPlayback() {
        guard mpv != nil else { return }
        clearPlaybackError()
        applyRequestHeaders(activeRequestHeaders)
        playbackStateGeneration &+= 1
        invalidateMediaInfoCache()
        isFileLoaded = false
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            guard self.mpv != nil, let path = self.getString("path") else { return }
            let pos = self.getDouble("time-pos")
            self.command("loadfile", args: [path, "replace"])
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                self?.command("seek", args: [String(format: "%.3f", pos), "absolute"])
            }
        }
    }

    func configureVideoOutput(
        hardwareDecoder: String,
        targetColorspaceHint: Bool,
        toneMapping: String,
        hdrComputePeak: Bool,
        targetPrimaries: String,
        targetTransfer: String,
        extendedDynamicRange: Bool,
        deband: Bool,
        interpolation: Bool,
        brightness: Int,
        contrast: Int,
        saturation: Int,
        gamma: Int
    ) {
        lastVideoOutputSettings = VideoOutputSettings(
            hardwareDecoder: hardwareDecoder,
            targetColorspaceHint: targetColorspaceHint,
            toneMapping: toneMapping,
            hdrComputePeak: hdrComputePeak,
            targetPrimaries: targetPrimaries,
            targetTransfer: targetTransfer,
            extendedDynamicRange: extendedDynamicRange,
            deband: deband,
            interpolation: interpolation,
            brightness: brightness,
            contrast: contrast,
            saturation: saturation,
            gamma: gamma
        )
        metalLayer.wantsExtendedDynamicRangeContent = extendedDynamicRange
        guard mpv != nil else { return }

        setStringProperty("hwdec", resolvedHardwareDecoder(hardwareDecoder))
        setStringProperty("target-colorspace-hint", targetColorspaceHint ? "yes" : "no")
        setStringProperty("tone-mapping", toneMapping)
        setStringProperty("hdr-compute-peak", hdrComputePeak ? "yes" : "no")
        setStringProperty("target-prim", targetPrimaries)
        setStringProperty("target-trc", targetTransfer)
        setStringProperty("deband", deband ? "yes" : "no")
        setStringProperty("interpolation", interpolation ? "yes" : "no")
        setVideoEqualizer("brightness", brightness)
        setVideoEqualizer("contrast", contrast)
        setVideoEqualizer("saturation", saturation)
        setVideoEqualizer("gamma", gamma)
    }

    func setNightMode(_ enabled: Bool, filter: (filter: String, label: String)) {
        nightModeEnabled = enabled
        nightModeFilter = filter
        applyNightModeFilter()
    }

    static let nightModeSupported: Bool = {
        let supported = avfilter_get_by_name("acompressor") != nil && avfilter_get_by_name("alimiter") != nil
        if !supported {
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "night mode unavailable: FFmpeg build lacks acompressor/alimiter"
            )
        }
        return supported
    }()

    private func applyNightModeFilter() {
        guard mpv != nil, let nightModeFilter, Self.nightModeSupported else { return }
        if isNightModeFilterAttached {
            command("af", args: ["remove", nightModeFilter.label], checkForErrors: false)
            isNightModeFilterAttached = false
        }
        if nightModeEnabled {
            command("af", args: ["add", nightModeFilter.filter])
            isNightModeFilterAttached = true
        }
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "night mode \(nightModeEnabled ? "on" : "off")")
    }

    func configureAudioOutput(audioOutput: String) {
        guard mpv != nil else { return }
        let resolvedAudioOutput: String
        if audioOutput.contains("avfoundation") {
            resolvedAudioOutput = Self.defaultAudioOutput
        } else {
            resolvedAudioOutput = audioOutput
        }
        lastAudioOutput = resolvedAudioOutput
        setStringProperty("ao", resolvedAudioOutput)
    }

    func setSpeed(_ speed: Float) {
        guard mpv != nil else { return }
        setDoubleProperty("speed", Double(speed))
    }

    func getVolume() -> Float {
        guard mpv != nil else { return 1.0 }
        let baseVolume = getDouble("volume") / 100.0
        let gainDb = getDouble("volume-gain") - loudnessGainDb - audioAmplificationDb
        let gainMultiplier = pow(10.0, gainDb / 20.0)
        return Float(max(0.0, min(2.0, baseVolume * gainMultiplier)))
    }

    func setVolume(_ volume: Float) {
        lastVolume = volume
        guard mpv != nil else { return }
        let clamped = max(0.0, min(2.0, Double(volume)))

        if clamped <= 0.001 {
            setDoubleProperty("volume", 0.0)
            setDoubleProperty("volume-gain", 0.0)
            return
        }

        setDoubleProperty("volume", 100.0)
        setDoubleProperty("volume-gain", 20.0 * log10(clamped) + loudnessGainDb + audioAmplificationDb)
    }

    /// Loudness normalisation from the on-device analysis, added on top of the user's volume.
    private var loudnessGainDb: Double = 0

    func setLoudnessGainDb(_ gainDb: Double) {
        let clamped = max(-12.0, min(6.0, gainDb.isFinite ? gainDb : 0))
        guard abs(clamped - loudnessGainDb) > 0.01 else { return }
        loudnessGainDb = clamped
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "loudness gain \(String(format: "%.1f", clamped)) dB")
        guard mpv != nil else { return }
        setVolume(lastVolume ?? 1.0)
    }


    func setEmbeddedPreviewMode(_ enabled: Bool) {
        guard isEmbeddedPreviewMode != enabled else { return }
        isEmbeddedPreviewMode = enabled
        if isViewLoaded {
            setNeedsStatusBarAppearanceUpdate()
            setNeedsUpdateOfHomeIndicatorAutoHidden()
            setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
        }
    }

    func setMuted(_ muted: Bool) {
        lastMuted = muted
        guard mpv != nil else { return }
        setFlag("mute", muted)
    }

    func setVideoZoom(_ scale: Double) {
        let clamped = min(max(scale, 0.25), 4.0)
        lastVideoZoom = clamped
        guard mpv != nil else { return }
        setDoubleProperty("video-zoom", log2(clamped))
    }

    func setResize(_ mode: Int) {
        lastResizeMode = mode
        guard mpv != nil else { return }
        setStringProperty("video-unscaled", "no")
        switch mode {
        case 1: // Fill: stretch to the screen without cropping (ignores the aspect ratio)
            setStringProperty("keepaspect", "no")
            setStringProperty("panscan", "0.0")
        case 2: // Zoom: enlarge with the aspect ratio kept until the black bars are gone
            setStringProperty("keepaspect", "yes")
            setStringProperty("panscan", "1.0")
        default: // Fit
            setStringProperty("keepaspect", "yes")
            setStringProperty("panscan", "0.0")
        }
    }

    // MARK: - Track selection

    func selectAudio(_ trackId: Int) {
        lastSelectedAudioTrackId = trackId
        guard mpv != nil else { return }
        setIntProperty("aid", Int64(trackId))
    }

    func applyAudioLanguagePreferences(_ languages: [String]) {
        let normalized = languages
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        setStringProperty("alang", normalized.joined(separator: ","))
        setStringProperty("aid", "auto")
    }

    func selectSubtitle(_ trackId: Int) {
        lastSelectedSubtitleTrackId = trackId
        onMpvQueue { [weak self] in
            guard let self else { return }
            self.subtitleTiming.beginTrack()
            let generation = self.subtitleTiming.captureGeneration()
            guard self.mpv != nil else { return }
            if trackId < 0 {
                self.setStringProperty("sid", "no")
            } else {
                self.setIntProperty("sid", Int64(trackId))
            }
            self.writeSubtitleTiming(generation)
        }
    }

    func addSubtitleUrl(_ url: String) {
        guard mpv != nil, isFileLoaded else {
            // Upstream: an add-on subtitle picked before mpv has loaded the file is queued and
            // added on MPV_EVENT_FILE_LOADED.
            pendingSubtitleUrl = url
            return
        }
        let coreGeneration = mpvGeneration
        let headers = activeRequestHeaders
        // Hebrew SRTs are often authored with sentence-final punctuation at the start
        // of the line (for legacy LTR renderers). mpv lays Hebrew out RTL, so that
        // punctuation shows at the start of the sentence. Fix the file off the main
        // thread before handing it to mpv; fall back to the original URL otherwise.
        MPVSubtitleRtlFix.prepare(url: url, headers: headers) { [weak self] localPath, title in
            guard let self else { return }
            let path = localPath
            let remote = url
            let addedTitle = title
            self.onMpvQueue { [weak self] in
                guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
                self.subtitleTiming.beginTrack()
                let generation = self.subtitleTiming.captureGeneration()
                if let path {
                    InAppLogBridge.shared.info(tag: "MPV/SubRtl", message: "using RTL-fixed subtitle copy")
                    self.command("sub-add", args: [path, "select", addedTitle])
                } else {
                    self.command("sub-add", args: [remote, "select"])
                }
                self.writeSubtitleTiming(generation)
            }
        }
    }

    /// Loads the local file at `path` in place of the external track loaded from `replacedUrl`,
    /// under that track's title and language, then drops the replaced track and earlier AutoSync
    /// copies (files named `autosync_*` next to `path`).
    func replaceExternalSubtitle(_ replacedUrl: String, path: String) {
        guard mpv != nil, isFileLoaded else {
            pendingSubtitleUrl = path
            return
        }
        var title: String?
        var language: String?
        let count = getInt("track-list/count")
        for i in stride(from: count - 1, through: 0, by: -1) {
            guard (getString("track-list/\(i)/type") ?? "") == "sub",
                  getFlag("track-list/\(i)/external"),
                  getString("track-list/\(i)/external-filename") == replacedUrl else { continue }
            title = getString("track-list/\(i)/title") ?? (replacedUrl as NSString).lastPathComponent
            language = getString("track-list/\(i)/lang")
            break
        }
        var args: [String?] = [path, "cached"]
        if let title {
            args.append(title)
            if let language { args.append(language) }
        }
        command("sub-add", args: args, checkForErrors: false)

        let earlierCopyPrefix = (path as NSString).deletingLastPathComponent + "/autosync_"
        let updatedCount = getInt("track-list/count")
        for i in stride(from: updatedCount - 1, through: 0, by: -1) {
            guard (getString("track-list/\(i)/type") ?? "") == "sub",
                  getFlag("track-list/\(i)/external"),
                  let filename = getString("track-list/\(i)/external-filename"),
                  filename != path,
                  filename == replacedUrl || filename.hasPrefix(earlierCopyPrefix) else { continue }
            let id = getInt("track-list/\(i)/id")
            command("sub-remove", args: ["\(id)"], checkForErrors: false)
        }
    }

    private func addSubtitle(_ subtitle: PluginSubtitle, mode: String) {
        guard mpv != nil else { return }
        let subtitleHeaders = sanitizeRequestHeaders(subtitle.headers ?? [:])
        let previousHeaders = activeRequestHeaders

        let coreGeneration = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            if !subtitleHeaders.isEmpty {
                self.applyRequestHeaders(
                    previousHeaders.merging(subtitleHeaders) { _, subtitleValue in subtitleValue }
                )
            }

            self.command(
                "sub-add",
                args: [subtitle.url, mode, subtitle.name ?? subtitle.language, subtitle.language],
                checkForErrors: false
            )

            if !subtitleHeaders.isEmpty {
                self.applyRequestHeaders(previousHeaders)
            }
        }
    }

    func removeExternalSubtitles() {
        pendingSubtitleUrl = nil
        guard mpv != nil else { return }
        let coreGeneration = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            self.subtitleTiming.beginTrack()
            let generation = self.subtitleTiming.captureGeneration()
            self.removeExternalSubtitleTracksOnMpvQueue()
            self.setStringProperty("sid", "no")
            self.writeSubtitleTiming(generation)
        }
    }

    func removeExternalSubtitlesAndSelect(_ trackId: Int) {
        pendingSubtitleUrl = nil
        guard mpv != nil else { return }
        let coreGeneration = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            self.removeExternalSubtitleTracksOnMpvQueue()
            if trackId >= 0 {
                self.selectSubtitle(trackId)
            } else {
                self.subtitleTiming.beginTrack()
                let generation = self.subtitleTiming.captureGeneration()
                self.setStringProperty("sid", "no")
                self.writeSubtitleTiming(generation)
            }
        }
    }

    private func removeExternalSubtitleTracksOnMpvQueue() {
        let count = getInt("track-list/count")
        for i in stride(from: count - 1, through: 0, by: -1) {
            let type = getString("track-list/\(i)/type") ?? ""
            let external = getFlag("track-list/\(i)/external")
            if type == "sub" && external {
                let id = getInt("track-list/\(i)/id")
                command("sub-remove", args: ["\(id)"], checkForErrors: false)
            }
        }
    }

    func setSubtitleFontPath(_ path: String) {
        subtitleFonts.setCustomFontPath(path.isEmpty ? nil : path)
    }

    func setSubtitleDelayMs(_ delayMs: Int) {
        let generation = subtitleTiming.captureGeneration()
        onMpvQueue { [weak self] in
            guard let self else { return }
            guard self.subtitleTiming.setUserDelay(delayMs, capturedGeneration: generation) else { return }
            self.writeSubtitleTiming(generation)
        }
    }

    /// Fitted speed and delay stay separate from the user's delay. A track change clears the fit.
    /// The generation is captured before the queue hop, so a fit for the previous track is dropped.
    func setFittedSubtitleSync(speed: Double, delayMs: Int64) {
        let generation = subtitleTiming.captureGeneration()
        onMpvQueue { [weak self] in
            guard let self else { return }
            guard self.subtitleTiming.setFit(speed: speed, delayMs: delayMs, capturedGeneration: generation) else { return }
            self.writeSubtitleTiming(generation)
        }
    }

    private func writeSubtitleTiming(_ generation: UInt64) {
        guard mpv != nil, let values = subtitleTiming.propertyValues(capturedGeneration: generation) else { return }
        if let speed = values["sub-speed"] {
            setDoubleProperty("sub-speed", speed)
        }
        if let delay = values["sub-delay"] {
            setDoubleProperty("sub-delay", delay)
        }
    }

    func setAudioDelayMs(_ delayMs: Int) {
        guard mpv != nil else { return }
        let clamped = max(-60_000, min(60_000, delayMs))
        setDoubleProperty("audio-delay", Double(clamped) / 1000.0)
    }

    private var audioAmplificationDb: Double = 0

    func setAudioAmplificationDb(_ db: Int) {
        audioAmplificationDb = Double(max(0, min(10, db)))
        guard mpv != nil else { return }
        setVolume(lastVolume ?? 1.0)
    }

    func setStereoDownmix(_ enabled: Bool) {
        guard mpv != nil else { return }
        setStringProperty("audio-channels", enabled ? "stereo" : "auto")
    }
    
    // MARK: - Audio Capture for Subtitle Auto Sync
    
    func startAudioEnergyCapture(startTimeMs: Int64) {
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Starting audio energy capture at \(startTimeMs)ms")
        audioCaptureProcessor.startCapture(startTimeMs: startTimeMs)
    }
    
    func stopAudioEnergyCapture() -> [ComposeApp.AudioEnergySample] {
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Stopping audio energy capture")
        return audioCaptureProcessor.stopCapture()
    }
    
    func getAudioCaptureDuration() -> Int64 {
        return audioCaptureProcessor.getCaptureDuration()
    }

    func audioCaptureFailureReason() -> String {
        audioCaptureProcessor.failureReason()
    }

    func audioCaptureSource() -> AudioCaptureSource {
        let request = lastLoadRequest
        var aid = 0
        let generation = mpvGeneration
        if DispatchQueue.getSpecific(key: Self.mpvQueueKey) != nil {
            if mpv != nil {
                aid = getInt("aid")
            }
        } else {
            mpvQueue.sync {
                if self.mpvGeneration == generation, self.mpv != nil {
                    aid = self.getInt("aid")
                }
            }
        }
        return AudioCaptureSource(
            mediaURLString: request?.urlString,
            externalAudioURLString: request?.audioUrl,
            headers: activeRequestHeaders,
            audioTrackId: aid
        )
    }

    /// Writes the demuxer cache around the playhead to a local Matroska file.
    /// A second network open of the same URL often sits past the old 12s cutoff
    /// with no warn line; this file is the media the player is already playing.
    func dumpCachedPlayback(startTimeMs: Int64) -> CachedPlaybackDump? {
        let generation = mpvGeneration
        if DispatchQueue.getSpecific(key: Self.mpvQueueKey) != nil {
            guard mpvGeneration == generation, mpv != nil else { return nil }
            return makeCachedPlaybackDump(startTimeMs: startTimeMs)
        }
        var dump: CachedPlaybackDump?
        mpvQueue.sync {
            guard self.mpvGeneration == generation, self.mpv != nil else { return }
            dump = self.makeCachedPlaybackDump(startTimeMs: startTimeMs)
        }
        return dump
    }

    private func makeCachedPlaybackDump(startTimeMs: Int64) -> CachedPlaybackDump? {
        guard mpv != nil else { return nil }
        let live = getDouble("time-pos")
        let playhead = live.isFinite && live >= 0 ? live : Double(startTimeMs) / 1000.0
        let hasVideo = getInt("vid") > 0
        let minimum = hasVideo ? 2.0 : 0.5
        let cacheStart = cachedRangeStart(playhead: playhead)
        let cacheEnd = cachedRangeEnd(playhead: playhead)
        guard cacheEnd - cacheStart >= minimum else {
            InAppLogBridge.shared.info(
                tag: "MPV/iOS/AudioCapture/PCM",
                message: "Playback cache too short (\(String(format: "%.2f", cacheEnd - cacheStart))s) for a local dump"
            )
            return nil
        }
        // The cues on screen start before the tap. Keep that speech in the dump
        // when the demuxer still has it, then fall back to the forward cache.
        let lookbackStart = max(cacheStart, playhead - 20)
        let coveredEnd = min(cacheEnd, max(playhead + 5, lookbackStart + 20))
        if let covered = writeCacheDump(start: lookbackStart, end: coveredEnd, minimum: minimum) {
            return covered
        }
        return writeCacheDump(start: max(cacheStart, playhead), end: min(cacheEnd, playhead + 30), minimum: minimum)
    }

    /// Absolute start of the seekable demuxer cache, or 0 when mpv does not report one.
    private func cachedRangeStart(playhead: Double) -> Double {
        let seekable = finiteProperty("demuxer-cache-state/seekable-ranges/0/start")
        if let seekable, seekable >= 0, seekable <= playhead + 1 {
            return seekable
        }
        return 0
    }

    /// Absolute end of the cached media. `demuxer-cache-time` is an end timestamp.
    /// `demuxer-cache-duration` is seconds ahead of the playhead, not an end time.
    private func cachedRangeEnd(playhead: Double) -> Double {
        demuxerCachedRangeEnd(
            playhead: playhead,
            seekableRangeEnd: finiteProperty("demuxer-cache-state/seekable-ranges/0/end"),
            cacheTime: finiteProperty("demuxer-cache-time"),
            cacheDuration: finiteProperty("demuxer-cache-duration")
        )
    }

    private func finiteProperty(_ name: String) -> Double? {
        guard let ctx = mpv else { return nil }
        var data = 0.0
        guard mpv_get_property(ctx, name, MPV_FORMAT_DOUBLE, &data) >= 0 else { return nil }
        guard data.isFinite else { return nil }
        return data
    }

    private func writeCacheDump(start: Double, end: Double, minimum: Double) -> CachedPlaybackDump? {
        guard end - start >= minimum else { return nil }
        let fileURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("nuvio-autosync-cache-\(UUID().uuidString).mkv")
        let status = commandSync(
            "dump-cache",
            args: [String(format: "%.3f", start), String(format: "%.3f", end), fileURL.path]
        )
        let byteCount = (try? FileManager.default.attributesOfItem(atPath: fileURL.path)[.size] as? NSNumber)?.int64Value ?? 0
        let header = (try? FileHandle(forReadingFrom: fileURL).read(upToCount: 4)) ?? Data()
        let isMatroska = header.count == 4 && header[0] == 0x1A && header[1] == 0x45 && header[2] == 0xDF && header[3] == 0xA3
        guard status >= 0, byteCount >= 8_192, isMatroska else {
            try? FileManager.default.removeItem(at: fileURL)
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS/AudioCapture/PCM",
                message: "Playback cache dump unusable status=\(status) bytes=\(byteCount) matroska=\(isMatroska) range=\(String(format: "%.2f", start))-\(String(format: "%.2f", end))"
            )
            return nil
        }
        let durationMs = Int64(((end - start) * 1000.0).rounded())
        let originMs = Int64((start * 1000.0).rounded())
        InAppLogBridge.shared.info(
            tag: "MPV/iOS/AudioCapture/PCM",
            message: "Playback cache dump \(byteCount) bytes from \(originMs)ms for \(durationMs)ms"
        )
        return CachedPlaybackDump(fileURL: fileURL, originMs: originMs, durationMs: durationMs)
    }

    private func commandSync(_ command: String, args: [String?]) -> CInt {
        guard let ctx = mpv else { return -1 }
        var cargs = makeCArgs(command, args).map { $0.flatMap { UnsafePointer<CChar>(strdup($0)) } }
        defer { for ptr in cargs where ptr != nil { free(UnsafeMutablePointer(mutating: ptr!)) } }
        return mpv_command(ctx, &cargs)
    }
    
    func getCurrentAudioOutput() -> String? {
        guard mpv != nil else { return nil }
        let coreGeneration = mpvGeneration
        var result: String?
        mpvQueue.sync { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            result = self.getString("current-ao")
        }
        return result
    }
    
    func getCurrentMediaURL() -> URL? {
        guard let request = lastLoadRequest else {
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS/AudioCapture",
                message: "getCurrentMediaURL: lastLoadRequest is nil (no media loaded yet)"
            )
            return nil
        }
        
        // Log raw URL string first for diagnostics
        let urlString = request.urlString
        InAppLogBridge.shared.info(
            tag: "MPV/iOS/AudioCapture",
            message: "getCurrentMediaURL: Raw URL string (first 200 chars): '\(urlString.prefix(200))'"
        )
        
        guard let url = URL(string: urlString) else {
            InAppLogBridge.shared.error(
                tag: "MPV/iOS/AudioCapture",
                message: "getCurrentMediaURL: Failed to parse URL (invalid format or unsupported scheme)"
            )
            return nil
        }
        
        let scheme = url.scheme ?? "no-scheme"
        let host = url.host ?? "no-host"
        let path = url.path.isEmpty ? "/" : String(url.path.prefix(80))
        
        InAppLogBridge.shared.info(
            tag: "MPV/iOS/AudioCapture",
            message: "getCurrentMediaURL: Parsed URL - scheme:\(scheme) host:\(host) path:\(path)"
        )
        
        // Check if scheme is compatible with AVAsset
        let avAssetCompatible = ["file", "http", "https"].contains(scheme.lowercased())
        if !avAssetCompatible {
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS/AudioCapture",
                message: "getCurrentMediaURL: URL scheme '\(scheme)' is NOT compatible with AVAsset (only file/http/https work)"
            )
        }
        
        return url
    }
    
    func getActiveRequestHeaders() -> [String: String] {
        return activeRequestHeaders
    }
    
    // MARK: - Test Support
    
    /**
     * Run AVAsset audio capture test harness.
     * This is a self-contained test that validates AVAsset capture without needing MPV playback.
     * Returns a test report with pass/fail status.
     */
    @objc func runAudioCaptureTest() -> String {
        InAppLogBridge.shared.info(
            tag: "MPV/iOS/Test",
            message: "Starting AVAsset audio capture test harness..."
        )
        
        let report = AVAssetAudioCaptureTestHarness.runAllTests()
        
        return report.summary()
    }

    func applySubtitleStyle(
        textColor: String,
        backgroundColor: String,
        outlineColor: String,
        outlineSize: Float,
        bold: Bool,
        fontSize: Float,
        subPos: Int,
        stripSdh: Bool,
        styledOverlay: Bool,
        outlineBlur: Int,
        customizeAss: Bool,
        assScale: Double
    ) {
        lastSubtitleStyle = SubtitleStyleSettings(
            textColor: textColor,
            backgroundColor: backgroundColor,
            outlineColor: outlineColor,
            outlineSize: outlineSize,
            bold: bold,
            fontSize: fontSize,
            subPos: subPos,
            stripSdh: stripSdh,
            styledOverlay: styledOverlay,
            outlineBlur: outlineBlur,
            customizeAss: customizeAss,
            assScale: assScale
        )
        guard mpv != nil else { return }

        let hasBackground = !backgroundColor.hasPrefix("#00")

        let effectiveOutlineColor = hasBackground ? backgroundColor : outlineColor
        let effectiveOutlineSize = hasBackground
            ? max(Double(outlineSize), 1.0)
            : Double(outlineSize)

        subtitleFonts.reapplyFont()
        setStringProperty("sub-ass-override", "no")
        setStringProperty("sub-color", textColor)
        setStringProperty("sub-back-color", backgroundColor)
        setStringProperty("sub-outline-color", effectiveOutlineColor)
        setStringProperty("sub-border-style", hasBackground ? "opaque-box" : "outline-and-shadow")
        setStringProperty("sub-bold", bold ? "yes" : "no")
        setDoubleProperty("sub-outline-size", effectiveOutlineSize)
        setDoubleProperty("sub-blur", Double(outlineBlur))
        setDoubleProperty("sub-font-size", Double(fontSize))
        setStringProperty("sub-filter-sdh", stripSdh ? "yes" : "no")
        setStringProperty("sub-filter-sdh-harder", stripSdh ? "yes" : "no")
        usesStyledSubtitles = styledOverlay
        currentCustomizeAss = customizeAss
        currentAssScale = assScale
        currentSubtitleBold = bold
        currentSubtitlePos = subPos
        updateStyledSubtitle()
    }

    private func resetAppliedSubtitleOverrides() {
        appliedAssOverride = nil
        appliedAssScale = 1.0
        appliedAssBold = nil
        appliedSubPos = nil
    }

    private func updateStyledSubtitle() {
        guard mpv != nil else { return }
        let codec = getString("current-tracks/sub/codec") ?? ""
        let assOverride = SubtitleRendering.shared.assOverride(
            codec: codec,
            customizeAss: currentCustomizeAss,
            assScale: currentAssScale
        )
        if appliedAssOverride != assOverride {
            checkError(mpv_set_property_string(mpv, "sub-ass-override", assOverride))
            appliedAssOverride = assOverride
        }
        var scale = assOverride == "scale" ? currentAssScale : 1.0
        if appliedAssScale != scale {
            checkError(mpv_set_property(mpv, "sub-scale", MPV_FORMAT_DOUBLE, &scale))
            appliedAssScale = scale
        }
        let targetSubPos = assOverride == "scale" ? 100 : currentSubtitlePos
        if appliedSubPos != targetSubPos {
            var position = Int64(targetSubPos)
            checkError(mpv_set_property(mpv, "sub-pos", MPV_FORMAT_INT64, &position))
            appliedSubPos = targetSubPos
        }
        let assBold: Bool? = assOverride == "force" ? currentSubtitleBold : nil
        if appliedAssBold != assBold {
            if let assBold {
                command("change-list", args: ["sub-ass-style-overrides", "set", assBold ? "Bold=1" : "Bold=0"])
            } else {
                command("change-list", args: ["sub-ass-style-overrides", "clr", ""])
            }
            appliedAssBold = assBold
        }
        let styled = usesStyledSubtitles && SubtitleRendering.shared.supportsTextOverlay(codec: codec)
        if styled != styledSubtitleVisible {
            setStringProperty("sub-visibility", styled ? "no" : "yes")
            styledSubtitleVisible = styled
        }
        let cueText = getString("sub-text") ?? ""
        pictureInPictureController?.setSubtitleText(cueText, bold: lastSubtitleStyle?.bold ?? false)
        let text = styled ? (getString("sub-text/ass") ?? cueText) : ""
        if text != lastSubtitleText {
            lastSubtitleText = text
            subtitleTextHandler?.onTextChanged(text: text)
        }
    }

    func destroyPlayer(completion: (() -> Void)? = nil) {
        if !Thread.isMainThread {
            // Keep the controller until this runs. A weak hop would let
            // `destroy()` free it first, and the wakeup would stay armed.
            DispatchQueue.main.async { [self] in
                self.destroyPlayer(completion: completion)
            }
            return
        }
        if teardownFinished {
            completion?()
            return
        }
        MediaAnalysisBackground.shared.playerReleased()
        if isPlayerDestroyed {
            if let completion { teardownWaiters.append(completion) }
            return
        }
        pictureInPictureController?.invalidate()
        pictureInPictureController = nil
        NotificationCenter.default.removeObserver(self)
        if !isEmbeddedPreviewMode {
            UIApplication.shared.endReceivingRemoteControlEvents()
            resignFirstResponder()
        }
        pendingLoadRetryWorkItem?.cancel()
        pendingLoadRetryWorkItem = nil
        deviceLossRecoveryProbeWorkItem?.cancel()
        deviceLossRecoveryProbeWorkItem = nil
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        isDeviceLossResumePending = false
        isDeviceLossRecoveryPending = false
        pendingSurfaceLayoutWorkItems.forEach { $0.cancel() }
        pendingSurfaceLayoutWorkItems.removeAll(keepingCapacity: false)
        pendingLoadRequest = nil
        startupSubtitles = []
        pendingSubtitleUrl = nil
        isFileLoaded = false
        if !isEmbeddedPreviewMode {
            nowPlayingController.invalidate()
        }
        clearPlaybackError()
        isPlayerDestroyed = true
        isRecoveringFromDeviceLoss = false
        releaseGpuProbeResources()
        flushPendingCoalescedLog()
        // `destroy()` drops this controller as soon as we return. The audio
        // hop below is the only thing that used to reach `teardownMpvCore`,
        // and it captured `self` weakly, so a freed controller left the core
        // and its wakeup armed. Disarm on this turn. The deferred block keeps
        // the handle, both queues, and the layer, and still calls
        // `mpv_terminate_destroy` when the controller is already gone.
        let disarmed = disarmMpvForTeardown()
        let finishTeardown: () -> Void = { [weak self] in
            let done: () -> Void = {
                #if DEBUG
                Self.markPlayerTeardownFinished()
                #endif
                guard let self else {
                    completion?()
                    return
                }
                let waiters = self.teardownWaiters
                self.teardownWaiters = []
                self.teardownFinished = true
                Self.livePlayers.removeAll { $0.value == nil || $0.value === self }
                completion?()
                waiters.forEach { $0() }
            }
            guard let disarmed else {
                done()
                return
            }
            Self.destroyDisarmedMpvCore(disarmed, owner: self, completion: done)
        }
        // `setActive(false)` talks to mediaserverd and can block the caller.
        // The main thread has to stay free: the teardown completion, and the
        // next episode's player, are dispatched there.
        if isEmbeddedPreviewMode {
            finishTeardown()
        } else {
            Self.logTeardown("audio-deactivate-begin")
            let controller = audioSessionController
            DispatchQueue.global(qos: .userInitiated).async {
                controller.deactivate()
                Self.logTeardown("audio-deactivate-end")
                DispatchQueue.main.async(execute: finishTeardown)
            }
        }
    }

    private func activateAudioSessionForPlayback() {
        audioSessionController.activate()
    }

    private func deactivateAudioSession() {
        audioSessionController.deactivate()
    }

    // MARK: - Media Info

    func getMediaInfoJson() -> String {
        guard mpv != nil else { return "{}" }
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedMediaInfoJson
    }

    private func invalidateMediaInfoCache() {
        mediaInfoLock.lock()
        cachedMediaInfoJson = "{}"
        cachedVideoWidth = 0
        cachedVideoHeight = 0
        cachedFrameRate = 30.0
        lastMediaInfoRefreshTime = 0
        mediaInfoGeneration &+= 1
        mediaInfoLock.unlock()
    }

    private func scheduleMediaInfoRefreshIfNeeded() {
        let now = CACurrentMediaTime()
        mediaInfoLock.lock()
        let shouldRefresh = !isMediaInfoRefreshInFlight &&
            (now - lastMediaInfoRefreshTime) >= Self.mediaInfoRefreshInterval
        if shouldRefresh {
            isMediaInfoRefreshInFlight = true
            lastMediaInfoRefreshTime = now
        }
        let generation = mediaInfoGeneration
        mediaInfoLock.unlock()
        guard shouldRefresh else { return }

        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            let json = self.computeMediaInfoJson()
            let width = self.readCurrentVideoWidth()
            let height = self.readCurrentVideoHeight()
            let frameRate = self.readCurrentFrameRate()
            self.mediaInfoLock.lock()
            self.isMediaInfoRefreshInFlight = false
            if generation == self.mediaInfoGeneration {
                self.cachedMediaInfoJson = json
                self.cachedVideoWidth = width
                self.cachedVideoHeight = height
                self.cachedFrameRate = frameRate
            }
            self.mediaInfoLock.unlock()
        }
    }

    private func computeMediaInfoJson() -> String {
        guard mpv != nil else { return "{}" }
        let count = getInt("track-list/count")

        var videoCodec = getString("video-codec") ?? ""
        var videoDecoder = ""
        var dvProfile = ""
        var codecProfile = ""
        let filename = getString("filename") ?? ""
        let gamma = getString("video-params/gamma") ?? ""
        let primaries = getString("video-params/primaries") ?? ""
        let colorLevels = getString("video-params/colorlevels") ?? ""
        let pixelFormat = getString("video-out-params/pixelformat") ?? ""
        let videoWidth = getInt("video-params/w")
        let videoHeight = getInt("video-params/h")
        let fps = getDouble("container-fps")
        let hwdecCurrent = getString("hwdec-current") ?? ""
        var hdrFormat = ""

        for index in 0..<count {
            let type = getString("track-list/\(index)/type") ?? ""
            if type == "video" {
                videoCodec = getString("track-list/\(index)/codec") ?? videoCodec
                videoDecoder = getString("track-list/\(index)/decoder-desc") ?? ""
                dvProfile = getString("track-list/\(index)/dolby-vision-profile") ?? ""
                if dvProfile.isEmpty {
                    dvProfile = getString("track-list/\(index)/dv_profile") ?? ""
                }
                codecProfile = getString("track-list/\(index)/codec-profile") ?? ""
                let dvLower = dvProfile.lowercased()
                let isDolbyVision = !dvProfile.isEmpty &&
                    dvLower != "none" &&
                    dvLower != "unknown" &&
                    dvLower != "0" &&
                    dvLower != "false"
                if isDolbyVision ||
                    videoCodec.localizedCaseInsensitiveContains("dvhe") ||
                    videoCodec.localizedCaseInsensitiveContains("dvh1") ||
                    videoDecoder.localizedCaseInsensitiveContains("dovi") ||
                    codecProfile.localizedCaseInsensitiveContains("dovi") {
                    hdrFormat = "dolby_vision"
                }
                break
            }
        }

        if hdrFormat.isEmpty {
            if gamma.caseInsensitiveCompare("hlg") == .orderedSame {
                hdrFormat = "hlg"
            } else if gamma.caseInsensitiveCompare("pq") == .orderedSame {
                hdrFormat = "hdr"
            } else if primaries.caseInsensitiveCompare("bt.2020") == .orderedSame ||
                        primaries.caseInsensitiveCompare("bt.2020nc") == .orderedSame {
                hdrFormat = "hdr"
            } else if gamma.caseInsensitiveCompare("sdr") == .orderedSame {
                hdrFormat = "sdr"
            }
        }

        var audioCodec = getString("audio-codec") ?? ""
        var audioDecoder = ""
        var audioChannels = ""
        var audioSampleRate = ""
        var audioLang = ""
        for index in 0..<count {
            let type = getString("track-list/\(index)/type") ?? ""
            let selected = getFlag("track-list/\(index)/selected")
            if type == "audio" && selected {
                audioCodec = getString("track-list/\(index)/codec") ?? audioCodec
                audioDecoder = getString("track-list/\(index)/decoder-desc") ?? ""
                let channelCount = getInt("track-list/\(index)/demux-channel-count")
                audioChannels = channelCount > 0 ? "\(channelCount)" : ""
                let sampleRate = getInt("track-list/\(index)/demux-samplerate")
                audioSampleRate = sampleRate > 0 ? "\(sampleRate)" : ""
                audioLang = getString("track-list/\(index)/lang") ?? ""
                break
            }
        }

        let videoBitrate = getDouble("video-bitrate")
        let audioBitrate = getDouble("audio-bitrate")
        let videoBitrateKbps = videoBitrate.isFinite && videoBitrate > 0 ? Int(videoBitrate / 1000.0) : 0
        let audioBitrateKbps = audioBitrate.isFinite && audioBitrate > 0 ? Int(audioBitrate / 1000.0) : 0

        let payload: [String: Any] = [
            "engine": "libmpv",
            "filename": filename,
            "videoCodec": videoCodec,
            "videoDecoder": videoDecoder,
            "dvProfile": dvProfile,
            "codecProfile": codecProfile,
            "hdrFormat": hdrFormat,
            "gamma": gamma,
            "primaries": primaries,
            "colorLevels": colorLevels,
            "pixelFormat": pixelFormat,
            "videoWidth": videoWidth,
            "videoHeight": videoHeight,
            "fps": fps.isFinite ? fps : 0.0,
            "hwdecCurrent": hwdecCurrent,
            "audioCodec": audioCodec,
            "audioDecoder": audioDecoder,
            "audioChannels": audioChannels,
            "audioSampleRate": audioSampleRate,
            "audioLang": audioLang,
            "videoBitrateKbps": videoBitrateKbps,
            "audioBitrateKbps": audioBitrateKbps,
        ]

        guard let data = try? JSONSerialization.data(withJSONObject: payload, options: []),
              let jsonString = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return jsonString
    }

    private struct PlaybackStateSnapshot {
        let isLoading: Bool
        let isPlaying: Bool
        let isEnded: Bool
        let durationMs: Int64
        let positionMs: Int64
        let timePosValid: Bool
        let bufferedMs: Int64
        let speed: Float
        let incomingBytesPerSec: Int64
        let mediaBitrateBps: Int64
        let networkSpeedBytesPerSecond: Int64
    }

    func refreshPlaybackState() {
        guard mpv != nil else { return }

        stateRefreshLock.lock()
        if isPlaybackStateRefreshInFlight {
            stateRefreshLock.unlock()
            return
        }
        isPlaybackStateRefreshInFlight = true
        stateRefreshLock.unlock()

        let generation = playbackStateGeneration
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            let snapshot = self.readPlaybackStateSnapshot()

            self.stateRefreshLock.lock()
            self.isPlaybackStateRefreshInFlight = false
            self.stateRefreshLock.unlock()

            guard let snapshot else { return }
            DispatchQueue.main.async {
                guard generation == self.playbackStateGeneration else { return }
                self.applyPlaybackStateSnapshot(snapshot)
            }
        }
    }

    /// Nil until mpv has a finite `time-pos` for this file. Zero is a real position.
    private func finiteTimePosSeconds() -> Double? {
        guard let ctx = mpv else { return nil }
        var data = Double.nan
        let status = mpv_get_property(ctx, "time-pos", MPV_FORMAT_DOUBLE, &data)
        guard status >= 0, data.isFinite, data >= 0 else { return nil }
        return data
    }

    private func readPlaybackStateSnapshot() -> PlaybackStateSnapshot? {
        guard mpv != nil else { return nil }
        let duration = getDouble("duration")
        let timePos = finiteTimePosSeconds()
        let playhead = timePos ?? 0
        let bufferedEnd = demuxerCachedRangeEnd(
            playhead: playhead,
            seekableRangeEnd: finiteProperty("demuxer-cache-state/seekable-ranges/0/end"),
            cacheTime: finiteProperty("demuxer-cache-time"),
            cacheDuration: finiteProperty("demuxer-cache-duration")
        )
        let speed = getDouble("speed")
        let paused = getFlag("pause")
        let eofReached = getFlag("eof-reached")
        let idle = getFlag("core-idle")
        let seeking = getFlag("seeking")
        let bufferingCache = getFlag("paused-for-cache")
        let cacheSpeed = getCacheSpeedBytesPerSecond()
        let videoBitrate = finiteProperty("video-bitrate")
        let audioBitrate = finiteProperty("audio-bitrate")
        let bitrateSum = [videoBitrate, audioBitrate].compactMap { $0 }.filter { $0 > 0 }.reduce(0, +)

        return PlaybackStateSnapshot(
            isLoading: (idle && !paused && !eofReached) || seeking || bufferingCache,
            isPlaying: !paused && !idle && !eofReached,
            isEnded: eofReached,
            durationMs: Int64(duration * 1000),
            positionMs: Int64((timePos ?? 0) * 1000),
            timePosValid: timePos != nil,
            bufferedMs: Int64(max(bufferedEnd, 0) * 1000),
            speed: Float(speed > 0 ? speed : 1.0),
            incomingBytesPerSec: cacheSpeed,
            mediaBitrateBps: bitrateSum > 0 ? Int64(bitrateSum) : 0,
            networkSpeedBytesPerSecond: cacheSpeed
        )
    }

    var interpolatedPositionSeconds: Double {
        positionSampleLock.lock()
        let base = Double(positionSampleMs) / 1000.0
        let sampledAt = positionSampleTime
        let rate = positionSampleRate
        positionSampleLock.unlock()
        guard sampledAt > 0 else { return base }
        return base + max(0, CACurrentMediaTime() - sampledAt) * rate
    }

    private func applyPlaybackStateSnapshot(_ snapshot: PlaybackStateSnapshot) {
        isPlayerLoading = snapshot.isLoading
        isPlayerPlaying = snapshot.isPlaying
        isPlayerEnded = snapshot.isEnded
        durationMs = snapshot.durationMs
        positionMs = snapshot.positionMs
        timePosValid = snapshot.timePosValid
        bufferedMs = snapshot.bufferedMs
        currentSpeed = snapshot.speed
        incomingBytesPerSec = snapshot.incomingBytesPerSec
        mediaBitrateBps = snapshot.mediaBitrateBps
        networkSpeedBytesPerSecond = snapshot.networkSpeedBytesPerSecond

        positionSampleLock.lock()
        positionSampleMs = snapshot.positionMs
        positionSampleTime = CACurrentMediaTime()
        positionSampleRate = snapshot.isPlaying ? Double(snapshot.speed) : 0.0
        positionSampleLock.unlock()

        let shouldPublishNowPlayingState = !isEmbeddedPreviewMode &&
            (!isPlayerLoading || isPlayerPlaying || durationMs > 0 || positionMs > 0)
        if shouldPublishNowPlayingState {
            syncNowPlayingPlaybackState(isPlaying: isPlayerPlaying)
        }
    }

    private func syncNowPlayingPlaybackState(isPlaying: Bool, force: Bool = false) {
        let start = CACurrentMediaTime()
        pictureInPictureController?.updatePlaybackState()
        nowPlayingController.syncPlayback(
            positionMs: positionMs,
            durationMs: durationMs,
            isPlaying: isPlaying,
            playbackSpeed: currentSpeed,
            force: force
        )
        let elapsedMs = (CACurrentMediaTime() - start) * 1000
        if elapsedMs >= 100 {
            InAppLogBridge.shared.warn(
                tag: "Audio/iOS",
                message: "Now Playing sync (isPlaying=\(isPlaying)) took \(Int(elapsedMs))ms on main thread"
            )
        }
    }

    func updateState() {
        refreshPlaybackState()
        refreshTracks()
        updateStyledSubtitle()
    }

    private func refreshTracks() {
        guard mpv != nil else { return }

        stateRefreshLock.lock()
        if isTrackRefreshInFlight {
            stateRefreshLock.unlock()
            return
        }
        isTrackRefreshInFlight = true
        stateRefreshLock.unlock()

        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            let tracks = self.readTracks()

            self.stateRefreshLock.lock()
            self.isTrackRefreshInFlight = false
            self.stateRefreshLock.unlock()

            guard let tracks else { return }
            DispatchQueue.main.async {
                guard tracks.audio != self.audioTracks || tracks.subtitles != self.subtitleTracks else { return }
                self.audioTracks = tracks.audio
                self.tracksGeneration &+= 1
                self.subtitleTracks = tracks.subtitles
            }
        }
    }

    private func readTracks() -> (audio: [TrackInfo], subtitles: [TrackInfo])? {
        guard mpv != nil else { return nil }
        var audio = [TrackInfo]()
        var subs = [TrackInfo]()
        let count = getInt("track-list/count")
        var audioIdx = 0
        var subIdx = 0

        for i in 0..<count {
            let type = getString("track-list/\(i)/type") ?? ""
            let id = getInt("track-list/\(i)/id")
            let title = getTrackString(i, "title")
            let lang = getTrackString(i, "lang")
            let codec = getTrackString(i, "codec")
            let decoderDescription = getTrackString(i, "decoder-desc")
            let channels = getTrackString(i, "demux-channels")
            let channelCount = getInt("track-list/\(i)/demux-channel-count")
            let selected = getFlag("track-list/\(i)/selected")
            let displayTitle = formatTrackTitle(
                type: type,
                index: type == "audio" ? audioIdx : subIdx,
                title: title,
                lang: lang,
                codec: codec,
                decoderDescription: decoderDescription,
                channels: channels,
                channelCount: channelCount
            )

            if type == "audio" {
                audio.append(TrackInfo(index: audioIdx, id: id, type: type, title: displayTitle, lang: lang, codec: codec, selected: selected))
                audioIdx += 1
            } else if type == "sub" {
                subs.append(TrackInfo(index: subIdx, id: id, type: type, title: displayTitle, lang: lang, codec: codec, selected: selected))
                subIdx += 1
            }
        }
        return (audio, subs)
    }

    func updateNowPlayingMetadata(
        title: String,
        subtitle: String?,
        artworkUrl: String?
    ) {
        cachedNowPlayingMetadata = CachedNowPlayingMetadata(
            title: title,
            subtitle: subtitle,
            artworkUrl: artworkUrl
        )
        nowPlayingController.updateMetadata(
            title: title,
            subtitle: subtitle,
            artworkUrl: artworkUrl
        )
        publishNowPlayingForPlaybackSession()
    }

    func clearNowPlayingInfo() {
        cachedNowPlayingMetadata = nil
        nowPlayingController.clear()
    }

    private func publishCachedNowPlayingInfoIfNeeded() {
        guard let metadata = cachedNowPlayingMetadata else { return }
        nowPlayingController.updateMetadata(
            title: metadata.title,
            subtitle: metadata.subtitle,
            artworkUrl: metadata.artworkUrl
        )
    }

    private func publishNowPlayingForPlaybackSession() {
        guard !isEmbeddedPreviewMode else { return }
        activateAudioSessionForPlayback()
        if isViewLoaded, view.window != nil {
            becomeFirstResponder()
        }
        UIApplication.shared.beginReceivingRemoteControlEvents()
        publishCachedNowPlayingInfoIfNeeded()
        syncNowPlayingPlaybackState(isPlaying: isPlayerPlaying)
    }

    private func getTrackString(_ index: Int, _ field: String) -> String {
        (getString("track-list/\(index)/\(field)") ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func formatTrackTitle(
        type: String,
        index: Int,
        title: String,
        lang: String,
        codec: String,
        decoderDescription: String,
        channels: String,
        channelCount: Int
    ) -> String {
        let base = ifNotBlank(title)
            ?? localizedLanguageName(lang)
            ?? (type == "sub" ? "Subtitle \(index + 1)" : "Track \(index + 1)")
        let codecName = type == "sub" ? nil : (codecDisplayName(codec) ?? codecDisplayName(decoderDescription))
        let channelName = type == "audio" ? channelLayoutName(channels: channels, channelCount: channelCount) : nil
        let details = [channelName, codecName]
            .compactMap { $0 }
            .filter { detail in !base.localizedCaseInsensitiveContains(detail) }
        return details.isEmpty ? base : "\(base) (\(details.joined(separator: ", ")))"
    }

    private func ifNotBlank(_ value: String) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }

    private func localizedLanguageName(_ languageCode: String) -> String? {
        guard let code = ifNotBlank(languageCode) else { return nil }
        return Locale.current.localizedString(forLanguageCode: code) ?? code
    }

    private func channelLayoutName(channels: String, channelCount: Int) -> String? {
        if let normalized = ifNotBlank(channels), normalized != "unknown" {
            let lower = normalized.lowercased()
            if lower == "mono" { return "Mono" }
            if lower == "stereo" { return "Stereo" }
            return normalized
        }
        switch channelCount {
        case 1:
            return "Mono"
        case 2:
            return "Stereo"
        case 6:
            return "5.1"
        case 8:
            return "7.1"
        case let count where count > 0:
            return "\(count)ch"
        default:
            return nil
        }
    }

    private func codecDisplayName(_ value: String) -> String? {
        guard let raw = ifNotBlank(value) else { return nil }
        let codec = raw.lowercased()
        if codec.contains("eac3") || codec.contains("e-ac-3") || codec.contains("e ac-3") {
            return codec.contains("joc") || codec.contains("atmos") ? "E-AC-3-JOC" : "E-AC-3"
        }
        if codec.contains("truehd") || codec.contains("true hd") { return "TrueHD" }
        if codec.contains("ac3") || codec.contains("ac-3") { return "AC-3" }
        if codec.contains("dts-hd") || codec.contains("dtshd") || codec.contains("dts hd") { return "DTS-HD" }
        if codec.contains("dts") || codec == "dca" { return "DTS" }
        if codec.contains("aac") { return "AAC" }
        if codec.contains("mp3") || codec.contains("mpeg audio") { return "MP3" }
        if codec.contains("mp2") { return "MP2" }
        if codec.contains("opus") { return "Opus" }
        if codec.contains("vorbis") { return "Vorbis" }
        if codec.contains("flac") { return "FLAC" }
        if codec.contains("alac") { return "ALAC" }
        if codec.contains("pcm") || codec.contains("wav") { return "WAV" }
        if codec.contains("amr_wb") || codec.contains("amr-wb") { return "AMR-WB" }
        if codec.contains("amr_nb") || codec.contains("amr-nb") { return "AMR-NB" }
        if codec.contains("amr") { return "AMR" }
        if codec.contains("iamf") { return "IAMF" }
        if codec.contains("mpegh") || codec.contains("mpeg-h") { return "MPEG-H" }
        if codec.contains("pgs") || codec.contains("hdmv") { return "PGS" }
        if codec.contains("subrip") || codec == "srt" { return "SRT" }
        if codec.contains("ass") || codec.contains("ssa") { return "SSA" }
        if codec.contains("webvtt") || codec == "vtt" { return "VTT" }
        if codec.contains("ttml") { return "TTML" }
        if codec.contains("mov_text") || codec.contains("tx3g") { return "TX3G" }
        if codec.contains("dvb") { return "DVB" }
        return raw
    }

    private func clearPlaybackError() {
        errorStateLock.lock()
        recentPlaybackLogs.removeAll(keepingCapacity: true)
        _currentErrorMessage = nil
        errorStateLock.unlock()
    }

    private func appendPlaybackLog(prefix: String, level: String, text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        guard level == "warn" || level == "error" || level == "fatal" else { return }

        if !sawDeviceLossInLog, trimmed.contains("VK_ERROR_DEVICE_LOST") {
            sawDeviceLossInLog = true
            handleVideoOutputDeviceLost()
        }

        if let reconnect = Self.keepAliveReconnectLog(prefix: prefix, text: trimmed) {
            if reconnect == .summary,
               emitCoalescedLog(prefix: prefix, level: "debug", text: Self.keepAliveReconnectSummary) {
                InAppLogBridge.shared.mpv(
                    platform: "iOS", prefix: prefix, level: "debug", message: Self.keepAliveReconnectSummary
                )
            }
        } else if emitCoalescedLog(prefix: prefix, level: level, text: trimmed) {
            InAppLogBridge.shared.mpv(platform: "iOS", prefix: prefix, level: level, message: trimmed)
        }

        let formatted = "[\(prefix)] \(trimmed)"
        errorStateLock.lock()
        recentPlaybackLogs.append(formatted)
        if recentPlaybackLogs.count > 4 {
            recentPlaybackLogs.removeFirst(recentPlaybackLogs.count - 4)
        }
        errorStateLock.unlock()
    }

    private enum KeepAliveReconnectLog {
        case summary
        case folded
    }

    private static func keepAliveReconnectLog(prefix: String, text: String) -> KeepAliveReconnectLog? {
        guard prefix == "ffmpeg" || prefix.hasPrefix("ffmpeg/") else { return nil }
        switch text {
        case "tls: Error in the pull function.", "tls: IO error: End of file":
            return .folded
        case "https: Error reading HTTP response: End of file":
            return .summary
        default:
            return text.contains("keepalive request failed") ? .summary : nil
        }
    }

    private static let keepAliveReconnectSummary =
        "HTTP keep-alive connection closed by the server; reconnecting"

    private func emitCoalescedLog(prefix: String, level: String, text: String) -> Bool {
        let key = "\(prefix)|\(level)|\(text)"
        let now = CACurrentMediaTime()

        var summary: String?
        logCoalesceLock.lock()
        if var entry = throttledLogEntries[key] {
            entry.count += 1
            if now - entry.lastEmitTime >= Self.logCoalesceInterval {
                summary = "\(text) (repeated ×\(entry.count))"
                entry.count = 0
                entry.lastEmitTime = now
            }
            throttledLogEntries[key] = entry
            logCoalesceLock.unlock()

            if let summary {
                InAppLogBridge.shared.mpv(platform: "iOS", prefix: prefix, level: level, message: summary)
            }
            return false
        }

        if throttledLogEntries.count > 64 { throttledLogEntries.removeAll(keepingCapacity: true) }
        throttledLogEntries[key] = ThrottledLogEntry(
            prefix: prefix,
            level: level,
            text: text,
            count: 0,
            lastEmitTime: now
        )
        logCoalesceLock.unlock()
        return true
    }

    private func flushPendingCoalescedLog() {
        logCoalesceLock.lock()
        let pending = throttledLogEntries.values.filter { $0.count > 0 }
        throttledLogEntries.removeAll(keepingCapacity: false)
        logCoalesceLock.unlock()

        for entry in pending {
            InAppLogBridge.shared.mpv(
                platform: "iOS",
                prefix: entry.prefix,
                level: entry.level,
                message: "\(entry.text) (repeated ×\(entry.count))"
            )
        }
    }

    private func setPlaybackError(_ fallback: String) {
        let trimmedFallback = fallback.trimmingCharacters(in: .whitespacesAndNewlines)
        errorStateLock.lock()
        var parts = recentPlaybackLogs.suffix(3)
        if !trimmedFallback.isEmpty && !parts.contains(trimmedFallback) {
            parts.append(trimmedFallback)
        }
        _currentErrorMessage = parts.isEmpty ? "Unable to play this stream." : parts.joined(separator: "\n")
        errorStateLock.unlock()
    }

    // MARK: - Event Loop

    private func readEvents() {
        let coreGeneration = mpvGeneration
        eventQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, let mpv = self.mpv else { return }

            while true {
                let event = mpv_wait_event(mpv, 0)
                guard let eventPtr = event else { break }
                if eventPtr.pointee.event_id == MPV_EVENT_NONE { break }

                switch eventPtr.pointee.event_id {
                case MPV_EVENT_PROPERTY_CHANGE:
                    self.subtitleFonts.handlePropertyChange(eventPtr)
                    let property = eventPtr.pointee.data?.assumingMemoryBound(to: mpv_event_property.self)
                    let name = property?.pointee.name.map { String(cString: $0) }
                    if name == "sub-text" {
                        DispatchQueue.main.async { self.updateStyledSubtitle() }
                    } else if name == "video-params/colormatrix" {
                        let matrix = property?.pointee.format == MPV_FORMAT_STRING
                            ? property?.pointee.data?.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee
                                .map { String(cString: $0) }
                            : nil
                        DispatchQueue.main.async { self.setVideoColorMatrix(matrix) }
                    } else {
                        DispatchQueue.main.async { self.updateState() }
                    }
                case MPV_EVENT_FILE_LOADED:
                    DispatchQueue.main.async {
                        self.clearPlaybackError()
                        self.isPlayerLoading = false
                        self.playbackStateGeneration &+= 1
                        self.invalidateMediaInfoCache()
                        self.isFileLoaded = true
                        let subtitles = self.startupSubtitles
                        self.startupSubtitles = []
                        subtitles.forEach { self.addSubtitle($0, mode: "auto") }
                        if let url = self.pendingSubtitleUrl {
                            self.pendingSubtitleUrl = nil
                            self.addSubtitleUrl(url)
                        }
                        self.updateState()
                        if !self.isEmbeddedPreviewMode {
                            self.publishNowPlayingForPlaybackSession()
                        }
                        self.logCurrentAudioOutput()
                        self.logHardwareDecoderOnce()
                        self.performDeviceLossResume()
                    }
                case MPV_EVENT_PLAYBACK_RESTART:
                    DispatchQueue.main.async {
                        self.updateState()
                        if !self.isEmbeddedPreviewMode {
                            self.publishNowPlayingForPlaybackSession()
                            self.syncNowPlayingPlaybackState(isPlaying: self.isPlayerPlaying, force: true)
                        }
                    }
                case MPV_EVENT_END_FILE:
                    if let data = eventPtr.pointee.data {
                        let endFile = UnsafePointer<mpv_event_end_file>(OpaquePointer(data)).pointee
                        if endFile.reason == MPV_END_FILE_REASON_ERROR {
                            let errorText = String(cString: mpv_error_string(endFile.error))
                            DispatchQueue.main.async { self.cancelPendingDeviceLossResume() }
                            self.setPlaybackError("[mpv] \(errorText)")
                            InAppLogBridge.shared.error(tag: "MPV/iOS", message: "End file error: \(errorText)")
                            print("[MPV] End file error: \(errorText)")
                        }
                    }
                case MPV_EVENT_SHUTDOWN:
                    return
                case MPV_EVENT_LOG_MESSAGE:
                    if let msg = UnsafeMutablePointer<mpv_event_log_message>(OpaquePointer(eventPtr.pointee.data)) {
                        let prefix = String(cString: msg.pointee.prefix!)
                        let level = String(cString: msg.pointee.level!)
                        let text = String(cString: msg.pointee.text!)
                        self.appendPlaybackLog(prefix: prefix, level: level, text: text)
                        print("[MPV][\(prefix)] \(level): \(text)", terminator: "")
                    }
                default:
                    break
                }
            }
        }
    }

    var currentVideoWidth: Int {
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedVideoWidth
    }

    var currentVideoHeight: Int {
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedVideoHeight
    }

    var currentRenderFrameRate: Double {
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedFrameRate
    }

    private func readCurrentFrameRate() -> Double {
        let container = getDouble("container-fps")
        if container.isFinite, container >= 12 { return container }
        let estimated = getDouble("estimated-vf-fps")
        return estimated.isFinite && estimated >= 12 ? estimated : 30.0
    }

    private func readCurrentVideoWidth() -> Int {
        let width = getInt("video-out-params/w")
        return width > 0 ? width : getInt("video-params/w")
    }

    private func readCurrentVideoHeight() -> Int {
        let height = getInt("video-out-params/h")
        return height > 0 ? height : getInt("video-params/h")
    }

    // MARK: - MPV Helpers

    func command(_ command: String, args: [String?] = [], checkForErrors: Bool = true) {
        guard mpv != nil else { return }
        let argv = makeCArgs(command, args)
        withMpvOnQueue { [weak self] ctx in
            var cargs = argv.map { $0.flatMap { UnsafePointer<CChar>(strdup($0)) } }
            defer { for ptr in cargs where ptr != nil { free(UnsafeMutablePointer(mutating: ptr!)) } }
            let ret = mpv_command(ctx, &cargs)
            if checkForErrors { self?.checkError(ret) }
        }
    }

    private func makeCArgs(_ command: String, _ args: [String?]) -> [String?] {
        var strArgs = args
        strArgs.insert(command, at: 0)
        strArgs.append(nil)
        return strArgs
    }

    func getDouble(_ name: String) -> Double {
        guard let ctx = mpv else { return 0.0 }
        var data = Double()
        mpv_get_property(ctx, name, MPV_FORMAT_DOUBLE, &data)
        return data
    }

    fileprivate func getString(_ name: String) -> String? {
        guard mpv != nil else { return nil }
        let cstr = mpv_get_property_string(mpv, name)
        let str: String? = cstr == nil ? nil : String(cString: cstr!)
        mpv_free(cstr)
        return str
    }

    func getFlag(_ name: String) -> Bool {
        guard let ctx = mpv else { return false }
        var data = CInt(0)
        mpv_get_property(ctx, name, MPV_FORMAT_FLAG, &data)
        return data > 0
    }

    func setFlag(_ name: String, _ flag: Bool) {
        withMpvOnQueue { ctx in
            var data = CInt(flag ? 1 : 0)  // MPV_FORMAT_FLAG is a C int
            mpv_set_property(ctx, name, MPV_FORMAT_FLAG, &data)
        }
    }

    func setStringProperty(_ name: String, _ value: String) {
        withMpvOnQueue { [weak self] ctx in
            self?.checkError(mpv_set_property_string(ctx, name, value))
        }
    }

    private func setDoubleProperty(_ name: String, _ value: Double) {
        withMpvOnQueue { [weak self] ctx in
            var data = value
            self?.checkError(mpv_set_property(ctx, name, MPV_FORMAT_DOUBLE, &data))
        }
    }

    private func setIntProperty(_ name: String, _ value: Int64) {
        withMpvOnQueue { [weak self] ctx in
            var data = value
            self?.checkError(mpv_set_property(ctx, name, MPV_FORMAT_INT64, &data))
        }
    }

    private func setVideoEqualizer(_ name: String, _ value: Int) {
        setIntProperty(name, Int64(max(-100, min(100, value))))
    }

    private func getCacheSpeedBytesPerSecond() -> Int64 {
        guard let ctx = mpv else { return -1 }
        var data = Int64()
        let status = mpv_get_property(ctx, "cache-speed", MPV_FORMAT_INT64, &data)
        return status >= 0 && data >= 0 ? data : -1
    }

    private func getInt(_ name: String) -> Int {
        guard let ctx = mpv else { return 0 }
        var data = Int64()
        mpv_get_property(ctx, name, MPV_FORMAT_INT64, &data)
        return Int(data)
    }

    private func logCurrentAudioOutput() {
        let coreGeneration = mpvGeneration
        mpvQueue.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            let currentAo = self.getString("current-ao") ?? "unknown"
            let channels = self.getString("audio-out-params/hr-channels")
                ?? self.getString("audio-params/hr-channels")
                ?? "unknown"
            let channelCount = self.getInt("audio-out-params/channel-count")
            let codec = self.getString("audio-codec-name") ?? "unknown"
            let message = "Audio output: ao=\(currentAo), channels=\(channels), channelCount=\(channelCount), codec=\(codec)"
            InAppLogBridge.shared.info(tag: "MPV/iOS", message: message)
            print("[MPV] \(message)")
        }
    }

    func checkError(_ status: CInt) {
        if status < 0 {
            let message = "API error: \(String(cString: mpv_error_string(status)))"
            InAppLogBridge.shared.warn(tag: "MPV/iOS", message: message)
            print("[MPV] \(message)")
        }
    }

    private func redactedPlaybackUrlForLogs(_ urlString: String, maxLength: Int = 180) -> String {
        let withoutQuery = urlString.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? urlString
        if withoutQuery.count <= maxLength {
            return withoutQuery
        }
        return String(withoutQuery.prefix(maxLength)) + "…"
    }

    private func sanitizeRequestHeaders(_ headers: [String: String]) -> [String: String] {
        guard !headers.isEmpty else { return [:] }

        var sanitized: [String: String] = [:]
        sanitized.reserveCapacity(headers.count)
        headers.forEach { rawKey, rawValue in
            let key = rawKey.trimmingCharacters(in: .whitespacesAndNewlines)
            let value = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !key.isEmpty, !value.isEmpty else { return }
            guard key.caseInsensitiveCompare("Range") != .orderedSame else { return }
            sanitized[key] = value
        }
        return sanitized
    }

    private func applyRequestHeaders(_ headers: [String: String]) {
        guard mpv != nil else { return }
        if headers.isEmpty {
            setStringProperty("http-header-fields", "")
            return
        }

        let serialized = headers
            .sorted { $0.key.localizedCaseInsensitiveCompare($1.key) == .orderedAscending }
            .map { key, value in
                let escapedValue = value
                    .replacingOccurrences(of: "\\", with: "\\\\")
                    .replacingOccurrences(of: ",", with: "\\,")
                return "\(key): \(escapedValue)"
            }
            .joined(separator: ",")
        setStringProperty("http-header-fields", serialized)
    }

    private func refreshImmersiveSystemUI() {
        guard !isEmbeddedPreviewMode else { return }
        setNeedsUpdateOfHomeIndicatorAutoHidden()
        setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
        setNeedsStatusBarAppearanceUpdate()

        var currentParent = parent
        while let controller = currentParent {
            controller.setNeedsUpdateOfHomeIndicatorAutoHidden()
            controller.setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
            controller.setNeedsStatusBarAppearanceUpdate()
            if let rootController = controller as? RootComposeViewController {
                rootController.refreshImmersiveSystemUI()
            }
            currentParent = controller.parent
        }
    }

    private func publishImmersiveSystemUIVisibility(isVisible: Bool) {
        guard !isEmbeddedPreviewMode else { return }
        if isVisible {
            SystemUI.shared.playerDidBecomeVisible(self)
        } else {
            SystemUI.shared.playerDidBecomeHidden(self)
        }
        NotificationCenter.default.post(
            name: nuvioPlayerImmersiveSystemUIVisibilityDidChange,
            object: self,
            userInfo: [nuvioPlayerImmersiveSystemUIVisibleKey: isVisible]
        )
    }

    // MARK: - Hardware keyboard shortcuts

    // mpv's view controller sees hardware key presses that never reach Compose, so it recognises
    // them here — but it deliberately does NOT act on the player itself. It reports the shortcut
    // to Kotlin, which runs the same action a tap or gesture would, so seek feedback, control
    // reveal and watch-progress syncing behave identically whichever layer caught the key.
    private enum KeyboardShortcut: String {
        case togglePlayback = "toggle_playback"
        case seekBackward = "seek_backward"
        case seekForward = "seek_forward"
        case volumeUp = "volume_up"
        case volumeDown = "volume_down"
        case exit

        init?(key: UIKey) {
            switch key.charactersIgnoringModifiers {
            case UIKeyCommand.inputEscape: self = .exit
            case UIKeyCommand.inputLeftArrow: self = .seekBackward
            case UIKeyCommand.inputRightArrow: self = .seekForward
            case UIKeyCommand.inputUpArrow: self = .volumeUp
            case UIKeyCommand.inputDownArrow: self = .volumeDown
            case " ": self = .togglePlayback
            default: return nil
            }
        }
    }

    func setKeyboardShortcutsEnabled(_ enabled: Bool) {
        keyboardShortcutsEnabled = enabled
    }

    func setKeyboardShortcutHandler(_ handler: ((String) -> Void)?) {
        keyboardShortcutHandler = handler
    }

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        guard keyboardShortcutsEnabled, let handler = keyboardShortcutHandler else {
            super.pressesBegan(presses, with: event)
            return
        }

        var unhandled: Set<UIPress> = []
        for press in presses {
            guard let key = press.key, let shortcut = KeyboardShortcut(key: key) else {
                unhandled.insert(press)
                continue
            }
            handler(shortcut.rawValue)
        }

        if !unhandled.isEmpty {
            super.pressesBegan(unhandled, with: event)
        }
    }
}

// MARK: - Host (what Compose holds)

final class PlayerHostViewController: UIViewController {
    private var player: MPVPlayerViewController?

    init(player: MPVPlayerViewController) {
        self.player = player
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        guard let player else { return }
        addChild(player)
        player.view.autoresizingMask = []
        player.view.frame = view.bounds
        view.addSubview(player.view)
        player.didMove(toParent: self)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        guard let playerView = player?.viewIfLoaded, playerView.superview === view else { return }
        if playerView.frame != view.bounds {
            playerView.frame = view.bounds
        }
    }

    func detachPlayer() {
        guard let player else { return }
        player.willMove(toParent: nil)
        player.view.removeFromSuperview()
        player.removeFromParent()
        self.player = nil
        setNeedsStatusBarAppearanceUpdate()
        setNeedsUpdateOfHomeIndicatorAutoHidden()
        setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
    }

    override func didMove(toParent parent: UIViewController?) {
        super.didMove(toParent: parent)
        if parent == nil { player?.hostDidLeaveParent() }
    }

    override var childForStatusBarHidden: UIViewController? { player }
    override var childForStatusBarStyle: UIViewController? { player }
    override var childForHomeIndicatorAutoHidden: UIViewController? { player }
    override var childForScreenEdgesDeferringSystemGestures: UIViewController? { player }
}

// MARK: - Bridge Creator (implements Kotlin protocol)

final class MPVPlayerBridgeCreator: NSObject, NuvioPlayerBridgeCreator {
    func createBridge() -> any NuvioPlayerBridge {
        return MPVPlayerBridgeImpl()
    }

    func closeParkedPictureInPicture() {
        DispatchQueue.main.async {
            guard PlayerPictureInPictureParking.shared.hasParkedPlayer else { return }
            PlayerPictureInPictureParking.shared.closeParked()
        }
    }
}

// MARK: - Registration (called from Swift app startup)

enum NuvioPlayerRegistration {
    static func register() {
        NuvioPlayerBridgeFactory.shared.registerFactory(creator: MPVPlayerBridgeCreator())
        NuvioSeekPreviewRegistry.shared.registerCreator(creator: FFmpegSeekPreviewGeneratorCreator())
        NuvioHeldFileRegistration.register()
    }
}
