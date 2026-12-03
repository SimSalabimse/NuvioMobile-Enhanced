import UIKit
import XCTest
@testable import Nuvio

/// Records layout that the vo-thread flush used to run off the main thread.
private final class LayoutThreadWatchView: UIView {
    private(set) var offMainLayoutCount = 0

    override func layoutSubviews() {
        if !Thread.isMainThread {
            offMainLayoutCount += 1
            return
        }
        super.layoutSubviews()
    }
}

final class PlayerSurfaceThreadingTests: XCTestCase {
    /// `vo` has to observe the size it just wrote. The attached layer is
    /// updated on the main thread, not by a commit on this queue.
    func testDrawableSizeFromABackgroundQueueIsVisibleBeforeReturning() {
        let layer = MetalLayer()
        layer.delegate = nil
        let done = expectation(description: "size")
        DispatchQueue.global(qos: .userInitiated).async {
            layer.drawableSize = CGSize(width: 32, height: 32)
            XCTAssertFalse(Thread.isMainThread)
            XCTAssertEqual(layer.drawableSize.width, 32)
            XCTAssertEqual(layer.drawableSize.height, 32)
            XCTAssertNil(layer.superlayer)
            XCTAssertFalse(layer.delegate is UIView)
            done.fulfill()
        }
        wait(for: [done], timeout: 2)
    }

    func testSealedLayerIgnoresVoThreadWrites() {
        let layer = MetalLayer()
        layer.delegate = nil
        let done = expectation(description: "sealed")
        DispatchQueue.main.async {
            layer.drawableSize = CGSize(width: 40, height: 24)
            layer.sealForVoThreadExit()
            DispatchQueue.global(qos: .userInitiated).async {
                XCTAssertFalse(Thread.isMainThread)
                layer.drawableSize = CGSize(width: 80, height: 60)
                XCTAssertNil(layer.nextDrawable())
                XCTAssertEqual(layer.drawableSize.width, 40)
                XCTAssertEqual(layer.drawableSize.height, 24)
                XCTAssertTrue(layer.refusesVoThreadLayerWork)
                done.fulfill()
            }
        }
        wait(for: [done], timeout: 3)
    }

