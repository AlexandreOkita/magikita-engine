// SPDX-License-Identifier: GPL-3.0-or-later
// C# 5 only: build.ps1 compiles this with the compiler every Windows 10 and 11 already has.
using System;
using System.Collections.Generic;
using System.Globalization;
using System.Text;
using System.Web.Script.Serialization;

namespace Magikita
{
    /// <summary>Where the program behind the panel is. The names are the engine's own (HostPanel.java), plus Stopped, Incomplete and Outdated.</summary>
    public enum HostState { Starting, Confirm, Ready, Reconnecting, Refused, Expired, Disconnected, Unreachable, Replaced, Stopped, Incomplete, Outdated }

    /// <summary>All the panel shows, changed by the lines the engine prints.</summary>
    public sealed class HostStatus
    {
        public const string Mark = "@host ";
        public HostState State = HostState.Starting;
        public string Code, Page;
        /// <summary>The version to install, once this one is too old for the site.</summary>
        public string Latest = "";
        public int Players, Turn;
        public bool Playing { get { return Players > 0; } }

        /// <summary>Reads one line of the engine's output; false when it is only log.</summary>
        public bool Read(string line)
        {
            if (!line.StartsWith(Mark, StringComparison.Ordinal)) return false;
            IDictionary<string, object> told;
            try { told = new JavaScriptSerializer().DeserializeObject(line.Substring(Mark.Length)) as IDictionary<string, object>; }
            catch (ArgumentException) { return false; }
            catch (InvalidOperationException) { return false; }
            if (told == null) return false;
            object value;
            var game = told.TryGetValue("game", out value) ? value as IDictionary<string, object> : null;
            if (game != null) { Players = Number(game, "players"); Turn = Number(game, "turn"); }
            HostState state;
            if (Known(Text(told, "state"), out state))
            {
                State = state;
                Code = state == HostState.Confirm ? Text(told, "code") : null;
                Page = state == HostState.Confirm ? WebPage(Text(told, "page")) : null;
            }
            return true;
        }
        /// <summary>The state of that name in the engine's own lower case, and no number: Enum.TryParse takes both.</summary>
        public static bool Known(string name, out HostState state)
        {
            foreach (HostState one in Enum.GetValues(typeof(HostState)))
                if (one.ToString().ToLowerInvariant() == name) { state = one; return true; }
            state = HostState.Starting;
            return false;
        }
        /// <summary>Only a web address is ever handed to Windows to open.</summary>
        private static string WebPage(string address)
        {
            Uri page;
            return Uri.TryCreate(address, UriKind.Absolute, out page) && (page.Scheme == "https" || page.Scheme == "http") ? page.AbsoluteUri : null;
        }
        private static string Text(IDictionary<string, object> from, string name) { object value; return from.TryGetValue(name, out value) ? value as string : null; }
        private static int Number(IDictionary<string, object> from, string name) { object value; return from.TryGetValue(name, out value) && value is int ? (int)value : 0; }
    }

    /// <summary>What the site says of this app (public/play/app.json).</summary>
    public sealed class Release
    {
        public string Latest = "", Minimum = "", Page = "";

        /// <summary>Null when it is not what was expected.</summary>
        public static Release Read(string json)
        {
            IDictionary<string, object> told;
            try { told = new JavaScriptSerializer().DeserializeObject(json) as IDictionary<string, object>; }
            catch (ArgumentException) { return null; }
            catch (InvalidOperationException) { return null; }
            if (told == null) return null;
            object latest, minimum, page;
            told.TryGetValue("latest", out latest); told.TryGetValue("minimum", out minimum); told.TryGetValue("page", out page);
            return latest is string && minimum is string && page is string ? new Release { Latest = (string)latest, Minimum = (string)minimum, Page = (string)page } : null;
        }
        /// <summary>Whether that version is too old for the site. What is not a version, as while developing, never is.</summary>
        public bool Refuses(string version)
        {
            Version mine, least;
            return Version.TryParse(version, out mine) && Version.TryParse(Minimum, out least) && mine < least;
        }
        /// <summary>Where to download it: only ever a page of the site itself.</summary>
        public string Address(string site)
        {
            Uri own = new Uri(site), page;
            return Uri.TryCreate(own, Page, out page) && page.Scheme == own.Scheme && page.Authority == own.Authority ? page.AbsoluteUri : site + "/play/computer";
        }
    }

    public enum Act { None, OpenPage, OpenRooms, AskAgain, Retry, Restart, Close, Download }
    public enum Tone { Waiting, Good, Bad }

    /// <summary>What the panel says and offers in each state. The Mac's own are in mac/Sources/Magikita/Words.swift.</summary>
    public sealed class Words
    {
        public static bool Portuguese = CultureInfo.CurrentUICulture.TwoLetterISOLanguageName == "pt";
        public static string T(string pt, string en) { return Portuguese ? pt : en; }
        public string Title, Detail, Link, Button = "";
        public Tone Tone;
        public Act Act;

