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
        // Pasteboard and Darwin never reached this process. The app puts the
        // same stage line on a window subview, `nuvio-teardown-stage`.
        let tappedAt = Date()
        if card.isHittable {
            card.tap()
        } else {
            card.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }
        let tapReturnedAfter = Date().timeIntervalSince(tappedAt)
        let deadline = Date().addingTimeInterval(15)
        var stage = ""
        var finishedAt: Date?
        while Date() < deadline && finishedAt == nil {
            stage = teardownStage(app)
            if let stamp = finishStamp(in: stage), stamp >= tappedAt.timeIntervalSince1970 {
                finishedAt = Date(timeIntervalSince1970: stamp)
                break
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        let episode2 = identified(app, "player-episode-2")
        let episode2Shown = episode2.waitForExistence(timeout: 30)
        let episode2After = Date().timeIntervalSince(tappedAt) - tapReturnedAfter
        if let finishedAt {
            let afterReturn = finishedAt.timeIntervalSince(tappedAt) - tapReturnedAfter
            XCTAssertLessThan(
                afterReturn,
                1.5,
                "Finish was \(String(format: "%.2f", afterReturn))s after tap() returned " +
                    "(tap itself \(String(format: "%.2f", tapReturnedAfter))s). Stage: \(stage)"
            )
        } else {
            XCTFail(
                "Player teardown did not finish within 15s after tap() returned " +
                    "(\(String(format: "%.2f", tapReturnedAfter))s, including the idle wait). " +
                    "Episode 2 \(episode2Shown ? "shown" : "missing") at " +
                    "\(String(format: "%.2f", episode2After))s. Stage: \(stage.isEmpty ? "(empty)" : stage)"
            )
            return
        }
        XCTAssertTrue(
            episode2Shown,
            "Episode 2 did not start. The player may have aborted on the vo thread. \(visibleButtons(app))"
        )
        XCTAssertTrue(app.state == .runningForeground, "App was not running after the switch")
    }

    private func teardownStage(_ app: XCUIApplication) -> String {
        let marker = identified(app, "nuvio-teardown-stage")
        if marker.exists {
            return "\(marker.label) \(marker.value as? String ?? "")"
        }
        let gate = app.otherElements["nuvio-app-gate"]
        if gate.exists {
            return "gate \(gate.label) \(gate.value as? String ?? "")"
        }
        return "marker-missing"
    }

    private func finishStamp(in log: String) -> TimeInterval? {
        for line in log.split(separator: "\n") {
            let parts = line.split(separator: " ")
            guard parts.count >= 3, parts[0] == "NUVIO_TEARDOWN", parts[2] == "finish" else { continue }
            return TimeInterval(parts[1])
        }
        return nil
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
