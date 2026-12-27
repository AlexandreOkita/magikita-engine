// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Linq;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Documents;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Shapes;
using System.Windows.Shell;

namespace Magikita
{
    /// <summary>The site's own colors (app/play/room.module.css), and the few shapes both windows use.</summary>
    internal static class Paint
    {
        public static readonly Brush Ground = Solid(0xFF101214), Side = Solid(0xFF16191B), Dark = Solid(0xFF0A0C0D), Ink = Solid(0xFFF5F7FA), Soft = Solid(0xFFC3CAD4),
            Gold = Solid(0xFFFDE68A), GoldLit = Solid(0xFFFEF0B4), GoldInk = Solid(0xFF1A1405), Teal = Solid(0xFF5EEAD4), Red = Solid(0xFFF87171), Amber = Solid(0xFFFCD34D),
            Line = Solid(0x1AFFFFFF), Lit = Solid(0x1FFFFFFF);
        public static readonly FontFamily Body = new FontFamily("Segoe UI"), Mono = new FontFamily("Consolas"), Icons = new FontFamily("Segoe MDL2 Assets");

        private static Brush Solid(uint argb)
        {
            var brush = new SolidColorBrush(Color.FromArgb((byte)(argb >> 24), (byte)(argb >> 16), (byte)(argb >> 8), (byte)argb));
            brush.Freeze(); return brush;
        }
        /// <summary>Narrow and heavy, as on the Mac: Bahnschrift comes with Windows 10 and 11.</summary>
        public static TextBlock Title(string text, double size)
        {
            return new TextBlock { Text = text.ToUpper(), FontFamily = new FontFamily("Bahnschrift, Segoe UI"), FontStretch = FontStretches.Condensed, FontWeight = FontWeights.Bold,
                FontSize = size, LineHeight = size, LineStackingStrategy = LineStackingStrategy.BlockLineHeight, TextWrapping = TextWrapping.Wrap };
        }
        public static TextBlock Say(string text, double size, Brush brush)
        { return new TextBlock { Text = text, FontSize = size, Foreground = brush, TextWrapping = TextWrapping.Wrap }; }

        /// <summary>A button drawn here from scratch: Windows' own would turn light blue under the pointer.</summary>
        public static Button Push(object label, Brush ground, Brush lit, Brush ink, Thickness padding, double corner, Action act)
        {
            var frame = new FrameworkElementFactory(typeof(Border), "frame");
            frame.SetValue(Border.CornerRadiusProperty, new CornerRadius(corner));
            frame.SetValue(Border.PaddingProperty, padding);
            frame.SetValue(Border.BackgroundProperty, ground);
            frame.SetValue(Border.BorderThicknessProperty, new Thickness(2));
            frame.SetValue(Border.BorderBrushProperty, Brushes.Transparent);
            var inside = new FrameworkElementFactory(typeof(ContentPresenter));
            inside.SetValue(FrameworkElement.HorizontalAlignmentProperty, HorizontalAlignment.Center);
            inside.SetValue(FrameworkElement.VerticalAlignmentProperty, VerticalAlignment.Center);
            frame.AppendChild(inside);
            var template = new ControlTemplate(typeof(Button)) { VisualTree = frame };
            var over = new Trigger { Property = UIElement.IsMouseOverProperty, Value = true };
            over.Setters.Add(new Setter(Border.BackgroundProperty, lit, "frame"));
            var focused = new Trigger { Property = UIElement.IsKeyboardFocusedProperty, Value = true };
            focused.Setters.Add(new Setter(Border.BorderBrushProperty, Ink, "frame"));
            template.Triggers.Add(over); template.Triggers.Add(focused);
            var button = new Button { Content = label, Template = template, Foreground = ink, Cursor = Cursors.Hand, FocusVisualStyle = null, HorizontalAlignment = HorizontalAlignment.Left };
            button.Click += (from, click) => act();
            return button;
        }
        public static Button Primary(string label, Action act)
        {
            var button = Push(label, Gold, GoldLit, GoldInk, new Thickness(18, 8, 18, 9), 8, act);
            button.FontSize = 14; button.FontWeight = FontWeights.SemiBold; button.IsDefault = true;
            return button;
        }
        public static Button Quiet(string label, Action act)
        {
            var text = new TextBlock { Text = label, TextDecorations = TextDecorations.Underline, FontSize = 12 };
            var button = Push(text, Brushes.Transparent, Lit, Soft, new Thickness(2, 3, 2, 3), 4, act);
            AutomationProperties.SetName(button, label);
            return button;
        }
        /// <summary>No title bar of Windows' own: the panel reaches the top, and the window keeps its shadow and is moved by that strip.</summary>
        public static void Bare(Window window)
        {
            window.Background = Ground; window.Foreground = Ink; window.FontFamily = Body; window.UseLayoutRounding = true;
            TextOptions.SetTextFormattingMode(window, TextFormattingMode.Display);
            WindowChrome.SetWindowChrome(window, new WindowChrome { CaptionHeight = 34, GlassFrameThickness = new Thickness(0, 0, 0, 1), ResizeBorderThickness = new Thickness(0), CornerRadius = new CornerRadius(0), UseAeroCaptionButtons = false });
        }
    }

