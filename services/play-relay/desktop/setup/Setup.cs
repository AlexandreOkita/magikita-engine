// SPDX-License-Identifier: GPL-3.0-or-later
// Installs the Windows app for one person, with no administrator: %LOCALAPPDATA%\Programs\Magikita, the Start menu and the list
// of installed apps. build.ps1 compiles this twice: with the app inside it is the installer, and without it the Uninstall.exe
// that goes next to the app. C# 5 only, as the rest.
//   --quiet          no window: 0 done, 1 failed, 3 Magikita is open
//   --lang pt|en     instead of the language of Windows
using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Runtime.Versioning;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Threading;
using Microsoft.Win32;

[assembly: TargetFramework(".NETFramework,Version=v4.7.2", FrameworkDisplayName = ".NET Framework 4.7.2")]

namespace Magikita
{
    internal static class Setup
    {
        private const string Package = "app.zip", Listed = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\Magikita";
        private static readonly string Local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        private static readonly string Home = Path.Combine(Local, "Programs", "Magikita"), Program = Path.Combine(Home, "Magikita.exe");
        private static readonly string Shortcut = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "Magikita.lnk");
        public static readonly bool Removes = Assembly.GetExecutingAssembly().GetManifestResourceInfo(Package) == null;

        [STAThread]
        private static int Main(string[] given)
        {
            int lang = Array.IndexOf(given, "--lang");
            if (lang >= 0 && lang + 1 < given.Length) Words.Portuguese = given[lang + 1] == "pt";
            var self = Assembly.GetExecutingAssembly().Location;
            if (Removes && string.Equals(Path.GetDirectoryName(self), Home, StringComparison.OrdinalIgnoreCase))
            {
                // A running program cannot delete its own folder, so a copy does it.
                var copy = Path.Combine(Path.GetTempPath(), "Magikita-uninstall.exe");
                File.Copy(self, copy, true);
                Process.Start(new ProcessStartInfo(copy, string.Join(" ", given)) { UseShellExecute = false, WorkingDirectory = Path.GetTempPath() }).Dispose();
                return 0;
            }
            if (given.Contains("--quiet"))
            {
                if (Open()) return 3;
                try { Work(done => { }); return 0; } catch (Exception error) { if (!Expected(error)) throw; return 1; }
            }
            return new Application().Run(new SetupWindow());
        }

        /// <summary>Whether the app is open, by the name it holds (App.cs). It is never closed from here: a game may be running in it.</summary>
        public static bool Open()
        {
            EventWaitHandle held;
            if (!EventWaitHandle.TryOpenExisting("Local\\br.com.magikita.host", out held)) return false;
            held.Dispose(); return true;
        }
        public static bool Expected(Exception error)
        { return error is IOException || error is UnauthorizedAccessException || error is InvalidDataException || error is COMException || error is System.Security.SecurityException; }
        public static void Launch() { Process.Start(new ProcessStartInfo(Program) { UseShellExecute = false, WorkingDirectory = Home }).Dispose(); }

        /// <param name="progress">Told how much is done, from 0 to 1.</param>
        public static void Work(Action<double> progress) { if (Removes) Remove(); else Install(progress); }

        private static void Install(Action<double> progress)
        {
            string fresh = Home + ".new", old = Home + ".old";
            if (Directory.Exists(Home) && !File.Exists(Program) && Directory.EnumerateFileSystemEntries(Home).Any())
                throw new IOException(Home + Words.T(" já existe e não é do Magikita.", " already exists and is not Magikita's."));
            Wipe(fresh);
            using (var packed = Assembly.GetExecutingAssembly().GetManifestResourceStream(Package))
            using (var zip = new ZipArchive(packed, ZipArchiveMode.Read))
            {
                int done = 0;
                foreach (var entry in zip.Entries)
                {
                    var to = Path.GetFullPath(Path.Combine(fresh, entry.FullName));
                    if (!to.StartsWith(fresh + "\\", StringComparison.OrdinalIgnoreCase)) throw new InvalidDataException(entry.FullName);
                    if (entry.Name == "") Directory.CreateDirectory(to);
                    else { Directory.CreateDirectory(Path.GetDirectoryName(to)); entry.ExtractToFile(to, true); }
                    progress(++done / (double)zip.Entries.Count);
                }
            }
            // The version there now goes only once the new one is whole.
            Wipe(old);
            if (Directory.Exists(Home)) Move(Home, old);
            try { Move(fresh, Home); }
            catch (Exception) { if (Directory.Exists(old) && !Directory.Exists(Home)) Move(old, Home); throw; }
            try { Wipe(old); } catch (IOException) { /* The next version tries again. */ } catch (UnauthorizedAccessException) { /* As above. */ }

            dynamic shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell"));
            dynamic link = shell.CreateShortcut(Shortcut);
            link.TargetPath = Program; link.WorkingDirectory = Home; link.Save();
            using (var key = Registry.CurrentUser.CreateSubKey(Listed))
            {
                key.SetValue("DisplayName", "Magikita"); key.SetValue("Publisher", "Magikita");
                key.SetValue("DisplayVersion", Version()); key.SetValue("DisplayIcon", Program); key.SetValue("InstallLocation", Home);
                key.SetValue("UninstallString", "\"" + Path.Combine(Home, "Uninstall.exe") + "\"");
                key.SetValue("QuietUninstallString", "\"" + Path.Combine(Home, "Uninstall.exe") + "\" --quiet");
                key.SetValue("NoModify", 1); key.SetValue("NoRepair", 1);
                key.SetValue("EstimatedSize", (int)(new DirectoryInfo(Home).EnumerateFiles("*", SearchOption.AllDirectories).Sum(file => file.Length) / 1024));
            }
        }
        private static void Remove()
        {
            if (File.Exists(Program)) Wipe(Home);
            Wipe(Home + ".old"); Wipe(Home + ".new");
            // The app's own files, with this computer's code: installing again asks for another.
            Wipe(Path.Combine(Local, "Magikita"));
            File.Delete(Shortcut);
            Registry.CurrentUser.DeleteSubKeyTree(Listed, false);
        }
        private static string Version()
        { return ((AssemblyInformationalVersionAttribute)Attribute.GetCustomAttribute(Assembly.GetExecutingAssembly(), typeof(AssemblyInformationalVersionAttribute))).InformationalVersion; }

