import XCTest

/// Walks the app's main screens and saves a screenshot of each, so the look can be checked
/// without a device (scripts/screen-tour.sh, the "Screens" workflow). Needs the network.
///
/// Every shot is attached to the test result, and written as a PNG to `SHOT_DIR` when the runner
/// is given one (xcodebuild passes `TEST_RUNNER_SHOT_DIR` on as `SHOT_DIR`). A step that can't be
/// reached is skipped, not failed, so one missing button doesn't cost the rest of the tour.
final class ScreenTourUITests: XCTestCase {
    private var app: XCUIApplication!
    private var count = 0

    override func setUp() {
        super.setUp()
        continueAfterFailure = true
        app = XCUIApplication()
        let env = ProcessInfo.processInfo.environment
        let language = env["SHOT_LANGUAGE"] ?? "zh-Hant"
        let locale = env["SHOT_LOCALE"] ?? "zh_TW"
        app.launchArguments = ["-uitesting", "-AppleLanguages", "(\(language))", "-AppleLocale", locale]
        app.launch()
    }

    override func tearDown() {
        app.terminate()
        super.tearDown()
    }

    func testTour() {
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30))
        settle(10) // the Home feed comes from the network
        shot("home")
        app.swipeUp()
        settle(2)
        shot("home-scrolled")
        app.swipeDown()
        app.swipeDown()

        if openTab(1, label: "探索") {
            settle(8)
            shot("explore")
        }
        if openTab(2, label: "資料庫") {
            settle(4)
            shot("library")
        }
        guard openTab(3, label: "搜尋") else { return }
        settle(2)
        shot("search")

        let field = app.textFields["search.field"]
        guard field.waitForExistence(timeout: 10) else { return }
        field.tap()
        field.typeText("周杰倫\n")
        settle(8)
        shot("search-results")

        let song = element("songRow")
        guard song.waitForExistence(timeout: 30) else { return }
        song.tap()
        let mini = element("miniPlayer")
        guard mini.waitForExistence(timeout: 30) else { return }
        settle(6)
        shot("mini-player")

        mini.tap()
        guard element("screen.nowPlaying").waitForExistence(timeout: 15)
            || app.buttons["nowPlaying.playPause"].waitForExistence(timeout: 5) else { return }
        settle(6)
        shot("now-playing")
        settle(12)
        shot("now-playing-later")

        if tapIfPresent("nowPlaying.lyrics") {
            settle(6)
            shot("lyrics")
            if tapIfPresent("lyrics.translate") {
                settle(10)
                shot("lyrics-translated")
            }
            _ = tapIfPresent("nowPlaying.lyrics")
            settle(2)
        }
        if tapIfPresent("nowPlaying.queue") {
            settle(4)
            shot("queue")
            _ = tapIfPresent("nowPlaying.queue")
            settle(2)
        }
        if tapIfPresent("nowPlaying.more") {
            settle(2)
            shot("now-playing-menu")
            app.tap() // dismiss
            settle(1)
        }
        if !tapIfPresent("nowPlaying.close") {
            app.swipeDown(velocity: .fast)
        }
        settle(2)

        if let url = URL(string: "bitchord://settings") {
            app.open(url)
            settle(4)
            shot("settings")
            for page in 1...6 {
                app.swipeUp()
                settle(1)
                shot("settings-\(page)")
            }
        }
    }

    // MARK: - Helpers

    /// Opens a tab by position (the iPhone tab bar) or by its title (iPad's top tab bar).
    private func openTab(_ index: Int, label: String) -> Bool {
        let bar = app.tabBars.buttons
        if bar.count > index {
            bar.element(boundBy: index).tap()
            return true
        }
        for query in [app.buttons, app.staticTexts, app.otherElements] {
            let byLabel = query[label]
            if byLabel.waitForExistence(timeout: 3), byLabel.isHittable {
                byLabel.tap()
                return true
            }
        }
        shot("missing-tab-\(index)")
        return false
    }

    private func element(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func tapIfPresent(_ identifier: String) -> Bool {
        let target = element(identifier)
        guard target.waitForExistence(timeout: 5), target.isHittable else { return false }
        target.tap()
        return true
    }

    private func settle(_ seconds: TimeInterval) {
        Thread.sleep(forTimeInterval: seconds)
    }

    private func shot(_ name: String) {
        count += 1
        let file = String(format: "%02d-%@", count, name)
        let screenshot = XCUIScreen.main.screenshot()
        let attachment = XCTAttachment(screenshot: screenshot)
        attachment.name = file
        attachment.lifetime = .keepAlways
        add(attachment)
        guard let dir = ProcessInfo.processInfo.environment["SHOT_DIR"], !dir.isEmpty else { return }
        let folder = URL(fileURLWithPath: dir, isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try? screenshot.pngRepresentation.write(to: folder.appendingPathComponent(file + ".png"))
    }
}
