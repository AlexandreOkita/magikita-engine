// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

namespace Magikita
{
    /// <summary>Runs the Forge bridge that comes next to the app and keeps what it says. Used from the window's thread alone.</summary>
    public sealed class Engine
    {
        private const int LogLines = 400;
        public readonly string Site;
        public readonly List<string> Log = new List<string>();
        public HostStatus Host = new HostStatus();
        public long Memory;
        /// <summary>None while developing, when nothing is ever too old.</summary>
        public string Version = Packed();
        /// <summary>Something the panel shows changed.</summary>
        public event Action Changed;
        private readonly Action<Action> later;
        private Process process;
        private Timer timer, checks;
        private Release release;
        private bool awake;

        /// <param name="later">Runs an action on the window's thread.</param>
        public Engine(string site, Action<Action> later) { Site = site.TrimEnd('/'); this.later = later; }

        public void Start()
        {
            if (process != null) return;
            if (checks == null && Version != null) checks = new Timer(nothing => Check(), null, 0, 3600000);
            Host = new HostStatus(); Log.Clear();
            var engine = new Process();
            try
            {
                if (!Prepare(engine.StartInfo)) { Host.State = HostState.Incomplete; Tell(); return; }
                engine.EnableRaisingEvents = true;
                engine.OutputDataReceived += (from, line) => { if (line.Data != null) later(() => Heard(line.Data, engine)); };
                engine.ErrorDataReceived += (from, line) => { if (line.Data != null) later(() => Heard(line.Data, engine)); };
                // Without a limit this also waits for its last lines, which say why it ended.
                engine.Exited += (from, nothing) => { engine.WaitForExit(); later(() => Ended(engine)); };
                engine.Start();
            }
            catch (Exception error)
            {
                if (!(error is Win32Exception || error is IOException || error is UnauthorizedAccessException)) throw;
                Note(error.Message); Host.State = HostState.Stopped; Tell(); return;
            }
            process = engine;
            engine.BeginOutputReadLine(); engine.BeginErrorReadLine();
            // With Windows set to UTF-8, .NET opens this stream with a byte order mark: it goes on a line of its own.
            Send("");
            timer = new Timer(nothing => later(() => Measure(engine)), null, 2000, 2000);
            Tell();
        }
        public void AskAgain() { Send("again"); }
        public void RetryNow() { Send("retry"); }
        public void Restart() { Stop(); Start(); }
        public void OpenPage() { Open(Host.Page ?? Site + "/play/computer"); }
        public void OpenDownload() { Open(release == null ? Site + "/play/computer" : release.Address(Site)); }
        public void OpenRooms() { Open(Site + "/play"); }

        /// <summary>Ends the engine by closing its input, and by force if it does not leave in time.</summary>
        public void Stop()
        {
            var engine = process;
            if (engine == null) return;
            Forget();
            try { engine.StandardInput.BaseStream.Close(); } catch (IOException) { /* It is already gone. */ }
            try { if (!engine.WaitForExit(4000)) { engine.Kill(); engine.WaitForExit(2000); } }
            catch (InvalidOperationException) { /* It ended in between. */ }
            catch (Win32Exception) { /* As above. */ }
        }

