# iOS audit

Audit only. No app code was changed. Scope is the iOS app and the Kotlin that compiles into it. Android, desktop, and web targets were not reviewed.

This VM is Linux and has no `xcodebuild` or `swiftc`, so nothing was compiled. Warning notes below are read from the source. Swift language mode is 5.0 (`iosApp/iosApp.xcodeproj/project.pbxproj` line 544). `IPHONEOS_DEPLOYMENT_TARGET` is 16.1 (line 515). `SWIFT_STRICT_CONCURRENCY`, `SWIFT_DEFAULT_ACTOR_ISOLATION`, and `SWIFT_APPROACHABLE_CONCURRENCY` are unset, so the Xcode 26 new-project defaults do not apply and concurrency mismatches are not diagnosed by this target.

LiveContainer keeps the current bundle id. No finding suggests changing it.

`BUG` means a later change should start with a failing test. `CLEANUP` means delete or split with no intended behavior change. `KNOWN` means the note already called out in the player work, confirmed still present.

## Summary

The wakeup fix on `beta` holds. `disarmMpvForTeardown` clears the callback on the main thread, bumps the generation, and `MPVWakeupBox.deliver` drops a retired pointer before it touches the controller (`MPVPlayerBridge.swift` 1904–1921, 1119–1129). The box stays alive for an in-flight `deliver` because the local `box` is a strong reference until the function returns. `release` runs only after `mpv_terminate_destroy` (1976–1980). No remaining callback was found that outlives that box. The metal layer passed with `Unmanaged.passUnretained` (1014) is owned by the view controller and held strongly inside `DisarmedMpvCore` until terminate returns.

Two player holes are still open. Libmpv property reads and some writes run on the caller thread while `mpvQueue` is also inside the client API. `setActive(false)` for the shared audio session runs on a background queue with no owner token, and the next screen can activate that session before the old deactivate finishes. A third, smaller hole: a refresh that loses the generation race never clears its in-flight flag, so a GPU rebuild can freeze position, track, and media-info updates.

The custom tab bar walks private UIKit view names. The home hero auto-advances with no Reduce Motion check. A self-test harness is compiled into the app and nothing calls it. Season overview already follows the system list and Reduce Motion, and detail artwork already bleeds under the status bar on purpose.

## Ranked findings