        private static void Wipe(string folder) { if (Directory.Exists(folder)) Patiently(() => { if (Directory.Exists(folder)) Directory.Delete(folder, true); }); }
        private static void Move(string from, string to) { Patiently(() => Directory.Move(from, to)); }
        /// <summary>An antivirus holds new files for a moment, and so does an engine that is just ending.</summary>
        private static void Patiently(Action act)
        {
            for (int tries = 0; ; tries++)
            {
                try { act(); return; }
                catch (IOException) { if (tries == 12) throw; }
                catch (UnauthorizedAccessException) { if (tries == 12) throw; }
                Thread.Sleep(400);
            }
        }
    }

    internal sealed class SetupWindow : Window
    {
        private readonly StackPanel lines = new StackPanel { Margin = new Thickness(32, 34, 32, 30), VerticalAlignment = VerticalAlignment.Center };
        private readonly DispatcherTimer waiting = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        private bool working;

        public SetupWindow()
        {
            Title = "Magikita"; Width = 480; Height = 270; ResizeMode = ResizeMode.CanMinimize; WindowStartupLocation = WindowStartupLocation.CenterScreen;
            Paint.Bare(this); Content = lines;
            waiting.Tick += (from, nothing) => { if (!Setup.Open()) { waiting.Stop(); Begin(); } };
            if (Setup.Removes) Show(Words.T("Desinstalar o Magikita?", "Uninstall Magikita?"), Words.T("Este computador deixa de rodar as suas mesas.", "This computer will stop running your tables."), Words.T("Desinstalar", "Uninstall"), Begin);
            else Show(Words.T("Instalar o Magikita", "Install Magikita"), Words.T("Suas mesas vão rodar neste computador. Ocupa cerca de 220 MB.", "Your tables will run on this computer. It takes about 220 MB."), Words.T("Instalar", "Install"), Begin);
        }
        private void Begin()
        {
            if (Setup.Open())
            {
                Show(Words.T("Feche o Magikita", "Close Magikita"), Words.T("Ele está aberto. Se houver uma partida, termine antes: continuamos assim que ele fechar.", "It is open. If there is a game, finish it first: this goes on as soon as it closes."), null, null);
                waiting.Start(); return;
            }
            var bar = new ProgressBar { Height = 3, Maximum = 1, IsIndeterminate = Setup.Removes, BorderThickness = new Thickness(0), Background = Paint.Line, Foreground = Paint.Gold, Margin = new Thickness(0, 24, 0, 0) };
            Show(Setup.Removes ? Words.T("Desinstalando", "Uninstalling") : Words.T("Instalando", "Installing"), Words.T("Leva alguns segundos.", "This takes a few seconds."), null, null);
            lines.Children.RemoveAt(lines.Children.Count - 1); lines.Children.Add(bar);
            working = true;
            ThreadPool.QueueUserWorkItem(nothing =>
            {
                string failed = null; double told = 0;
                try { Setup.Work(done => { if (done - told < .01) return; told = done; Dispatcher.BeginInvoke(new Action(() => bar.Value = done)); }); }
                catch (Exception error) { if (!Setup.Expected(error)) throw; failed = error.Message; }
                Dispatcher.BeginInvoke(new Action(() => End(failed)));
            });
        }
        private void End(string failed)
        {
            working = false;
            if (failed != null) Show(Words.T("Não deu certo", "That did not work"), failed, Words.T("Tentar de novo", "Try again"), Begin);
            else if (Setup.Removes) Show(Words.T("Magikita desinstalado", "Magikita uninstalled"), Words.T("Os arquivos do app foram apagados.", "The app's files were deleted."), null, null);
            else { Setup.Launch(); Close(); }
        }
        private void Show(string title, string detail, string label, Action act)
        {
            lines.Children.Clear();
            lines.Children.Add(Paint.Title(title, 38));
            var said = Paint.Say(detail, 14, Paint.Soft); said.LineHeight = 20; said.Margin = new Thickness(0, 10, 0, 0);
            lines.Children.Add(said);
            var buttons = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 22, 0, 0) };
            if (act != null) buttons.Children.Add(Paint.Primary(label, act));
            var close = Paint.Push(act == null ? Words.T("Fechar", "Close") : Words.T("Cancelar", "Cancel"), System.Windows.Media.Brushes.Transparent, Paint.Lit, Paint.Soft, new Thickness(14, 8, 14, 9), 8, Close);
            close.FontSize = 14; close.IsCancel = true; close.Margin = new Thickness(act == null ? -14 : 8, 0, 0, 0);
            buttons.Children.Add(close);
            lines.Children.Add(buttons);
        }
        /// <summary>Half a copy would be left behind.</summary>
        protected override void OnClosing(System.ComponentModel.CancelEventArgs closing) { closing.Cancel = working; base.OnClosing(closing); }
    }
}
