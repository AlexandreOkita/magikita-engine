// SPDX-License-Identifier: GPL-3.0-or-later
// The Windows app that hosts games: a panel over the Forge bridge in the folder next to it.
//   --state <name>   shows one state with example data and runs nothing ("game" is a game in progress)
//   --shots <folder> writes a picture of every state there and ends
//   --lang pt|en     instead of the language of Windows
using System;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Runtime.Versioning;
using System.Threading;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

// Without this WPF behaves as it did in 2010: blurred on a screen with another scale, among other things.
[assembly: TargetFramework(".NETFramework,Version=v4.7.2", FrameworkDisplayName = ".NET Framework 4.7.2")]

namespace Magikita
{
    internal static class App
    {
        private static string[] arguments;
        private static string After(string flag) { int at = Array.IndexOf(arguments, flag); return at >= 0 && at + 1 < arguments.Length ? arguments[at + 1] : null; }

        [STAThread]
        private static int Main(string[] given)
        {
            arguments = given;
            if (After("--lang") != null) Words.Portuguese = After("--lang") == "pt";
            var site = Environment.GetEnvironmentVariable("MAGIKITA_SITE");
            if (string.IsNullOrEmpty(site)) site = "https://www.magikita.com.br";
            var app = new Application { ShutdownMode = ShutdownMode.OnMainWindowClose };
            Action<Action> later = action => app.Dispatcher.BeginInvoke(DispatcherPriority.Normal, action);

            if (After("--shots") != null) return Pictures(site, later, After("--shots"));
            if (After("--state") != null)
            {
                var example = Example(site, later, After("--state"));
                return example == null ? 2 : app.Run(new Panel(example));
            }
            // A second copy would take the first one's connection, and its game: it shows the first instead.
            bool first;
            using (var call = new EventWaitHandle(false, EventResetMode.AutoReset, "Local\\br.com.magikita.host", out first))
            {
                if (!first) { AllowSetForegroundWindow(-1); call.Set(); return 0; }
                var engine = new Engine(site, later);
                var panel = new Panel(engine);
                var waiting = ThreadPool.RegisterWaitForSingleObject(call, (state, late) => later(() =>
                {
                    if (panel.WindowState == WindowState.Minimized) panel.WindowState = WindowState.Normal;
                    panel.Activate();
                }), null, Timeout.Infinite, false);
                app.SessionEnding += (from, ending) => panel.Leave();
                panel.Loaded += (from, nothing) => engine.Start();
                try { return app.Run(panel); }
                finally { engine.Stop(); waiting.Unregister(null); }
            }
        }
        [DllImport("user32.dll")] private static extern bool AllowSetForegroundWindow(int process);

        private static Engine Example(string site, Action<Action> later, string name)
        {
            HostState state;
            if (!HostStatus.Known(name == "game" || name == "log" ? "ready" : name, out state)) return null;
            var host = new HostStatus { State = state };
            if (state == HostState.Confirm) host.Code = "T662";
            if (state == HostState.Outdated) host.Latest = "0.2.0";
            if (name == "game") { host.Players = 4; host.Turn = 6; }
            bool idle = state == HostState.Starting || state == HostState.Stopped || state == HostState.Incomplete || state == HostState.Outdated;
            var engine = new Engine(site, later) { Host = host, Memory = idle ? 0 : name == "game" ? 1720000000 : 1180000000 };
            engine.Log.Add("Connected to the relay: rooms can now run on this computer");
            return engine;
        }
        private static int Pictures(string site, Action<Action> later, string folder)
        {
            Directory.CreateDirectory(folder);
            foreach (var name in Enum.GetNames(typeof(HostState)).Select(one => one.ToLowerInvariant()).Concat(new[] { "game", "log" }))
            {
                var panel = new Panel(Example(site, later, name));
                if (name == "log") panel.ShowLog(true);
                Picture(panel, panel.Drawn, Panel.Wide, panel.Height, Path.Combine(folder, name + ".png"));
            }
            var question = new Question(null);
            Picture(question, (FrameworkElement)question.Content, 420, double.PositiveInfinity, Path.Combine(folder, "closing.png"));
            return 0;
        }
        /// <summary>Draws a window's content without opening it, at twice the size.</summary>
        private static void Picture(Window window, FrameworkElement content, double wide, double tall, string file)
        {
            window.Content = null;
            var frame = new System.Windows.Controls.Border { Background = Paint.Ground, Child = content };
            System.Windows.Documents.TextElement.SetFontFamily(frame, Paint.Body);
            System.Windows.Documents.TextElement.SetForeground(frame, Paint.Ink);
            frame.Measure(new Size(wide, tall));
            frame.Arrange(new Rect(frame.DesiredSize));
            frame.UpdateLayout();
            var image = new RenderTargetBitmap((int)(frame.ActualWidth * 2), (int)(frame.ActualHeight * 2), 192, 192, PixelFormats.Pbgra32);
            image.Render(frame);
            var png = new PngBitmapEncoder(); png.Frames.Add(BitmapFrame.Create(image));
            using (var to = File.Create(file)) png.Save(to);
        }
    }
}