        private void Open(string address)
        {
            try { Process.Start(new ProcessStartInfo(address) { UseShellExecute = true }); }
            catch (Win32Exception error) { Note(address + ": " + error.Message); Tell(); }
        }
        private void Send(string command)
        {
            if (process == null) return;
            var line = Encoding.ASCII.GetBytes(command + "\n");
            try { process.StandardInput.BaseStream.Write(line, 0, line.Length); process.StandardInput.BaseStream.Flush(); }
            catch (IOException) { /* The engine just ended, and says so by itself. */ }
        }
        private void Heard(string line, Process engine)
        {
            if (engine != process) return;
            var page = Host.Page; var before = Host.State;
            if (!Host.Read(line)) Note(line);
            else if (Host.State == HostState.Confirm && Host.Page != page) OpenPage();
            // The first question may have been asked with no internet.
            if (Host.State == HostState.Ready && before != HostState.Ready && Version != null) ThreadPool.QueueUserWorkItem(nothing => Check());
            KeepAwake(Host.Playing);
            Tell();
            Refuse();
        }
        /// <summary>Asks the site whether this version still works with it. No answer changes nothing: the engine says by itself when the site is away.</summary>
        private void Check()
        {
            Release told;
            try
            {
                var ask = (HttpWebRequest)WebRequest.Create(Site + "/play/app.json");
                ask.Timeout = ask.ReadWriteTimeout = 10000;
                using (var answer = ask.GetResponse()) using (var text = new StreamReader(answer.GetResponseStream(), Encoding.UTF8)) told = Release.Read(text.ReadToEnd());
            }
            catch (WebException) { return; }
            catch (IOException) { return; }
            if (told != null) later(() => { release = told; Refuse(); });
        }
        /// <summary>Too old for the site: no more tables, but never in the middle of a game.</summary>
        private void Refuse()
        {
            if (release == null || !release.Refuses(Version) || Host.Playing || Host.State == HostState.Outdated) return;
            Stop(); Note("Version " + Version + " is too old for the site, which asks for " + release.Minimum);
            Host = new HostStatus { State = HostState.Outdated, Latest = release.Latest };
            Tell();
        }
        private static string Packed()
        {
            var version = (AssemblyInformationalVersionAttribute)Attribute.GetCustomAttribute(Assembly.GetExecutingAssembly(), typeof(AssemblyInformationalVersionAttribute));
            return version == null ? null : version.InformationalVersion;
        }
        private void Note(string line)
        {
            Log.Add(line);
            if (Log.Count > LogLines) Log.RemoveRange(0, Log.Count - LogLines);
        }
        private void Ended(Process engine)
        {
            if (engine != process) return;
            Note("The engine ended (" + engine.ExitCode + ").");
            Forget(); Host = new HostStatus { State = HostState.Stopped };
            Tell();
        }
        private void Forget()
        {
            if (timer != null) timer.Dispose();
            timer = null; process = null; Memory = 0;
            KeepAwake(false);
        }
        private void Measure(Process engine)
        {
            if (engine != process) return;
            try { engine.Refresh(); Memory = engine.WorkingSet64; } catch (InvalidOperationException) { return; }
            Tell();
        }
        private void Tell() { if (Changed != null) Changed(); }

        /// <summary>A computer that sleeps would end everybody's game. Windows ties this to the thread, always the window's here.</summary>
        private void KeepAwake(bool playing)
        {
            if (playing == awake) return;
            awake = playing;
            SetThreadExecutionState(playing ? 0x80000001u : 0x80000000u); // ES_CONTINUOUS, with ES_SYSTEM_REQUIRED during a game
        }
        [DllImport("kernel32.dll")] private static extern uint SetThreadExecutionState(uint flags);

        /// <summary>False when the engine is not next to the app, as when only Magikita.exe was copied somewhere.</summary>
        private bool Prepare(ProcessStartInfo start)
        {
            var inside = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "engine");
            var java = Path.Combine(inside, "java", "bin", "java.exe");
            var relay = Path.Combine(inside, "relay.txt");
            if (!File.Exists(java) || !File.Exists(relay) || !Directory.Exists(Path.Combine(inside, "assets")) || !Directory.Exists(Path.Combine(inside, "custom"))) return false;
            var home = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Magikita");
            var custom = Path.Combine(home, "Forge", "custom");
            if (Directory.Exists(custom)) Directory.Delete(custom, true);
            Copy(Path.Combine(inside, "custom"), custom);
            start.FileName = java;
            start.WorkingDirectory = inside;
            start.Arguments = "-Xmx1500m -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8 -cp \"lib/*\" deckbench.bridge.BridgeServer";
            start.UseShellExecute = false; start.CreateNoWindow = true;
            start.RedirectStandardInput = start.RedirectStandardOutput = start.RedirectStandardError = true;
            start.StandardOutputEncoding = start.StandardErrorEncoding = new UTF8Encoding(false);
            var environment = start.EnvironmentVariables;
            environment["PLAY_HOST_PANEL"] = "1";
            if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("PLAY_RELAY_URL"))) environment["PLAY_RELAY_URL"] = File.ReadAllText(relay).Trim();
            environment["PLAY_SITE_URL"] = Site;
            environment["PLAY_HOST_TOKEN_FILE"] = Path.Combine(home, "connection");
            // Forge keeps its files under these two; here they are the app's own, so an installed Forge is left alone.
            environment["APPDATA"] = home; environment["LOCALAPPDATA"] = home;
            environment["FORGE_ASSETS"] = Path.Combine(inside, "assets").Replace('\\', '/') + "/";
            environment["FORGE_BOT_AGENT"] = "rl.play.TabAgent:mode=full";
            environment.Remove("FORGE_DEV_REVEAL");
            return true;
        }
        private static void Copy(string from, string to)
        {
            Directory.CreateDirectory(to);
            foreach (var file in Directory.GetFiles(from)) File.Copy(file, Path.Combine(to, Path.GetFileName(file)), true);
            foreach (var folder in Directory.GetDirectories(from)) Copy(folder, Path.Combine(to, Path.GetFileName(folder)));
        }
    }
}
