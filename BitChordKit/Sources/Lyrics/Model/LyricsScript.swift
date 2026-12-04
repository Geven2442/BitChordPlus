import Foundation

/// BitChord+ fork (Android `LyricsScript.kt`): Simplified Chinese lyrics shown in Traditional
/// characters.
///
/// A conversion, not a translation: it needs no network and no translation button, and it keeps
/// every line's timing because the text is rewritten one character for one character. Only a song
/// that is really Simplified is touched. Traditional lyrics hold a few characters a Simplified
/// converter would "correct" (后, 干), and Japanese lyrics are full of kanji that mean something
/// else once converted, so a song with a fair share of kana or hangul is left alone, as is one
/// whose characters barely change.
public enum LyricsScript {
    private static let minHan = 8
    private static let minChanged = 3

    /// ICU's Simplified → Traditional transliterator, the one Android uses too.
    public static func convert(_ text: String) -> String {
        text.applyingTransform(StringTransform(rawValue: "Hans-Hant"), reverse: false) ?? text
    }

    private static func isHan(_ scalar: Unicode.Scalar) -> Bool { (0x4E00...0x9FFF).contains(scalar.value) }
    private static func isKanaOrHangul(_ scalar: Unicode.Scalar) -> Bool {
        let v = scalar.value
        return (0x3040...0x30FF).contains(v) || (0x1100...0x11FF).contains(v) || (0xAC00...0xD7AF).contains(v)
    }

    public static func toTraditional(_ lines: [LyricLine], convert: (String) -> String = convert) -> [LyricLine] {
        var sample = ""
        for line in lines {
            sample += line.text + "\n"
            if let background = line.background { sample += background.text + "\n" }
        }
        let scalars = Array(sample.unicodeScalars)
        let han = scalars.filter(isHan).count
        if han < minHan { return lines }
        if scalars.filter(isKanaOrHangul).count * 20 > han { return lines }
        let converted = Array(convert(sample).unicodeScalars)
        guard converted.count == scalars.count else { return lines.map { convertLine($0, convert) } }
        let changed = zip(scalars, converted).filter { $0 != $1 && isHan($0) }.count
        if changed < minChanged || changed * 10 < han { return lines }
        return lines.map { convertLine($0, convert) }
    }

    private static func convertLine(_ line: LyricLine, _ convert: (String) -> String) -> LyricLine {
        var out = line
        if let background = line.background { out.background = convertLine(background, convert) }
        let text = convert(line.text)
        // One character for one: anything else would misplace the word timings.
        guard text.count == line.text.count else { return out }
        let words = line.words.map { word -> LyricWord in
            var copy = word
            copy.text = convert(word.text)
            return copy
        }
        out.text = text
        guard zip(words, line.words).allSatisfy({ $0.text.count == $1.text.count }) else {
            out.words = line.words
            return out
        }
        // The words are located in the line by text, so they must still be there.
        var searchFrom = text.startIndex
        for word in words where !word.text.isEmpty {
            guard let found = text.range(of: word.text, range: searchFrom..<text.endIndex) else {
                out.words = line.words
                return out
            }
            searchFrom = found.upperBound
        }
        out.words = words
        return out
    }
}
