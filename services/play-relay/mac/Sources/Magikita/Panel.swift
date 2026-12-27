// SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI

/// The site's own colors (app/play/room.module.css).
enum Paint {
    static let ground = Color(red: 0.063, green: 0.071, blue: 0.078), side = Color(red: 0.086, green: 0.098, blue: 0.106)
    static let ink = Color(red: 0.961, green: 0.969, blue: 0.98), soft = Color(red: 0.765, green: 0.792, blue: 0.831)
    static let gold = Color(red: 0.992, green: 0.902, blue: 0.541), goldInk = Color(red: 0.102, green: 0.078, blue: 0.02)
    static let teal = Color(red: 0.369, green: 0.918, blue: 0.831), red = Color(red: 0.973, green: 0.443, blue: 0.443), amber = Color(red: 0.988, green: 0.827, blue: 0.302)
    static let line = Color.white.opacity(0.1)
}

struct Panel: View {
    @ObservedObject var engine: Engine
    @State var showsLog = false
    static let width: CGFloat = 720, height: CGFloat = 360, logHeight: CGFloat = 200

    var body: some View {
        let words = Words(engine.host)
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                now(words).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
                facts(words).frame(width: 268).frame(maxHeight: .infinity).background(Paint.side)
            }.frame(height: Panel.height)
            if showsLog { LogView(lines: engine.log).frame(height: Panel.logHeight) }
        }
        .frame(width: Panel.width).background(Paint.ground).foregroundStyle(Paint.ink)
        .environment(\.colorScheme, .dark)
    }

    private func now(_ words: Words) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(words.title.uppercased()).font(.system(size: 44, weight: .heavy)).fontWidth(.compressed)
                .lineSpacing(-4).fixedSize(horizontal: false, vertical: true).accessibilityLabel(words.title).accessibilityAddTraits(.isHeader)
            Text(words.detail).font(.system(size: 14)).foregroundStyle(Paint.soft).lineSpacing(3)
                .fixedSize(horizontal: false, vertical: true).padding(.top, 10)
            if let code = engine.host.code {
                Text(code).font(.system(size: 46, weight: .semibold, design: .monospaced)).kerning(10).foregroundStyle(Paint.teal)
                    .textSelection(.enabled).padding(.top, 14)
                    .accessibilityLabel(t("Código ", "Code ") + code.map(String.init).joined(separator: " "))
            }
            if engine.host.state == .starting { ProgressView().controlSize(.small).padding(.top, 22) }
            if let action = words.action {
                Button(words.button) { perform(action) }.buttonStyle(Gold()).keyboardShortcut(.defaultAction).padding(.top, 22)
            }
        }.padding(.horizontal, 32).padding(.bottom, 12)
    }
    private func facts(_ words: Words) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Fact(t("Conexão", "Connection")) {
                HStack(spacing: 7) {
                    Circle().fill(words.tone == .good ? Paint.teal : words.tone == .bad ? Paint.red : Paint.amber).frame(width: 8, height: 8).accessibilityHidden(true)
                    Text(words.link)
                }
            }
            Fact(t("Partida", "Game")) { Text(Words.game(engine.host.game)) }
            Fact(t("Memória em uso", "Memory in use")) { Text(Words.memory(engine.memory)).monospacedDigit() }
            Fact(t("Versão", "Version")) { Text(engine.version ?? t("Desenvolvimento", "Development")) }
            Spacer(minLength: 0)
            if engine.host.state == .ready, !engine.host.game.running {
                Button(t("Gerenciar conexão no site", "Manage the connection on the site")) { engine.openPage() }.buttonStyle(Quiet())
            }
            Button(showsLog ? t("Ocultar registro técnico", "Hide technical log") : t("Mostrar registro técnico", "Show technical log")) { showsLog.toggle() }.buttonStyle(Quiet())
        }.padding(.horizontal, 22).padding(.vertical, 20)
    }
    private func perform(_ action: Words.Action) {
        switch action {
        case .openPage: engine.openPage()
        case .openRooms: engine.openRooms()
        case .askAgain: engine.askAgain()
        case .retry: engine.retryNow()
        case .restart: engine.stop(); engine.start()
        case .download: engine.openDownload()
        }
    }
}

private struct Fact<Value: View>: View {
    let name: String, value: Value
    init(_ name: String, @ViewBuilder value: () -> Value) { self.name = name; self.value = value() }
    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(name).font(.system(size: 12)).foregroundStyle(Paint.soft)
            value.font(.system(size: 14, weight: .medium))
        }.frame(maxWidth: .infinity, alignment: .leading).padding(.bottom, 11)
            .overlay(alignment: .bottom) { Rectangle().fill(Paint.line).frame(height: 1) }.padding(.bottom, 11)
            .accessibilityElement(children: .combine)
    }
}

private struct LogView: View {
    let lines: [String]
    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            ScrollView {
                Text(lines.isEmpty ? t("Nada registrado ainda.", "Nothing logged yet.") : lines.joined(separator: "\n"))
                    .font(.system(size: 11, design: .monospaced)).foregroundStyle(Paint.soft).textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading).padding(14)
            }.defaultScrollAnchor(.bottom)
            Button(t("Copiar registro", "Copy log")) {
                NSPasteboard.general.clearContents(); NSPasteboard.general.setString(lines.joined(separator: "\n"), forType: .string)
            }.buttonStyle(Quiet()).padding(.horizontal, 14).padding(.bottom, 10)
        }.background(Color.black.opacity(0.35)).overlay(alignment: .top) { Rectangle().fill(Paint.line).frame(height: 1) }
    }
}

private struct Gold: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size: 14, weight: .semibold)).foregroundStyle(Paint.goldInk)
            .padding(.horizontal, 18).padding(.vertical, 10).background(Paint.gold.opacity(configuration.isPressed ? 0.8 : 1), in: RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
    }
}
private struct Quiet: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size: 12, weight: .medium)).foregroundStyle(configuration.isPressed ? Paint.ink : Paint.soft)
            .underline().padding(.vertical, 5).contentShape(Rectangle())
    }
}
