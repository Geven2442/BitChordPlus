import BitChordCore
import Foundation
import os

/// Translates a whole song with an online language model the person has a key for (Android
/// BitChord+: `LlmTranslator.kt`). The key stays on this device and goes only to the provider
/// they chose. Tried first while online; nil means "not set up or failed", and Google's
/// service answers as before.
public struct LlmLyricsConfig: Sendable, Equatable {
    public enum Provider: String, Sendable, CaseIterable {
        case off, gemini, openai, claude
    }

    public var provider: Provider
    public var apiKey: String
    public var model: String
    public var baseUrl: String

    public init(provider: Provider, apiKey: String, model: String, baseUrl: String) {
        self.provider = provider
        self.apiKey = apiKey
        self.model = model
        self.baseUrl = baseUrl
    }

    public var isConfigured: Bool { provider != .off && !apiKey.kTrimmed.isEmpty }

    public static func defaultModel(_ provider: Provider) -> String {
        switch provider {
        case .gemini: return "gemini-2.5-flash"
        case .openai: return "gpt-4o-mini"
        case .claude: return "claude-haiku-5-5"
        case .off: return ""
        }
    }

    public static let defaultOpenAIBase = "https://api.openai.com/v1"
}

public final class LlmLyricsTranslator: Sendable {
    public static let shared = LlmLyricsTranslator()

    /// Where the current settings come from; the app sets it once at launch.
    private let source = OSAllocatedUnfairLock<(@Sendable () async -> LlmLyricsConfig?)?>(initialState: nil)
    private let http: LyricsHTTP
    static let chunk = 80
    static let deadline: TimeInterval = 60

    public init(session: URLSession = BitChordHTTP.session) {
        http = LyricsHTTP(session: session)
    }

    public func configure(_ provider: @escaping @Sendable () async -> LlmLyricsConfig?) {
        source.withLock { $0 = provider }
    }

    /// One translation per line, or nil when no model is set up or a request failed.
    public func translate(_ lines: [String], target: String) async -> [String]? {
        guard let read = source.withLock({ $0 }), let config = await read(), config.isConfigured else { return nil }
        var out = [String]()
        out.reserveCapacity(lines.count)
        var start = 0
        while start < lines.count {
            let end = min(start + Self.chunk, lines.count)
            let chunk = Array(lines[start..<end])
            guard let reply = await request(Self.prompt(chunk, target: target), config: config),
                  let parsed = Self.parse(reply, expected: chunk.count) else { return nil }
            out += parsed
            start = end
        }
        return out
    }

    static func prompt(_ chunk: [String], target: String) -> String {
        let language = Locale(identifier: "en").localizedString(forIdentifier: target) ?? target
        var text = "Translate these song lyric lines into \(language). "
        text += "Read them as one song: keep the tone, idioms and meaning, not word for word. "
        text += "Reply with exactly the same numbering, one translated line per number and nothing else. "
        text += "Keep a line unchanged if it is already in \(language) or is only sounds or a name.\n\n"
        for (index, line) in chunk.enumerated() { text += "\(index + 1). \(line)\n" }
        return text
    }

    /// "1. …" / "1) …" / "1、…" lines back into a list; nil unless every number came back.
    static func parse(_ reply: String, expected: Int) -> [String]? {
        if expected <= 0 { return [] }
        var byNumber = [Int: String]()
        for raw in reply.split(whereSeparator: \.isNewline) {
            let line = raw.drop(while: \.isWhitespace)
            let digits = line.prefix(while: \.isNumber)
            guard !digits.isEmpty, let number = Int(digits) else { continue }
            let rest = line.dropFirst(digits.count)
            guard let mark = rest.first, [".", ")", "、"].contains(mark) else { continue }
            byNumber[number] = rest.dropFirst().trimmingCharacters(in: .whitespaces)
        }
        var result = [String]()
        for number in 1...expected {
            guard let text = byNumber[number], !text.isEmpty else { return nil }
            result.append(text)
        }
        return result
    }

    private func request(_ prompt: String, config: LlmLyricsConfig) async -> String? {
        let key = config.apiKey.kTrimmed
        let model = config.model.kTrimmed.isEmpty ? LlmLyricsConfig.defaultModel(config.provider) : config.model.kTrimmed
        let system = "You are a careful lyric translator."
        let url: URL?
        var headers = [String: String]()
        let body: [String: Any]
        switch config.provider {
        case .gemini:
            url = URL(string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):generateContent")
            headers["x-goog-api-key"] = key
            body = [
                "systemInstruction": ["parts": [["text": system]]],
                "contents": [["role": "user", "parts": [["text": prompt]]]],
            ]
        case .openai:
            var base = config.baseUrl.kTrimmed
            while base.hasSuffix("/") { base.removeLast() }
            if base.isEmpty { base = LlmLyricsConfig.defaultOpenAIBase }
            url = URL(string: base + "/chat/completions")
            headers["Authorization"] = "Bearer \(key)"
            body = [
                "model": model,
                "messages": [["role": "system", "content": system], ["role": "user", "content": prompt]],
            ]
        case .claude:
            url = URL(string: "https://api.anthropic.com/v1/messages")
            headers["x-api-key"] = key
            headers["anthropic-version"] = "2023-06-01"
            body = [
                "model": model,
                "max_tokens": 8192,
                "system": system,
                "messages": [["role": "user", "content": prompt]],
            ]
        case .off:
            return nil
        }
        guard let url, let data = try? JSONSerialization.data(withJSONObject: body),
              let reply = try? await http.postJSON(url, body: data, headers: headers, deadline: Self.deadline),
              let root = (try? JSONSerialization.jsonObject(with: Data(reply.utf8))) as? [String: Any]
        else { return nil }
        let text: String?
        switch config.provider {
        case .gemini:
            let parts = ((root["candidates"] as? [[String: Any]])?.first?["content"] as? [String: Any])?["parts"] as? [[String: Any]]
            text = parts?.compactMap { $0["text"] as? String }.joined()
        case .openai:
            text = ((root["choices"] as? [[String: Any]])?.first?["message"] as? [String: Any])?["content"] as? String
        case .claude:
            text = (root["content"] as? [[String: Any]])?.compactMap { $0["text"] as? String }.joined()
        case .off:
            text = nil
        }
        guard let text, !text.kTrimmed.isEmpty else { return nil }
        return text
    }
}