    /// Hosts the layer the way the player does and lets a `vo`-named thread
    /// exit after `nextDrawable`. The UIKit assert
    /// `_AssertAutoLayoutOnAllowedThreadsOnly` aborts the process if that
    /// thread still has a transaction when it exits. Main Thread Checker
    /// reports the same hop.
    func testVoThreadCanExitWhileTheLayerIsHosted() {
        let done = expectation(description: "exited")
        var finished = false
        DispatchQueue.main.async {
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 120, height: 80))
            let host = UIView()
            host.translatesAutoresizingMaskIntoConstraints = false
            window.addSubview(host)
            NSLayoutConstraint.activate([
                host.leadingAnchor.constraint(equalTo: window.leadingAnchor),
                host.topAnchor.constraint(equalTo: window.topAnchor),
                host.widthAnchor.constraint(equalToConstant: 120),
                host.heightAnchor.constraint(equalToConstant: 80),
            ])
            window.makeKeyAndVisible()
            window.layoutIfNeeded()
            let layer = MetalLayer()
            layer.delegate = nil
            layer.actions = [
                "contents": NSNull(),
                "bounds": NSNull(),
                "position": NSNull(),
                "frame": NSNull(),
                "contentsScale": NSNull(),
            ]
            layer.frame = host.bounds
            host.layer.addSublayer(layer)
            host.setNeedsLayout()
            let thread = Thread {
                layer.drawableSize = CGSize(width: 64, height: 48)
                _ = layer.nextDrawable()
            }
            thread.name = "vo"
            thread.start()
            let deadline = Date().addingTimeInterval(3)
            while !thread.isFinished && Date() < deadline {
                RunLoop.current.run(until: Date().addingTimeInterval(0.01))
            }
            finished = thread.isFinished
            host.layoutIfNeeded()
            XCTAssertNotNil(host.window)
            done.fulfill()
        }
        wait(for: [done], timeout: 5)
        XCTAssertTrue(finished)
    }

    /// A sealed `nextDrawable` has to sleep and return. MoltenVK retries nil
    /// on `vo`; an instant return never gets back to mpv, and the teardown
    /// completion does not fire. One sealed call is that yield. The finish
    /// stands in for `teardownMpvCore`'s completion and has to run within a
    /// second.
    func testSealedNextDrawableYieldsSoTeardownCanFinish() {
        let layer = MetalLayer()
        let finished = expectation(description: "finish")
        DispatchQueue.main.async {
            layer.sealForVoThreadExit()
            let thread = Thread {
                let start = Date()
                XCTAssertNil(layer.nextDrawable())
                XCTAssertGreaterThanOrEqual(Date().timeIntervalSince(start), 0.015)
                // Still attached: a sealed call returns nil. Once the layer is
                // detached the call returns nil too, without asking Metal for
                // a drawable. That request blocks on a layer with no window.
                layer.markDetachedFromView()
                _ = layer.nextDrawable()
                finished.fulfill()
            }
            thread.name = "vo"
            thread.start()
        }
        wait(for: [finished], timeout: 1)
    }

    /// MoltenVK sets `drawableSize` on `vo` from `vkCreateSwapchainKHR`.
    /// At 94022468 that setter flushed a Core Animation transaction while
    /// the layer was still in the hosting view, so `layoutSubviews` ran on
    /// `vo` and Auto Layout aborted. The host has pending layout. This fails
    /// if that flush is still there.
    func testSwapchainResizeFromVoDoesNotLayOutTheHostOffMain() {
        let finished = expectation(description: "resize")
        DispatchQueue.main.async {
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 120, height: 80))
            let host = LayoutThreadWatchView()
            host.translatesAutoresizingMaskIntoConstraints = false
            window.addSubview(host)
            NSLayoutConstraint.activate([
                host.leadingAnchor.constraint(equalTo: window.leadingAnchor),
                host.topAnchor.constraint(equalTo: window.topAnchor),
                host.widthAnchor.constraint(equalToConstant: 120),
                host.heightAnchor.constraint(equalToConstant: 80),
            ])
            window.makeKeyAndVisible()
            window.layoutIfNeeded()
            let layer = MetalLayer()
            layer.delegate = nil
            layer.frame = host.bounds
            host.layer.addSublayer(layer)
            host.setNeedsLayout()
            // The size is cached for `vo` and applied on the main queue.
            // This block is already that queue, so spinning the run loop
            // here never runs the apply queued behind it. The check is the
            // next main-queue block, after the apply.
            let thread = Thread {
                layer.drawableSize = CGSize(width: 64, height: 48)
                XCTAssertFalse(Thread.isMainThread)
                XCTAssertEqual(layer.drawableSize.width, 64, accuracy: 0.5)
                XCTAssertEqual(layer.drawableSize.height, 48, accuracy: 0.5)
                DispatchQueue.main.async {
                    XCTAssertEqual(host.offMainLayoutCount, 0)
                    host.layoutIfNeeded()
                    XCTAssertEqual(host.offMainLayoutCount, 0)
                    XCTAssertEqual(layer.drawableSize.width, 64, accuracy: 0.5)
                    XCTAssertEqual(layer.drawableSize.height, 48, accuracy: 0.5)
                    XCTAssertTrue(Thread.isMainThread)
                    window.isHidden = true
                    finished.fulfill()
                }
            }
            thread.name = "vo"
            thread.start()
        }
        wait(for: [finished], timeout: 5)
    }

    func testViewMutationIsAllowedOnTheMainThread() {
        let done = expectation(description: "main")
        DispatchQueue.main.async {
            PlayerSurfaceThreading.assertMainThread()
            XCTAssertTrue(PlayerSurfaceThreading.isMainThread)
            done.fulfill()
        }
        wait(for: [done], timeout: 2)
    }

    /// `destroy()` drops the view controller before the audio-session hop
    /// returns to main. The core still has to be destroyed, and the wakeup
    /// context from that core has to be a no-op — including after the box
    /// that backed it has been released.
    func testDestroyDropsTheControllerBeforeTheCoreIsDestroyed() {
        let done = expectation(description: "core destroyed")
        DispatchQueue.main.async {
            let liveBefore = MPVPlayerViewController.liveMpvCoreCountForTests
            let destroyedBefore = MPVPlayerViewController.destroyedMpvCoreCountForTests
            let armedBefore = MPVPlayerViewController.armedWakeupCountForTests
            let deinitBefore = MPVPlayerViewController.playerDeinitCountForTests
            let liveDeinitBefore = MPVPlayerViewController.deinitWithLiveMpvCountForTests

            var bridge: MPVPlayerBridgeImpl? = MPVPlayerBridgeImpl()
            var host: UIViewController? = bridge?.createPlayerViewController()
            host?.loadViewIfNeeded()

            XCTAssertEqual(MPVPlayerViewController.liveMpvCoreCountForTests, liveBefore + 1)
            XCTAssertEqual(MPVPlayerViewController.armedWakeupCountForTests, armedBefore + 1)
            let wakeup = MPVPlayerViewController.lastWakeupContextForTests
            XCTAssertNotNil(wakeup)

            bridge?.destroy()
            bridge = nil
            host = nil

            // The controller is still in this turn's autorelease pool, so its
            // deinit lands on a later main-queue turn. The wakeup is cleared
            // before `destroy()` returns.
            XCTAssertEqual(MPVPlayerViewController.deinitWithLiveMpvCountForTests, liveDeinitBefore)
            XCTAssertEqual(MPVPlayerViewController.armedWakeupCountForTests, armedBefore)
            XCTAssertGreaterThanOrEqual(MPVPlayerViewController.liveMpvCoreCountForTests, liveBefore)

            let retired = MPVPlayerViewController.wakeupDeliveryCountForTests
            MPVPlayerViewController.invokeWakeupForTests(wakeup)
            XCTAssertEqual(MPVPlayerViewController.wakeupDeliveryCountForTests, retired)

            let deadline = Date().addingTimeInterval(15)
            func poll() {
                let destroyed = MPVPlayerViewController.destroyedMpvCoreCountForTests
                let live = MPVPlayerViewController.liveMpvCoreCountForTests
                let deinited = MPVPlayerViewController.playerDeinitCountForTests
                if deinited > deinitBefore + 1 {
                    XCTFail("player deinit count \(deinited), expected \(deinitBefore + 1)")
                    done.fulfill()
                    return
                }
                if destroyed >= destroyedBefore + 1 && live == liveBefore && deinited == deinitBefore + 1 {
                    let afterRelease = MPVPlayerViewController.wakeupDeliveryCountForTests
                    MPVPlayerViewController.invokeWakeupForTests(wakeup)
                    XCTAssertEqual(MPVPlayerViewController.wakeupDeliveryCountForTests, afterRelease)
                    XCTAssertEqual(MPVPlayerViewController.deinitWithLiveMpvCountForTests, liveDeinitBefore)
                    done.fulfill()
                    return
                }
                if Date() >= deadline {
                    XCTFail(
                        "mpv core was not destroyed " +
                        "(live=\(live) destroyed=\(destroyed) deinit=\(deinited) expectedDeinit=\(deinitBefore + 1))"
                    )
                    done.fulfill()
                    return
                }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.05, execute: poll)
            }
            poll()
        }
        wait(for: [done], timeout: 20)
    }

    func testCreateDestroyLoopLeavesNoMpvCore() {
        let done = expectation(description: "no leaked core")
        DispatchQueue.main.async {
            let liveBefore = MPVPlayerViewController.liveMpvCoreCountForTests
            let destroyedBefore = MPVPlayerViewController.destroyedMpvCoreCountForTests
            let rounds = 3
            func round(_ index: Int) {
                if index == rounds {
                    XCTAssertEqual(MPVPlayerViewController.liveMpvCoreCountForTests, liveBefore)
                    XCTAssertEqual(
                        MPVPlayerViewController.destroyedMpvCoreCountForTests,
                        destroyedBefore + rounds
                    )
                    done.fulfill()
                    return
                }
                let bridge = MPVPlayerBridgeImpl()
                let host = bridge.createPlayerViewController()
                host.loadViewIfNeeded()
                XCTAssertEqual(MPVPlayerViewController.liveMpvCoreCountForTests, liveBefore + 1)
                bridge.destroy()
                let target = destroyedBefore + index + 1
                let deadline = Date().addingTimeInterval(15)
                func poll() {
                    if MPVPlayerViewController.destroyedMpvCoreCountForTests >= target &&
                        MPVPlayerViewController.liveMpvCoreCountForTests == liveBefore {
                        round(index + 1)
                        return
                    }
                    if Date() >= deadline {
                        XCTFail(
                            "mpv core leaked on round \(index) " +
                            "(live=\(MPVPlayerViewController.liveMpvCoreCountForTests))"
                        )
                        done.fulfill()
                        return
                    }
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.05, execute: poll)
                }
                poll()
            }
            round(0)
        }
        wait(for: [done], timeout: 60)
    }
}
