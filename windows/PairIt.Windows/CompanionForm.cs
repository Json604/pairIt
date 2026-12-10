using System.Diagnostics;
using PairIt.Core;
using PairIt.Windows.Audio;
using PairIt.Windows.Storage;
using QRCoder;

namespace PairIt.Windows;

internal sealed class CompanionForm : Form
{
    private readonly DesktopSessions sessions;
    private readonly LocalIdentity identity;
    private readonly RelayServer server;
    private readonly NearbyPhones nearbyPhones;
    private DesktopSettings preferences;
    private readonly ReleaseUpdates updates = new();
    private readonly UpdatePromptPolicy updatePrompts = new();
    private readonly InstallerProgress installer = new();
    private readonly ToolTip toolTip = new();
    internal Func<Task>? UpdateRestartRequested;
    private Task InstallUpdateAsync() => updates.Available is { } entry && UpdateRestartRequested != null ? installer.StartOrCancelAsync(entry.Build, UpdateRestartRequested) : Task.CompletedTask;
    private readonly Label status = TextLabel("No phones connected"), device = TextLabel(Environment.MachineName);
    private readonly Button phone = ActionButton("Phone"), computer = ActionButton("Computer");
    private readonly Button pair = ActionButton("Pair a phone"), disconnect = ActionButton("Disconnect");
    private readonly Panel outputs = new() { Dock = DockStyle.Top, Height = 65, BackColor = Color.Transparent };
    private readonly FlowLayoutPanel pairedPhonesPanel = new() { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, BackColor = Color.Transparent, Margin = Padding.Empty, Padding = Padding.Empty, Visible = false };
    private readonly TableLayoutPanel content;
    private readonly System.Windows.Forms.Timer updateTimer = new() { Interval = 900000, Enabled = true };
    private bool updating, playbackBusy, refreshingAudio;
    private string? connectingPhone, renderedConnecting;
    private CancellationTokenSource? connectCts;
    private IReadOnlyList<NearbyPhone> renderedPaired = [];
    private readonly PlaybackButton playback = new() { Text = "Resume audio", Dock = DockStyle.Fill, BackColor = Color.FromArgb(17, 17, 17), ForeColor = Color.White, FlatStyle = FlatStyle.Flat };
    private readonly Button refreshAudio = ActionButton("Refresh audio");
    private readonly TableLayoutPanel playbackRow = new() { Dock = DockStyle.Fill, ColumnCount = 2, Margin = Padding.Empty, Padding = new Padding(0, 2, 0, 2), BackColor = Color.Transparent };
    private Form? pairingWindow;
    internal bool ExitRequested;