    internal sealed class Panel : Window
    {
        public const double Wide = 720, Tall = 372, LogTall = 200;
        private readonly Engine engine;
        private readonly StackPanel now = new StackPanel { VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(32, 34, 32, 34) };
        private readonly TextBlock link = Paint.Say("", 14, Paint.Ink), game = Paint.Say("", 14, Paint.Ink), memory = Paint.Say("", 14, Paint.Ink);
        private readonly Ellipse light = new Ellipse { Width = 8, Height = 8, Margin = new Thickness(0, 2, 7, 0) };
        private readonly Button manage, toggle;
        private readonly TextBox log = new TextBox { IsReadOnly = true, BorderThickness = new Thickness(0), Background = Brushes.Transparent, Foreground = Paint.Soft, FontFamily = Paint.Mono, FontSize = 12,
            TextWrapping = TextWrapping.Wrap, VerticalScrollBarVisibility = ScrollBarVisibility.Auto, Padding = new Thickness(12, 10, 12, 4) };
        private readonly Grid logArea = new Grid { Background = Paint.Dark, Visibility = Visibility.Collapsed };
        private string shown;
        private bool leaving;

        public Panel(Engine engine)
        {
            this.engine = engine;
            Title = "Magikita"; Width = Wide; Height = Tall; ResizeMode = ResizeMode.CanMinimize; WindowStartupLocation = WindowStartupLocation.CenterScreen;
            Paint.Bare(this);
            manage = Paint.Quiet(Words.T("Gerenciar conexão no site", "Manage the connection on the site"), engine.OpenPage);
            toggle = Paint.Quiet("", () => ShowLog(logArea.Visibility != Visibility.Visible));
            Content = Build();
            ShowLog(false);
            engine.Changed += Draw;
            Draw();
        }
        /// <summary>What a picture is taken of.</summary>
        public FrameworkElement Drawn { get { return (FrameworkElement)Content; } }
        /// <summary>Closes without a question: Windows itself is shutting down.</summary>
        public void Leave() { leaving = true; }

        private UIElement Build()
        {
            var facts = new StackPanel();
            var state = new DockPanel(); state.Children.Add(light); state.Children.Add(link);
            facts.Children.Add(Fact(Words.T("Conexão", "Connection"), state));
            facts.Children.Add(Fact(Words.T("Partida", "Game"), game));
            facts.Children.Add(Fact(Words.T("Memória em uso", "Memory in use"), memory));
            facts.Children.Add(Fact(Words.T("Versão", "Version"), Paint.Say(engine.Version ?? Words.T("Desenvolvimento", "Development"), 14, Paint.Ink)));
            var links = new StackPanel { VerticalAlignment = VerticalAlignment.Bottom };
            links.Children.Add(manage); links.Children.Add(toggle);
            var side = new Grid { Margin = new Thickness(22, 42, 22, 12) };
            side.Children.Add(facts); side.Children.Add(links);

            var corner = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Top };
            corner.Children.Add(Corner("\uE921", Words.T("Minimizar", "Minimize"), Paint.Lit, () => WindowState = WindowState.Minimized));
            corner.Children.Add(Corner("\uE8BB", Words.T("Fechar", "Close"), Brushes.Firebrick, Close));