        public Words(HostStatus host)
        {
            switch (host.State)
            {
                case HostState.Starting:
                    Say(T("Preparando a mesa", "Setting the table"), T("Carregando as cartas. Leva alguns segundos.", "Loading the cards. This takes a few seconds."),
                        Tone.Waiting, T("Aguardando", "Waiting"), Act.None, ""); break;
                case HostState.Confirm:
                    Say(T("Confirme no navegador", "Confirm in your browser"), T("O código da página precisa ser igual a este.", "The code on the page must match this one."),
                        Tone.Waiting, T("Aguardando você", "Waiting for you"), Act.OpenPage, T("Abrir página", "Open the page")); break;
                case HostState.Ready:
                    if (host.Playing) Say(T("Partida em andamento", "Game in progress"),
                        T("Mantenha este computador ligado e com internet. Fechar o app encerra a partida para todos.", "Keep this computer on and online. Closing the app ends the game for everyone."),
                        Tone.Good, T("Conectado", "Connected"), Act.OpenRooms, T("Voltar à mesa", "Back to the table"));
                    else Say(T("Pronto para jogar", "Ready to play"),
                        T("As mesas que você abrir no site vão rodar neste computador.", "The tables you open on the site will run on this computer."),
                        Tone.Good, T("Conectado", "Connected"), Act.OpenRooms, T("Ir para as salas", "Go to the rooms"));
                    break;
                case HostState.Reconnecting:
                    Say(T("Sem conexão", "Not connected"), host.Playing
                            ? T("A partida continua aqui, mas ninguém consegue jogar até a conexão voltar.", "The game is still here, but nobody can play until the connection is back.")
                            : T("Tentando de novo. Confira a internet deste computador.", "Trying again. Check this computer's internet connection."),
                        Tone.Bad, T("Reconectando", "Reconnecting"), Act.Retry, T("Tentar agora", "Try now")); break;
                case HostState.Unreachable:
                    Say(T("O site não respondeu", "The site did not answer"), T("Confira a internet deste computador e tente de novo.", "Check this computer's internet connection and try again."),
                        Tone.Bad, T("Sem conexão", "Not connected"), Act.AskAgain, T("Tentar de novo", "Try again")); break;
                case HostState.Expired:
                    Say(T("O código expirou", "The code expired"), T("Cada código vale por dez minutos.", "Each code lasts ten minutes."),
                        Tone.Waiting, T("Não conectado", "Not connected"), Act.AskAgain, T("Pedir outro código", "Get another code")); break;
                case HostState.Refused:
                    Say(T("Conexão recusada", "Connection refused"), T("O pedido foi recusado no navegador.", "The request was refused in the browser."),
                        Tone.Waiting, T("Não conectado", "Not connected"), Act.AskAgain, T("Pedir outro código", "Get another code")); break;
                case HostState.Disconnected:
                    Say(T("Computador desconectado", "Computer disconnected"),
                        T("Este computador foi desconectado no navegador. Para usá-lo de novo, confirme outro código.", "This computer was disconnected in the browser. To use it again, confirm another code."),
                        Tone.Waiting, T("Não conectado", "Not connected"), Act.AskAgain, T("Conectar de novo", "Connect again")); break;
                case HostState.Replaced:
                    Say(T("Aberto em outro lugar", "Open somewhere else"), T("Outra cópia do app usou esta conexão, então esta parou.", "Another copy of the app took this connection, so this one stopped."),
                        Tone.Waiting, T("Não conectado", "Not connected"), Act.Restart, T("Usar aqui", "Use it here")); break;
                case HostState.Incomplete:
                    Say(T("Extraia a pasta primeiro", "Extract the folder first"),
                        T("Faltam arquivos ao lado do Magikita.exe. Extraia o arquivo .zip inteiro e abra o app na pasta extraída.", "Files are missing next to Magikita.exe. Extract the whole .zip file and open the app in the extracted folder."),
                        Tone.Bad, T("Não conectado", "Not connected"), Act.Close, T("Fechar", "Close")); break;
                case HostState.Outdated:
                    Say(T("Atualize para jogar", "Update to play"),
                        T("Esta versão não funciona mais com o site. Instale a nova: este computador continua conectado à sua conta.", "This version no longer works with the site. Install the new one: this computer stays connected to your account."),
                        Tone.Bad, T("Versão antiga", "Old version"), Act.Download, T("Baixar a versão ", "Download version ") + host.Latest); break;
                default:
                    Say(T("O app parou de rodar as mesas", "The app stopped running tables"),
                        T("Se havia uma partida, ela terminou. O registro técnico mostra o motivo.", "Any game in progress has ended. The technical log shows why."),
                        Tone.Bad, T("Não conectado", "Not connected"), Act.Restart, T("Iniciar de novo", "Start again")); break;
            }
        }
        private void Say(string title, string detail, Tone tone, string link, Act act, string button)
        { Title = title; Detail = detail; Tone = tone; Link = link; Act = act; Button = button; }

        public static string Game(HostStatus host)
        {
            if (!host.Playing) return T("Nenhuma", "None");
            var seats = host.Players + T(" lugares", " seats");
            return host.Turn > 0 ? T("Turno ", "Turn ") + host.Turn + ", " + seats : seats;
        }
        public static string Memory(long bytes)
        {
            return bytes == 0 ? "–" : (bytes / 1073741824.0).ToString("0.0", CultureInfo.GetCultureInfo(Portuguese ? "pt-BR" : "en-US")) + " GB";
        }
    }
}
