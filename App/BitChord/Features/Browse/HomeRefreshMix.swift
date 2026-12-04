import BitChordCore
import Foundation

/// BitChord+ fork (Android `HomeRefreshMix.kt`): what opening or pulling Home does to the feed,
/// YouTube Music style. The first song shelf (Quick picks) is rebuilt from radios of a few songs
/// drawn at random from recent listening, mixed with what YouTube sent, and the card shelves come
/// back in a new order, so each visit looks different even when YouTube returns the same feed.
enum HomeRefreshMix {
    private static let seedPool = 30
    private static let seeds = 3
    private static let radioTake = 15

    /// Shelves that are a record of the past rather than suggestions; left as they are.
    private static let keepAsIs = ["listen again", "recently played", "再次收聽", "最近播放", "重新聆聽", "再听一遍", "最近播放的"]

    static func refresh(_ shelves: [HomeShelf], catalog: BrowseCatalog) async -> [HomeShelf] {
        let quickIndex = shelves.firstIndex { isSongShelf($0) && !isKept($0) }
        let radio = quickIndex == nil ? [] : await radioSongs(catalog)
        return shelves.enumerated().map { index, shelf in
            var shelf = shelf
            if index == quickIndex {
                shelf.items = mixQuickPicks(shelf.items, radio: radio)
            } else if !isKept(shelf) && !isSongShelf(shelf) {
                shelf.items.shuffle()
            }
            return shelf
        }
    }

    static func mixQuickPicks(_ original: [ShelfItem], radio: [Song]) -> [ShelfItem] {
        let size = max(original.count, 12)
        var seenIds = Set<String>()
        let fromRadio = radio
            .filter { !$0.isVideo }
            .map { ShelfItem(title: $0.title, subtitle: $0.artist, thumbnailUrl: $0.thumbnailUrl, videoId: $0.videoId, browseId: nil) }
            .filter { seenIds.insert($0.videoId ?? UUID().uuidString).inserted }
            .shuffled()
        let keepOriginal = Array(original.shuffled().prefix(size / 3))
        var seen = Set<String>()
        // The same song comes back under more than one id (the single and the album cut, or a
        // Simplified and a Traditional title), so a row also goes when its title and a credited
        // name are already on the shelf.
        var titles: [String: [Set<String>]] = [:]
        var out: [ShelfItem] = []
        for item in keepOriginal + fromRadio + original.shuffled() {
            if let id = item.videoId, !seen.insert(id).inserted { continue }
            let title = titleKey(item.title)
            if !title.isEmpty {
                let credit = artistSet(item.subtitle)
                let held = titles[title, default: []]
                if held.contains(where: { $0.isEmpty || credit.isEmpty || !$0.isDisjoint(with: credit) }) { continue }
                titles[title, default: []].append(credit)
            }
            out.append(item)
            if out.count == size { break }
        }
        return out.shuffled()
    }

    /// A title folded so its Simplified and Traditional spellings, spacing and punctuation match.
    static func titleKey(_ title: String) -> String {
        let traditional = title.applyingTransform(StringTransform(rawValue: "Hans-Hant"), reverse: false) ?? title
        let folded = traditional.lowercased().replacingOccurrences(of: "沒", with: "没")
        return String(folded.unicodeScalars.filter { CharacterSet.alphanumerics.contains($0) }.map(Character.init))
    }

    /// The credited names in a card subtitle ("Song • 李佳薇 & X" → {"李佳薇", "x"}).
    static func artistSet(_ subtitle: String) -> Set<String> {
        let first = subtitle.components(separatedBy: " • ").first { segment in
            let s = segment.trimmingCharacters(in: .whitespaces).lowercased()
            return !s.isEmpty && !["song", "video", "歌曲", "影片", "单曲", "單曲"].contains(s)
        } ?? ""
        let names = first.replacingOccurrences(of: " & ", with: ",").replacingOccurrences(of: "、", with: ",")
            .replacingOccurrences(of: " x ", with: ",").replacingOccurrences(of: " feat. ", with: ",")
            .components(separatedBy: ",")
            .map { $0.trimmingCharacters(in: .whitespaces).lowercased() }
            .filter { !$0.isEmpty }
        return Set(names)
    }

    private static func isSongShelf(_ shelf: HomeShelf) -> Bool {
        let songs = shelf.items.filter { $0.videoId != nil }.count
        return !shelf.items.isEmpty && songs * 2 > shelf.items.count
    }

    private static func isKept(_ shelf: HomeShelf) -> Bool {
        let title = shelf.title.lowercased()
        return keepAsIs.contains { title.contains($0) }
    }

    private static func radioSongs(_ catalog: BrowseCatalog) async -> [Song] {
        guard let history = try? await catalog.history() else { return [] }
        var seenSeeds = Set<String>()
        let pool = history.prefix(seedPool).filter { seenSeeds.insert($0.videoId).inserted }
        let chosen = Array(pool.shuffled().prefix(seeds))
        return await withTaskGroup(of: [Song].self) { group in
            for seed in chosen {
                group.addTask {
                    let songs = (try? await catalog.radio(videoId: seed.videoId)) ?? []
                    return Array(songs.filter { $0.videoId != seed.videoId }.shuffled().prefix(radioTake))
                }
            }
            var all: [Song] = []
            for await part in group { all += part }
            return all
        }
    }
}