    public CompanionForm(DesktopSessions sessions, LocalIdentity identity, RelayServer server, NearbyPhones nearbyPhones)
    {
        this.sessions = sessions; this.identity = identity; this.server = server; this.nearbyPhones = nearbyPhones; preferences = SettingsStore.Load();
        Text = "PairIt - AudioRelay"; Font = new Font("Segoe UI", 9); BackColor = Color.FromArgb(250, 250, 250);
        ForeColor = Color.FromArgb(23, 23, 23); FormBorderStyle = FormBorderStyle.FixedToolWindow;
        ShowInTaskbar = false; MaximizeBox = false; MinimizeBox = false; AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(300, 326); StartPosition = FormStartPosition.Manual;
        content = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(14, 10, 14, 12), ColumnCount = 1, RowCount = 8, BackColor = BackColor };
        content.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        foreach (var height in new[] { 38, 30, 48, 65, 48, 0, 45 }) content.RowStyles.Add(new RowStyle(SizeType.Absolute, height));
        var header = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 3, Margin = Padding.Empty };
        header.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 28)); header.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); header.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 34));
        var logo = new PictureBox { Image = Icon.ExtractAssociatedIcon(Application.ExecutablePath)?.ToBitmap(), SizeMode = PictureBoxSizeMode.Zoom, Width = 22, Height = 22, Anchor = AnchorStyles.Left, AccessibleName = "PairIt logo" };
        var brand = TextLabel("PairIt"); brand.Font = new Font(Font.FontFamily, 12, FontStyle.Bold); brand.Anchor = AnchorStyles.Left; brand.Dock = DockStyle.Fill; brand.AutoEllipsis = true;
        var settings = ActionButton("⚙"); settings.AccessibleName = "Settings"; settings.Dock = DockStyle.Fill; settings.Click += (_, _) => { try { ShowSettings(); } catch { status.Text = "Audio settings unavailable."; } };
        header.Controls.Add(logo, 0, 0); header.Controls.Add(brand, 1, 0); header.Controls.Add(settings, 2, 0); content.Controls.Add(header, 0, 0);
        device.Font = new Font(Font.FontFamily, 11, FontStyle.Bold); device.Dock = DockStyle.Fill; device.AutoEllipsis = true; content.Controls.Add(device, 0, 1);
        status.Dock = DockStyle.Fill; status.ForeColor = Color.FromArgb(100, 100, 100); content.Controls.Add(status, 0, 2);
        var label = TextLabel("Audio output"); label.Dock = DockStyle.Top; label.Height = 20;
        var segment = new TableLayoutPanel { Dock = DockStyle.Bottom, Height = 40, Padding = new Padding(3), BackColor = Color.FromArgb(238, 238, 238), ColumnCount = 2 };
        segment.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50)); segment.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
        phone.Dock = computer.Dock = DockStyle.Fill; phone.Click += async (_, _) => await SetOutputAsync(false); computer.Click += async (_, _) => await SetOutputAsync(true);
        segment.Controls.Add(phone, 0, 0); segment.Controls.Add(computer, 1, 0); outputs.Controls.Add(segment); outputs.Controls.Add(label); content.Controls.Add(outputs, 0, 3);
        playbackRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 52));
        playbackRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 48));
        playback.Margin = new Padding(0, 0, 4, 0);
        refreshAudio.Dock = DockStyle.Fill;
        refreshAudio.Margin = new Padding(4, 0, 0, 0);
        toolTip.SetToolTip(refreshAudio, "Restart computer audio capture and re-align playback timing without disconnecting phones");
        refreshAudio.Click += async (_, _) => await RefreshAudioAsync();
        playbackRow.Controls.Add(playback, 0, 0);
        playbackRow.Controls.Add(refreshAudio, 1, 0);
        content.Controls.Add(playbackRow, 0, 4);
        playback.Click+=async (_,_)=>{
            if(playbackBusy||refreshingAudio)return;bool playing=sessions.Status.ActiveReceivers==0||sessions.Status.ComputerOutput;
            playbackBusy=true;playback.Busy=true;playback.Text=playing?"Resuming…":"Pausing…";playback.Enabled=false;refreshAudio.Enabled=false;
            string? failure=null;
            try{await sessions.RequestPlaybackAsync(playing);}catch(Exception error){failure=error.Message;}
            finally{playbackBusy=false;playback.Busy=false;Render(sessions.Status);if(failure!=null)status.Text=failure;}
        };
        content.Controls.Add(pairedPhonesPanel, 0, 5);
        var actions = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, Padding = new Padding(0, 8, 0, 0) };
        actions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 55)); actions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 45));
        pair.Dock = disconnect.Dock = DockStyle.Fill; pair.Click += async (_, _) => { try { await PairAsync(); } catch { status.Text = "Could not show pairing code."; } }; disconnect.Click += async (_, _) => await StopAllAsync();
        actions.Controls.Add(pair, 0, 0); actions.Controls.Add(disconnect, 1, 0); content.Controls.Add(actions, 0, 6); Controls.Add(content);
        var updateNotice = new LinkLabel { Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleLeft,
            LinkColor = Color.FromArgb(0, 85, 170), AccessibleName = "Download PairIt update", Visible = false };
        content.RowStyles.Add(new RowStyle(SizeType.Absolute, 0)); content.Controls.Add(updateNotice, 0, 7);
        updateNotice.LinkClicked += async (_, _) => await InstallUpdateAsync();
        void RefreshUpdateNotice() {
            if (IsDisposed || Disposing) return;
            var available = updates.Available;
            updateNotice.Text = installer.Status ?? (available == null ? "" : $"Download & install · {available.Version}");
            updateNotice.Enabled = available != null && (!installer.Busy || installer.CanCancel);
            updateNotice.Visible = available != null || installer.Status != null;
            SetDynamicRowHeight(7, !updateNotice.Visible ? 0 : (int)Math.Ceiling(38 * DeviceDpi / 96.0));
        }
        void OnNearbyPhonesChanged(IReadOnlyList<NearbyPhone> _) {
            if (IsDisposed || Disposing || !IsHandleCreated) return;
            try { BeginInvoke(RenderPairedPhones); } catch (InvalidOperationException) { }
        }
        nearbyPhones.Changed += OnNearbyPhonesChanged;
        updates.Changed += RefreshUpdateNotice;
        updates.Changed += async () => await PromptForUpdateAsync();
        installer.Changed += RefreshUpdateNotice;
        RefreshUpdateNotice();
        updateTimer.Tick += async (_, _) => await updates.CheckAsync(); Shown += async (_, _) => { RenderPairedPhones(); await updates.CheckAsync(); };
        Activated += async (_, _) => await updates.CheckAsync();
        FormClosing += (_, e) => { if (!ExitRequested) { e.Cancel = true; Hide(); } };
        VisibleChanged += (_, _) => { if (!Visible) pairingWindow?.Close(); };
        Disposed += (_, _) => { nearbyPhones.Changed -= OnNearbyPhonesChanged; connectCts?.Cancel(); connectCts?.Dispose(); toolTip.Dispose(); updateTimer.Dispose(); updates.Dispose(); installer.Dispose(); logo.Image?.Dispose(); pairingWindow?.Dispose(); };
        Render(sessions.Status);
    }
    private void SetDynamicRowHeight(int rowIndex, int targetHeight)
    {
        var change = targetHeight - (int)content.RowStyles[rowIndex].Height;
        if (change == 0) return;
        content.RowStyles[rowIndex].Height = targetHeight;
        ClientSize = new Size(ClientSize.Width, ClientSize.Height + change);
        if (Visible)
        {
            var area = Screen.FromControl(this).WorkingArea;
            Location = new Point(Math.Max(area.Left, Math.Min(Left, area.Right - Width)),
                Math.Max(area.Top, Math.Min(Top, area.Bottom - Height)));
        }
    }
    private void RenderPairedPhones()
    {
        if (IsDisposed || Disposing) return;
        var saved = NearbyPhones.FilterReconnectable(nearbyPhones.Current, sessions.Phones).Take(4).ToArray();
        if (renderedConnecting == connectingPhone && saved.Length == renderedPaired.Count &&
            saved.Zip(renderedPaired).All(pair => pair.First.Id == pair.Second.Id && pair.First.Name == pair.Second.Name &&
                pair.First.Available == pair.Second.Available && pair.First.AllIds.SequenceEqual(pair.Second.AllIds))) return;
        renderedPaired = saved;
        renderedConnecting = connectingPhone;
        pairedPhonesPanel.SuspendLayout();
        foreach (Control old in pairedPhonesPanel.Controls) old.Dispose();
        pairedPhonesPanel.Controls.Clear();
        pairedPhonesPanel.Visible = saved.Length > 0;
        if (saved.Length > 0)
        {
            var heading = new Label
            {
                Text = "PAIRED PHONES", Width = 266, Height = 20, AutoSize = false,
                Font = new Font(Font.FontFamily, 7.5f, FontStyle.Bold), ForeColor = Color.FromArgb(110, 110, 110),
                TextAlign = ContentAlignment.BottomLeft, BackColor = Color.Transparent, Margin = new Padding(0, 2, 0, 2)
            };
            pairedPhonesPanel.Controls.Add(heading);
            foreach (var item in saved)
            {
                var row = new TableLayoutPanel { Width = 266, Height = 42, ColumnCount = 3, Margin = new Padding(0, 2, 0, 2), BackColor = Color.Transparent };
                row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
                row.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 76));
                row.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 30));
                var labels = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, Margin = Padding.Empty, BackColor = Color.Transparent };
                labels.RowStyles.Add(new RowStyle(SizeType.Percent, 52));
                labels.RowStyles.Add(new RowStyle(SizeType.Percent, 48));
                var nameLabel = new Label { Text = item.Name, Dock = DockStyle.Fill, AutoEllipsis = true, Font = new Font(Font.FontFamily, 9f, FontStyle.Bold), TextAlign = ContentAlignment.BottomLeft, BackColor = Color.Transparent, Margin = Padding.Empty };
                var stateLabel = new Label { Text = item.Available ? "PairIt is open on this phone" : "Open PairIt on this phone to connect", Dock = DockStyle.Fill, AutoEllipsis = true, Font = new Font(Font.FontFamily, 7.5f), ForeColor = Color.FromArgb(110, 110, 110), TextAlign = ContentAlignment.TopLeft, BackColor = Color.Transparent, Margin = Padding.Empty };
                labels.Controls.Add(nameLabel, 0, 0); labels.Controls.Add(stateLabel, 0, 1);
                var connect = ActionButton(connectingPhone == item.Id ? "…" : "Connect");
                connect.Dock = DockStyle.Fill; connect.Margin = new Padding(4, 4, 2, 4);
                connect.Enabled = item.Available && connectingPhone == null && !updating;
                PairItAppearance.Select(connect, item.Available);
                toolTip.SetToolTip(connect, item.Available ? $"Connect {item.Name} and start listening" : $"Open PairIt on {item.Name} first");
                connect.Click += async (_, _) => await ConnectPhoneAsync(item);
                var forget = ActionButton("×");
                forget.Dock = DockStyle.Fill; forget.Margin = new Padding(2, 4, 0, 4);
                forget.AccessibleName = $"Forget {item.Name}";
                toolTip.SetToolTip(forget, $"Forget {item.Name} on this PC");
                forget.Click += (_, _) => ForgetPhone(item);
                row.Controls.Add(labels, 0, 0); row.Controls.Add(connect, 1, 0); row.Controls.Add(forget, 2, 0);
                pairedPhonesPanel.Controls.Add(row);
            }
        }
        pairedPhonesPanel.ResumeLayout();
        var height = saved.Length == 0 ? 0 : (int)Math.Ceiling((26 + saved.Length * 46) * DeviceDpi / 96.0);
        SetDynamicRowHeight(5, height);
    }
    private void ForgetPhone(NearbyPhone item)
    {
        if (connectingPhone != null && item.AllIds.Contains(connectingPhone))
        {
            connectingPhone = null;
            connectCts?.Cancel();
        }
        nearbyPhones.Forget(item.AllIds);
        RenderPairedPhones();
    }
    private async Task ConnectPhoneAsync(NearbyPhone item)
    {
        if (connectingPhone != null || updating) return;
        if (!sessions.CurrentSettings.SharingEnabled && !sessions.CurrentSettings.MicrophoneEnabled)
        {
            var available = WindowsAudioEndpoints.List();
            var source = available.FirstOrDefault(x => x.Id == preferences.SourceEndpointId) ?? available.FirstOrDefault();
            if (source == null) { status.Text = "Choose an audio source in Settings."; return; }
            await ApplyAsync(preferences with { SourceEndpointId = source.Id, SharingEnabled = true });
            if (!sessions.CurrentSettings.SharingEnabled) return;
        }
        connectingPhone = item.Id;
        RenderPairedPhones();
        server.ExpectConnection(item.Id);
        connectCts?.Cancel(); connectCts?.Dispose();
        var cts = new CancellationTokenSource();
        connectCts = cts;
        var sent = await nearbyPhones.RequestConnectionAsync(item.Id, cts.Token);
        if (IsDisposed || Disposing) return;
        if (!sent)
        {
            if (connectingPhone == item.Id) connectingPhone = null;
            status.Text = "Couldn’t reach that phone. Open PairIt on it, on the same Wi-Fi.";
            RenderPairedPhones();
            return;
        }
        try { await Task.Delay(TimeSpan.FromSeconds(20), cts.Token); }
        catch (OperationCanceledException) { return; }
        if (!IsDisposed && !Disposing && connectingPhone == item.Id)
        {
            connectingPhone = null;
            status.Text = "The phone didn’t connect. Keep PairIt open on it and try again.";
            RenderPairedPhones();
        }
    }
    private async Task PromptForUpdateAsync()
    {
        if (IsDisposed || Disposing || installer.Busy || updates.Available is not { } entry ||
            !updatePrompts.TryPresent(entry.Build, DateTimeOffset.UtcNow)) return;
        var install = false;
        try {
            Show(); Activate();
            using var dialog = new Form {
                Text = "PairIt update available", ClientSize = new Size(360, 180),
                BackColor = BackColor, ForeColor = ForeColor, Font = Font,
                StartPosition = FormStartPosition.CenterParent, FormBorderStyle = FormBorderStyle.FixedDialog,
                MinimizeBox = false, MaximizeBox = false, ShowInTaskbar = false, AutoScaleMode = AutoScaleMode.Dpi
            };
            var message = TextLabel($"PairIt {entry.Version} is ready.\nDownload and install the update, then PairIt will reopen.");
            message.SetBounds(20, 20, 320, 90);
            var later = ActionButton("Later"); later.SetBounds(20, 125, 110, 36); later.DialogResult = DialogResult.Cancel;
            var update = ActionButton("Update app"); update.SetBounds(145, 125, 195, 36); update.DialogResult = DialogResult.OK;
            dialog.Controls.AddRange(new Control[] { message, later, update });
            dialog.AcceptButton = update; dialog.CancelButton = later;
            install = dialog.ShowDialog(this) == DialogResult.OK;
        } finally { updatePrompts.Dismiss(); }
        if (install && !IsDisposed && !installer.Busy) await InstallUpdateAsync();
    }
    private void Render(DesktopStatus value)
    {
        var phones = sessions.Phones;
        nearbyPhones.Remember(phones);
        if (connectingPhone != null && phones.Any(p => p.InstallationId == connectingPhone))
        {
            connectingPhone = null;
            connectCts?.Cancel();
        }
        var ready = value.Receivers > 0;
        status.Text = value.Receivers > 0 ? $"{value.PhoneNames}\n{(value.ActiveReceivers > 0 && !value.ComputerOutput ? "Listening" : value.ComputerOutput ? "Computer output" : "Paused")}" : sessions.CurrentSettings.MicrophoneEnabled ? value.MicrophoneActive ? "Phone microphone active" : "Phone microphone ready. Start it on your phone." : "No phones connected";
        playbackRow.Visible = ready;
        playback.Visible = ready; playback.Enabled = ready && !playbackBusy && !refreshingAudio;
        if (!playbackBusy) playback.Text = value.ActiveReceivers > 0 && !value.ComputerOutput ? "Pause audio" : "Resume audio";
        refreshAudio.Visible = ready;
        refreshAudio.Enabled = ready && value.ActiveReceivers > 0 && !value.ComputerOutput && !updating && !playbackBusy && !refreshingAudio;
        if (!refreshingAudio) refreshAudio.Text = "Refresh audio";
        outputs.Visible = ready; disconnect.Visible = ready || sessions.CurrentSettings.SharingEnabled || sessions.CurrentSettings.MicrophoneEnabled;
        phone.Enabled = computer.Enabled = sessions.CurrentSettings.SharingEnabled && !updating;
        PairItAppearance.Select(phone, !value.ComputerOutput); PairItAppearance.Select(computer, value.ComputerOutput);
        PairItAppearance.Select(pair, !ready);
        RenderPairedPhones();
    }
    public void UpdateStatus(DesktopStatus value)
    {
        if (IsDisposed || Disposing || !IsHandleCreated) return;
        if (InvokeRequired) { try { BeginInvoke(() => UpdateStatus(value)); } catch (InvalidOperationException) { } return; }
        Render(value);
    }
    public void ShowPaired() { pairingWindow?.Close(); Render(sessions.Status); }
    public void Reveal()
    {
        var area = Screen.FromPoint(Cursor.Position).WorkingArea;
        Location = new Point(Math.Max(area.Left, area.Right - Width - 12), Math.Max(area.Top, area.Bottom - Height - 12)); Show(); Activate();
    }
    public async Task StopAllAsync()
    {
        await ApplyAsync(preferences with { MicrophoneEnabled = false, SharingEnabled = false }); Render(sessions.Status);
    }
    private async Task ApplyAsync(DesktopSettings settings)
    {
        if (updating) return; updating = true; string? error = null;
        try { preferences = settings; if (!await SettingsApplication.ApplyAsync(sessions, settings, SettingsStore.Save)) error = "Settings could not be saved."; }
        catch { error = "Audio unavailable. Check Settings."; }
        finally { updating = false; Render(sessions.Status); if (error != null) status.Text = error; }
    }
    private async Task SetOutputAsync(bool useComputer)
    {
        if (updating) return; updating = true; Render(sessions.Status); string? error = null;
        try { await sessions.SetComputerOutputAsync(useComputer); }
        catch { error = "Could not switch output."; }
        finally { updating = false; Render(sessions.Status); if (error != null) status.Text = error; }
    }
    private async Task RefreshAudioAsync()
    {
        if (refreshingAudio || playbackBusy || updating) return;
        refreshingAudio = true; refreshAudio.Text = "Refreshing…"; Render(sessions.Status); string? error = null;
        try { await sessions.RefreshAudioAsync(); }
        catch { error = "Could not refresh audio."; }
        finally { refreshingAudio = false; Render(sessions.Status); if (error != null) status.Text = error; }
    }
    private async Task PairAsync()
    {
        if (!sessions.CurrentSettings.SharingEnabled && !sessions.CurrentSettings.MicrophoneEnabled)
        {
            var available = WindowsAudioEndpoints.List();
            var source = available.FirstOrDefault(x => x.Id == preferences.SourceEndpointId) ?? available.FirstOrDefault();
            if (source == null) { status.Text = "Choose an audio source in Settings."; return; }
            await ApplyAsync(preferences with { SourceEndpointId = source.Id, SharingEnabled = true });
            if (!sessions.CurrentSettings.SharingEnabled) return;
        }
        if (pairingWindow != null) { pairingWindow.Activate(); return; }
        var dialog = new Form { Text = "Pair a phone", ClientSize = new Size(300, 390), FormBorderStyle = FormBorderStyle.FixedDialog, MaximizeBox = false, MinimizeBox = false, BackColor = Color.White, Font = Font, StartPosition = FormStartPosition.CenterParent };
        pairingWindow = dialog;
        var addresses = new ComboBox { Dock = DockStyle.Top, DropDownStyle = ComboBoxStyle.DropDownList, AccessibleName = "Computer network address" };
        foreach (var address in NetworkAddresses.List()) addresses.Items.Add(address);
        var picture = new PictureBox { Width = 224, Height = 224, SizeMode = PictureBoxSizeMode.Zoom, AccessibleName = "Private pairing QR code" };
        var copy = ActionButton("Copy pairing code");
        addresses.SelectedIndexChanged += (_, _) => {
            if (addresses.SelectedItem is not LocalAddress address) return;
            using var data = QRCodeGenerator.GenerateQrCode(identity.PairingCode(address.Host), QRCodeGenerator.ECCLevel.M);
            using var renderer = new PngByteQRCode(data); using var stream = new MemoryStream(renderer.GetGraphic(6)); using var bitmap = Image.FromStream(stream);
            picture.Image?.Dispose(); picture.Image = new Bitmap(bitmap);
        };
        copy.Click += (_, _) => { try { if (addresses.SelectedItem is LocalAddress address) Clipboard.SetText(identity.PairingCode(address.Host)); } catch { copy.Text = "Clipboard unavailable"; } };
        var layout = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, Padding = new Padding(20, 14, 20, 14) };
        addresses.Width = 254; layout.Controls.Add(addresses); picture.Margin = new Padding(15, 6, 0, 6); layout.Controls.Add(picture); copy.Width = 254; layout.Controls.Add(copy); layout.Controls.Add(TextLabel("Keep this code private.")); layout.Controls.Add(PhoneDownloads()); dialog.Controls.Add(layout);
        dialog.FormClosed += (_, _) => { picture.Image?.Dispose(); pairingWindow = null; };
        if (addresses.Items.Count > 0) addresses.SelectedIndex = 0;
        dialog.Show(this);
    }
    private void ShowSettings()
    {
        using var dialog = new Form { Text = "Settings", ClientSize = new Size(320, 580), BackColor = Color.White, Font = Font, FormBorderStyle = FormBorderStyle.FixedDialog, MaximizeBox = false, MinimizeBox = false, StartPosition = FormStartPosition.CenterParent };
        var panel = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoScroll = true, Padding = new Padding(14) };
        panel.Controls.Add(TextLabel("Audio source"));
        var source = new ComboBox { Width = 266, DropDownStyle = ComboBoxStyle.DropDownList, AccessibleName = "Audio source" };
        foreach (var endpoint in WindowsAudioEndpoints.List()) source.Items.Add(endpoint);
        source.SelectedItem = source.Items.Cast<RenderEndpoint>().FirstOrDefault(x => x.Id == preferences.SourceEndpointId);
        if (source.SelectedIndex < 0 && source.Items.Count > 0) source.SelectedIndex = 0;
        panel.Controls.Add(source);
        var apply = ActionButton("Apply source"); apply.Click += async (_, _) => { if (source.SelectedItem is RenderEndpoint endpoint) await ApplyAsync(preferences with { SourceEndpointId = endpoint.Id }); }; panel.Controls.Add(apply);
        var explanation = TextLabel("Local speakers stay on. Use a virtual output to silence them."); explanation.Width = 266; explanation.Height = 45; panel.Controls.Add(explanation);
        panel.Controls.Add(TextLabel("Phone microphone"));
        var cable = new ComboBox { Width = 266, DropDownStyle = ComboBoxStyle.DropDownList, AccessibleName = "Virtual microphone cable" };
        foreach (var endpoint in WindowsAudioEndpoints.List().Where(value => value.IsVirtualCable)) cable.Items.Add(endpoint);
        cable.SelectedItem = cable.Items.Cast<RenderEndpoint>().FirstOrDefault(value => value.Id == preferences.MicrophoneEndpointId);
        panel.Controls.Add(cable);
        var confirm = new CheckBox { Text = "This is my installed virtual audio cable", Width = 266, Height = 38, Checked = preferences.VirtualEndpointConfirmed };
        panel.Controls.Add(confirm);
        var microphone = ActionButton(sessions.CurrentSettings.MicrophoneEnabled ? "Turn off microphone" : "Enable microphone"); microphone.Width = 266;
        microphone.Click += async (_, _) => {
            if (sessions.CurrentSettings.MicrophoneEnabled) await ApplyAsync(preferences with { MicrophoneEnabled = false });
            else if (cable.SelectedItem is RenderEndpoint endpoint && confirm.Checked) await ApplyAsync(preferences with { SharingEnabled = false, MicrophoneEnabled = true, MicrophoneEndpointId = endpoint.Id, VirtualEndpointConfirmed = true });
            else { status.Text = "Choose and confirm your virtual cable first."; return; }
            microphone.Text = sessions.CurrentSettings.MicrophoneEnabled ? "Turn off microphone" : "Enable microphone";
        };
        panel.Controls.Add(microphone);
        var microphoneHelp = TextLabel("Enabling stops computer sharing. Select the cable’s recording output in your calling app, then explicitly start the microphone on your phone."); microphoneHelp.Width = 266; microphoneHelp.Height = 76; panel.Controls.Add(microphoneHelp);
        var update = ActionButton("Check for updates");
        var updateStatus = TextLabel(updates.Status); updateStatus.Width = 266; updateStatus.Height = 64;
        var getUpdate = ActionButton("Download & install"); getUpdate.Visible = updates.Available != null;
        getUpdate.Click += async (_, _) => await InstallUpdateAsync();
        void RefreshInstaller() {
            if (dialog.IsDisposed) return;
            update.Enabled = !installer.Busy;
            updateStatus.Text = installer.Status ?? updates.Status;
            getUpdate.Text = installer.Busy ? installer.CanCancel ? "Cancel download" : "Preparing installation…" : "Download & install";
            getUpdate.Enabled = !installer.Busy || installer.CanCancel;
            getUpdate.Visible = updates.Available != null;
        }
        installer.Changed += RefreshInstaller; updates.Changed += RefreshInstaller;
        dialog.FormClosed += (_, _) => { installer.Changed -= RefreshInstaller; updates.Changed -= RefreshInstaller; };
        RefreshInstaller();
        update.Click += async (_, _) => {
            installer.ClearStatus();
            update.Enabled = false; updateStatus.Text = "Checking for updates…";
            await updates.CheckAsync(force: true);
            if (dialog.IsDisposed) return;
            RefreshInstaller();
        };
        panel.Controls.Add(update); panel.Controls.Add(updateStatus); panel.Controls.Add(getUpdate);
        var help = ActionButton("Help"); help.Click += (_, _) => { try { Process.Start(new ProcessStartInfo(Path.Combine(AppContext.BaseDirectory, "README.md")) { UseShellExecute = true }); } catch { } }; panel.Controls.Add(help);
        panel.Controls.Add(PhoneDownloads());
        dialog.Controls.Add(panel); dialog.ShowDialog(this);
    }
    private static Control PhoneDownloads()
    {
        var row = new FlowLayoutPanel { Width = 266, Height = 40, WrapContents = false, Margin = Padding.Empty };
        foreach (var android in new[] { true, false }) {
            var button = ActionButton(android ? "Android ↗" : "iPhone ↗");
            var image = new Bitmap(18, 18);
            using (var g = Graphics.FromImage(image)) {
                g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                using var pen = new Pen(Color.FromArgb(30,30,30), 1.5f);
                if (android) {
                    g.DrawArc(pen, 3, 5, 12, 12, 180, 180); g.DrawLine(pen, 3, 11, 15, 11);
                    g.DrawLine(pen, 5, 6, 3, 3); g.DrawLine(pen, 13, 6, 15, 3);
                    g.FillEllipse(Brushes.Black, 6, 8, 1.5f, 1.5f); g.FillEllipse(Brushes.Black, 11, 8, 1.5f, 1.5f);
                } else { g.DrawRectangle(pen, 5, 2, 8, 14); g.DrawLine(pen, 8, 13, 10, 13); }
            }
            button.Image = image; button.TextImageRelation = TextImageRelation.ImageBeforeText;
            button.AccessibleName = android ? "Download PairIt for Android" : "PairIt for iPhone";
            var anchor = android ? "android" : "iphone";
            button.Click += (_, _) => { try { Process.Start(new ProcessStartInfo("https://pairit.kartikey.xyz/downloads.html#" + anchor) { UseShellExecute = true }); } catch { button.Text = "Open website"; } };
            button.Disposed += (_, _) => image.Dispose(); row.Controls.Add(button);
        }
        return row;
    }
    private static Label TextLabel(string text) => new() { Text = text, AutoSize = false, Height = 22, Width = 266, TextAlign = ContentAlignment.MiddleLeft, BackColor = Color.Transparent, Margin = Padding.Empty };
    private static Button ActionButton(string text) => new FrostButton { Text = text, AutoSize = false, Width = 130, Height = 34, Margin = new Padding(0, 2, 3, 2), Padding = Padding.Empty };
}
