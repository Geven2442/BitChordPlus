import BitChordCore
import Foundation
import Lyrics
import SwiftUI

// BitChord+ (ports Android ui/replay/year/BestPart.kt + BestParts.kt and the player's Best Part
// pill): where a song's best part starts, from YouTube's "Most replayed" curve or, failing that,
// the first chorus in its synced lyrics — never from the audio.

/// YouTube's "Most replayed" curve: how much each `segmentMs` stretch is replayed, 0…1.
struct BestPartHeatmap: Codable, Equatable {
    let segmentMs: Int
    let intensity: [Double]
    var durationMs: Int { segmentMs * intensity.count }
}

enum BestPart {
    static let skipHeadMs = 5_000
    static let skipTailMs = 30_000
    static let minSongMs = 60_000
    private static let minMarkers = 10
    private static let minRise = 0.08
    private static let minLift = 0.03
    private static let smoothHalfMs = 4_500.0
    private static let trendHalfMs = 45_000.0
    private static let trendFloor = 0.05

    /// The heat markers in a youtube.com `next` answer, wherever the framework updates put them.
    static func parseHeatmap(_ answer: Any) -> BestPartHeatmap? {
        var found: [[String: Any]] = []
        func walk(_ value: Any) {
            if let object = value as? [String: Any] {
                for (key, child) in object {
                    if key == "macroMarkersListEntity", let entity = child as? [String: Any] { found.append(entity) } else { walk(child) }
                }
            } else if let array = value as? [Any] {
                array.forEach(walk)
            }
        }
        walk(answer)
        func text(_ any: Any?) -> String? {
            if let string = any as? String { return string }
            if let number = any as? NSNumber { return number.stringValue }
            return nil
        }
        guard let list = found.lazy.compactMap({ $0["markersList"] as? [String: Any] })
                .first(where: { text($0["markerType"]) == "MARKER_TYPE_HEATMAP" }),
              let raw = list["markers"] as? [[String: Any]] else { return nil }
        let markers: [(Int, Int, Double)] = raw.compactMap { marker in
            guard let start = text(marker["startMillis"]).flatMap({ Int($0) }),
                  let length = text(marker["durationMillis"]).flatMap({ Int($0) }),
                  let heat = text(marker["intensityScoreNormalized"]).flatMap({ Double($0) }) else { return nil }
            return (start, length, min(max(heat, 0), 1))
        }.sorted { $0.0 < $1.0 }
        guard markers.count >= minMarkers else { return nil }
        let segment = markers.map(\.1).sorted()[markers.count / 2]
        guard segment > 0 else { return nil }
        return BestPartHeatmap(segmentMs: segment, intensity: markers.map(\.2))
    }

    /// Where the most replayed stretch begins: the biggest bump above the curve's falling trend,
    /// walked back to where it starts climbing. Nil when nothing stands out.
    static func peakMs(_ heat: BestPartHeatmap, durationMs: Int = 0) -> Int? {
        let duration = durationMs > 0 ? durationMs : heat.durationMs
        let n = heat.intensity.count
        guard duration >= minSongMs, n >= minMarkers else { return nil }
        let seg = heat.segmentMs
        let half = max(Int((smoothHalfMs / Double(seg)).rounded()), 1)
        let smooth: [Double] = (0..<n).map { i in
            let window = heat.intensity[max(i - half, 0)...min(i + half, n - 1)]
            return window.reduce(0, +) / Double(window.count)
        }
        let wide = max(Int((trendHalfMs / Double(seg)).rounded()), 3)
        let trend: [Double] = (0..<n).map { i in
            let from = max(i - wide, 1), to = min(i + wide, n - 1)
            guard from <= to else { return smooth[i] }
            let sorted = smooth[from...to].sorted()
            return sorted[sorted.count / 2]
        }
        func rise(_ i: Int) -> Double { smooth[i] / max(trend[i], trendFloor) - 1 }
        let head = max(skipHeadMs, 2 * seg)
        let candidates = (0..<n).filter { $0 * seg >= head && $0 * seg <= duration - skipTailMs }
        guard let peak = candidates.max(by: { rise($0) < rise($1) }),
              rise(peak) >= minRise, smooth[peak] - trend[peak] >= minLift else { return nil }
        let floor = rise(peak) * 0.5
        let allowed = Set(candidates)
        var start = peak
        while allowed.contains(start - 1), rise(start - 1) >= floor { start -= 1 }
        var jump = start
        for i in start...peak where heat.intensity[i] / max(trend[i], trendFloor) - 1 >= floor {
            jump = i
            break
        }
        return jump * seg
    }

    /// The first time the most repeated lyric comes round, walked back over its block.
    static func chorusMs(_ lines: [LyricLine], durationMs: Int) -> Int? {
        if durationMs > 0, durationMs < minSongMs { return nil }
        let timed = lines.filter { $0.timeMs >= 0 && !$0.isGap && !$0.text.trimmingCharacters(in: .whitespaces).isEmpty }
        guard timed.count >= 4 else { return nil }
        let keys = timed.map { $0.text.lowercased().filter { $0.isLetter || $0.isNumber } }
        var counts = [String: Int]()
        for key in keys where key.count >= 4 { counts[key, default: 0] += 1 }
        guard let most = counts.values.max(), most >= 2 else { return nil }
        let limit = durationMs > 0 ? durationMs - skipTailMs : Int.max
        guard let first = keys.indices.first(where: {
            counts[keys[$0]] == most && timed[$0].timeMs >= skipHeadMs && timed[$0].timeMs <= limit
        }) else { return nil }
        var start = first
        while start - 1 >= 0 {
            let count = counts[keys[start - 1]] ?? 0
            if count < 2 || count < most - 1 { break }
            if timed[start - 1].timeMs < skipHeadMs || first - start >= 4 { break }
            start -= 1
        }
        return timed[start].timeMs
    }

