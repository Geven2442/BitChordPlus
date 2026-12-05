import Foundation
import Observation
import UIKit

/// BitChord+ iOS update check: reads the SideStore/AltStore source the build workflow publishes
/// (`apps.json` on the `ios-builds` branch) and offers a newer build. A sideloaded app cannot
/// replace itself, so "update" means: one tap in SideStore when it is installed, otherwise the IPA
/// download for Sideloadly.
@MainActor
@Observable
final class IOSUpdateChecker {
    static let shared = IOSUpdateChecker()

    static let sourceURL = URL(string: "https://raw.githubusercontent.com/Geven2442/BitChordPlus/ios-builds/apps.json")!
    static let ipaURL = URL(string: "https://github.com/Geven2442/BitChordPlus/raw/ios-builds/BitChordPlus-iOS.ipa")!
    static let releaseURL = URL(string: "https://github.com/Geven2442/BitChordPlus/releases/tag/ios-latest")!
    private static let dismissedKey = "ios_update_dismissed_build"

    struct Available: Equatable, Identifiable {
        let version: String
        let build: Int
        var id: Int { build }
    }

    /// A newer build than this one, set by ``check(force:)``; the root view shows it as an alert.
    var offer: Available?
    /// The last manual check's answer, for the Settings row.
    private(set) var lastResult: String?
    private(set) var checking = false

    static var currentBuild: Int {
        Int(Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "") ?? 0
    }

    static var currentVersion: String {
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "?"
        return "\(version) (\(currentBuild))"
    }

    /// `force` comes from the Settings row: it ignores "Later" and reports "up to date".
    func check(force: Bool = false) async {
        guard !checking else { return }
        checking = true
        defer { checking = false }
        var request = URLRequest(url: Self.sourceURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        request.setValue("BitChordPlus-iOS", forHTTPHeaderField: "User-Agent")
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let latest = Self.parse(data)
        else {
            if force { lastResult = L10n.updateCheckFailed }
            return
        }
        if latest.build > Self.currentBuild {
            let dismissed = UserDefaults.standard.integer(forKey: Self.dismissedKey)
            if force || latest.build > dismissed { offer = latest }
            if force { lastResult = L10n.iosUpdateAvailable(latest.version) }
        } else if force {
            lastResult = L10n.updateUpToDate
        }
    }

    func later() {
        if let offer { UserDefaults.standard.set(offer.build, forKey: Self.dismissedKey) }
        offer = nil
    }

    /// SideStore updates in place when it is installed and has this source; otherwise the IPA is
    /// downloaded for Sideloadly.
    func update() {
        offer = nil
        let encoded = Self.sourceURL.absoluteString.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? ""
        if let sidestore = URL(string: "sidestore://source?url=\(encoded)") {
            UIApplication.shared.open(sidestore, options: [:]) { opened in
                if !opened { UIApplication.shared.open(Self.ipaURL) }
            }
        } else {
            UIApplication.shared.open(Self.ipaURL)
        }
    }

    func download() {
        offer = nil
        UIApplication.shared.open(Self.ipaURL)
    }

    static func parse(_ data: Data) -> Available? {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let app = (root["apps"] as? [[String: Any]])?.first,
              let version = (app["versions"] as? [[String: Any]])?.first,
              let build = Int(version["buildVersion"] as? String ?? "")
        else { return nil }
        return Available(version: version["version"] as? String ?? "\(build)", build: build)
    }
}