| id | area | finding | evidence | risk | payoff | effort | proposed fix |
| --- | --- | --- | --- | --- | --- | --- | --- |
| B1 | player | BUG. Libmpv client calls are not confined to `mpvQueue`. `mpv_wait_event` on `eventQueue` is the allowed exception. `getDouble` / `getString` / `getFlag` / `getInt` call `mpv_get_property` on whatever thread entered them. `updateStyledSubtitle` then calls `mpv_set_property` on the main queue that `readEvents` hops to. `seekToMs` reads `time-pos` on the caller before it queues the seek. The client API is not safe to call from two threads. | `MPVPlayerBridge.swift` 3969–3973, 3037–3057, 3842–3843, 1627–1640, 2595–2601, 2888–2892 | crash | high | L | One client thread for every `mpv_*` call except `mpv_wait_event` and the wakeup callback. Do not add `@MainActor` as a cover. |
| B2 | player | BUG. Audio-session deactivate can land after the next activate. Deactivate is `setActive(false)` on a global queue, with no shared generation. `destroy()` does not wait. Compose pushes Now Playing metadata, which activates, as soon as the new controller exists. `retireOtherPlayers` only delays `setupMpv` inside `viewDidLoad`. A controller that never reached `livePlayers` still deactivates. | `PlayerAudioSessionController.swift` 50–65; `MPVPlayerBridge.swift` 307–312, 673–702, 3162–3171, 3604–3606; `PlayerEngine.ios.kt` 721–728; `PlayerScreenRuntimeEffects.kt` 393–415 | UX | high | M | One session owner. Deactivate only if this controller is still the owner. The next activate must win. |
| B3 | player | BUG. An in-flight refresh that loses the generation check returns without clearing its flag. Device-loss teardown bumps the generation and then creates a new core. The next `refreshPlaybackState`, track refresh, and media-info refresh then no-op, so position and codec info stay stale after a rebuild that otherwise succeeded. | `MPVPlayerBridge.swift` 3370–3384, 3506–3519, 3207–3225, 1810–1818, 1914 | UX | high | S | Clear each in-flight flag on every exit from the queued block, including the generation mismatch. |
| K1 | player | KNOWN. `teardownWaiters` are dropped when `done` runs after the controller is gone. The completion passed into that call still runs. A later `destroyPlayer` only appends to `teardownWaiters`. That is the waiter `retireOtherPlayers` uses to `leave` its group, so the next `setupMpv` can wait forever. | `MPVPlayerBridge.swift` 3097–3099, 3137–3151, 693–702 | UX | med | M | Keep waiters off the controller, next to the disarmed core. Not a drive-by. |
| B4 | player | BUG. `subs-fallback` is set to `no`, then immediately to `yes`. `setSetupOption` is a single `mpv_set_option_string`, so the second call wins. The comment above the pair says `yes` picks an arbitrary track and Off must stay off. The shared selector treats an engine-selected index as not a user choice. | `MPVPlayerBridge.swift` 1041–1045, 1220–1222; `PlayerTrackSelection.kt` 562–566 | UX | med | S | Delete the `yes` line. Leave `no`. |
| K2 | player | KNOWN. `deinit` does not destroy a live core. The log and counter exist only in Debug. Release frees the controller, leaks the core, and leaves the unretained `wid` pointing at a layer that is going away. | `MPVPlayerBridge.swift` 624–638, 1014 | crash | med | M | Keep destroy on the main-thread path that already disarms. Do not destroy inside `deinit`. |
| C1 | shell | CLEANUP. The morphed tab bar is a `UISegmentedControl` that searches for `_UILiquidLensView` and `UISegment`. The system `TabView` is already in the same file and is hidden whenever the pill is the bar. A private view name breaks on an OS update and leaves no tab bar. | `NuvioSegmentedTabBar.swift` 415–427, 552–564; `ContentView.swift` 1415–1419, 2322–2416 | crash | med | M | Delete the private-view walk. Use the system tab bar that is already built. See redesign. |
| B5 | home | BUG. The hero pager animates to the next page every 8 seconds. Nothing in that effect reads Reduce Motion. The home screen already reads `systemReduceMotionEnabled()` for other motion, and the iOS actual is `UIAccessibilityIsReduceMotionEnabled`. | `HomeHeroSection.kt` 137, 278–288; `HomeScreen.kt` 277; `ReduceMotion.ios.kt` 16–17 | UX | med | S | When Reduce Motion is on, leave the settled page. Swipes still work. |
| C2 | player | CLEANUP. `runAudioCaptureTest` and `AVAssetAudioCaptureTestHarness` are compiled into the app target and have no caller. `deactivateAudioSession()` has no caller. `iosApp/run_audio_capture_test.swift` is outside the synchronized app folder and its own header says it cannot run. The synchronized root excludes only `Info.plist`. | `MPVPlayerBridge.swift` 2955–2970, 3179–3181; `iosApp/iosApp/Tests/AVAssetAudioCaptureTestHarness.swift` 22; `iosApp/run_audio_capture_test.swift` 1–8; `project.pbxproj` 84–89, 107–113 | maintenance | med | S | Delete the method, the harness, and the script. Delete the unused deactivate wrapper. |
| C3 | player UI | CLEANUP. Player chrome glass is `isRenderEffectSupported()` from the Kyant backdrop library. When that is false, the transport paints a 160 pt top scrim and a 220–260 pt bottom scrim. The native tab bar is real UIKit glass. These are two different materials. The iOS return value of the Kyant check was not executed here. | `LiquidGlass.kt` 51–65, 324–328; `PlayerControls.kt` 289–318 | UX | med | M | One short bottom transport. No tall black scrim when the backdrop is inactive. See redesign. |
| C4 | structure | CLEANUP. Several types are past a size where a change can be reviewed. Worst Swift files: `MPVPlayerBridge.swift` 4269, `ContentView.swift` 2541, `MediaAnalyzer.swift` 1225, `NuvioSegmentedTabBar.swift` 934. Shared UI that ships on iOS includes `MetaDetailsScreen.kt` 3190, `HomeScreen.kt` 2465, `PlayerControls.kt` 1777, `HomeHeroSection.kt` 1144, `PlayerEngine.ios.kt` 868. | line counts on those paths | maintenance | med | L | Split only the file being touched. Proposed cuts are below. |
| C5 | analyzer | CLEANUP. The same FFmpeg interrupt callback, `passUnretained` of the abort flag, is pasted three times. The flag is owned by the job for the whole `run()`, and seek-preview decode holds the generator lock, so this is duplication rather than a use-after-free. | `MediaAnalyzer.swift` 350–354, 441–445, 704–708; `FFmpegSeekPreviewGenerator.swift` 44–46, 158–162 | maintenance | low | S | One function that installs the callback. Do not change lifetime. |
| C6 | warnings | CLEANUP. Likely SDK deprecation warnings, not compiled here. `navigationBarHidden` is soft-deprecated. `UIScreen.main` is the fallback when the view has no window. `cornerRadius` is soft-deprecated. Strict-concurrency warnings will not appear until those build settings are turned on. | `ContentView.swift` 1812; `MPVPlayerBridge.swift` 964; `DiagnosticsIntroSheet.swift` 46 | maintenance | low | S | `toolbar(.hidden, for: .navigationBar)`, the window scene screen, and `clipShape`. Leave them if a file is not otherwise open. |
| C7 | player | CLEANUP. Every mpv log line force-unwraps `prefix`, `level`, and `text`. Other `!` uses that were checked are guarded: `vDSP` buffers are non-empty (`MediaAnalyzer.swift` 913–935), `scheme!` follows a nil test (`DiagnosticsRedactor.swift` 67), and `init(coder:)` `fatalError` is the unavailable-initializer path. | `MPVPlayerBridge.swift` 3897–3900 | crash | low | S | Skip the line when any of the three C strings is null. |

