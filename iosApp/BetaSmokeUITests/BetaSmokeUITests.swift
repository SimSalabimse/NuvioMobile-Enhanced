import UIKit
import XCTest

final class BetaSmokeUITests: XCTestCase {
    override func setUp() {
        super.setUp()
        continueAfterFailure = false
    }

    func testAppLaunchesHomeRendersAndSettingsOpens() {
        let app = XCUIApplication()
        // A fresh install opens the account screen. "Continue Without Account" sits in a
        // Compose scroll view whose accessibility frame is off-screen, so a tap never leaves
        // it. Debug binaries honour this argument, open Home, and release the tab bar.
        // Release launches ignore it.
        app.launchArguments = ["-uiTestSkipOnboarding"]
        app.launch()

        let home = app.buttons["nuvio-tab-Home"]
        XCTAssertTrue(
            home.waitForExistence(timeout: 45),
            "Home did not render. Visible buttons: \(visibleButtons(app))"
        )

        let settings = app.buttons["nuvio-tab-Settings"]
        XCTAssertTrue(
            settings.waitForExistence(timeout: 15),
            "Settings tab was not on screen. Visible buttons: \(visibleButtons(app))"
        )
        if settings.isHittable {
            settings.tap()
        } else {
            settings.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }

        let opened = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "isSelected == true"),
            object: settings
        )
        XCTAssertEqual(
            XCTWaiter().wait(for: [opened], timeout: 15),
            .completed,
            "Settings did not open. \(describe(settings)) \(describeGate(app))"
        )
    }

    /// Episode 1 is a remote URL. Episode 2 is a downloaded file. Tapping the
    /// card takes the non-handoff teardown. The process has to still be alive
    /// on episode 2. A crash here is the vo-thread Auto Layout abort.
    func testStreamedEpisodeOpensTheDownloadedNextEpisode() {
        let app = XCUIApplication()
        app.launchArguments = ["-uiTestSkipOnboarding", "-NuvioUiFixture", "next-episode-download"]
        app.launch()

        let episode1 = identified(app, "player-episode-1")
        XCTAssertTrue(
            episode1.waitForExistence(timeout: 45),
            "Episode 1 did not open. Visible buttons: \(visibleButtons(app))"
        )

        let card = identified(app, "next-episode-card")
        XCTAssertTrue(
            card.waitForExistence(timeout: 90),
            "Next-episode card did not appear. Visible buttons: \(visibleButtons(app))"
        )
        // `vo` used to spin on a nil drawable after the seal, so
        // mpv_terminate_destroy never finished and episode 2 stayed black.
        // The app writes start and finish times when teardown joins `vo`.
        let teardownBefore = UIPasteboard.general.string ?? ""
        let tappedAt = Date()
        if card.isHittable {
            card.tap()
        } else {
            card.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }
        let tapReturnedAfter = Date().timeIntervalSince(tappedAt)
        let deadline = Date().addingTimeInterval(15)
        var teardown = ""
        while Date() < deadline {
            let pasted = UIPasteboard.general.string ?? ""
            if pasted != teardownBefore, pasted.hasPrefix("player-teardown|") {
                teardown = pasted
                break
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.05))
        }
        if teardown.isEmpty {
            let marker = app.descendants(matching: .any).matching(
                NSPredicate(format: "identifier BEGINSWITH 'player-teardown|'")
            ).firstMatch
            if marker.waitForExistence(timeout: 5), marker.identifier.hasPrefix("player-teardown|") {
                teardown = marker.identifier
            }
        }
        XCTAssertFalse(
            teardown.isEmpty,
            "Player teardown did not finish within 15s after tap() returned " +
                "(\(String(format: "%.2f", tapReturnedAfter))s, including the idle wait). " +
                "Pasteboard was \(UIPasteboard.general.string ?? "nil")"
        )
        let pieces = teardown.split(separator: "|")
        XCTAssertEqual(pieces.count, 4, "Unexpected teardown marker \(teardown)")
        let started = Double(pieces[2]) ?? 0
        let finished = Double(pieces[3]) ?? 0
        let elapsed = finished - started
        XCTAssertLessThan(
            elapsed,
            1.5,
            "Player teardown took \(elapsed)s. Finish has to run within about a second of the seal"
        )

        let episode2 = identified(app, "player-episode-2")
        XCTAssertTrue(
            episode2.waitForExistence(timeout: 30),
            "Episode 2 did not start. The player may have aborted on the vo thread. \(visibleButtons(app))"
        )
        XCTAssertTrue(app.state == .runningForeground, "App was not running after the switch")
    }

    private func identified(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        let button = app.buttons[identifier]
        if button.exists { return button }
        let other = app.otherElements[identifier]
        if other.exists { return other }
        return app.descendants(matching: .any)[identifier]
    }

    private func describe(_ element: XCUIElement) -> String {
        let frame = element.frame
        let value = element.value as? String ?? ""
        return "hittable=\(element.isHittable) selected=\(element.isSelected) value=\(value) frame=(\(frame.minX),\(frame.minY) \(frame.width)x\(frame.height))"
    }

    private func describeGate(_ app: XCUIApplication) -> String {
        let gate = app.otherElements["nuvio-app-gate"]
        let frame = gate.frame
        return "gateExists=\(gate.exists) gateHittable=\(gate.isHittable) gateFrame=(\(frame.minX),\(frame.minY) \(frame.width)x\(frame.height))"
    }

    private func visibleButtons(_ app: XCUIApplication) -> String {
        app.buttons.allElementsBoundByIndex.prefix(16).map { button in
            let label = button.label.isEmpty ? "(unlabeled)" : button.label
            return button.identifier.isEmpty ? label : "\(label)#\(button.identifier)"
        }.joined(separator: ", ")
    }
}
