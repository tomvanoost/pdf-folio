import XCTest

/// Walks through the app like a person would and keeps a picture of every screen.
final class Walkthrough: XCTestCase {
    let app = XCUIApplication()

    private func shot(_ n: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot()); a.name = n; a.lifetime = .keepAlways; add(a)
    }
    /// On a failure: a picture and everything on the screen, in the log.
    override func record(_ issue: XCTIssue) {
        shot("99-failed-" + name.filter(\.isLetter))
        print("SCREEN \(app.debugDescription)")
        super.record(issue)
    }
    private func open(_ extra: [String] = []) {
        continueAfterFailure = false
        app.launchArguments = ["-demo", "YES"] + extra
        app.launch()
        XCTAssertTrue(app.staticTexts["Library"].waitForExistence(timeout: 20))
    }
    private var firstPdf: XCUIElement { app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'The Lighthouse'")).firstMatch }

    func testLibraryAndReader() {
        open()
        XCTAssertTrue(firstPdf.waitForExistence(timeout: 10)); sleep(2); shot("01-library")
        firstPdf.tap(); sleep(3); shot("02-reader")
        app.swipeLeft(); sleep(2); shot("03-reader-next-page")
        XCTAssertTrue(app.staticTexts["2 of 5"].exists)
        app.buttons["More"].firstMatch.tap(); sleep(1); shot("04-reader-menu")
        app.buttons["Contents & Pages"].tap(); sleep(3); shot("05-contents")
        app.buttons["Done"].firstMatch.tap(); sleep(1)
        app.buttons["Read Aloud"].tap(); sleep(3); shot("06-read-aloud")
        app.buttons["Stop"].tap()
        XCUIDevice.shared.orientation = .landscapeLeft; sleep(3); shot("07-landscape-two-pages")
        XCUIDevice.shared.orientation = .portrait; sleep(2)
        app.navigationBars.buttons.element(boundBy: 0).tap(); sleep(2); shot("08-continue-reading")
    }

    func testEditor() {
        open()
        firstPdf.tap(); sleep(2)
        app.buttons["Edit"].firstMatch.tap(); sleep(3); shot("10-editor")
        let canvas = app.descendants(matching: .any)["canvas"].firstMatch
        XCTAssertTrue(canvas.waitForExistence(timeout: 5))
        app.buttons["Add text"].tap()
        canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.35, dy: 0.7)).tap()
        XCTAssertTrue(app.navigationBars["Text"].waitForExistence(timeout: 8))
        // The simulator can act as if a hardware keyboard is attached, so look at the focus and not at the on-screen keyboard.
        let box = app.textViews["typing"]
        XCTAssertTrue(box.waitForExistence(timeout: 8))
        let focused = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasKeyboardFocus == true"), object: box)
        let opened = XCTWaiter.wait(for: [focused], timeout: 10) == .completed
        if !opened { box.tap(); sleep(2) }
        app.typeText("My own note")
        XCTAssertEqual(box.value as? String, "My own note"); shot("11-text")
        app.buttons["Done"].firstMatch.tap(); sleep(1); shot("12-text-placed")
        app.buttons["Draw"].tap()
        canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.3, dy: 0.8)).press(forDuration: 0.05, thenDragTo: canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.7, dy: 0.85)))
        app.buttons["Edit text"].tap(); sleep(1); shot("13-edit-text")
        app.buttons["Save"].tap(); sleep(3); shot("14-saved")
        XCTAssertTrue(app.buttons["Edit"].firstMatch.exists)
        XCTAssertTrue(opened, "The text box has to take the focus by itself")
    }

    func testSheets() {
        open()
        app.buttons["Settings"].tap(); sleep(1); shot("20-settings"); app.buttons["Done"].tap()
        app.buttons["Find in all PDFs"].tap(); sleep(1); app.typeText("storm"); sleep(3); shot("21-search")
        app.buttons.matching(NSPredicate(format: "label ==[c] 'cancel' OR label ==[c] 'close'")).firstMatch.tap(); sleep(2)
        app.buttons["add"].firstMatch.tap(); sleep(1); shot("22-new-pdf")
        app.descendants(matching: .any).matching(NSPredicate(format: "label == 'Generate with AI'")).firstMatch.tap()
        app.buttons["Create"].tap(); sleep(4); shot("23-ai-chat")
    }

    func testDark() {
        open(["-dark", "YES", "-theme", "night"])
        sleep(2); shot("30-dark-library"); firstPdf.tap(); sleep(3); shot("31-night-reader")
    }
}
