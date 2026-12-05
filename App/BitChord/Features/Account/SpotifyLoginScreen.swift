import BitChordCore
import InnerTube
import SwiftUI
import WebKit

/// In-app Spotify sign-in (ports Android BitChord+ auth/SpotifyLoginScreen.kt). The real
/// accounts.spotify.com page handles the login — passwords, codes, Google/Apple/Facebook — and once
/// it lands on open.spotify.com the `sp_dc` cookie is lifted out of the web view's jar, once. That
/// cookie is what Spotify Canvas (animated covers) needs; it goes to the Keychain and is only sent
/// to Spotify.
struct SpotifyLoginScreen: View {
    @Environment(AppSettings.self) private var settings
    @Environment(\.dismiss) private var dismiss
    @State private var controller = SpotifyLoginWebController()

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 4) {
                Button {
                    dismiss()
                } label: {
                    Image(systemName: AppSymbol.close)
                        .font(.body.weight(.semibold))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .foregroundStyle(.primary)
                .accessibilityLabel(L10n.close)
                Text(L10n.spotifySignIn)
                    .font(AppTheme.Typeface.title)
                    .accessibilityAddTraits(.isHeader)
                Spacer()
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(.bar)
            SpotifyLoginWebView(controller: controller)
                .ignoresSafeArea(edges: .bottom)
                // Hidden once the cookie is in hand, so the web player it landed on doesn't flash up.
                .opacity(controller.captured ? 0 : 1)
        }
        .background(Color(red: 0x12 / 255, green: 0x12 / 255, blue: 0x12 / 255))
        .onAppear {
            controller.onConnected = { cookie in
                settings.spotifySpdcToken = cookie
                // Animated covers are what the sign-in is for.
                settings.animatedCanvas = true
                dismiss()
            }
            controller.start()
        }
        .onDisappear { controller.stop() }
    }
}

enum SpotifyLogin {
    static let loginURL = URL(string: "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F")!

    /// Spotify's own pages and the identity providers its sign-in hands off to; anything else is
    /// not part of logging in.
    static let loginHostSuffixes = ["spotify.com", "scdn.co", "spotifycdn.com", "google.com", "gstatic.com",
                                    "googleusercontent.com", "facebook.com", "fbcdn.net", "apple.com", "recaptcha.net"]

    static func isLoginHost(_ url: URL?) -> Bool {
        guard let url, url.scheme == "https", let host = url.host?.lowercased() else { return false }
        return loginHostSuffixes.contains { host == $0 || host.hasSuffix("." + $0) }
    }

    static func landedOnPlayer(_ url: URL?) -> Bool {
        url?.host?.lowercased() == "open.spotify.com"
    }

    /// Signs the web views out of Spotify: forgetting the stored cookie alone would let the jar sign
    /// the next "Sign in" straight back in. Only Spotify's records go — the same store holds the
    /// YouTube Music sign-in.
    @MainActor
    static func clearWebSession() async {
        let store = WKWebsiteDataStore.default()
        let records = await store.dataRecords(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes())
        let spotify = records.filter { $0.displayName.lowercased().contains("spotify") }
        await store.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), for: spotify)
        let cookies = await store.httpCookieStore.allCookies()
        for cookie in cookies where cookie.domain.lowercased().hasSuffix("spotify.com") {
            await store.httpCookieStore.deleteCookie(cookie)
        }
    }
}

@MainActor
@Observable
final class SpotifyLoginWebController: NSObject, WKNavigationDelegate {
    let webView: WKWebView
    private(set) var captured = false
    @ObservationIgnored var onConnected: ((String) -> Void)?
    @ObservationIgnored private var started = false
    @ObservationIgnored private var urlObservation: NSKeyValueObservation?

    override init() {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        // Present as Safari: a bare WKWebView agent has no `Version/… Safari/…` and gets the
        // unsupported-browser page.
        configuration.applicationNameForUserAgent = YouTubeWebLogin.safariApplicationName
        webView = WKWebView(frame: .zero, configuration: configuration)
        super.init()
        webView.navigationDelegate = self
        // The player routes itself with pushState, which no navigation callback sees.
        urlObservation = webView.observe(\.url, options: [.new]) { [weak self] view, _ in
            let url = view.url
            Task { @MainActor in self?.check(url) }
        }
    }

    func start() {
        guard !started else { return }
        started = true
        webView.load(URLRequest(url: SpotifyLogin.loginURL))
    }

    func stop() {
        webView.pauseAllMediaPlayback()
        webView.stopLoading()
    }

    private func check(_ url: URL?) {
        guard !captured, SpotifyLogin.landedOnPlayer(url) else { return }
        Task { await readCookie() }
    }

    private func readCookie() async {
        let cookies = await webView.configuration.websiteDataStore.httpCookieStore.allCookies()
        guard !captured,
              let value = cookies.first(where: { $0.name == "sp_dc" && $0.domain.lowercased().hasSuffix("spotify.com") })?.value,
              !value.isEmpty
        else { return }
        captured = true
        await webView.pauseAllMediaPlayback()
        onConnected?(value)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        check(webView.url)
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        // Sub-frames (captcha, identity widgets) load whatever they need; top-level pages stay
        // inside the sign-in flow.
        guard navigationAction.targetFrame?.isMainFrame == true else { return decisionHandler(.allow) }
        decisionHandler(SpotifyLogin.isLoginHost(navigationAction.request.url) ? .allow : .cancel)
    }
}

struct SpotifyLoginWebView: UIViewRepresentable {
    let controller: SpotifyLoginWebController

    func makeUIView(context: Context) -> WKWebView {
        let webView = controller.webView
        webView.allowsBackForwardNavigationGestures = true
        webView.isOpaque = false
        webView.backgroundColor = UIColor(red: 0x12 / 255, green: 0x12 / 255, blue: 0x12 / 255, alpha: 1)
        return webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