`C4` splits, when a file is already open:

- `MPVPlayerBridge.swift`: wakeup and teardown, the event loop plus the property helpers, subtitles, device-loss rebuild. Leave the bridge facade in place.
- `ContentView.swift`: edge-pop gesture, app gate, detail destination, tab shell.
- `MediaAnalyzer.swift`: battery and heat throttle, fingerprint, intro and credits windows.
- `NuvioSegmentedTabBar.swift`: only if C1 does not delete it. Otherwise delete.
- `PlayerControls.kt`: center transport in one file, timeline and chapter marks in another.
- `HomeHeroSection.kt`: pager and auto-scroll in one file, trailer playback in another.
- `MetaDetailsScreen.kt` and `HomeScreen.kt`: split by section composable, not by a new architecture.

Checked and not filed:

- `CADisplayLink` in the tab bar is invalidated in `didMoveToWindow` when the window is nil, and the proxy invalidates the link if the control is gone (`NuvioSegmentedTabBar.swift` 398–410, 742–746).
- App-lifetime observers in `OrientationLockCoordinator`, `DiagnosticsManager`, and `DownloadsLiveActivityManager` match process lifetime and use `weak self`.
- `ContentView` readiness and tab tasks are cancelled and captured weakly (1523–1558).
- Battery observers in `MediaAnalyzer` are process-lifetime on purpose (1078–1093).
- SPM: `sherpa-onnx` is linked and called from `AudioSyncNativeBridge.swift`. No CocoaPods project. No unused iOS Gradle dependency was proven. Android-only libraries sit on the Android source set.
- There is no `Localizable.strings` catalog. Copy lives in Compose XML. Keys were not exhaustively matched to call sites.
- `DemuxerCacheEnd.swift` lines 12–13 name a desktop copy at `MPVKit/Sources/DesktopMPVBridge/DemuxerCacheEnd.swift`. That file is not in the tree. `MPVPlayerBridge.swift` 1159 says the cache sizes match `PlaybackMemory.kt`. That file is not in the tree. Comment drift only.
- The drawable-size write reviewed with the wakeup work is on the main thread (`layoutPlayerSurfaces`, 969–990). `PlayerSurfaceThreading.assertMainThread` is compiled only in Debug (`MetalLayer.swift` 13–16).

## Redesign

Only changes that are clearly better. Season overview stays: it is already a system grouped list, and the download glyph is still when Reduce Motion is on (`SeasonOverviewListView.swift` 529–546). Detail artwork staying under the status bar is already the intended layout (`ContentView.swift` 1881–1907). Do not add a second title there.

### Tab bar

Before: on the morphed style the system tab bar is hidden and a segmented control pretends to be Liquid Glass by finding `_UILiquidLensView`. Icons are `UIImage`s, so they do not get SF Symbol effects. Reduce Motion already skips the pill animation, but the private lens walk still runs.

