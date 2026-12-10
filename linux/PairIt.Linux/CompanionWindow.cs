using System.Net.NetworkInformation;
using System.Net.Sockets;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Controls.Primitives;
using Avalonia.Styling;
using Avalonia.Layout;
using Avalonia.Input.Platform;
using Avalonia.Media;
using Avalonia.Media.Imaging;
using Avalonia.Threading;
using PairIt.Core;
using QRCoder;

namespace PairIt.Linux;

internal sealed class CompanionWindow : Window
{
    private readonly ComboBox outputs = new() { Foreground = Brush.Parse("#171717"), Background = Brush.Parse("#EEEEEE"), HorizontalAlignment = HorizontalAlignment.Stretch };
    private readonly ComboBox addresses = new() { Foreground = Brush.Parse("#171717"), Background = Brush.Parse("#EEEEEE"), HorizontalAlignment = HorizontalAlignment.Stretch };
    private readonly TextBlock status = Label("Getting ready…");
    private readonly Button phone = new() { Content = "Phone headphones" }, computer = new() { Content = "Computer speakers" };
    private readonly Button playback = new() { Content = "Resume audio", Height = 40 };
    private readonly Button refreshAudio = new() { Content = "Refresh audio", Height = 40 };
    private readonly Grid playbackRow = new() { ColumnDefinitions = new ColumnDefinitions("*,*"), ColumnSpacing = 8 };
    private bool playbackBusy, refreshingAudio;
    private readonly Button show = new() { Content = "Pair a phone" };
    private LocalIdentity? identity;
    private DesktopSessions? sessions;
    private RelayServer? server;
    private ComputerDiscovery? discovery;
    private NearbyPhones? nearbyPhones;
    private FileStream? instance;
    private bool busy, closing, closed;
    private string? connectingPhone, renderedConnecting;
    private CancellationTokenSource? connectCts;
    private IReadOnlyList<NearbyPhone> renderedPaired = [];
    private int lastPairedCount;
    private Window? pairingWindow, settingsWindow;
    private DesktopTray? tray;
    private bool expandedForPlayback;
    private readonly StackPanel outputArea = new() { Spacing = 7 };
    private readonly StackPanel pairedPhonesPanel = new() { Spacing = 6, IsVisible = false };
    private readonly Button disconnect = new() { Content = "Disconnect" };
    private readonly Button updateNotice = new() { IsVisible = false, HorizontalAlignment = HorizontalAlignment.Stretch,
        Background = Brush.Parse("#E8F0FA"), Foreground = Brush.Parse("#173C68"), CornerRadius = new CornerRadius(9), MinHeight = 36 };
    private readonly ReleaseUpdates? releaseUpdates;
    private readonly InstallerProgress installer = new();
    private readonly UpdatePromptPolicy updatePrompts = new();
    private Task InstallUpdateAsync() => releaseUpdates?.Available is { } entry ? installer.StartOrCancelAsync(entry.Build, () => { Close(); return Task.CompletedTask; }) : Task.CompletedTask;
    private readonly DispatcherTimer? updateTimer;

