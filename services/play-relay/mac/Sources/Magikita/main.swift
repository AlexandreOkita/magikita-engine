// SPDX-License-Identifier: GPL-3.0-or-later
// The Mac app that hosts games: a panel over the Forge bridge it carries inside.
//   --state <name>   shows one state with example data and runs nothing ("game" is a game in progress)
//   --shots <folder> writes a picture of every state there and ends
import AppKit
import SwiftUI

let arguments = CommandLine.arguments
func option(after flag: String) -> String? { arguments.firstIndex(of: flag).flatMap { arguments.indices.contains($0 + 1) ? arguments[$0 + 1] : nil } }
let site = URL(string: ProcessInfo.processInfo.environment["MAGIKITA_SITE"] ?? "https://www.magikita.com.br")!

@MainActor func example(_ name: String) -> Engine? {
    var host = HostStatus()
    if name == "game" { host.state = .ready; host.game = Game(players: 4, turn: 6) }
    else if let state = HostState(rawValue: name) { host.state = state; if state == .confirm { host.code = "T662" }; if state == .outdated { host.latest = "0.2.0" } }
    else { return nil }
    let idle = name == "starting" || name == "stopped" || name == "outdated"
    return Engine(site: site, showing: host, memory: idle ? 0 : name == "game" ? 1_720_000_000 : 1_180_000_000, log: ["Connected to the relay: rooms can now run on this computer"])
}

@MainActor final class App: NSObject, NSApplicationDelegate, NSWindowDelegate {
    let engine = option(after: "--state").flatMap(example) ?? Engine(site: site)
    private var window: NSWindow!

    func applicationDidFinishLaunching(_ note: Notification) {
        NSApp.mainMenu = menu()
        let content = NSHostingController(rootView: Panel(engine: engine))
        content.sizingOptions = .preferredContentSize
        window = NSWindow(contentViewController: content)
        window.styleMask = [.titled, .closable, .miniaturizable, .fullSizeContentView]
        window.titlebarAppearsTransparent = true; window.titleVisibility = .hidden; window.title = "Magikita"
        window.appearance = NSAppearance(named: .darkAqua); window.isMovableByWindowBackground = true
        window.delegate = self; window.center(); window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        if option(after: "--state") == nil { engine.start() }
    }
    func applicationShouldTerminateAfterLastWindowClosed(_ app: NSApplication) -> Bool { true }
    func windowShouldClose(_ window: NSWindow) -> Bool { NSApp.terminate(nil); return false }
    func applicationShouldTerminate(_ app: NSApplication) -> NSApplication.TerminateReply {
        guard engine.host.game.running else { return .terminateNow }
        let question = NSAlert()
        question.messageText = t("Encerrar a partida?", "End the game?")
        question.informativeText = t("A partida roda neste Mac. Ao fechar o app, ela termina para todos os jogadores.", "The game runs on this Mac. Closing the app ends it for every player.")
        question.addButton(withTitle: t("Continuar jogando", "Keep playing"))
        question.addButton(withTitle: t("Encerrar partida", "End the game")).hasDestructiveAction = true
        return question.runModal() == .alertSecondButtonReturn ? .terminateNow : .terminateCancel
    }
    func applicationWillTerminate(_ note: Notification) { engine.stop() }

    private func menu() -> NSMenu {
        let bar = NSMenu()
        func add(_ title: String, _ items: [NSMenuItem]) {
            let holder = NSMenuItem(), menu = NSMenu(title: title)
            items.forEach(menu.addItem); holder.submenu = menu; bar.addItem(holder)
        }
        add("Magikita", [
            NSMenuItem(title: t("Sobre o Magikita", "About Magikita"), action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: ""), .separator(),
            NSMenuItem(title: t("Ocultar Magikita", "Hide Magikita"), action: #selector(NSApplication.hide(_:)), keyEquivalent: "h"), .separator(),
            NSMenuItem(title: t("Encerrar Magikita", "Quit Magikita"), action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")])
        add(t("Editar", "Edit"), [
            NSMenuItem(title: t("Copiar", "Copy"), action: #selector(NSText.copy(_:)), keyEquivalent: "c"),
            NSMenuItem(title: t("Selecionar tudo", "Select All"), action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")])
        add(t("Janela", "Window"), [
            NSMenuItem(title: t("Minimizar", "Minimize"), action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m"),
            NSMenuItem(title: t("Fechar", "Close"), action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")])
        return bar
    }
}

@MainActor func pictures(to folder: String) {
    try? FileManager.default.createDirectory(atPath: folder, withIntermediateDirectories: true)
    for name in HostState.allCases.map(\.rawValue) + ["game", "log"] {
        let view = NSHostingView(rootView: Panel(engine: example(name == "log" ? "ready" : name)!, showsLog: name == "log"))
        view.appearance = NSAppearance(named: .darkAqua)
        view.frame = NSRect(origin: .zero, size: view.fittingSize)
        view.layoutSubtreeIfNeeded()
        guard let image = view.bitmapImageRepForCachingDisplay(in: view.bounds) else { continue }
        view.cacheDisplay(in: view.bounds, to: image)
        try? image.representation(using: .png, properties: [:])?.write(to: URL(filePath: folder).appending(path: name + ".png"))
    }
}

MainActor.assumeIsolated {
    let app = NSApplication.shared
    if let folder = option(after: "--shots") { pictures(to: folder); exit(0) }
    let delegate = App()
    app.delegate = delegate
    app.setActivationPolicy(.regular)
    withExtendedLifetime(delegate) { app.run() }
}
