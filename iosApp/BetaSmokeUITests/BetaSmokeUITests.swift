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
        // The episode title is a static text inside the clickable row. A tap
        // on that text does not run the row's click. The card button owns the
        // click. When XCTest says that button is not hittable, the same point
        // is sent to the window so the hit test reaches the row.
        let title = onScreenText(app, "S1 E2 • Episode 2")
            ?? onScreenText(app, "Next Episode")
        let cardButton = app.buttons["next-episode-card"]
        let tappedAt = Date()
        let tapped: String
        if cardButton.exists && cardButton.isHittable {
            cardButton.tap()
            tapped = "button \(frameDescription(cardButton.frame))"
        } else if let title {
            tapWindow(app, title.frame)
            tapped = "window \(title.label) \(frameDescription(title.frame))"
        } else if cardButton.exists {
            tapWindow(app, cardButton.frame)
            tapped = "window button \(frameDescription(cardButton.frame))"
        } else {
            tapWindow(app, card.frame)
            tapped = "window card \(frameDescription(card.frame))"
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

    /// One static text with this label. A query that matches the player title
    /// and the card throws if it is read as a single element. The card is the
    /// lower of the tight frames.
    private func onScreenText(_ app: XCUIApplication, _ label: String) -> XCUIElement? {
        let query = app.staticTexts.matching(NSPredicate(format: "label == %@", label))
        let count = query.count
        var best: XCUIElement?
        var bestMaxY: CGFloat = -1
        for index in 0..<count {
            let element = query.element(boundBy: index)
            let frame = element.frame
            guard frame.width > 1, frame.height > 1, frame.width < 500, frame.height < 80 else { continue }
            if frame.maxY > bestMaxY {
                bestMaxY = frame.maxY
                best = element
            }
        }
        return best
    }

    private func tapWindow(_ app: XCUIApplication, _ frame: CGRect) {
        let screen = app.frame
        guard screen.width > 1, screen.height > 1, frame.width > 1, frame.height > 1 else { return }
        let dx = min(max(frame.midX / screen.width, 0), 1)
        let dy = min(max(frame.midY / screen.height, 0), 1)
        app.coordinate(withNormalizedOffset: CGVector(dx: dx, dy: dy)).tap()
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