    public CompanionWindow(bool startServices = true)
    {
        Title = "PairIt - AudioRelay"; Width = 340; Height = 230; MinWidth = 300; MinHeight = 220;
        CanResize = true; WindowStartupLocation = WindowStartupLocation.CenterScreen; RequestedThemeVariant = ThemeVariant.Light;
        Background = Brush.Parse("#FAFAFA"); Foreground = Brush.Parse("#171717");
        var panel = new StackPanel { Margin = new Thickness(14, 10, 14, 12), Spacing = 10 };
        var header = new DockPanel { Height = 28, LastChildFill = false };
        var settings = new Button { Content = "⚙", Width = 32, Height = 28, Padding = new Thickness(0) };
        settings.Click += (_, _) => ShowSettings(); DockPanel.SetDock(settings, Dock.Right); header.Children.Add(settings);
        var brand = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 7, VerticalAlignment = VerticalAlignment.Center };
        try { using var stream = Avalonia.Platform.AssetLoader.Open(new Uri("avares://PairIt/PairIt.ico")); brand.Children.Add(new Image { Source = new Bitmap(stream), Width = 22, Height = 22 }); } catch (IOException) { }
        brand.Children.Add(new TextBlock { Foreground = Brush.Parse("#171717"), Text = "PairIt", FontSize = 17, FontWeight = FontWeight.SemiBold, VerticalAlignment = VerticalAlignment.Center }); header.Children.Add(brand); panel.Children.Add(header);
        panel.Children.Add(new TextBlock { Foreground = Brush.Parse("#171717"), Text = Environment.MachineName, FontSize = 15, FontWeight = FontWeight.SemiBold, TextTrimming = TextTrimming.CharacterEllipsis });
        status.FontSize = 12; status.Text = "No phones connected"; status.MinHeight = 38; panel.Children.Add(status);
        outputArea.Children.Add(new TextBlock { Text = "Audio output", FontSize = 10, Foreground = Brush.Parse("#666666") });
        phone.Content = "Phone"; computer.Content = "Computer";
        var segment = new Grid { ColumnDefinitions = new ColumnDefinitions("*,*"), Height = 36 };
        Grid.SetColumn(computer, 1); segment.Children.Add(phone); segment.Children.Add(computer);
        outputArea.Children.Add(new Border { Background = Brush.Parse("#EEEEEE"), CornerRadius = new CornerRadius(12), Padding = new Thickness(3), Child = segment }); panel.Children.Add(outputArea);
        Grid.SetColumn(refreshAudio, 1);
        playbackRow.Children.Add(playback);
        playbackRow.Children.Add(refreshAudio);
        panel.Children.Add(playbackRow);
        playback.Click += async (_, _) => {
            if (playbackBusy || refreshingAudio || sessions == null) return;
            bool playing = sessions.Status.ActiveReceivers == 0 || sessions.Status.ComputerOutput; playbackBusy = true; playback.IsEnabled = false; refreshAudio.IsEnabled = false;
            var loading = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, HorizontalAlignment = HorizontalAlignment.Center };
            loading.Children.Add(new PlaybackSpinner()); loading.Children.Add(new TextBlock { Foreground = Brushes.White, Text = playing ? "Resuming…" : "Pausing…" }); playback.Content = loading;
            try { await sessions.RequestPlaybackAsync(playing); } catch (Exception error) { status.Text = error.Message; }
            finally { playbackBusy = false; UpdateButtons(); }
        };
        refreshAudio.Click += async (_, _) => {
            if (refreshingAudio || playbackBusy || busy || sessions == null) return;
            refreshingAudio = true; refreshAudio.Content = "Refreshing…"; UpdateButtons();
            try { await sessions.RefreshAudioAsync(); } catch { status.Text = "Could not refresh audio. Try again."; }
            finally { refreshingAudio = false; refreshAudio.Content = "Refresh audio"; UpdateButtons(); }
        };
        playback.CornerRadius = new CornerRadius(12); playback.HorizontalContentAlignment = HorizontalAlignment.Center; playback.Background = Brush.Parse("#111111"); playback.Foreground = Brushes.White; playback.HorizontalAlignment = HorizontalAlignment.Stretch;
        refreshAudio.CornerRadius = new CornerRadius(12); refreshAudio.HorizontalContentAlignment = HorizontalAlignment.Center; refreshAudio.Background = Brush.Parse("#EEEEEE"); refreshAudio.Foreground = Brushes.Black; refreshAudio.HorizontalAlignment = HorizontalAlignment.Stretch;
        panel.Children.Add(pairedPhonesPanel);
        show.Content = "Pair a phone";
        var actions = new Grid { ColumnDefinitions = new ColumnDefinitions("*,*"), Height = 36 };
        Grid.SetColumn(disconnect, 1); actions.Children.Add(show); actions.Children.Add(disconnect); panel.Children.Add(actions);
        disconnect.Click += async (_, _) => { await ChangeAsync(() => sessions!.ConfigureAsync(sessions.CurrentSettings with { SharingEnabled = false, MicrophoneEnabled = false })); UpdateButtons(); };
        foreach (var button in new[] { phone, computer, show, disconnect, settings }) {
            button.Background = Brushes.Transparent; button.Foreground = Brushes.Black; button.CornerRadius = new CornerRadius(9);
            button.Padding = new Thickness(6, 3); button.HorizontalAlignment = HorizontalAlignment.Stretch;
        }
        panel.Children.Add(updateNotice);
        updateNotice.Click += async (_, _) => await InstallUpdateAsync();
        installer.Changed += UpdateReleaseNotice;
        if (startServices) {
            releaseUpdates = new ReleaseUpdates();
            updateTimer = new DispatcherTimer { Interval = TimeSpan.FromMinutes(15) };
            updateTimer.Tick += async (_, _) => await releaseUpdates.CheckAsync();
            updateTimer.Start();
            releaseUpdates.Changed += () => Dispatcher.UIThread.Post(async () => {
                UpdateReleaseNotice();
                if (!releaseUpdates.Checking) await PromptForUpdateAsync();
            });
            Activated += async (_, _) => { if (!closing) await releaseUpdates.CheckAsync(); };
        }
        Content = ScrollContent(panel);
        outputs.SelectionChanged += (_, _) => UpdateButtons();
        addresses.SelectionChanged += (_, _) => HideCode();
        phone.Click += async (_, _) => await ChangeAsync(() => sessions!.SetComputerOutputAsync(false));
        computer.Click += async (_, _) => await ChangeAsync(() => sessions!.SetComputerOutputAsync(true));
        show.Click += async (_, _) => { try { await PairAsync(); } catch { status.Text = "Could not show pairing code."; } };
        Opened += (_, _) => {
            FitToScreen(this);
            if (startServices && !Program.SmokeTest) {
                try { tray = new DesktopTray(this); } catch (Exception) { /* The taskbar remains available without tray support. */ }
            }
        };
        if (startServices) Opened += async (_, _) => { await StartAsync(); await releaseUpdates!.CheckAsync(); };
        Closing += async (_, e) => {
            if (closed) return;
            e.Cancel = true;
            if (closing) return;
            closing = true; connectCts?.Cancel(); connectCts?.Dispose(); installer.Dispose(); updateTimer?.Stop(); releaseUpdates?.Dispose(); UpdateButtons();
            try { nearbyPhones?.Dispose(); discovery?.Dispose(); if (server != null) await server.DisposeAsync(); }
            finally { tray?.Dispose(); identity?.Dispose(); instance?.Dispose(); closed = true; Close(); }
        };
        UpdateButtons();
    }
    private async Task PromptForUpdateAsync()
    {
        if (closing || installer.Busy || releaseUpdates?.Available is not { } entry ||
            !updatePrompts.TryPresent(entry.Build, DateTimeOffset.UtcNow)) return;
        bool install = false;
        try {
            Show(); WindowState = WindowState.Normal; Activate();
            var dialog = CreateDialog("PairIt update available", 380, 240);
            var later = new Button { Content = "Later", Foreground = Brushes.Black, Background = Brush.Parse("#EEEEEE"), CornerRadius = new CornerRadius(12), MinHeight = 40 };
            var update = new Button { Content = "Update app", Foreground = Brushes.White, Background = Brush.Parse("#111111"), CornerRadius = new CornerRadius(12), MinHeight = 40 };
            later.Click += (_, _) => dialog.Close(false);
            update.Click += (_, _) => dialog.Close(true);
            var actions = new Grid { ColumnDefinitions = new ColumnDefinitions("*,*"), ColumnSpacing = 10 };
            Grid.SetColumn(update, 1); actions.Children.Add(later); actions.Children.Add(update);
            dialog.Content = ScrollContent(new StackPanel { Margin = new Thickness(20), Spacing = 18, Children = {
                new TextBlock { Text = "Update available", FontSize = 22, FontWeight = FontWeight.SemiBold, Foreground = Brushes.Black },
                Label($"PairIt {entry.Version} is ready. Download and install the update, then PairIt will reopen."), actions
            } });
            install = await dialog.ShowDialog<bool>(this);
        } finally { updatePrompts.Dismiss(); }
        if (install && !closing && !installer.Busy) await InstallUpdateAsync();
    }
    private void UpdateReleaseNotice()
    {
        if (closing) return;
        updateNotice.IsVisible = releaseUpdates?.Available != null || installer.Status != null;
        updateNotice.IsEnabled = releaseUpdates?.Available != null && (!installer.Busy || installer.CanCancel);
        updateNotice.Content = new TextBlock { Foreground = Brush.Parse("#171717"), Text = installer.Status ?? $"Download & install · {releaseUpdates?.Available?.Version}", TextWrapping = TextWrapping.Wrap };
    }
    private static ScrollViewer ScrollContent(Control content) => new() {
        Content = content, HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto
    };
    private static Window CreateDialog(string title, double width, double height)
    {
        var dialog = new Window {
            Title = title, Width = width, Height = height, MinWidth = 280, MinHeight = 220,
            CanResize = true, ShowInTaskbar = false, Background = Brushes.White, Foreground = Brush.Parse("#171717"),
            RequestedThemeVariant = ThemeVariant.Light, WindowStartupLocation = WindowStartupLocation.CenterOwner
        };
        dialog.Opened += (_, _) => FitToScreen(dialog);
        return dialog;
    }
    private static void FitToScreen(Window window)
    {
        var screen = window.Screens.ScreenFromWindow(window);
        if (screen == null) return;
        // WorkingArea is physical pixels; dimensions are logical pixels. Leave room for decorations.
        var width = Math.Max(160, screen.WorkingArea.Width / window.RenderScaling - 32);
        var height = Math.Max(140, screen.WorkingArea.Height / window.RenderScaling - 64);
        window.MinWidth = Math.Min(window.MinWidth, width);
        window.MinHeight = Math.Min(window.MinHeight, height);
        window.MaxHeight = height;
        window.Width = Math.Min(window.Width, width);
        window.Height = Math.Min(window.Height, height);
        // CenterOwner can calculate a position using the pre-clamped dialog size.
        // Window managers differ in whether they correct that position afterward.
        var area = screen.WorkingArea;
        var right = Math.Max(area.X, area.Right - (int)Math.Ceiling(window.Width * window.RenderScaling));
        var bottom = Math.Max(area.Y, area.Bottom - (int)Math.Ceiling(window.Height * window.RenderScaling));
        var safeLeft = Math.Min(right, area.X + (int)(8 * window.RenderScaling));
        var safeTop = Math.Min(bottom, area.Y + (int)(24 * window.RenderScaling));
        window.Position = new PixelPoint(Math.Clamp(window.Position.X, safeLeft, right),
            Math.Clamp(window.Position.Y, safeTop, bottom));
    }
    private static TextBlock Label(string text) => new() { Foreground = Brush.Parse("#171717"), Text = text, TextWrapping = TextWrapping.Wrap, FontSize = 14 };
    private static TextBlock Heading(string text) => new() { Foreground = Brush.Parse("#171717"), Text = text, FontSize = 12, FontWeight = FontWeight.SemiBold };
    private async Task StartAsync()
    {
        try
        {
            identity = LocalIdentity.LoadOrCreate();
            var lockPath = Path.Combine(LocalIdentity.DirectoryPath, "running.lock");
            if (new FileInfo(lockPath).LinkTarget != null) throw new IOException();
            instance = new FileStream(lockPath, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None);
            sessions = new DesktopSessions(new LinuxAudioEndpoints());
            nearbyPhones = new NearbyPhones(Path.Combine(LocalIdentity.DirectoryPath, "paired-phones.json"), identity.Token, identity.Pin);
            nearbyPhones.Changed += _ => Dispatcher.UIThread.Post(RenderPairedPhones);
            sessions.StatusChanged += value => Dispatcher.UIThread.Post(() => {
                if (closing) return;
                var phones = sessions.Phones;
                nearbyPhones?.Remember(phones);
                if (connectingPhone != null && phones.Any(p => p.InstallationId == connectingPhone))
                {
                    connectingPhone = null;
                    connectCts?.Cancel();
                }
                status.Text = ConnectionStatus(value);
                UpdateButtons();
                RenderPairedPhones();
            });
            sessions.PairingAcknowledged += () => Dispatcher.UIThread.Post(() => { status.Text = ConnectionStatus(sessions.Status); pairingWindow?.Close(); UpdateButtons(); RenderPairedPhones(); });
            server = new RelayServer(identity.Certificate, identity.Token, sessions); server.Start();
            discovery = new ComputerDiscovery(identity.Pin, "linux", Environment.MachineName);
            RefreshAddresses();
            await RefreshAsync();
            RenderPairedPhones();
            if (Program.SmokeTest) {
                Console.WriteLine("PASS: Linux graphical companion opened.");
                var timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) }; timer.Tick += (_, _) => { timer.Stop(); Close(); }; timer.Start();
            }
        }
        catch { status.Text = "Could not start. Check that PairIt is not already running, port 5002 is free, and your PairIt data directory is private. See START-HERE.txt."; }
        UpdateButtons();
    }
    private void RefreshAddresses()
    {
        var previous = addresses.SelectedItem as string;
        var available = NetworkInterface.GetAllNetworkInterfaces()
            .Where(n => n.OperationalStatus == OperationalStatus.Up && n.NetworkInterfaceType != NetworkInterfaceType.Loopback)
            .SelectMany(n => n.GetIPProperties().UnicastAddresses)
            .Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork)
            .Select(a => a.Address.ToString()).Distinct().ToArray();
        addresses.ItemsSource = available;
        addresses.SelectedItem = available.Contains(previous) ? previous : available.FirstOrDefault();
    }
    private string ConnectionStatus(DesktopStatus value) => value.MicrophoneActive ? "Phone microphone active" : sessions?.CurrentSettings.MicrophoneEnabled == true ? "Ready for phone microphone" : value.Receivers > 0
        ? value.PhoneNames + "\n" +
          (value.ActiveReceivers > 0 && !value.ComputerOutput ? "Listening" : value.ComputerOutput ? "Computer output" : "Paused")
        : "No phones connected";
    private async Task RefreshAsync()
    {
        await ChangeAsync(async () => {
            var previous = (outputs.SelectedItem as AudioOutput)?.Monitor;
            var items = (await PulseAudio.ListAsync()).Where(o => !o.IsRelay).ToArray(); outputs.ItemsSource = items;
            outputs.SelectedItem = items.FirstOrDefault(o => o.Monitor == previous) ?? items.FirstOrDefault();
            status.Text = items.Length == 0 ? "Choose an audio source in Settings." : sessions == null ? "No phones connected" : ConnectionStatus(sessions.Status);
        });
    }
    private async Task ChangeAsync(Func<Task> action)
    {
        if (busy || closing) return;
        busy = true; UpdateButtons();
        try { await action(); }
        catch { status.Text = "Audio action failed. Install pulseaudio-utils, check your PipeWire/PulseAudio session and selected output, then try again."; }
        finally { busy = false; UpdateButtons(); }
    }
    private void UpdateButtons()
    {
        var running = sessions?.CurrentSettings.SharingEnabled == true;
        var ready = sessions?.Status.Receivers > 0;
        ExpandForPlayback(ready);
        playbackRow.IsVisible = ready;
        playback.IsVisible = ready; playback.IsEnabled = ready && !playbackBusy && !refreshingAudio && !closing;
        if (!playbackBusy) playback.Content = sessions?.Status.ActiveReceivers > 0 && sessions?.Status.ComputerOutput != true ? "Pause audio" : "Resume audio";
        refreshAudio.IsVisible = ready;
        refreshAudio.IsEnabled = ready && sessions?.Status.ActiveReceivers > 0 && sessions?.Status.ComputerOutput != true && !busy && !playbackBusy && !refreshingAudio && !closing;
        outputArea.IsVisible = ready; disconnect.IsVisible = ready || running || sessions?.CurrentSettings.MicrophoneEnabled == true;
        Grid.SetColumnSpan(show, disconnect.IsVisible ? 1 : 2);
        disconnect.IsEnabled = !busy && !closing && sessions != null;
        phone.IsEnabled = computer.IsEnabled = !busy && !closing && running;
        var onComputer = sessions?.Status.ComputerOutput == true;
        phone.Background = onComputer ? Brush.Parse("#EEEEEE") : Brush.Parse("#111111");
        phone.Foreground = onComputer ? Brushes.Black : Brushes.White;
        computer.Background = onComputer ? Brush.Parse("#111111") : Brush.Parse("#EEEEEE");
        computer.Foreground = onComputer ? Brushes.White : Brushes.Black;
        show.IsEnabled = !busy && !closing && server != null;
    }
    internal void ExpandForPlayback(bool connected)
    {
        if (connected == expandedForPlayback) return;
        expandedForPlayback = connected;
        UpdateWindowHeight();
    }
    private void UpdateWindowHeight()
    {
        var baseHeight = expandedForPlayback ? 350 : 230;
        var savedHeight = lastPairedCount == 0 ? 0 : 28 + lastPairedCount * 48;
        Height = Math.Min(MaxHeight, baseHeight + savedHeight);
        FitToScreen(this);
    }
    private void RenderPairedPhones()
    {
        if (closing) return;
        var saved = nearbyPhones == null || sessions == null
            ? Array.Empty<NearbyPhone>()
            : NearbyPhones.FilterReconnectable(nearbyPhones.Current, sessions.Phones).Take(4).ToArray();
        if (renderedConnecting == connectingPhone && saved.Length == renderedPaired.Count &&
            saved.Zip(renderedPaired).All(pair => pair.First.Id == pair.Second.Id && pair.First.Name == pair.Second.Name &&
                pair.First.Available == pair.Second.Available && pair.First.AllIds.SequenceEqual(pair.Second.AllIds))) return;
        renderedPaired = saved;
        renderedConnecting = connectingPhone;
        pairedPhonesPanel.Children.Clear();
        pairedPhonesPanel.IsVisible = saved.Length > 0;
        if (saved.Length > 0)
        {
            pairedPhonesPanel.Children.Add(new TextBlock
            {
                Text = "PAIRED PHONES", FontSize = 10, FontWeight = FontWeight.Medium,
                Foreground = Brush.Parse("#666666"), Margin = new Thickness(0, 2, 0, 0)
            });
            foreach (var item in saved)
            {
                var row = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto,Auto"), ColumnSpacing = 6 };
                var info = new StackPanel { Spacing = 1, VerticalAlignment = VerticalAlignment.Center };
                info.Children.Add(new TextBlock { Text = item.Name, FontSize = 12, FontWeight = FontWeight.SemiBold, Foreground = Brush.Parse("#171717"), TextTrimming = TextTrimming.CharacterEllipsis });
                info.Children.Add(new TextBlock { Text = item.Available ? "PairIt is open on this phone" : "Open PairIt on this phone to connect", FontSize = 10, Foreground = Brush.Parse("#666666"), TextTrimming = TextTrimming.CharacterEllipsis });
                var connect = new Button
                {
                    Content = connectingPhone == item.Id ? "Connecting" : "Connect",
                    IsEnabled = item.Available && connectingPhone == null && !busy && !closing,
                    Background = item.Available ? Brush.Parse("#111111") : Brush.Parse("#B0B0B0"),
                    Foreground = Brushes.White, CornerRadius = new CornerRadius(14),
                    Padding = new Thickness(11, 5), FontSize = 11, FontWeight = FontWeight.SemiBold,
                    VerticalAlignment = VerticalAlignment.Center
                };
                ToolTip.SetTip(connect, item.Available ? $"Connect {item.Name} and start listening" : $"Open PairIt on {item.Name} first");
                connect.Click += async (_, _) => await ConnectPhoneAsync(item);
                var forget = new Button
                {
                    Content = "×", Width = 28, Height = 28, Padding = new Thickness(0),
                    HorizontalContentAlignment = HorizontalAlignment.Center, VerticalContentAlignment = VerticalAlignment.Center,
                    Background = Brushes.Transparent, Foreground = Brush.Parse("#666666"),
                    CornerRadius = new CornerRadius(9), FontSize = 14, VerticalAlignment = VerticalAlignment.Center
                };
                ToolTip.SetTip(forget, $"Forget {item.Name} on this computer");
                Avalonia.Automation.AutomationProperties.SetName(forget, $"Forget {item.Name}");
                forget.Click += (_, _) => ForgetPhone(item);
                Grid.SetColumn(info, 0); Grid.SetColumn(connect, 1); Grid.SetColumn(forget, 2);
                row.Children.Add(info); row.Children.Add(connect); row.Children.Add(forget);
                pairedPhonesPanel.Children.Add(row);
            }
        }
        if (lastPairedCount != saved.Length)
        {
            lastPairedCount = saved.Length;
            UpdateWindowHeight();
        }
    }
    private void ForgetPhone(NearbyPhone item)
    {
        if (connectingPhone != null && item.AllIds.Contains(connectingPhone))
        {
            connectingPhone = null;
            connectCts?.Cancel();
        }
        nearbyPhones?.Forget(item.AllIds);
        RenderPairedPhones();
    }
    private async Task ConnectPhoneAsync(NearbyPhone item)
    {
        if (sessions == null || server == null || nearbyPhones == null || connectingPhone != null || busy || closing) return;
        if (!sessions.CurrentSettings.SharingEnabled)
        {
            if (outputs.SelectedItem is not AudioOutput selected) { status.Text = "Choose an audio source in Settings."; return; }
            await ChangeAsync(() => sessions.ConfigureAsync(new DesktopSettings(SourceEndpointId: selected.Monitor, SharingEnabled: true)));
            if (!sessions.CurrentSettings.SharingEnabled) return;
        }
        connectingPhone = item.Id;
        RenderPairedPhones();
        server.ExpectConnection(item.Id);
        connectCts?.Cancel(); connectCts?.Dispose();
        var cts = new CancellationTokenSource();
        connectCts = cts;
        var sent = await nearbyPhones.RequestConnectionAsync(item.Id, cts.Token);
        if (closing) return;
        if (!sent)
        {
            if (connectingPhone == item.Id) connectingPhone = null;
            status.Text = "Couldn’t reach that phone. Open PairIt on it, on the same Wi-Fi.";
            RenderPairedPhones();
            return;
        }
        try { await Task.Delay(TimeSpan.FromSeconds(20), cts.Token); }
        catch (OperationCanceledException) { return; }
        if (!closing && connectingPhone == item.Id)
        {
            connectingPhone = null;
            status.Text = "The phone didn’t connect. Keep PairIt open on it and try again.";
            RenderPairedPhones();
        }
    }
    private async Task PairAsync()
    {
        if (sessions == null || identity == null) return;
        if (pairingWindow != null) { pairingWindow.Activate(); return; }
        RefreshAddresses();
        if (addresses.SelectedItem is not string) { status.Text = "Connect this computer to your local network, then try again."; return; }
        if (!sessions.CurrentSettings.SharingEnabled) {
            if (outputs.SelectedItem is not AudioOutput selected) { status.Text = "Choose an audio source in Settings."; return; }
            await ChangeAsync(() => sessions.ConfigureAsync(new DesktopSettings(SourceEndpointId: selected.Monitor, SharingEnabled: true)));
            if (!sessions.CurrentSettings.SharingEnabled) return;
        }
        if (pairingWindow != null) { pairingWindow.Activate(); return; }
        var dialog = CreatePairingWindow(identity.PairingCode, addresses.ItemsSource?.Cast<string>() ?? [], addresses.SelectedIndex);
        pairingWindow = dialog;
        dialog.Closed += (_, _) => pairingWindow = null;
        dialog.Show(this);
    }
    internal Window CreatePairingWindow(Func<string, string> codeForHost, IEnumerable<string> hosts, int selectedIndex)
    {
        var dialog = CreateDialog("Pair a phone", 360, 460);
        var choices = new ComboBox { Foreground = Brush.Parse("#171717"), Background = Brush.Parse("#EEEEEE"), ItemsSource = hosts, HorizontalAlignment = HorizontalAlignment.Stretch };
        var picture = new Image { Width = 220, Height = 220 };
        Bitmap? bitmap = null;
        choices.SelectionChanged += (_, _) => {
            if (choices.SelectedItem is not string host) return;
            using var data = QRCodeGenerator.GenerateQrCode(codeForHost(host), QRCodeGenerator.ECCLevel.M);
            using var renderer = new PngByteQRCode(data); bitmap?.Dispose(); bitmap = new Bitmap(new MemoryStream(renderer.GetGraphic(6))); picture.Source = bitmap;
        };
        var copyCode = new Button { Content = "Copy pairing code", MinHeight = 40, HorizontalContentAlignment = HorizontalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Stretch, Background = Brush.Parse("#111111"), Foreground = Brushes.White, CornerRadius = new CornerRadius(12) };
        copyCode.Click += async (_, _) => { try { if (choices.SelectedItem is string host && Clipboard != null) await Clipboard.SetTextAsync(codeForHost(host)); } catch { copyCode.Content = "Clipboard unavailable"; } };
        dialog.Content = ScrollContent(new StackPanel { Margin = new Thickness(18), Spacing = 12, Children = { Label("Open PairIt on your phone and scan this code."), choices, picture, copyCode, new TextBlock { Foreground = Brush.Parse("#171717"), Text = "Keep this code private.", FontSize = 10 }, PhoneDownloads() } });
        choices.SelectedIndex = selectedIndex;
        dialog.Closed += (_, _) => bitmap?.Dispose();
        return dialog;
    }
    private void HideCode() { pairingWindow?.Close(); }
    internal void ShowSettings()
    {
        if (settingsWindow != null) { settingsWindow.Activate(); return; }
        settingsWindow = CreateSettingsWindow();
        settingsWindow.Closed += (_, _) => settingsWindow = null;
        settingsWindow.Show(this);
    }
    internal Window CreateSettingsWindow()
    {
        var dialog = CreateDialog("Settings", 380, 450);
        var choices = new ComboBox { Foreground = Brush.Parse("#171717"), Background = Brush.Parse("#EEEEEE"), ItemsSource = outputs.ItemsSource, SelectedItem = outputs.SelectedItem, HorizontalAlignment = HorizontalAlignment.Stretch };
        choices.SelectionChanged += (_, _) => { outputs.SelectedItem = choices.SelectedItem; };
        var apply = new Button { Foreground = Brushes.Black, Background = Brush.Parse("#EEEEEE"), Content = "Apply source" };
        apply.Click += async (_, _) => { if (choices.SelectedItem is AudioOutput selected && sessions != null) await ChangeAsync(() => sessions.ConfigureAsync(sessions.CurrentSettings with { SourceEndpointId = selected.Monitor })); };
        var reload = new Button { Foreground = Brushes.Black, Background = Brush.Parse("#EEEEEE"), Content = "Refresh outputs" }; reload.Click += async (_, _) => { await RefreshAsync(); choices.ItemsSource = outputs.ItemsSource; choices.SelectedItem = outputs.SelectedItem; };
        var update = new Button { Foreground = Brushes.Black, Background = Brush.Parse("#EEEEEE"), Content = "Check for updates" };
        var downloadUpdate = new Button { Foreground = Brushes.Black, Background = Brush.Parse("#EEEEEE"), Content = "Download & install", IsVisible = releaseUpdates?.Available != null };
        downloadUpdate.Click += async (_, _) => await InstallUpdateAsync();
        var updateStatus = new TextBlock { Foreground = Brush.Parse("#171717"), Text = releaseUpdates?.Status ?? "", FontSize = 11, TextWrapping = TextWrapping.Wrap };
        void RefreshInstaller() {
            update.IsEnabled = !installer.Busy;
            updateStatus.Text = installer.Status ?? releaseUpdates?.Status ?? "";
            downloadUpdate.Content = installer.Busy ? installer.CanCancel ? "Cancel download" : "Preparing installation…" : "Download & install";
            downloadUpdate.IsEnabled = !installer.Busy || installer.CanCancel;
            downloadUpdate.IsVisible = releaseUpdates?.Available != null;
        }
        installer.Changed += RefreshInstaller;
        dialog.Closed += (_, _) => installer.Changed -= RefreshInstaller;
        RefreshInstaller();
        update.Click += async (_, _) => {
            if (releaseUpdates == null) return;
            installer.ClearStatus();
            update.IsEnabled = false; update.Content = "Checking…";
            try { await releaseUpdates.CheckAsync(force: true); }
            finally {
                update.IsEnabled = true;
                update.Content = "Check for updates"; downloadUpdate.IsVisible = releaseUpdates.Available != null;
                RefreshInstaller();
            }
        };
        var virtualOutputs = (outputs.ItemsSource as IEnumerable<AudioOutput> ?? []).Where(o => o.Virtual).ToArray();
        var micOutputs = new ComboBox { Foreground = Brush.Parse("#171717"), Background = Brush.Parse("#EEEEEE"), ItemsSource = virtualOutputs, SelectedIndex = virtualOutputs.Length > 0 ? 0 : -1, HorizontalAlignment = HorizontalAlignment.Stretch };
        var mic = new Button { Foreground = Brushes.Black, Background = Brush.Parse("#EEEEEE"), Content = sessions?.CurrentSettings.MicrophoneEnabled == true ? "Turn off phone microphone" : "Use phone microphone" };
        mic.Click += async (_, _) => {
            if (sessions == null) return;
            if (sessions.CurrentSettings.MicrophoneEnabled) {
                await ChangeAsync(() => sessions.ConfigureAsync(sessions.CurrentSettings with { MicrophoneEnabled = false }));
            } else if (micOutputs.SelectedItem is AudioOutput selected) {
                await ChangeAsync(() => sessions.ConfigureAsync(sessions.CurrentSettings with {
                    SharingEnabled = false, MicrophoneEnabled = true, MicrophoneEndpointId = selected.Name, VirtualEndpointConfirmed = true }));
            }
            mic.Content = sessions.CurrentSettings.MicrophoneEnabled ? "Turn off phone microphone" : "Use phone microphone";
        };
        mic.IsEnabled = virtualOutputs.Length > 0 || sessions?.CurrentSettings.MicrophoneEnabled == true;
        dialog.Content = ScrollContent(new StackPanel { Margin = new Thickness(14), Spacing = 8, Children = { Label("Audio source"), choices, new WrapPanel { Children = { apply, reload } }, Label("Phone sends this output to your phone. Computer restores playback to this computer."), Heading("Phone microphone"), micOutputs, mic, new TextBlock { Foreground = Brush.Parse("#171717"), Text = "Choose a virtual sink, then its monitor as the microphone in your calling app. Start capture explicitly on your phone. See START-HERE.txt for setup.", TextWrapping = TextWrapping.Wrap, FontSize = 11 }, update, updateStatus, downloadUpdate, PhoneDownloads() } });
        return dialog;
    }
    private Control PhoneDownloads()
    {
        var row = new WrapPanel { Orientation = Orientation.Horizontal };
        foreach (var android in new[] { true, false }) {
            var icon = new Avalonia.Controls.Shapes.Path {
                Data = Geometry.Parse(android ? "M3,11 A6,6 0 0 1 15,11 Z M5,6 L3,3 M13,6 L15,3 M6,8 L6,9 M12,8 L12,9" : "M5,2 L13,2 L13,16 L5,16 Z M8,13 L10,13"),
                Stroke = Brushes.Black, StrokeThickness = 1.5, Width = 18, Height = 18
            };
            var button = new Button { Foreground = Brush.Parse("#171717"), Background = Brush.Parse("#EEEEEE"), Content = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6,
                Children = { icon, new TextBlock { Foreground = Brush.Parse("#171717"), Text = android ? "Android ↗" : "iPhone ↗", FontSize = 12, VerticalAlignment = VerticalAlignment.Center } } },
                MinWidth = 118, Margin = new Thickness(0, 0, 6, 6), MinHeight = 36, CornerRadius = new CornerRadius(9) };
            var anchor = android ? "android" : "iphone";
            button.Click += (_, _) => OpenUrl("https://pairit.kartikey.xyz/downloads.html#" + anchor);
            Avalonia.Automation.AutomationProperties.SetName(button, android ? "Download PairIt for Android" : "PairIt for iPhone");
            row.Children.Add(button);
        }
        return row;
    }
    private void OpenUrl(string url)
    {
        try { var info = new System.Diagnostics.ProcessStartInfo("/usr/bin/xdg-open") { UseShellExecute = false }; info.ArgumentList.Add(url); System.Diagnostics.Process.Start(info)?.Dispose(); }
        catch { status.Text = "Open pairit.kartikey.xyz/downloads.html in your browser."; }
    }
}
