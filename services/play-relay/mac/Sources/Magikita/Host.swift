// SPDX-License-Identifier: GPL-3.0-or-later
import Foundation

/// Where the program behind the panel is. The names are the engine's own (HostPanel.java), plus `stopped` and `outdated`.
enum HostState: String, CaseIterable {
    case starting, confirm, ready, reconnecting, refused, expired, disconnected, unreachable, replaced, stopped, outdated
}

struct Game: Equatable, Decodable {
    var players = 0, turn = 0
    var running: Bool { players > 0 }
}

/// All the panel shows, changed by the lines the engine prints.
struct HostStatus: Equatable {
    static let mark = "@host "
    var state = HostState.starting
    var code: String?
    var page: URL?
    var game = Game()
    /// The version to install, once this one is too old for the site.
    var latest = ""

    private struct Line: Decodable { var state: String?; var code: String?; var page: String?; var game: Game? }

    /// Reads one line of the engine's output; false when it is only log.
    mutating func read(_ line: String) -> Bool {
        guard line.hasPrefix(HostStatus.mark), let told = try? JSONDecoder().decode(Line.self, from: Data(line.dropFirst(HostStatus.mark.count).utf8)) else { return false }
        if let game = told.game { self.game = game }
        if let state = told.state.flatMap(HostState.init) {
            self.state = state
            code = state == .confirm ? told.code : nil
            page = state == .confirm ? told.page.flatMap(URL.init) : nil
        }
        return true
    }
}

/// What the site says of this app (public/play/app.json).
struct Release: Equatable, Decodable {
    var latest: String, minimum: String, page: String

    /// Whether that version is too old for the site. What is not a version, as while developing, never is.
    func refuses(_ version: String) -> Bool {
        guard let mine = Release.numbers(version), let least = Release.numbers(minimum) else { return false }
        return mine.lexicographicallyPrecedes(least)
    }
    /// Where to download it: only ever a page of the site itself.
    func address(on site: URL) -> URL {
        let own = site.appending(path: "play/computer")
        guard let page = URL(string: page, relativeTo: site)?.absoluteURL, page.scheme == site.scheme, page.host() == site.host(), page.port == site.port else { return own }
        return page
    }
    private static func numbers(_ version: String) -> [Int]? {
        let parts = version.split(separator: ".", omittingEmptySubsequences: false).map { Int($0) }
        return parts.count == 3 && !parts.contains(nil) ? parts.compactMap { $0 } : nil
    }
}

/// Splits the engine's output into lines, whatever pieces it arrives in. Only the output's own reader uses it.
final class LineSplitter: @unchecked Sendable {
    private var rest = Data()
    func add(_ data: Data) -> [String] {
        rest.append(data)
        var lines: [String] = []
        while let end = rest.firstIndex(of: 10) {
            lines.append(String(decoding: rest[rest.startIndex..<end], as: UTF8.self))
            rest = Data(rest[rest.index(after: end)...])
        }
        return lines
    }
}
