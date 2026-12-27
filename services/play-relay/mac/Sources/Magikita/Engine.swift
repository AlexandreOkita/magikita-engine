// SPDX-License-Identifier: GPL-3.0-or-later
import AppKit

/// Runs the Forge bridge that comes inside the app and keeps what it says.
@MainActor final class Engine: ObservableObject {
    @Published private(set) var host = HostStatus()
    @Published private(set) var memory: UInt64 = 0
    @Published private(set) var log: [String] = []
    let site: URL
    /// None while developing, when nothing is ever too old; MAGIKITA_VERSION stands in for it.
    let version = ProcessInfo.processInfo.environment["MAGIKITA_VERSION"] ?? Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String
    private var process: Process?
    private var release: Release?
    private var checks: Timer?
    private var input: FileHandle?
    private var timer: Timer?
    private var awake: NSObjectProtocol?
    private static let logLines = 400

    init(site: URL) { self.site = site }

    /// A panel that only shows one state, for looking at it (`--state`).
    init(site: URL, showing host: HostStatus, memory: UInt64, log: [String]) { self.site = site; self.host = host; self.memory = memory; self.log = log }

    func start() {
        guard process == nil else { return }
        if checks == nil {
            checks = Timer.scheduledTimer(withTimeInterval: 3600, repeats: true) { _ in MainActor.assumeIsolated { self.check() } }
            check()
        }
        host = HostStatus(); log = []
        let engine = Process(), output = Pipe(), commands = Pipe()
        do { try Engine.prepare(engine, site: site) }
        catch { note("\(error.localizedDescription)"); host.state = .stopped; return }
        engine.standardOutput = output; engine.standardError = output; engine.standardInput = commands
        let splitter = LineSplitter()
        output.fileHandleForReading.readabilityHandler = { handle in
            let data = handle.availableData
            if data.isEmpty { handle.readabilityHandler = nil; return }
            let lines = splitter.add(data)
            if !lines.isEmpty { DispatchQueue.main.async { MainActor.assumeIsolated { self.heard(lines, from: engine) } } }
        }
        engine.terminationHandler = { ended in DispatchQueue.main.async { MainActor.assumeIsolated { self.ended(ended) } } }
        do { try engine.run() } catch { note("\(error.localizedDescription)"); host.state = .stopped; return }
        process = engine; input = commands.fileHandleForWriting
        // Writing to an engine that just died must not end the app too.
        signal(SIGPIPE, SIG_IGN)
        timer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { _ in MainActor.assumeIsolated { self.measure() } }
    }
    func askAgain() { send("again") }
    func retryNow() { send("retry") }
    func openPage() { NSWorkspace.shared.open(host.page ?? site.appending(path: "play/computer")) }
    func openDownload() { NSWorkspace.shared.open(release?.address(on: site) ?? site.appending(path: "play/computer")) }
    func openRooms() { NSWorkspace.shared.open(site.appending(path: "play")) }

    /// Ends the engine by closing its input, and by force if it does not leave in time.
    func stop() {
        guard let engine = process else { return }
        engine.terminationHandler = nil
        try? input?.close()
        let limit = Date().addingTimeInterval(4)
        while engine.isRunning && Date() < limit { usleep(50_000) }
        if engine.isRunning { engine.terminate(); usleep(300_000) }
        if engine.isRunning { kill(engine.processIdentifier, SIGKILL) }
        forget()
    }

