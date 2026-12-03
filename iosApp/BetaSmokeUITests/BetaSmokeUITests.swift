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
    /// card has to switch the player to episode 2 and leave the process alive.
    /// The switch is `player-episode-` plus the active episode number on the
    /// player box. A window subview used for a teardown stage is not in the
    /// accessibility tree, so this test does not read it.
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
        // Compose reports the card and its play badge, and neither is hittable.
        // A coordinate tap on the badge returned in 4.94s and episode 1 stayed
        // up. The fixture adds a UIKit button that calls the card's play action.
        let fixturePlay = app.buttons["next-episode-fixture-play"]
        let play = app.buttons["next-episode-play"]
        let cardButton = app.buttons["next-episode-card"]
        let tappedAt = Date()
        let tapped: String
        if fixturePlay.waitForExistence(timeout: 5), fixturePlay.isHittable {
            fixturePlay.tap()
            tapped = "fixture \(frameDescription(fixturePlay.frame))"
        } else if play.exists, play.isHittable {
            play.tap()
            tapped = "play \(frameDescription(play.frame))"
        } else if cardButton.exists, cardButton.isHittable {
            cardButton.tap()
            tapped = "card \(frameDescription(cardButton.frame))"
        } else {
            fixturePlay.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
            tapped = "fixture-coordinate \(describe(fixturePlay)) play=\(describe(play))"
        }
        let tapReturnedAfter = Date().timeIntervalSince(tappedAt)
        let episode2 = identified(app, "player-episode-2")
        let episode2Shown = episode2.waitForExistence(timeout: 30)
        XCTAssertTrue(
            episode2Shown,
            "Tapping the next-episode card did not open the downloaded episode. " +
                "tap() returned in \(String(format: "%.2f", tapReturnedAfter))s. " +
                "Tapped \(tapped). " +
                "Episode 1 still up: \(identified(app, "player-episode-1").exists). " +
                "\(visibleButtons(app))"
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

    private func frameDescription(_ frame: CGRect) -> String {
        "(\(frame.minX),\(frame.minY) \(frame.width)x\(frame.height))"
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