After: the system `TabView` that `nativeTabs` already builds, with `tabBarMinimizeBehavior` left on. Labels use SF Symbols. The bar minimizes on scroll the way the Apple TV app, Music, and Podcasts do on iOS 26. One glass surface, grouped by the system, instead of a second glass container sampling the first.

Where: Apple TV app and the iOS 26 tab bar. Human Interface Guidelines: Liquid Glass is the system material, controls use SF Symbols, and motion yields to Reduce Motion.

Effort: M. This is C1. Do it on a device, because the pill and the system bar currently swap.

### Home hero

Before: every 8 seconds the hero animates to the next page while the screen is active, including when Reduce Motion is on. Trailer playback already suppresses the timer. The carousel still moves on its own.

After: with Reduce Motion on, the hero stays on the page the user left. With motion allowed, keep the 8 second advance. Page indicators stay so the user can swipe.

Where: Apple’s motion guidance, and the same switch this app already uses for the home reconnect animation. Infuse does not auto-page a library. The Apple TV app’s featured shelf does not keep animating when Reduce Motion is on.

Effort: S. This is B5.

### Player transport

Before: the picture is covered by a tall top gradient and a taller bottom gradient whenever the Compose backdrop reports that glass is off. Play, skip, and the scrubber sit in that dark band. Chapter marks already exist on the timeline (`PlayerControls.kt` around 1496). Brightness and volume gestures already exist (`FoldControls.kt`).

After: one bottom cluster, about a toolbar tall, that fades with the controls: play, the scrubber, and close. No top band except the close button. Use a system material, the same family as the tab bar, rather than a second fake glass that depends on an Android render effect. Honor Reduce Motion by fading opacity instead of sliding. Infuse and the Apple TV player both keep the picture clear and put transport in a short bar.

Where: Infuse playback, Apple TV playback, Channels playback. iOS 26 Liquid Glass: glass wraps the control, it does not frost half the video. Do not adopt `.glassEffect` inside Compose. The native shell is the place for UIKit glass.

Effort: M. This is C3. Judge it on a device in both the glass-on and glass-off settings.

## Bring back to beta as small PRs

Each item is one concern. Bugs need a failing test first.

1. B3. Clear the three in-flight refresh flags when the queued block exits early. Test: bump the generation while a refresh is queued and show that a later refresh still samples.
2. B4. Delete the second `subs-fallback` write. Test: the option applied at setup is `no`.
3. B5. Home hero does not auto-scroll when Reduce Motion is on. Test the effect with the flag set.
4. C2. Delete `runAudioCaptureTest`, `AVAssetAudioCaptureTestHarness.swift`, `iosApp/run_audio_capture_test.swift`, and `deactivateAudioSession()`.
5. C5. One helper for the FFmpeg interrupt callback. No lifetime change.
6. C6. Replace the three deprecated calls. Confirm the warning list once an iOS build exists.
7. C7. Null-check the mpv log strings.

C4 splits are not in this list. Split a file only in the PR that is already changing it.

## Do not touch

These need a device, or they reopen teardown that just landed.

- B1. Moving every libmpv call onto one queue changes seek, subtitle style, and the event loop together.
- B2. A wrong session token drops audio for the next episode or for Picture in Picture.
- K1 and K2. Destroying from `deinit` races the main-thread disarm. Losing the waiters stalls the next core. Both are known.
- The wakeup box, `drawableSize` on the main thread, and the order inside `destroyDisarmedMpvCore` (`stop`, then detach the layer, then `mpv_terminate_destroy`). That order is documented at 1935–1940 because sealing the layer first wedges `stop`.
- C1 and C3 until they can be tried on a phone. The pill is the only tab bar in the morphed style.
- Bundle id.
- `PlayerSurfaceThreading` and the vo-thread transaction flush. The assert is Debug-only on purpose.

## What was not verified

- No iOS simulator and no compiler on this VM. The deprecation lines were not confirmed as warning text.
- `isRenderEffectSupported()` was not executed on iOS. The fallback brushes are what the app uses when it returns false.
- Compose string keys were not cross-checked. There is no iOS strings catalog to diff.
- Picture in Picture parking, route changes, and a real next-episode switch were not run. The audio-session race is from the call order, not from a captured log.
- No Instruments trace.