            var columns = new Grid();
            columns.ColumnDefinitions.Add(new ColumnDefinition());
            columns.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(268) });
            var right = new Border { Background = Paint.Side, Child = side };
            Grid.SetColumn(right, 1); Grid.SetColumn(corner, 1);
            columns.Children.Add(now); columns.Children.Add(right); columns.Children.Add(corner);

            logArea.RowDefinitions.Add(new RowDefinition());
            logArea.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            AutomationProperties.SetName(log, Words.T("Registro técnico", "Technical log"));
            var copy = Paint.Quiet(Words.T("Copiar registro", "Copy log"), Copy);
            copy.Margin = new Thickness(12, 0, 12, 8); Grid.SetRow(copy, 1);
            logArea.Children.Add(log); logArea.Children.Add(copy);

            var rows = new Grid { Background = Paint.Ground, Width = Wide };
            rows.RowDefinitions.Add(new RowDefinition { Height = new GridLength(Tall) });
            rows.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            Grid.SetRow(logArea, 1); logArea.Height = LogTall;
            rows.Children.Add(columns); rows.Children.Add(logArea);
            return rows;
        }
        private static UIElement Fact(string name, UIElement value)
        {
            var lines = new StackPanel();
            lines.Children.Add(Paint.Say(name, 12, Paint.Soft)); lines.Children.Add(value);
            return new Border { BorderBrush = Paint.Line, BorderThickness = new Thickness(0, 0, 0, 1), Padding = new Thickness(0, 0, 0, 9), Margin = new Thickness(0, 0, 0, 9), Child = lines };
        }
        private static Button Corner(string icon, string name, Brush lit, Action act)
        {
            var button = Paint.Push(new TextBlock { Text = icon, FontFamily = Paint.Icons, FontSize = 10 }, Brushes.Transparent, lit, Paint.Ink, new Thickness(16, 9, 16, 9), 0, act);
            button.Cursor = Cursors.Arrow; button.IsTabStop = false; button.ToolTip = name;
            AutomationProperties.SetName(button, name);
            WindowChrome.SetIsHitTestVisibleInChrome(button, true);
            return button;
        }

        private void Draw()
        {
            var host = engine.Host; var words = new Words(host);
            // Rebuilt only when it says something else, or the button would lose the keyboard at every line of the log.
            var says = words.Title + "\n" + words.Detail + "\n" + host.Code;
            if (says != shown) { shown = says; ShowNow(host, words); }
            link.Text = words.Link; game.Text = Words.Game(host); memory.Text = Words.Memory(engine.Memory);
            light.Fill = words.Tone == Tone.Good ? Paint.Teal : words.Tone == Tone.Bad ? Paint.Red : Paint.Amber;
            manage.Visibility = host.State == HostState.Ready && !host.Playing ? Visibility.Visible : Visibility.Collapsed;
            if (logArea.Visibility == Visibility.Visible) ShowLines();
        }
        private void ShowNow(HostStatus host, Words words)
        {
            now.Children.Clear();
            var title = Paint.Title(words.Title, 44);
            AutomationProperties.SetName(title, words.Title); AutomationProperties.SetLiveSetting(title, AutomationLiveSetting.Polite);
            now.Children.Add(title);
            var detail = Paint.Say(words.Detail, 14, Paint.Soft);
            detail.LineHeight = 20; detail.Margin = new Thickness(0, 10, 0, 0);
            now.Children.Add(detail);
            if (host.Code != null)
            {
                // WPF has no letter spacing: each character stands apart by itself.
                var code = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 12, 0, 0) };
                foreach (var letter in host.Code) code.Children.Add(new TextBlock { Text = letter.ToString(), FontFamily = Paint.Mono, FontSize = 46, FontWeight = FontWeights.Bold, Foreground = Paint.Teal, Margin = new Thickness(0, 0, 10, 0) });
                AutomationProperties.SetName(code, Words.T("Código ", "Code ") + string.Join(" ", host.Code.ToCharArray()));
                now.Children.Add(code);
            }
            if (host.State == HostState.Starting)
                now.Children.Add(new ProgressBar { IsIndeterminate = true, Height = 3, Width = 140, BorderThickness = new Thickness(0), Background = Paint.Line, Foreground = Paint.Gold, HorizontalAlignment = HorizontalAlignment.Left, Margin = new Thickness(0, 24, 0, 0) });
            if (words.Act != Act.None)
            {
                var button = Paint.Primary(words.Button, () => Do(words.Act));
                button.Margin = new Thickness(0, 22, 0, 0);
                now.Children.Add(button);
            }
        }
        private void Do(Act act)
        {
            if (act == Act.OpenPage) engine.OpenPage();
            else if (act == Act.OpenRooms) engine.OpenRooms();
            else if (act == Act.AskAgain) engine.AskAgain();
            else if (act == Act.Retry) engine.RetryNow();
            else if (act == Act.Restart) engine.Restart();
            else if (act == Act.Download) engine.OpenDownload();
            else if (act == Act.Close) Close();
        }
        public void ShowLog(bool visible)
        {
            logArea.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
            Height = visible ? Tall + LogTall : Tall;
            var label = visible ? Words.T("Ocultar registro técnico", "Hide technical log") : Words.T("Mostrar registro técnico", "Show technical log");
            ((TextBlock)toggle.Content).Text = label; AutomationProperties.SetName(toggle, label);
            if (visible) ShowLines();
        }
        private void ShowLines()
        {
            var text = engine.Log.Count == 0 ? Words.T("Nada registrado ainda.", "Nothing logged yet.") : string.Join("\r\n", engine.Log);
            if (text == log.Text) return;
            // Whoever is selecting or reading back is left there.
            bool follow = log.SelectionLength == 0 && log.VerticalOffset + log.ViewportHeight >= log.ExtentHeight - 4;
            log.Text = text;
            if (follow) log.ScrollToEnd();
        }
        private void Copy()
        {
            // Another program may hold the clipboard for a moment.
            try { Clipboard.SetDataObject(string.Join("\r\n", engine.Log), true); } catch (ExternalException) { }
        }

        protected override void OnClosing(System.ComponentModel.CancelEventArgs closing)
        {
            if (!leaving && engine.Host.Playing && !new Question(this).Ask()) closing.Cancel = true;
            base.OnClosing(closing);
        }
        protected override void OnClosed(EventArgs closed) { engine.Changed -= Draw; engine.Stop(); base.OnClosed(closed); }
    }

    /// <summary>Asks before a game ends for everyone. Enter and Esc both keep playing.</summary>
    internal sealed class Question : Window
    {
        private bool end;
        public Question(Window owner)
        {
            if (owner != null) Owner = owner;
            Title = "Magikita"; Width = 420; SizeToContent = SizeToContent.Height; ResizeMode = ResizeMode.NoResize; ShowInTaskbar = false;
            WindowStartupLocation = WindowStartupLocation.CenterOwner;
            Paint.Bare(this);
            var lines = new StackPanel { Margin = new Thickness(26, 24, 26, 24) };
            lines.Children.Add(Paint.Title(Words.T("Encerrar a partida?", "End the game?"), 30));
            var detail = Paint.Say(Words.T("A partida roda neste computador. Ao fechar o app, ela termina para todos os jogadores.", "The game runs on this computer. Closing the app ends it for every player."), 14, Paint.Soft);
            detail.LineHeight = 20; detail.Margin = new Thickness(0, 8, 0, 20);
            lines.Children.Add(detail);
            var keep = Paint.Primary(Words.T("Continuar jogando", "Keep playing"), Close);
            keep.IsCancel = true;
            var stop = Paint.Push(Words.T("Encerrar partida", "End the game"), Brushes.Transparent, Paint.Lit, Paint.Red, new Thickness(14, 8, 14, 9), 8, () => { end = true; Close(); });
            stop.FontSize = 14; stop.Margin = new Thickness(8, 0, 0, 0);
            var buttons = new StackPanel { Orientation = Orientation.Horizontal };
            buttons.Children.Add(keep); buttons.Children.Add(stop);
            lines.Children.Add(buttons);
            Content = lines;
            Loaded += (from, nothing) => keep.Focus();
        }
        public bool Ask() { ShowDialog(); return end; }
    }
}
