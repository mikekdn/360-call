import XCTest

/// Walks through the app against a private copy of the server on the same Mac, taking a picture of
/// each screen. Never point it at a real room. TOUR_SERVER and TOUR_PASSWORD say where that copy is
/// (localhost:8080 and no password, if they are not set).
final class Tour: XCTestCase {
    private let app = XCUIApplication()
    private let phone = XCUIApplication(bundleIdentifier: "com.apple.springboard")

    override func setUp() { continueAfterFailure = true }

    private func picture(_ name: String) {
        let kept = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        kept.name = name
        kept.lifetime = .keepAlways
        add(kept)
    }

    private func wait(_ seconds: Double) { _ = XCTWaiter.wait(for: [expectation(description: "time")], timeout: seconds) }

    /// Answers iOS's own question, if there is one.
    private func allow() {
        for label in ["Allow", "OK", "Allow While Using App"] {
            let button = phone.alerts.buttons[label]
            if button.waitForExistence(timeout: 3) { return button.tap() }
        }
    }

    private func press(_ label: String, file: StaticString = #filePath, line: UInt = #line) {
        let button = app.buttons[label].firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 8), "no button: \(label)", file: file, line: line)
        if button.exists { button.tap() }
    }

    /// Taps a box until it takes the typing.
    private func type(_ text: String, into box: XCUIElement) {
        XCTAssertTrue(box.waitForExistence(timeout: 8), "no box for: \(text)")
        for _ in 0..<4 {
            box.tap()
            wait(0.7)
            if app.keyboards.firstMatch.exists, box.value(forKey: "hasKeyboardFocus") as? Bool == true { return box.typeText(text) }
        }
        picture("could not type \(text)")
        XCTFail("the box never took the typing: \(text)")
    }

    func testTour() {
        app.launch()
        picture("01 no rooms")
        press("Join a room")
        press("Type its name and password")
        let given = ProcessInfo.processInfo.environment
        type(given["TOUR_SERVER"] ?? "localhost:8080", into: app.textFields.element(boundBy: 0))
        type("x6", into: app.textFields.element(boundBy: 1))
        if let password = given["TOUR_PASSWORD"] { type(password, into: app.secureTextFields.firstMatch) }
        picture("02 join card")
        press("Join room")
        XCTAssertTrue(app.staticTexts["What is your name?"].waitForExistence(timeout: 10), "was not let into the room")
        wait(1)
        type("Tester", into: app.textFields["Your name"])
        picture("03 name card")
        press("Save")
        allow()
        wait(1)
        picture("04 chat")

        type("Hello from the iPhone", into: app.textFields["Message"])
        picture("05 typing")
        press("Send")
        XCTAssertTrue(app.staticTexts["Hello from the iPhone"].waitForExistence(timeout: 8), "the message did not come back")
        XCTAssertTrue(app.staticTexts["Hello from the computer"].waitForExistence(timeout: 8), "the other person's message is not there")
        wait(1)
        picture("06 sent")
        app.staticTexts["Hello from the computer"].firstMatch.press(forDuration: 1)
        wait(1)
        picture("07 message menu")
        press("Reply")
        wait(1)
        picture("08 replying")
        press("Stop replying")
        // A picture's menu opens too, though a tap opens the picture.
        let photo = app.descendants(matching: .any)["grid.png"].firstMatch
        if photo.waitForExistence(timeout: 5) {
            photo.press(forDuration: 1)
            wait(1)
            XCTAssertTrue(app.buttons["Save"].exists, "holding a picture opened no menu")
            picture("09 picture menu")
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.12)).tap()
            wait(1)
        } else { XCTFail("no picture in the chat") }
        press("Join the call with voice")
        allow()
        wait(8)
        picture("10 call")
        let screen = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        screen.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.5)))
        wait(1)
        picture("11 looked right")
        screen.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.75)))
        wait(1)
        picture("12 looked up")
        XCUIDevice.shared.orientation = .landscapeLeft
        wait(2)
        picture("13 on its side")
        XCUIDevice.shared.orientation = .portrait
        wait(2)
        screen.tap()
        press("Chat")
        wait(2)
        picture("14 chat beside the call")
        press("Close the chat")
        wait(1)
        screen.tap()
        press("End call")
        wait(2)
        picture("15 after the call")
        press("Back to the list of rooms")
        wait(2)
        picture("16 rooms")
    }
}
