// SPDX-License-Identifier: GPL-3.0-or-later
import Foundation

let portuguese = Locale.preferredLanguages.first?.hasPrefix("pt") ?? false
func t(_ pt: String, _ en: String) -> String { portuguese ? pt : en }

/// What the panel says and offers in each state.
struct Words {
    enum Action { case openPage, openRooms, askAgain, retry, restart, download }
    enum Tone { case waiting, good, bad }
    var title: String, detail: String, link: String, tone: Tone
    var action: Action?, button = ""

    init(_ host: HostStatus) {
        switch host.state {
        case .starting:
            title = t("Preparando a mesa", "Setting the table"); tone = .waiting; link = t("Aguardando", "Waiting")
            detail = t("Carregando as cartas. Leva alguns segundos.", "Loading the cards. This takes a few seconds.")
        case .confirm:
            title = t("Confirme no navegador", "Confirm in your browser"); tone = .waiting; link = t("Aguardando você", "Waiting for you")
            detail = t("O código da página precisa ser igual a este.", "The code on the page must match this one.")
            action = .openPage; button = t("Abrir página", "Open the page")
        case .ready where host.game.running:
            title = t("Partida em andamento", "Game in progress"); tone = .good; link = t("Conectado", "Connected")
            detail = t("Mantenha este Mac ligado e com internet. Fechar o app encerra a partida para todos.", "Keep this Mac on and online. Closing the app ends the game for everyone.")
            action = .openRooms; button = t("Voltar à mesa", "Back to the table")
        case .ready:
            title = t("Pronto para jogar", "Ready to play"); tone = .good; link = t("Conectado", "Connected")
            detail = t("As mesas que você abrir no site vão rodar neste Mac.", "The tables you open on the site will run on this Mac.")
            action = .openRooms; button = t("Ir para as salas", "Go to the rooms")
        case .reconnecting:
            title = t("Sem conexão", "Not connected"); tone = .bad; link = t("Reconectando", "Reconnecting")
            detail = host.game.running
                ? t("A partida continua aqui, mas ninguém consegue jogar até a conexão voltar.", "The game is still here, but nobody can play until the connection is back.")
                : t("Tentando de novo. Confira a internet deste Mac.", "Trying again. Check this Mac's internet connection.")
            action = .retry; button = t("Tentar agora", "Try now")
        case .unreachable:
            title = t("O site não respondeu", "The site did not answer"); tone = .bad; link = t("Sem conexão", "Not connected")
            detail = t("Confira a internet deste Mac e tente de novo.", "Check this Mac's internet connection and try again.")
            action = .askAgain; button = t("Tentar de novo", "Try again")
        case .expired:
            title = t("O código expirou", "The code expired"); tone = .waiting; link = t("Não conectado", "Not connected")
            detail = t("Cada código vale por dez minutos.", "Each code lasts ten minutes.")
            action = .askAgain; button = t("Pedir outro código", "Get another code")
        case .refused:
            title = t("Conexão recusada", "Connection refused"); tone = .waiting; link = t("Não conectado", "Not connected")
            detail = t("O pedido foi recusado no navegador.", "The request was refused in the browser.")
            action = .askAgain; button = t("Pedir outro código", "Get another code")
        case .disconnected:
            title = t("Mac desconectado", "Mac disconnected"); tone = .waiting; link = t("Não conectado", "Not connected")
            detail = t("Este Mac foi desconectado no navegador. Para usá-lo de novo, confirme outro código.", "This Mac was disconnected in the browser. To use it again, confirm another code.")
            action = .askAgain; button = t("Conectar de novo", "Connect again")
        case .replaced:
            title = t("Aberto em outro lugar", "Open somewhere else"); tone = .waiting; link = t("Não conectado", "Not connected")
            detail = t("Outra cópia do app usou esta conexão, então esta parou.", "Another copy of the app took this connection, so this one stopped.")
            action = .restart; button = t("Usar aqui", "Use it here")
        case .stopped:
            title = t("O app parou de rodar as mesas", "The app stopped running tables"); tone = .bad; link = t("Não conectado", "Not connected")
            detail = t("Se havia uma partida, ela terminou. O registro técnico mostra o motivo.", "Any game in progress has ended. The technical log shows why.")
            action = .restart; button = t("Iniciar de novo", "Start again")
        case .outdated:
            title = t("Atualize para jogar", "Update to play"); tone = .bad; link = t("Versão antiga", "Old version")
            detail = t("Esta versão não funciona mais com o site. Instale a nova: este Mac continua conectado à sua conta.", "This version no longer works with the site. Install the new one: this Mac stays connected to your account.")
            action = .download; button = t("Baixar a versão \(host.latest)", "Download version \(host.latest)")
        }
    }
    static func game(_ game: Game) -> String {
        guard game.running else { return t("Nenhuma", "None") }
        let seats = t("\(game.players) lugares", "\(game.players) seats")
        return game.turn > 0 ? t("Turno \(game.turn), \(seats)", "Turn \(game.turn), \(seats)") : seats
    }
    static func memory(_ bytes: UInt64) -> String {
        bytes == 0 ? "–" : (Double(bytes) / 1_073_741_824).formatted(.number.precision(.fractionLength(1))) + " GB"
    }
}
