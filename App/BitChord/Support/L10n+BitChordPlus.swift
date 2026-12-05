import Foundation

// Strings the BitChord+ fork added on iOS (Spotify sign-in, AI lyric translation).
extension L10n {
    static var spotifySignIn: String { tr("spotify_sign_in") }
    static var spotifySignInSubtitle: String { tr("spotify_sign_in_subtitle") }
    static var spotifyConnected: String { tr("spotify_connected") }
    static var spotifyDisconnect: String { tr("spotify_disconnect") }
    static var spotifyFooter: String { tr("spotify_footer") }
    static var llmTranslation: String { tr("llm_translation") }
    static var llmProvider: String { tr("llm_provider") }
    static var llmOff: String { tr("llm_off") }
    static var llmGemini: String { tr("llm_gemini") }
    static var llmOpenAI: String { tr("llm_openai") }
    static var llmClaude: String { tr("llm_claude") }
    static var llmApiKey: String { tr("llm_api_key") }
    static var llmKeySet: String { tr("llm_key_set") }
    static var llmKeyNotSet: String { tr("llm_key_not_set") }
    static var llmModel: String { tr("llm_model") }
    static var llmBaseUrl: String { tr("llm_base_url") }
    static var llmFooter: String { tr("llm_footer") }
}

extension L10n {
    static var contentPreferences: String { tr("content_preferences") }
    static var hideRecents: String { tr("hide_recents") }
    static var hideRecentsSubtitle: String { tr("hide_recents_subtitle") }
    static var showTotalDuration: String { tr("show_total_duration") }
    static var showTotalDurationSubtitle: String { tr("show_total_duration_subtitle") }
}