    /// Pulled back to a lyric line starting near it, else a second earlier.
    static func snap(_ target: Int, lineStarts: [Int]) -> Int {
        if let line = lineStarts.filter({ ($0 >= target - 4_000) && ($0 <= target + 1_500) })
            .min(by: { abs($0 - target) + ($0 > target ? 1_500 : 0) < abs($1 - target) + ($1 > target ? 1_500 : 0) }) {
            return max(line - 250, 0)
        }
        return max(target - 1_000, 0)
    }

    /// The heat curve's answer, else the chorus; nil when neither says anything.
    static func pick(heat: BestPartHeatmap?, lines: [LyricLine], durationMs: Int) -> Int? {
        let starts = lines.filter { $0.timeMs >= 0 && !$0.isGap }.map(\.timeMs)
        if let heat, let peak = peakMs(heat, durationMs: durationMs) { return snap(peak, lineStarts: starts) }
        if let chorus = chorusMs(lines, durationMs: durationMs) { return snap(chorus, lineStarts: starts) }
        return nil
    }
}

/// Fetches and keeps the heat curves (a month; "none" for an hour), as Android's BestParts.
@MainActor
final class BestPartStore {
    static let shared = BestPartStore()

    private struct Stored: Codable {
        let heat: BestPartHeatmap?
        let fetchedAt: Date
    }

    private var stored: [String: Stored] = [:]
    private var loaded = false
    private static let webClientVersion = "2.20260708.00.00"
    private static let webAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

    private var fileURL: URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent("best_part_heatmaps.json")
    }

    func heatmap(for videoId: String) async -> BestPartHeatmap? {
        guard videoId.count == 11, videoId.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" }) else { return nil }
        load()
        if let kept = stored[videoId] {
            let age = Date().timeIntervalSince(kept.fetchedAt)
            if age < (kept.heat != nil ? 30 * 86_400 : 3_600) { return kept.heat }
        }
        guard let answer = await fetch(videoId) else { return stored[videoId]?.heat }
        let heat = BestPart.parseHeatmap(answer)
        stored[videoId] = Stored(heat: heat, fetchedAt: Date())
        save()
        return heat
    }

    private func fetch(_ videoId: String) async -> Any? {
        guard let url = URL(string: "https://www.youtube.com/youtubei/v1/next?prettyPrint=false") else { return nil }
        var request = URLRequest(url: url, timeoutInterval: 8)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(Self.webAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("https://www.youtube.com", forHTTPHeaderField: "Origin")
        request.setValue("https://www.youtube.com/", forHTTPHeaderField: "Referer")
        request.setValue("1", forHTTPHeaderField: "X-YouTube-Client-Name")
        request.setValue(Self.webClientVersion, forHTTPHeaderField: "X-YouTube-Client-Version")
        let body: [String: Any] = [
            "context": ["client": ["clientName": "WEB", "clientVersion": Self.webClientVersion, "hl": "en", "gl": "US"]],
            "videoId": videoId,
        ]
        request.httpBody = try? JSONSerialization.data(withJSONObject: body)
        guard let (data, response) = try? await BitChordHTTP.session.data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        return try? JSONSerialization.jsonObject(with: data)
    }

    private func load() {
        guard !loaded else { return }
        loaded = true
        guard let url = fileURL, let data = try? Data(contentsOf: url),
              let kept = try? JSONDecoder().decode([String: Stored].self, from: data) else { return }
        stored = kept
    }

    private func save() {
        guard let url = fileURL else { return }
        let kept = Dictionary(uniqueKeysWithValues: stored.sorted { $0.value.fetchedAt > $1.value.fetchedAt }.prefix(500).map { ($0.key, $0.value) })
        try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONEncoder().encode(kept).write(to: url, options: .atomic)
    }
}

/// The "Best part" pill in the player: shown while the playhead is before it, gone once heard.
struct PlayerBestPartButton: View {
    let song: Song
    let lines: [LyricLine]?

    @Environment(PlayerController.self) private var player
    @Environment(AppSettings.self) private var settings
    @State private var start: Int?
    @State private var heard = false

    var body: some View {
        let positionMs = Int(player.position * 1000)
        let ahead = start.map { positionMs < $0 - 1_500 } ?? false
        Group {
            if settings.showBestPart, let start, ahead, !heard {
                Button {
                    Haptics.shared.play(.tap)
                    heard = true
                    player.seek(to: TimeInterval(start) / 1000)
                } label: {
                    Label(L10n.bestPart, systemImage: "sparkles")
                        .font(.footnote.weight(.semibold))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 7)
                        .background(.white.opacity(0.18), in: Capsule())
                        .foregroundStyle(.white)
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("nowPlaying.bestPart")
                .transition(.opacity.combined(with: .scale(scale: 0.9)))
            }
        }
        .animation(.easeOut(duration: 0.3), value: ahead && !heard && start != nil)
        .onChange(of: positionMs / 1000) { _, _ in
            if let start, (start - 1_500...start + 20_000).contains(positionMs) { heard = true }
        }
        .task(id: "\(song.videoId)|\(lines?.count ?? 0)") {
            heard = false
            guard settings.showBestPart else { start = nil; return }
            let durationMs = Int(max(player.duration, 0) * 1000)
            let heat = await BestPartStore.shared.heatmap(for: song.videoId)
            start = BestPart.pick(heat: heat, lines: lines ?? [], durationMs: durationMs)
        }
    }
}