    /// Asks the site whether this version still works with it. No answer changes nothing: the engine says by itself when the site is away.
    private func check() {
        guard version != nil else { return }
        let ask = URLRequest(url: site.appending(path: "play/app.json"), cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
        Task {
            guard let (data, answer) = try? await URLSession.shared.data(for: ask), (answer as? HTTPURLResponse)?.statusCode == 200,
                  let told = try? JSONDecoder().decode(Release.self, from: data) else { return }
            release = told; refuse()
        }
    }
    /// Too old for the site: no more tables, but never in the middle of a game.
    private func refuse() {
        guard let release, let version, release.refuses(version), !host.game.running, host.state != .outdated else { return }
        stop(); note("Version \(version) is too old for the site, which asks for \(release.minimum)")
        host = HostStatus(); host.state = .outdated; host.latest = release.latest
    }

    private func send(_ command: String) { try? input?.write(contentsOf: Data((command + "\n").utf8)) }
    private func heard(_ lines: [String], from engine: Process) {
        guard engine === process else { return }
        for line in lines {
            let before = host
            guard host.read(line) else { note(line); continue }
            if host.state == .confirm, host.page != before.page { openPage() }
            // The first question may have been asked with no internet.
            if host.state == .ready, before.state != .ready { check() }
        }
        keepAwake(host.game.running)
        refuse()
    }
    private func note(_ line: String) {
        log.append(line)
        if log.count > Engine.logLines { log.removeFirst(log.count - Engine.logLines) }
    }
    private func ended(_ engine: Process) {
        guard engine === process else { return }
        note("The engine ended (\(engine.terminationStatus)).")
        forget(); host = HostStatus(); host.state = .stopped
    }
    private func forget() {
        timer?.invalidate(); timer = nil; process = nil; input = nil; memory = 0
        keepAwake(false)
    }
    /// A Mac that sleeps would end everybody's game.
    private func keepAwake(_ playing: Bool) {
        if playing, awake == nil { awake = ProcessInfo.processInfo.beginActivity(options: [.userInitiated, .idleSystemSleepDisabled], reason: "Hosting a game") }
        else if !playing, let held = awake { ProcessInfo.processInfo.endActivity(held); awake = nil }
    }
    private func measure() {
        guard let engine = process else { return }
        var usage = rusage_info_current()
        let read = withUnsafeMutablePointer(to: &usage) { $0.withMemoryRebound(to: rusage_info_t?.self, capacity: 1) { proc_pid_rusage(engine.processIdentifier, RUSAGE_INFO_CURRENT, $0) } }
        if read == 0 { memory = usage.ri_phys_footprint }
    }

    /// MAGIKITA_ENGINE, a shell command, stands in for the engine inside the app while developing.
    private static func prepare(_ engine: Process, site: URL) throws {
        var environment = ProcessInfo.processInfo.environment
        environment["PLAY_HOST_PANEL"] = "1"
        if let command = environment["MAGIKITA_ENGINE"] {
            engine.executableURL = URL(filePath: "/bin/sh"); engine.arguments = ["-c", "exec " + command]
            engine.environment = environment
            return
        }
        let files = FileManager.default
        let inside = Bundle.main.resourceURL!.appending(path: "engine")
        let home = try files.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true).appending(path: "Magikita")
        // Forge keeps its files under user.home; this one is the app's own, so an installed Forge is left alone.
        let forge = home.appending(path: "Library/Application Support/Forge")
        try files.createDirectory(at: forge, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let custom = forge.appending(path: "custom")
        if files.fileExists(atPath: custom.path) { try files.removeItem(at: custom) }
        try files.copyItem(at: inside.appending(path: "custom"), to: custom)
        environment["PLAY_RELAY_URL"] = try environment["PLAY_RELAY_URL"] ?? String(contentsOf: inside.appending(path: "relay.txt"), encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        environment["PLAY_SITE_URL"] = site.absoluteString
        environment["PLAY_HOST_TOKEN_FILE"] = home.appending(path: "connection").path
        environment["FORGE_ASSETS"] = inside.appending(path: "assets").path + "/"
        environment["FORGE_BOT_AGENT"] = "rl.play.TabAgent:mode=full"
        environment.removeValue(forKey: "FORGE_DEV_REVEAL")
        engine.executableURL = inside.appending(path: "java/bin/java")
        engine.currentDirectoryURL = inside
        // The bot's own log would otherwise go inside the app, and break its signature.
        engine.arguments = ["-Xmx1500m", "-XX:+ExitOnOutOfMemoryError", "-Dfile.encoding=UTF-8", "-Duser.home=" + home.path, "-Dapple.awt.UIElement=true",
                            "-Dplay.log=" + home.appending(path: "last_game.log").path,
                            "-cp", "lib/*", "deckbench.bridge.BridgeServer"]
        engine.environment = environment
    }
}
