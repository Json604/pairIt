package dev.bluetoothswitch.relay;

import android.app.*;
import android.content.*;
import android.media.*;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.*;
import android.util.Log;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** Playback owns AudioTrack; main thread owns user intent and audio focus. */
public class RelayService extends Service {
    static volatile String computerVolume = "";
    private static final String TAG = "AudioRelayLab";
    static volatile RelayState state = new RelayState(RelayState.Phase.IDLE, "Your headphones. Both devices.", "Choose an output on this phone, then listen to your computer.");
    static volatile String diagnostics = "No active session.";
    static volatile String headphoneName = "Bluetooth headphones";
    static volatile String activeTransportLabel = "Local network · TLS";
    static volatile boolean bluetoothSessionActive;
    static volatile String routeKey = "default";
    static volatile String timingProfileKey = "";
    static volatile boolean outputControlSupported, computerOutputSelected;
    private static volatile RelayService liveInstance;
    private static volatile long lastFailedWakeAt;
    private static volatile long lastManualStopAt;

    static boolean isLive() { return liveInstance != null; }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicReference<Socket> openingSocket = new AtomicReference<>();
    private final TransportRoamer roamer = new TransportRoamer();
    private final java.util.concurrent.atomic.AtomicBoolean roamProbeActive = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile RelaySettings.TransportMode nextTransportOverride;
    private volatile boolean silentTransportSwitch;
    private volatile boolean lastConnectWasSilentSwitch;
    private volatile boolean running, requestedMac, focusGranted;
    private volatile Socket socket;
    private volatile AudioTrack activeTrack;
    private volatile RelayHandoff handoff;
    private volatile int pendingOutputOnConnect = -1;
    private volatile RelayHandoff.Intent parkedIntent = RelayHandoff.Intent.PAUSE;
    private volatile int outputRevision;
    private volatile OutputRoute selectedOutput = OutputRoute.BLUETOOTH;
    private volatile boolean interactiveMode, profileReady;
    static volatile String groupTimingStatus = "";
    /** Shown when an updated Mac has not been allowed to pause its media from earphones. */
    static volatile String mediaControlHint = "";
    /** The computer is silent (its player paused) while this phone keeps listening. */
    static volatile boolean computerPlayerPaused;
    private volatile boolean computerVolumeLinked;
    private final java.util.concurrent.ConcurrentLinkedQueue<String> mediaCommands = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile String alignmentReport = "STATS ALIGN1 320 -1\n";
    private volatile int selectedDeviceId = -1;
    private volatile String activeProfileKey = "";
    private String sessionPin, sessionOverride;
    private int manualResyncs, connections;
    private volatile long lastTrafficAt;
    private final ListeningFeedback listeningFeedback = new ListeningFeedback();
    private final Object controlWake = new Object();
    private android.database.ContentObserver volumeObserver;
    private int watchdogMisses;
    private final Runnable connectionWatchdog = new Runnable() {
        public void run() {
            if (!running || userStopped || socket == null) { watchdogMisses = 0; return; }
            if (ConnectionHealth.expired(SystemClock.elapsedRealtime(), lastTrafficAt, requestedMac || parkedIntent == RelayHandoff.Intent.PHONE, computerOutputSelected)) {
                // Confirm across two consecutive ticks so a Doze-exit wake burst lets relay-network drain first.
                if (++watchdogMisses >= 2) {
                    watchdogMisses = 0;
                    recoverNetwork("traffic timeout");
                    return;
                }
            } else {
                watchdogMisses = 0;
            }
            main.postDelayed(this, 500);
        }
    };
    private android.net.ConnectivityManager connectivity;
    private android.net.Network localNetwork;
    private volatile boolean networkAvailable = true;
    private volatile int networkRevision;
    private volatile boolean resumeWhenQuietAfterReconnect;

    private final android.net.ConnectivityManager.NetworkCallback networkCallback = new android.net.ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(android.net.Network network) {
            if (liveInstance != RelayService.this) return;
            if (network.equals(localNetwork)) return;
            boolean hadNoNetwork = localNetwork == null || !networkAvailable;
            boolean trafficStale = SystemClock.elapsedRealtime() - lastTrafficAt > 3000L;
            localNetwork = network; networkAvailable = true; networkRevision++;
            lastFailedWakeAt = 0;
            if (settings.paired() && settings.transportMode().allowsWifi()
                    && (bluetoothWakeProbe || (running && socket == null && !outputRecovery.waiting()))) {
                discovery.start(settings.pin());
            }
            // Do not tear down a healthy Wi-Fi socket when unlock/Doze-exit announces a secondary interface.
            if ((hadNoNetwork || trafficStale) && running && !bluetoothSessionActive
                    && (requestedMac || parkedIntent == RelayHandoff.Intent.PHONE)) {
                recoverNetwork("network available");
                if (running && reconnectable()) locks.reconnectWindow();
            }
            main.post(RelayService.this::scheduleExternalOutput);
            if (worker != null) LockSupport.unpark(worker);
        }
        @Override public void onLost(android.net.Network network) {
            if (liveInstance != RelayService.this) return;
            if (!network.equals(localNetwork)) return;
            localNetwork = null; networkAvailable = false; networkRevision++;
            // Keep an active Bluetooth session running even when Wi-Fi drops completely.
            if (running && !bluetoothSessionActive && (requestedMac || parkedIntent == RelayHandoff.Intent.PHONE)) {
                recoverNetwork("network lost");
            }
        }
    };

    private boolean canReachTransport() {
        RelaySettings.TransportMode mode = settings.transportMode();
        return (mode.allowsBluetooth() && BluetoothRelayTransport.isAvailable(this))
                || (mode.allowsWifi() && (networkAvailable || hasLocalNetwork(this)));
    }

    private boolean reconnectable() {
        return !userStopped && (outputRecovery.waiting() || ConnectionHealth.retainSession(settings.autoReconnect(), requestedMac, parkedIntent, false));
    }

    private void recoverNetwork(String reason) {
        if (!running || userStopped || (!requestedMac && parkedIntent != RelayHandoff.Intent.PHONE)) return;
        Log.i(TAG, "Recovering connection (" + reason + ")");
        if (!reconnectable()) {
            pausePlayback(RelayState.Phase.ERROR, "Computer unavailable", "Keep PairIt open on your computer, then tap Connect.");
            return;
        }
        mute(); generation.incrementAndGet(); closeConnection(); locks.release();
        lastTrafficAt = SystemClock.elapsedRealtime();
        watchdogMisses = 0;
        main.removeCallbacks(connectionWatchdog);
        if (settings.paired() && settings.transportMode().allowsWifi()) discovery.start(settings.pin());
        armBackgroundReconnectTimeout();
        publish(requestedMac ? RelayState.Phase.RECONNECTING : RelayState.Phase.PHONE,
                "Waiting for your computer",
                "Reconnecting automatically. Keep PairIt open on your computer.");
        foreground(false);
    }

    static boolean hasLocalNetwork(Context context) {
        try {
            android.net.ConnectivityManager cm = context.getSystemService(android.net.ConnectivityManager.class);
            if (cm != null) {
                for (android.net.Network net : cm.getAllNetworks()) {
                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps != null && (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))) {
                        return true;
                    }
                }
            }
        } catch (SecurityException ignored) { }
        try {
            java.util.Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                String name = iface.getName().toLowerCase(Locale.ROOT);
                if (!(name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")
                        || name.startsWith("eth") || name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm"))) continue;
                java.util.Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) return true;
                }
            }
        } catch (SocketException ignored) { }
        return false;
    }

    private static boolean hasExternalAudioOutput(Context context) {
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return false;
        return OutputRoute.BLUETOOTH.find(manager) != null || OutputRoute.WIRED.find(manager) != null;
    }

    static void restoreOutputMonitoring(Context context) {
        if (liveInstance != null) return;
        RelaySettings saved = new RelaySettings(context);
        if (!ExternalOutputRecovery.shouldWakeOnBluetooth(
                saved.autoReconnect(), saved.paired(), saved.outputRecoveryPin(), saved.pin(), saved.output() == OutputRoute.SPEAKER)) return;
        if (!hasExternalAudioOutput(context)) return;
        RelaySettings.TransportMode mode = saved.transportMode();
        boolean pathReady = (mode.allowsBluetooth() && BluetoothRelayTransport.isAvailable(context))
                || (mode.allowsWifi() && hasLocalNetwork(context));
        if (!pathReady) return;
        try { context.startForegroundService(new Intent(context, RelayService.class).setAction("RESTORE_OUTPUT")); }
        catch (IllegalStateException | SecurityException error) { Log.w(TAG, "Output monitoring could not restart", error); }
    }

    static void onBluetoothAudioConnected(Context context) {
        RelayService runningService = liveInstance;
        if (runningService != null) {
            runningService.main.post(() -> {
                if (liveInstance != runningService || runningService.userStopped) return;
                if (runningService.outputRecovery.waiting()) {
                    runningService.automaticOutputAttempts = 0;
                    runningService.scheduleExternalOutput();
                } else if (!runningService.requestedMac && runningService.settings.autoReconnect()
                        && runningService.settings.paired() && runningService.settings.output() != OutputRoute.SPEAKER
                        && (runningService.state.phase == RelayState.Phase.PAUSED
                        || runningService.state.phase == RelayState.Phase.HEADPHONES
                        || runningService.state.phase == RelayState.Phase.IDLE)) {
                    // Headphones re-attached while an earlier paused/idle service was still alive.
                    runningService.outputRecovery.armWake(true);
                    runningService.automaticOutputAttempts = 0;
                    runningService.scheduleExternalOutput();
                }
            });
            return;
        }
        RelaySettings saved = new RelaySettings(context);
        if (!ExternalOutputRecovery.canWakeOnHeadphoneConnect(
                saved.autoReconnect(), saved.paired(), saved.output() == OutputRoute.SPEAKER,
                SystemClock.elapsedRealtime(), lastFailedWakeAt, lastManualStopAt)) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 31
                && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            context.startForegroundService(new Intent(context, RelayService.class).setAction("BLUETOOTH_WAKE"));
        } catch (IllegalStateException | SecurityException error) {
            Log.w(TAG, "Bluetooth auto-reconnect wake refused", error);
        }
    }

    /**
     * Handles a hardware-filtered BLE wake beacon sent when the user clicks Connect on a paired Mac.
     * Verifies WANT1 over pinned TLS (Bluetooth or Wi-Fi) so spoofed/replayed beacons can never connect,
     * then starts listening directly — or posts a 1-tap heads-up notification if Android restricts background FGS.
     */
    static void onMacWakeSignal(Context appContext, PairingCode computer,
                                android.bluetooth.BluetoothDevice device,
                                BroadcastReceiver.PendingResult pendingResult) {
        Thread worker = new Thread(() -> {
            try {
                RelayService current = liveInstance;
                if (current != null && current.running && current.requestedMac
                        && computer.pin.equals(current.settings.pin())) {
                    return;
                }
                RelaySettings saved = new RelaySettings(appContext);
                String installation = saved.installationId();
                RelaySettings.TransportMode mode = saved.transportMode();
                boolean confirmed;
                try {
                    confirmed = RelayConnection.confirmConnectRequest(
                            appContext, computer.host, computer.pin, computer.token, installation, mode);
                } catch (Exception error) {
                    Log.w(TAG, "Mac BLE wake confirmation failed: " + error.getMessage());
                    return;
                }
                if (!confirmed) {
                    Log.i(TAG, "Mac BLE wake not confirmed by WANT1");
                    return;
                }
                if (!computer.pin.equals(saved.pin())) {
                    saved.pair(computer);
                }
                if (device != null) {
                    BluetoothRelayTransport.hintDevice(computer.pin, device);
                }
                RelayService live = liveInstance;
                if (live != null && !live.userStopped) {
                    live.main.post(() -> {
                        if (liveInstance == live && !live.userStopped) {
                            live.startListening(true, true);
                        }
                    });
                    return;
                }
                try {
                    appContext.startForegroundService(new Intent(appContext, RelayService.class).setAction("PLAY"));
                    Log.i(TAG, "Mac BLE wake started playback directly");
                } catch (IllegalStateException | SecurityException restricted) {
                    Log.w(TAG, "Background FGS restricted on Mac wake; posting 1-tap notification", restricted);
                    showMacWakeNotification(appContext, computer.name);
                }
            } finally {
                if (pendingResult != null) {
                    try { pendingResult.finish(); } catch (RuntimeException ignored) { }
                }
            }
        }, "relay-mac-wake");
        worker.setDaemon(true);
        worker.start();
    }

    @android.annotation.SuppressLint("NotificationPermission")
    private static void showMacWakeNotification(Context context, String computerName) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        String channelId = "relay_connect";
        NotificationChannel channel = new NotificationChannel(channelId, "Connect requests", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Shown when a paired Mac asks to connect while background launch is restricted.");
        manager.createNotificationChannel(channel);
        PendingIntent connect = PendingIntent.getForegroundService(
                context, 7103, new Intent(context, RelayService.class).setAction("PLAY"),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notice = new Notification.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(computerName)
                .setContentText("Tap to start listening")
                .setCategory(Notification.CATEGORY_CALL)
                .setAutoCancel(true)
                .setTimeoutAfter(25_000L)
                .setContentIntent(connect)
                .addAction(new Notification.Action.Builder(null, "Connect", connect).build())
                .build();
        try {
            manager.notify(2, notice);
        } catch (SecurityException ignored) { }
    }

    static boolean hasControlConnection() { RelayService service = liveInstance; return service != null && service.socket != null; }

    private Thread worker;
    private AudioManager audio;
    private PlaybackLocks locks;
    private RelaySettings settings;
    private MacDiscovery discovery;
    private AudioFocusRequest focus;
    private MediaSession mediaSession;
    private boolean userStopped;
    private boolean bluetoothWakeProbe;
    private boolean wakeComputerVerified;
    private boolean silentProbeStop;
    private boolean backgroundReconnectArmed;
    private volatile int wakeProbeTicket;
    private final ExternalOutputRecovery outputRecovery = new ExternalOutputRecovery();
    private int automaticOutputAttempts;
    private final Runnable retryExternalOutput = this::resumeExternalOutput;
    private final Runnable bluetoothWakeTimeout = this::finishBluetoothWakeProbe;
    private final Runnable outputWaitTimeout = this::finishIdleServicePreservingRecovery;
    private final Runnable parkedIdleTimeout = () -> {
        if (liveInstance != this || userStopped || requestedMac) return;
        // Stop idle parked FGS after 15 minutes so Android never penalizes background battery usage.
        if (settings.autoReconnect() && selectedOutput != OutputRoute.SPEAKER) {
            settings.outputRecovery(true);
        }
        finishIdleServicePreservingRecovery();
    };
    private final Runnable backgroundReconnectTimeout = () -> {
        backgroundReconnectArmed = false;
        if (liveInstance != this || userStopped || socket != null) return;
        if (MainActivity.activityVisible) {
            backgroundReconnectArmed = true;
            main.postDelayed(this.backgroundReconnectTimeout, 30_000L);
            return;
        }
        finishIdleServicePreservingRecovery();
    };

    private void armParkedIdleTimeout() {
        main.removeCallbacks(parkedIdleTimeout);
        main.postDelayed(parkedIdleTimeout, ExternalOutputRecovery.PARKED_IDLE_STOP_MS);
    }

    private void clearParkedIdleTimeout() {
        main.removeCallbacks(parkedIdleTimeout);
    }

    private void armBackgroundReconnectTimeout() {
        if (backgroundReconnectArmed || userStopped || socket != null) return;
        backgroundReconnectArmed = true;
        main.removeCallbacks(backgroundReconnectTimeout);
        main.postDelayed(backgroundReconnectTimeout, ExternalOutputRecovery.BACKGROUND_RECONNECT_TIMEOUT_MS);
    }

    private void clearBackgroundReconnectTimeout() {
        backgroundReconnectArmed = false;
        main.removeCallbacks(backgroundReconnectTimeout);
    }

    private void finishBluetoothWakeProbe() {
        if (!bluetoothWakeProbe || liveInstance != this || userStopped) return;
        if (socket != null) { bluetoothWakeProbe = false; locks.releaseMulticast(); return; }
        lastFailedWakeAt = SystemClock.elapsedRealtime();
        finishIdleServicePreservingRecovery();
    }

    /** Stops the service cleanly with zero lingering notification or locks while keeping
     *  auto-reconnect ready for the next Bluetooth headphone connection. */
    private void finishIdleServicePreservingRecovery() {
        if (liveInstance != this || userStopped) return;
        bluetoothWakeProbe = false;
        wakeComputerVerified = false;
        silentProbeStop = true;
        ++startTicket;
        ++wakeProbeTicket;
        outputRecovery.cancel();
        clearBackgroundReconnectTimeout();
        clearParkedIdleTimeout();
        main.removeCallbacks(bluetoothWakeTimeout);
        main.removeCallbacks(outputWaitTimeout);
        main.removeCallbacks(retryExternalOutput);
        main.removeCallbacks(connectionWatchdog);
        main.removeCallbacks(renewLocks);
        main.removeCallbacks(finishPausedService);
        requestedMac = false; focusGranted = false; running = false; profileReady = false;
        generation.incrementAndGet(); mute(); closeConnection(); locks.release();
        discovery.stop();
        if (worker != null) LockSupport.unpark(worker);
        audio.abandonAudioFocusRequest(focus);
        settings.controlsSource("");
        if (mediaSession != null) mediaSession.setActive(false);
        state = new RelayState(RelayState.Phase.IDLE, "Ready when you are", "Choose Computer to listen through your selected output.");
        stopSelf();
    }

    private void startWakeProbe() {
        final int ticket = ++wakeProbeTicket;
        final String pin = settings.pin();
        final RelaySettings.TransportMode mode = settings.transportMode();
        locks.probeWindow(mode.allowsWifi());
        new Thread(() -> {
            long start = SystemClock.elapsedRealtime();
            String lastWifiCandidate = "";
            long lastWifiProbeAt = 0L;
            boolean btTriedOnce = false;
            while (ticket == wakeProbeTicket && bluetoothWakeProbe && liveInstance == RelayService.this && !userStopped) {
                long now = SystemClock.elapsedRealtime();
                long elapsed = now - start;
                if (elapsed >= 7200L) break;

                // 1. Try Bluetooth L2CAP probe first when enabled (works screen-off, immune to stale DHCP IPs).
                if (mode.allowsBluetooth() && BluetoothRelayTransport.isAvailable(RelayService.this)
                        && (!btTriedOnce || elapsed >= 2600L)) {
                    btTriedOnce = true;
                    if (RelayConnection.probeAvailable(RelayService.this, "", pin, RelaySettings.TransportMode.BLUETOOTH, 2500)) {
                        onWakeProbeSucceeded(ticket);
                        return;
                    }
                }

                // 2. Try Wi-Fi/LAN probe if enabled (allowing up to 3.5s for sleeping Wi-Fi to associate).
                if (mode.allowsWifi()) {
                    boolean lanUp = networkAvailable || hasLocalNetwork(RelayService.this);
                    if (lanUp) {
                        String discovered = discovery.host;
                        if (discovered != null && !discovered.isEmpty()) {
                            settings.discovered(discovered, pin);
                        }
                        String candidate = settings.connectionHost(discovered);
                        boolean freshCandidate = !candidate.isEmpty() && !candidate.equals(lastWifiCandidate);
                        boolean retryDue = !candidate.isEmpty() && (now - lastWifiProbeAt >= 1500L);
                        if (freshCandidate || retryDue) {
                            lastWifiCandidate = candidate;
                            lastWifiProbeAt = now;
                            if (RelayConnection.probeAvailable(candidate, pin, 1600)) {
                                settings.discovered(candidate, pin);
                                onWakeProbeSucceeded(ticket);
                                return;
                            }
                        }
                    } else if (!mode.allowsBluetooth() && elapsed >= 3800L) {
                        break; // Away from Wi-Fi and Bluetooth transport disabled.
                    }
                } else if (btTriedOnce && elapsed >= 4500L) {
                    break;
                }

                LockSupport.parkNanos(200_000_000L);
            }
            main.post(() -> {
                if (ticket == wakeProbeTicket && bluetoothWakeProbe && liveInstance == RelayService.this && socket == null) {
                    finishBluetoothWakeProbe();
                }
            });
        }, "relay-wake-probe").start();
    }

    private void onWakeProbeSucceeded(int ticket) {
        main.post(() -> {
            if (ticket != wakeProbeTicket || !bluetoothWakeProbe || liveInstance != RelayService.this || userStopped) return;
            locks.releaseMulticast();
            wakeComputerVerified = true;
            resumeExternalOutput();
        });
    }

    private void cancelOutputRecovery() {
        bluetoothWakeProbe = false;
        wakeComputerVerified = false;
        silentProbeStop = false;
        ++wakeProbeTicket;
        locks.releaseMulticast();
        main.removeCallbacks(bluetoothWakeTimeout);
        main.removeCallbacks(outputWaitTimeout);
        settings.outputRecovery(false);
        outputRecovery.cancel();
        main.removeCallbacks(retryExternalOutput);
    }

    private void scheduleExternalOutput() {
        if (!outputRecovery.waiting()) return;
        main.removeCallbacks(retryExternalOutput);
        main.postDelayed(retryExternalOutput, bluetoothWakeProbe ? 200 : 600);
    }

    private void resumeExternalOutput() {
        if (!outputRecovery.waiting() || userStopped || liveInstance != this) return;
        if (!settings.autoReconnect() || !settings.paired()) {
            cancelOutputRecovery(); requestStop(); return;
        }
        if (bluetoothWakeProbe && !wakeComputerVerified) return;
        AudioDeviceInfo destination = selectedOutput.find(audio);
        OutputRoute kind = selectedOutput;
        if (destination == null) {
            for (OutputRoute candidate : new OutputRoute[]{OutputRoute.BLUETOOTH, OutputRoute.WIRED}) {
                destination = candidate.find(audio);
                if (destination != null) { kind = candidate; break; }
            }
        }
        boolean allowed = canReachTransport() && audio.getMode() == AudioManager.MODE_NORMAL && PhoneAudioSession.availableTo(this);
        if (!outputRecovery.ready(destination != null && kind != OutputRoute.SPEAKER, allowed)) {
            if (destination != null || bluetoothWakeProbe) scheduleExternalOutput();
            return;
        }
        if (++automaticOutputAttempts > 4) {
            // Preserve recovery intent for future headphone connections instead of permanently wiping it.
            finishIdleServicePreservingRecovery();
            return;
        }
        settings.output(kind, destination.getId());
        selectedOutput = kind;
        outputRevision++;
        bluetoothWakeProbe = false;
        wakeComputerVerified = false;
        locks.releaseMulticast();
        main.removeCallbacks(bluetoothWakeTimeout);
        main.removeCallbacks(outputWaitTimeout);
        outputRecovery.cancel();
        main.removeCallbacks(retryExternalOutput);
        startListening(true, false);
        if (!requestedMac && !userStopped && state.phase == RelayState.Phase.PHONE) {
            outputRecovery.lost(true, settings.autoReconnect());
            settings.outputRecovery(outputRecovery.waiting());
            scheduleExternalOutput();
        }
        if (worker != null) LockSupport.unpark(worker);
    }

    private void waitForExternalOutput() {
        outputRecovery.lost(selectedOutput != OutputRoute.SPEAKER, settings.autoReconnect());
        settings.outputRecovery(outputRecovery.waiting());
        if (!outputRecovery.waiting()) {
            park(RelayHandoff.Intent.OUTPUT, RelayState.Phase.HEADPHONES, "Output disconnected");
            return;
        }
        ++startTicket;
        main.removeCallbacks(finishPausedService);
        main.removeCallbacks(connectionWatchdog);
        main.removeCallbacks(renewLocks);
        clearBackgroundReconnectTimeout();
        clearParkedIdleTimeout();
        requestedMac = false; focusGranted = false; running = false; profileReady = false; parkedIntent = RelayHandoff.Intent.OUTPUT;
        resumeWhenQuietAfterReconnect = false; pendingOutputOnConnect = -1;
        generation.incrementAndGet(); mute(); closeConnection(); handoff = null; locks.release(); discovery.stop();
        if (worker != null) LockSupport.unpark(worker);
        audio.abandonAudioFocusRequest(focus);
        outputControlSupported = false; computerOutputSelected = false; mediaSession.setActive(false);
        publish(RelayState.Phase.HEADPHONES, "Waiting for headphones", "Reconnect Bluetooth, wired or USB audio to resume automatically.");
        foreground(false);
        main.removeCallbacks(outputWaitTimeout);
        main.postDelayed(outputWaitTimeout, ExternalOutputRecovery.OUTPUT_WAIT_TIMEOUT_MS);
        scheduleExternalOutput();
    }

    private int startTicket;
    private final Runnable finishPausedService = () -> { if (!requestedMac && socket == null && !reconnectable()) stopSelf(); };
    private final AudioAttributes attributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    static boolean ownsAudioFocus() { RelayService service = liveInstance; return service != null && service.focusGranted && service.requestedMac; }

    private boolean canPlay() {
        RelayHandoff current = handoff;
        return running && requestedMac && focusGranted && (current == null || !current.computerOutput());
    }

    private final Runnable renewLocks = new Runnable() {
        public void run() {
            if (canPlay() && socket != null) locks.acquire(!bluetoothSessionActive);
            else if (!bluetoothWakeProbe) locks.release();
            if (running) main.postDelayed(this, 60000);
        }
    };

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            for (AudioDeviceInfo d : added) {
                if (d.isSink() && (OutputRoute.BLUETOOTH.accepts(d) || OutputRoute.WIRED.accepts(d))) {
                    automaticOutputAttempts = 0;
                    scheduleExternalOutput();
                    break;
                }
            }
        }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            for (AudioDeviceInfo device : removed) {
                if (device.isSink() && device.getId() == selectedDeviceId && !computerOutputSelected) {
                    if (requestedMac || parkedIntent == RelayHandoff.Intent.PHONE) {
                        loseOutput();
                    } else if (state.phase == RelayState.Phase.PAUSED && settings.autoReconnect() && selectedOutput != OutputRoute.SPEAKER) {
                        // In-ear detection paused seconds before the earbud case closed: preserve auto-reconnect
                        // and stop the idle paused service cleanly.
                        settings.outputRecovery(true);
                        finishIdleServicePreservingRecovery();
                    }
                }
            }
        }
    };

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        public void onReceive(Context context, Intent intent) {
            if (!computerOutputSelected && selectedOutput != OutputRoute.SPEAKER && (requestedMac || parkedIntent == RelayHandoff.Intent.PHONE)) {
                loseOutput();
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate(); liveInstance = this;
        audio = getSystemService(AudioManager.class);
        settings = new RelaySettings(this);
        if (state.phase == RelayState.Phase.IDLE && settings.paired()) {
            if ("paused".equals(settings.controlsSource())) state = new RelayState(RelayState.Phase.PAUSED, "Listening paused", "Resume with your headphones or choose Computer.");
            else if ("phone".equals(settings.controlsSource())) state = new RelayState(RelayState.Phase.PHONE, "Phone audio", "Choose Computer in the notification to return.");
        }
        locks = new PlaybackLocks(this);
        discovery = new MacDiscovery(this);
        discovery.onDiscovered = (host, pin) -> settings.discovered(host, pin);
        connectivity = getSystemService(android.net.ConnectivityManager.class);
        try {
            connectivity.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_ETHERNET).build(), networkCallback, main);
        } catch (SecurityException error) { Log.w(TAG, "Network monitoring unavailable"); }

        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
                .setWillPauseWhenDucked(true).setOnAudioFocusChangeListener(change -> {
                    if (change < 0) ConnectionChime.stopSound();
                    if (change != AudioManager.AUDIOFOCUS_GAIN && requestedMac && !computerOutputSelected) {
                        park(audio.getMode() == AudioManager.MODE_NORMAL
                                ? RelayHandoff.Intent.PHONE : RelayHandoff.Intent.OUTPUT,
                                RelayState.Phase.PHONE, "Phone audio has priority");
                    }
                }, main).build();
        audio.registerAudioDeviceCallback(devices, main);
        volumeObserver = new android.database.ContentObserver(main) {
            @Override public void onChange(boolean self) { synchronized (controlWake) { controlWake.notifyAll(); } }
        };
        try { getContentResolver().registerContentObserver(android.provider.Settings.System.CONTENT_URI, true, volumeObserver); }
        catch (SecurityException error) { volumeObserver = null; }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), RECEIVER_NOT_EXPORTED);
        else registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("relay", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW));
        mediaSession = new MediaSession(this, "Computer audio");
        mediaSession.setPlaybackToLocal(attributes);
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        if (Build.VERSION.SDK_INT >= 31) mediaSession.setMediaButtonBroadcastReceiver(new ComponentName(this, RelayControlsReceiver.class));
        else setLegacyMediaReceiver();
        mediaSession.setSessionActivity(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                if (playComputerWhilePaused()) return;
                if (state.macSelected()) mediaAction("PLAY");
            }
            @Override public void onPause() { if (!playComputerWhilePaused()) pauseComputer(); }
            @Override public void onStop() { if (!playComputerWhilePaused()) pauseComputer(); }
            @Override public void onSkipToNext() { sendMediaKey("NEXT"); if (state.phase == RelayState.Phase.PAUSED) mediaAction("PLAY"); }
            @Override public void onSkipToPrevious() { sendMediaKey("PREVIOUS"); if (state.phase == RelayState.Phase.PAUSED) mediaAction("PLAY"); }
            @Override public void onCustomAction(String action, Bundle extras) {
                if ("disconnect".equals(action)) { settings.groupGuest(false); requestStop(); }
                else if ("use_phone".equals(action)) mediaAction("USE_PHONE");
            }
        }, main);
        mediaSession.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Computer audio")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.app_name)).build());
        mediaSession.setActive(state.macSelected()); updateMediaState();
        BleWakeScanner.sync(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null) {
            silentProbeStop = true;
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if ("RESTORE_OUTPUT".equals(action) || "BLUETOOTH_WAKE".equals(action)) {
            if (!foreground(false)) {
                bluetoothWakeProbe = false;
                silentProbeStop = true;
                outputRecovery.cancel();
                stopSelf();
                return START_NOT_STICKY;
            }
            if (running && requestedMac) return START_NOT_STICKY;
            selectedOutput = settings.output();
            boolean eligible = settings.autoReconnect() && settings.paired() && selectedOutput != OutputRoute.SPEAKER;
            if ("BLUETOOTH_WAKE".equals(action)) {
                outputRecovery.armWake(eligible);
            } else {
                outputRecovery.restore(settings.outputRecoveryPin(), settings.pin(), eligible);
            }
            if (!outputRecovery.waiting()) {
                finishIdleServicePreservingRecovery();
                return START_NOT_STICKY;
            }
            bluetoothWakeProbe = true;
            wakeComputerVerified = false;
            silentProbeStop = false;
            automaticOutputAttempts = 0;
            clearParkedIdleTimeout();
            main.removeCallbacks(bluetoothWakeTimeout);
            main.removeCallbacks(outputWaitTimeout);
            main.postDelayed(bluetoothWakeTimeout, ExternalOutputRecovery.BLUETOOTH_WAKE_TIMEOUT_MS);
            if (settings.paired() && settings.transportMode().allowsWifi()) discovery.start(settings.pin());
            publish(RelayState.Phase.HEADPHONES, "Checking for " + settings.computerName(), "Connecting automatically if your computer is ready.");
            startWakeProbe();
            scheduleExternalOutput();
            return START_NOT_STICKY;
        }
        lastFailedWakeAt = 0;
        bluetoothWakeProbe = false;
        wakeComputerVerified = false;
        silentProbeStop = false;
        ++wakeProbeTicket;
        locks.releaseMulticast();
        main.removeCallbacks(bluetoothWakeTimeout);
        main.removeCallbacks(outputWaitTimeout);
        if (!foreground(canPlay() || "PLAY".equals(action) || "MEDIA_RESUME".equals(action))) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if ("STOP".equals(action)) {
            lastManualStopAt = SystemClock.elapsedRealtime();
            settings.groupGuest(false);
            requestStop();
            return START_NOT_STICKY;
        }
        if ("OUTPUT_COMPUTER".equals(action)) { selectComputerOutput(); return START_NOT_STICKY; }
        if ("LOCAL_OUTPUT".equals(action)) {
            cancelOutputRecovery();
            boolean resume = requestedMac && !computerOutputSelected;
            if (resume) requestedMac = false;
            mute(); activeTrack = null;
            selectedOutput = settings.output();
            AudioDeviceInfo destination = selectedOutput.find(audio, settings.outputDeviceId());
            selectedDeviceId = destination == null ? -1 : destination.getId();
            outputRevision++; generation.incrementAndGet();
            if (resume) startListening(false);
            else if (!running || socket == null) stopSelf();
            return START_NOT_STICKY;
        }
        if ("SYNC".equals(action)) return START_NOT_STICKY;
        if ("RESYNC".equals(action)) {
            if (canPlay()) { manualResyncs++; generation.incrementAndGet(); publish(RelayState.Phase.BUFFERING, "Refreshing audio", "Keeping your selected output connected."); }
            return START_NOT_STICKY;
        }
        if ("PAUSE".equals(action) || "USE_PHONE".equals(action)) {
            park(RelayHandoff.Intent.PAUSE, RelayState.Phase.PHONE, "Phone audio");
            return START_NOT_STICKY;
        }
        if ("MEDIA_RESUME".equals(action)) {
            if (!"paused".equals(settings.controlsSource())) { stopSelf(); return START_NOT_STICKY; }
            action = "PLAY";
        }
        if ("MEDIA_PAUSE".equals(action)) {
            if (state.macSelected()) pauseComputer(); else stopSelf();
            return START_NOT_STICKY;
        }
        if (!"PLAY".equals(action)) { requestStop(); return START_NOT_STICKY; }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(2);
        cancelOutputRecovery(); automaticOutputAttempts = 0;
        main.removeCallbacks(finishPausedService);
        clearBackgroundReconnectTimeout();
        clearParkedIdleTimeout();
        final int ticket = ++startTicket;
        startWhenReleased(ticket, SystemClock.uptimeMillis() + 5000);
        return START_NOT_STICKY;
    }

    private void startWhenReleased(int ticket, long deadline) {
        if (ticket != startTicket || userStopped) return;
        if ((!running && worker != null && worker.isAlive()) || !PhoneAudioSession.availableTo(this)) {
            if (SystemClock.uptimeMillis() >= deadline) {
                publish(RelayState.Phase.ERROR, "Audio is still stopping", "Wait a moment, then choose Computer again.");
                stopSelf(); return;
            }
            main.postDelayed(() -> startWhenReleased(ticket, deadline), 50); return;
        }
        startListening(true);
    }

    private void startListening(boolean selectPhoneOutput) { startListening(selectPhoneOutput, selectPhoneOutput); }

    private void startListening(boolean selectPhoneOutput, boolean allowOutputFallback) {
        if (!settings.paired()) {
            publish(RelayState.Phase.ERROR, "Connect your computer", "Paste a pairing code from the desktop companion.");
            stopSelf(); return;
        }
        if (running && requestedMac && focusGranted && worker != null && worker.isAlive()) return;
        if (userStopped) return;
        clearParkedIdleTimeout();
        RelayHandoff current = handoff;
        selectedOutput = settings.output();
        interactiveMode = settings.interactive(); profileReady = false; timingProfileKey = "";
        sessionPin = settings.pin(); sessionOverride = settings.overrideHost();
        AudioDeviceInfo chosenOutput = settings.connectionOutput(audio, allowOutputFallback);
        if (chosenOutput != null) {
            selectedOutput = OutputRoute.kind(chosenOutput);
            settings.output(selectedOutput, chosenOutput.getId());
            headphoneName = OutputRoute.name(chosenOutput);
        }
        if (chosenOutput == null && selectedOutput != OutputRoute.SPEAKER && settings.autoReconnect()) { waitForExternalOutput(); return; }
        if (chosenOutput == null) {
            publish(RelayState.Phase.HEADPHONES, "Output unavailable", "Connect " + selectedOutput.label.toLowerCase(Locale.ROOT) + ", or choose another output in Settings.");
            if (!running) stopSelf();
            return;
        }
        interactiveMode = settings.interactive();
        selectedDeviceId = chosenOutput.getId();
        resumeWhenQuietAfterReconnect = false;
        if (!PhoneAudioSession.availableTo(this)) {
            android.widget.Toast.makeText(this, PhoneAudioSession.busyReason(), android.widget.Toast.LENGTH_LONG).show();
            if (!running) stopSelf();
            return;
        }
        if (selectPhoneOutput) {
            pendingOutputOnConnect = 0;
            if (current != null) current.requestOutput(false);
        }
        if (current != null && current.computerOutput()) {
            requestedMac = true; current.request(RelayHandoff.Intent.LISTEN);
            settings.controlsSource("computer");
            publish(RelayState.Phase.COMPUTER_OUTPUT, "Playing on computer", "Switching audio to this phone. Your connection stays paired.");
            return;
        }
        if (!PhoneAudioSession.acquire(this)) {
            String reason = PhoneAudioSession.busyReason();
            publish(RelayState.Phase.ERROR, "Finish the current session", reason);
            android.widget.Toast.makeText(this, reason, android.widget.Toast.LENGTH_LONG).show();
            stopSelf(); return;
        }
        requestedMac = true;
        foreground(true);
        focusGranted = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        generation.incrementAndGet();
        if (!focusGranted) {
            requestedMac = false;
            PhoneAudioSession.release(this);
            if (current != null) current.request(RelayHandoff.Intent.PAUSE);
            settings.controlsSource("phone");
            publish(RelayState.Phase.PHONE, "Phone audio has priority", "Finish the current call or audio session, then choose Computer.");
            if (!running) {
                if (selectedOutput != OutputRoute.SPEAKER && settings.autoReconnect()) {
                    waitForExternalOutput();
                } else {
                    stopSelf();
                }
            }
            return;
        }
        lastTrafficAt = SystemClock.elapsedRealtime();
        main.removeCallbacks(connectionWatchdog);
        if (socket != null) main.postDelayed(connectionWatchdog, 500);
        else {
            if (settings.transportMode().allowsWifi()) discovery.start(settings.pin());
            armBackgroundReconnectTimeout();
        }
        locks.acquire(!bluetoothSessionActive && settings.transportMode().allowsWifi());
        if (current != null) current.request(RelayHandoff.Intent.LISTEN);
        mediaSession.setActive(true);
        settings.controlsSource("computer");
        if (selectedOutput != OutputRoute.SPEAKER && settings.autoReconnect()) settings.outputRecovery(true);
        publish(RelayState.Phase.CONNECTING, "Connecting to " + settings.computerName(), "Output: " + headphoneName + ". Keep the desktop companion open.");
        if (!running || worker == null || !worker.isAlive()) {
            running = true; main.removeCallbacks(renewLocks); main.post(renewLocks);
            worker = new Thread(this::receive, "relay-playback"); worker.start();
        }
    }

    private void selectComputerOutput() {
        cancelOutputRecovery();
        RelayHandoff current = handoff;
        if (current == null || !current.outputSupported()) {
            android.widget.Toast.makeText(this, "Connect to an updated computer companion to change its output.", android.widget.Toast.LENGTH_LONG).show();
            if (!running || socket == null) stopSelf();
            return;
        }
        pendingOutputOnConnect = 1; current.requestOutput(true);
        holdForComputerOutput();
    }

    private void holdForComputerOutput() {
        groupTimingStatus = "";
        computerOutputSelected = true;
        focusGranted = false; profileReady = false;
        generation.incrementAndGet(); mute(); locks.release();
        audio.abandonAudioFocusRequest(focus);
        mediaSession.setActive(false);
        RelayHandoff current = handoff;
        boolean confirmed = current != null && current.computerOutputConfirmed();
        if (requestedMac) publish(RelayState.Phase.COMPUTER_OUTPUT,
                confirmed ? "Playing on computer" : "Switching to computer",
                confirmed ? "The computer output is selected for all listeners. Choose Listen here to return to this phone."
                        : "Waiting for your computer to confirm the output change. Your connection stays paired.");
        else publish(state.phase, state.title,
                "Computer output is selected for all listeners. This phone stays paused until you choose Listen here.");
        foreground(false);
        armParkedIdleTimeout();
    }

    private void mute() {
        AudioTrack track = activeTrack;
        if (track != null) try { track.setVolume(0); } catch (IllegalStateException ignored) { }
    }

    private void pausePlayback(RelayState.Phase phase, String title, String detail) {
        groupTimingStatus = "";
        cancelOutputRecovery();
        clearBackgroundReconnectTimeout();
        clearParkedIdleTimeout();
        ++startTicket; main.removeCallbacks(finishPausedService);
        main.removeCallbacks(renewLocks); main.removeCallbacks(connectionWatchdog);
        requestedMac = false; focusGranted = false; running = false; profileReady = false;
        generation.incrementAndGet(); mute(); closeConnection(); locks.release(); discovery.stop();
        audio.abandonAudioFocusRequest(focus);
        settings.controlsSource("phone");
        mediaSession.setActive(false);
        publish(phase, title, detail); stopSelf();
    }

    private void pauseComputer() {
        if (outputRecovery.waiting()) { cancelOutputRecovery(); pausePlayback(RelayState.Phase.PAUSED, "Listening paused", "Tap Resume when ready."); return; }
        if (!state.macSelected() || state.phase == RelayState.Phase.PAUSED) return;
        park(RelayHandoff.Intent.PAUSE, RelayState.Phase.PAUSED, "Listening paused");
    }

    private void loseOutput() {
        if (userStopped || outputRecovery.waiting()) return;
        waitForExternalOutput();
    }

    private boolean foreground(boolean playing) {
        boolean hasBtPerm = Build.VERSION.SDK_INT < 31
                || checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        int primaryType;
        if (playing) {
            primaryType = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    | (hasBtPerm ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE : 0);
        } else {
            primaryType = hasBtPerm
                    ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    : android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        }
        try {
            startForeground(1, notification(), primaryType);
            return true;
        } catch (IllegalStateException | SecurityException error) {
            if (playing) {
                try {
                    // Always fall back to MEDIA_PLAYBACK (never CONNECTED_DEVICE) when BLUETOOTH_CONNECT is absent.
                    startForeground(1, notification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                    return true;
                } catch (IllegalStateException | SecurityException fallback) {
                    Log.w(TAG, "Foreground playback unavailable", fallback);
                }
            } else {
                Log.w(TAG, "Foreground service unavailable", error);
            }
            return false;
        }
    }

    private void park(RelayHandoff.Intent intent, RelayState.Phase phase, String title) {
        groupTimingStatus = "";
        // Keep outputRecoveryPin intact on phone-audio interruptions or earbud pauses if external headphones remain selected.
        boolean preserveHeadphoneWake = settings.autoReconnect() && selectedOutput != OutputRoute.SPEAKER;
        if (!preserveHeadphoneWake) {
            cancelOutputRecovery();
        } else {
            bluetoothWakeProbe = false; wakeComputerVerified = false; silentProbeStop = false; ++wakeProbeTicket;
            locks.releaseMulticast();
            main.removeCallbacks(bluetoothWakeTimeout); main.removeCallbacks(outputWaitTimeout);
            outputRecovery.cancel(); main.removeCallbacks(retryExternalOutput);
            settings.outputRecovery(true);
        }
        if (intent != RelayHandoff.Intent.PHONE) clearBackgroundReconnectTimeout();
        if (userStopped) return;
        ++startTicket; main.removeCallbacks(finishPausedService);
        requestedMac = false; focusGranted = false; profileReady = false; parkedIntent = intent;
        resumeWhenQuietAfterReconnect = false;
        generation.incrementAndGet(); mute(); locks.release();
        audio.abandonAudioFocusRequest(focus);
        RelayHandoff current = handoff;
        if (current != null) current.request(intent);
        settings.controlsSource(phase == RelayState.Phase.PAUSED ? "paused" : "phone");
        mediaSession.setActive(phase == RelayState.Phase.PAUSED);
        publish(phase, title, "Returning audio control to your phone. Choose Computer to listen again.");
        foreground(false);
        armParkedIdleTimeout();
        if (!running || socket == null) main.postDelayed(finishPausedService, 2000);
    }

    private void controlStatus(Socket connection, RelayHandoff control, int value) {
        boolean resumeOffer = control.acceptStatus(value);
        if (socket == connection && handoff == control && control.computerOutput()) mute();
        main.post(() -> {
            if (socket != connection || handoff != control) return;
            outputControlSupported = control.outputSupported();
            mediaControlHint = computerVolumeLinked && control.supported() && !control.playerControl()
                    ? "On your Mac, open PairIt and choose Allow next to Headphone buttons so earphones can pause Mac videos." : "";
            if (userStopped) { if (control.released()) finishStop(); return; }
            if (!control.outputSupported() && pendingOutputOnConnect == 1) {
                pendingOutputOnConnect = -1; computerOutputSelected = false;
                park(RelayHandoff.Intent.PAUSE, RelayState.Phase.PAUSED, "Computer output unavailable");
                return;
            }
            if (control.pendingOutput() < 0 && (pendingOutputOnConnect == 0 && !control.computerOutputConfirmed()
                    || pendingOutputOnConnect == 1 && control.computerOutputConfirmed())) pendingOutputOnConnect = -1;
            if (control.computerOutput()) {
                if (!computerOutputSelected || focusGranted || requestedMac
                        && control.computerOutputConfirmed() && state.title.equals("Switching to computer")) holdForComputerOutput();
                return;
            }
            if (control.supported() && control.readyForAudio() && canPlay() && !listeningFeedback.established()) {
                listeningFeedback.audioStarted();
                acknowledgeConnection(connections, 0);
            }
            boolean returningFromComputer = computerOutputSelected;
            computerOutputSelected = false;
            if (returningFromComputer && requestedMac) {
                startListening(false);
                return;
            }
            if (returningFromComputer) mediaSession.setActive(state.phase == RelayState.Phase.PAUSED);
            if (!requestedMac && control.held()) {
                String detail = control.playerPaused() ? "Computer player paused. Choose Computer to return."
                        : (!settings.platform().equals("windows") && !settings.platform().equals("linux")) ? "Mac output is held. Media may still be playing silently. Choose Computer to return."
                        : "Relay is held. Pause unsupported computer players yourself; choose Computer to return.";
                if (!state.detail.equals(detail)) publish(state.phase, state.title, detail);
            }
            if ((resumeOffer && control.isCurrentOffer(value) || resumeWhenQuietAfterReconnect && control.held() && !audio.isMusicActive())
                    && (state.phase == RelayState.Phase.PHONE || state.phase == RelayState.Phase.PAUSED && control.intent() == RelayHandoff.Intent.PAUSE && resumeOffer)
                    && audio.getMode() == AudioManager.MODE_NORMAL && PhoneAudioSession.availableTo(this)
                    && selectedOutput == settings.output()) {
                AudioDeviceInfo route = selectedOutput.find(audio, settings.outputDeviceId());
                if (route == null) route = selectedOutput.find(audio, -1);
                if (route != null) {
                    selectedDeviceId = route.getId();
                    startListening(false);
                }
            }
        });
    }

    private void desktopPlaybackRequest(Socket connection, RelayHandoff control, int value) {
        main.post(() -> {
            if (socket != connection || handoff != control || userStopped) return;
            int desktopRequest = control.desktopRequest(value);
            if (desktopRequest == 2) { lastManualStopAt = SystemClock.elapsedRealtime(); settings.groupGuest(false); requestStop(); return; }
            if (desktopRequest == 0) { park(RelayHandoff.Intent.PAUSE, RelayState.Phase.PAUSED, "Listening paused"); return; }
            if (desktopRequest == 1) {
                if (audio.getMode() == AudioManager.MODE_NORMAL && PhoneAudioSession.availableTo(this)) startListening(true);
                else park(RelayHandoff.Intent.OUTPUT, RelayState.Phase.PHONE, "Finish the current phone session, then resume");
            }
        });
    }

    private int phoneVolumeLevel() {
        return PhoneVolume.level(audio.getStreamVolume(AudioManager.STREAM_MUSIC), audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
    }

    private void setPhoneVolume(int level) {
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        int index = PhoneVolume.index(level, current, max);
        if (index == current) return;
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0); }
        catch (SecurityException error) { Log.w(TAG, "Phone volume change refused"); }
    }

    private boolean playComputerWhilePaused() {
        if (!requestedMac || !computerPlayerPaused || (state.phase != RelayState.Phase.PLAYING && state.phase != RelayState.Phase.BUFFERING)) return false;
        sendMediaKey("PLAY"); return true;
    }

    private void sendMediaKey(String key) {
        if (socket == null || handoff == null) return;
        mediaCommands.add("STATS MEDIA1 " + key + "\n");
        synchronized (controlWake) { controlWake.notifyAll(); }
    }

    static boolean awaitingPlaybackAcknowledgment() { RelayService s = liveInstance; return s != null && s.handoff != null && !s.handoff.acknowledged(); }

    private static final class OutputUnavailable extends IOException {
        OutputUnavailable(String message) { super(message); }
    }

    private AudioTrack newTrack(int rate) throws IOException {
        AudioDeviceInfo device = selectedOutput.find(audio, settings.outputDeviceId());
        if (device == null) throw new OutputUnavailable("Selected output disconnected");
        selectedDeviceId = device.getId();
        headphoneName = OutputRoute.name(device);
        profileReady = false;
        int minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new OutputUnavailable("Unsupported sample rate");
        AudioTrack track = new AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(Math.max(minimum * 2, rate * 4 * PlaybackBuffer.TARGET_MS / 1000)).build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) { track.release(); throw new OutputUnavailable("Couldn’t open audio output"); }
        track.setVolume(0);
        if (!track.setPreferredDevice(device)) { track.release(); throw new OutputUnavailable("Selected output is unavailable"); }
        activeTrack = track;
        int requestedFrames = rate * PlaybackBuffer.TARGET_MS / 1000;
        if (interactiveMode) InteractivePlayback.configure(track, minimum);
        else track.setBufferSizeInFrames(Math.max(minimum / 4, requestedFrames));
        if (!interactiveMode && Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(Math.min(requestedFrames, track.getBufferSizeInFrames()));
        Log.i(TAG, "TRACK rate=" + rate + " size=" + track.getBufferSizeInFrames() + " capacity=" + track.getBufferCapacityInFrames() + " threshold=" + PlaybackBuffer.startThreshold(track));
        track.addOnRoutingChangedListener(router -> {
            // Only treat a route change as lost AFTER the initial A2DP stream setup has confirmed `profileReady`,
            // and debounce briefly so unlock audio-policy refreshes (setBluetoothA2dpOn) never drop a live session.
            if (activeTrack == track && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING
                    && profileReady && !selectedOutput.confirmed(router, selectedDeviceId)) {
                try { track.setVolume(0); } catch (IllegalStateException ignored) { }
                main.postDelayed(() -> {
                    if (liveInstance != this || activeTrack != track || track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING
                            || !profileReady) return;
                    if (!selectedOutput.confirmed(track, selectedDeviceId)) {
                        Log.i(TAG, "Output route changed away from selected device");
                        mute();
                        loseOutput();
                    } else if (canPlay()) {
                        try { track.setVolume(1); } catch (IllegalStateException ignored) { }
                    }
                }, 450);
            }
        }, main);
        return track;
    }

    private void receive() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        int failures = 0;
        try {
            while (running) {
                if (outputRecovery.waiting()) { LockSupport.parkNanos(500_000_000L); continue; }
                if (!requestedMac && !reconnectable()) { LockSupport.parkNanos(100_000_000L); continue; }
                if (!canReachTransport()) { LockSupport.parkNanos(500_000_000L); continue; }
                final int attemptNetwork = networkRevision;
                String discovered = discovery.host;
                if (discovered != null && !discovered.isEmpty()) settings.discovered(discovered, settings.pin());
                String host = settings.connectionHost(discovered);
                final RelaySettings.TransportMode modeOverride = nextTransportOverride;
                nextTransportOverride = null;
                final boolean wasSilentSwitch = silentTransportSwitch;
                boolean connectedOverBt = false;
                try (Socket connection = RelayConnection.open(this, host, settings, false, modeOverride, openingSocket::set)) {
                    openingSocket.set(null);
                    boolean overBt = RelayConnection.isBluetoothSocket(connection);
                    connectedOverBt = overBt;
                    if (!running || userStopped || (!overBt && (attemptNetwork != networkRevision || !networkAvailable))) continue;
                    bluetoothSessionActive = overBt;
                    lastConnectWasSilentSwitch = wasSilentSwitch;
                    silentTransportSwitch = false;
                    roamer.onSessionStarted(overBt, SystemClock.elapsedRealtime());
                    if (!overBt && RelaySettings.validHost(host)) settings.discovered(host, settings.pin());
                    resumeWhenQuietAfterReconnect = connections > 0 && !requestedMac && parkedIntent == RelayHandoff.Intent.PHONE;
                    socket = connection; connections++; profileReady = false;
                    lastTrafficAt = SystemClock.elapsedRealtime();
                    main.post(() -> {
                        if (socket == connection) {
                            bluetoothWakeProbe = false; wakeComputerVerified = false; lastFailedWakeAt = 0;
                            locks.releaseMulticast();
                            main.removeCallbacks(bluetoothWakeTimeout); main.removeCallbacks(outputWaitTimeout);
                            clearBackgroundReconnectTimeout(); discovery.stop();
                            main.removeCallbacks(connectionWatchdog); main.postDelayed(connectionWatchdog, 500);
                            if (requestedMac && focusGranted) {
                                clearParkedIdleTimeout();
                                locks.acquire(!overBt);
                                foreground(true);
                            } else {
                                armParkedIdleTimeout();
                            }
                        }
                    });
                    handoff = new RelayHandoff(requestedMac ? RelayHandoff.Intent.LISTEN : parkedIntent);
                    int pendingOutput = pendingOutputOnConnect;
                    if (pendingOutput >= 0) handoff.requestOutput(pendingOutput == 1);
                    interactiveMode = settings.interactive();
                    alignmentReport = "STATS ALIGN1 320 -1\n"; groupTimingStatus = "";
                    startControl(connection);
                    playSession(connection, overBt);
                    failures = 0;
                } catch (Exception error) {
                    openingSocket.set(null);
                    bluetoothSessionActive = false;
                    if (!running) break;
                    if (silentTransportSwitch) {
                        // Intentional Auto BT <-> Wi-Fi roaming switch closed the active socket.
                        failures = 0;
                        continue;
                    }
                    if (wasSilentSwitch && modeOverride == RelaySettings.TransportMode.BLUETOOTH
                            && settings.transportMode() == RelaySettings.TransportMode.AUTO) {
                        // Wi-Fi -> BT return probe could not complete L2CAP; bounce straight back to Wi-Fi silently.
                        roamer.onBluetoothReturnFailed(SystemClock.elapsedRealtime());
                        nextTransportOverride = RelaySettings.TransportMode.WIFI;
                        silentTransportSwitch = true;
                        failures = 0;
                        continue;
                    }
                    Log.w(TAG, "Connection interrupted: " + error.getClass().getSimpleName() + " (" + error.getMessage() + ")");
                    if (error instanceof PcmInbox.GroupFull) {
                        main.post(() -> pausePlayback(RelayState.Phase.ERROR, "Listening group is full", "Four phones are already connected. Disconnect one phone, then tap Connect again."));
                        break;
                    } else if (ConnectionHealth.identityRejected(error)) {
                        main.post(() -> pausePlayback(RelayState.Phase.ERROR, "Pair with your computer again", "Open pairing in the desktop companion and enter its new code in Connection settings."));
                        break;
                    } else if (error instanceof OutputUnavailable) {
                        main.post(this::loseOutput);
                    } else if (outputRecovery.waiting()) {
                        // Socket closed deliberately while waiting for external output.
                    } else if (connectedOverBt && settings.transportMode() == RelaySettings.TransportMode.AUTO
                            && roamer.preferWifiAfterBluetoothDrop(SystemClock.elapsedRealtime())
                            && (networkAvailable || hasLocalNetwork(this))) {
                        // Bluetooth dropped at edge of range; switch straight to Wi-Fi without an 8.5 s BT retry.
                        Log.i(TAG, "ROAM BT dropped at weak signal -> immediate Wi-Fi fallback");
                        roamer.onSwitchingToWifi(SystemClock.elapsedRealtime());
                        nextTransportOverride = RelaySettings.TransportMode.WIFI;
                        silentTransportSwitch = true;
                        failures = 0;
                        continue;
                    } else if (requestedMac || reconnectable()) {
                        failures++;
                        if (!reconnectable()) {
                            String hint = settings.transportMode() == RelaySettings.TransportMode.BLUETOOTH
                                    ? "Keep Bluetooth on and PairIt open on your Mac, then tap Connect."
                                    : "Keep PairIt open on your computer, then tap Connect.";
                            main.post(() -> pausePlayback(RelayState.Phase.ERROR, "Computer unavailable", hint));
                            break;
                        }
                        main.post(() -> {
                            if (liveInstance == this && running && socket == null) {
                                locks.release(); foreground(false); main.removeCallbacks(connectionWatchdog);
                                if (settings.paired() && settings.transportMode().allowsWifi()) discovery.start(settings.pin());
                                armBackgroundReconnectTimeout();
                            }
                        });
                        publish(requestedMac ? RelayState.Phase.RECONNECTING : RelayState.Phase.PHONE,
                                "Reconnecting to your computer",
                                "Check Bluetooth or Wi-Fi and keep PairIt open on your computer.");
                    }
                } finally {
                    openingSocket.set(null);
                    bluetoothSessionActive = false;
                    if (!silentTransportSwitch) main.post(this::endListeningFeedback);
                    socket = null; handoff = null;
                    outputControlSupported = false; computerOutputSelected = false;
                    if (!requestedMac && !reconnectable()) {
                        main.post(() -> {
                            if (liveInstance == this && !silentProbeStop && !requestedMac && socket == null && !reconnectable()) {
                                if (!userStopped && state.phase != RelayState.Phase.ERROR)
                                    publish(RelayState.Phase.ERROR, "Computer disconnected", "Keep PairIt open on your computer, then reconnect.");
                                stopSelf();
                            }
                        });
                        break;
                    }
                }
                if (silentTransportSwitch) continue;
                long until = SystemClock.elapsedRealtime() + Math.min(4000, 400L << Math.min(failures, 3));
                while (running && (requestedMac || reconnectable()) && SystemClock.elapsedRealtime() < until && attemptNetwork == networkRevision) {
                    LockSupport.parkNanos(50_000_000L);
                }
            }
        } finally {
            PhoneAudioSession.release(this);
        }
    }

    private void playSession(Socket connection, boolean overBluetooth) throws Exception {
        computerVolume = ""; computerPlayerPaused = false;
        groupTimingStatus = ""; mediaControlHint = ""; computerVolumeLinked = false; mediaCommands.clear();
        activeTransportLabel = overBluetooth ? "Bluetooth · TLS" : "Wi-Fi · TLS";
        PcmInbox inbox = new PcmInbox(OpusAudioDecoder::new);
        RelayHandoff control = handoff;
        inbox.onHeartbeat = () -> lastTrafficAt = SystemClock.elapsedRealtime();
        inbox.onControlStatus = value -> controlStatus(connection, control, value);
        inbox.onDesktopRequest = value -> desktopPlaybackRequest(connection, control, value);
        inbox.onComputerVolume = value -> main.post(() -> {
            if (socket != connection) return;
            computerVolumeLinked = (value & 0x20000) != 0;
            computerVolume = (value & 0x10000) != 0 ? "Computer muted"
                    : (value & 0x20000) != 0 ? "Computer volume keys linked"
                    : "Computer volume · " + Math.round((value & 0x3FF) / 10f) + "%";
        });
        inbox.onPlayerState = playing -> main.post(() -> {
            if (socket != connection || computerPlayerPaused == ((playing & 1) == 0)) return;
            computerPlayerPaused = (playing & 1) == 0;
            updateMediaState(); getSystemService(NotificationManager.class).notify(1, notification());
        });
        inbox.onVolumeSet = level -> main.post(() -> { if (socket == connection) setPhoneVolume(level); });
        InputStream input = connection.getInputStream();
        Thread reader = new Thread(() -> inbox.read(input), "relay-network"); reader.start();
        AudioTrack track = null;
        int seenOutputRevision = outputRevision;
        int rate = 0, seenGeneration = -1, underruns = 0, primedFrames = 0, leadFrames = 0;
        int cushionMs = PlayoutTiming.CUSHION_MS, minimumCushionMs = cushionMs, outputDelayMs = -1, lockedPresentationMs = -1;
        alignmentReport = "STATS ALIGN1 " + minimumCushionMs + " -1\n";
        // Bluetooth L2CAP + Opus runs at Reliable 320 ms cushion to absorb BLE connection-interval bursts cleanly.
        InteractivePlayback interactive = (!overBluetooth && interactiveMode) ? new InteractivePlayback() : null;
        boolean learning = interactive != null;
        long previousSequence = -1, writtenFrames = 0, lastReport = 0, started = 0, lastPacketAtNs = 0, routeMismatchSince = 0, lastRoamCheckAt = SystemClock.elapsedRealtime();
        boolean playing = false, routeConfigured = false, wasComputerPaused = false, trackUnmuted = false;
        PlaybackBuffer policy = new PlaybackBuffer();
        PlayoutTiming timing = new PlayoutTiming();
        VideoTiming videoTiming = new VideoTiming();
        PcmRamp ramp = new PcmRamp();
        PcmInbox.Packet firstPacket = null;
        try {
            while (running && socket == connection) {
              try {
                if (seenOutputRevision != outputRevision) {
                    if (track != null) { activeTrack = null; releaseTrack(track); track = null; }
                    seenOutputRevision = outputRevision; inbox.clear();
                    interactiveMode = !overBluetooth && settings.interactive();
                    interactive = interactiveMode ? new InteractivePlayback() : null;
                    learning = interactive != null;
                    cushionMs = minimumCushionMs = PlayoutTiming.CUSHION_MS;
                    timing = new PlayoutTiming();
                    outputDelayMs = -1; alignmentReport = "STATS ALIGN1 " + minimumCushionMs + " -1\n";
                }
                if (!canPlay()) {
                    groupTimingStatus = "";
                    if (track != null) { activeTrack = null; releaseTrack(track); track = null; }
                    main.post(() -> { if (!canPlay()) PhoneAudioSession.release(this); });
                    inbox.next(); inbox.clear();
                    continue;
                }
                if (interactiveMode && interactive != null && interactive.fallback() && track != null) {
                    interactiveMode = false; learning = false; cushionMs = minimumCushionMs = PlayoutTiming.CUSHION_MS;
                    alignmentReport = "STATS ALIGN1 " + minimumCushionMs + " " + outputDelayMs + "\n";
                    int previousRecoveries = timing.recoveries;
                    timing = new PlayoutTiming(); timing.recoveries = previousRecoveries;
                    track.setVolume(0); trackUnmuted = false; track.pause(); track.flush();
                    AudioDeviceInfo fallbackRoute = selectedOutput.find(audio, settings.outputDeviceId());
                    if (fallbackRoute == null) throw new OutputUnavailable("Selected output disconnected");
                    policy = new PlaybackBuffer(); policy.configure(track, fallbackRoute, rate); routeConfigured = true;
                    profileReady = false; generation.incrementAndGet();
                    publish(RelayState.Phase.BUFFERING, "Using Reliable for this session", "The connection needs a larger audio buffer.");
                }
                PcmInbox.Packet packet = inbox.next();
                if (seenOutputRevision != outputRevision) continue;
                if (packet != null) lastTrafficAt = SystemClock.elapsedRealtime();
                if (packet == null) {
                    if (computerPlayerPaused) wasComputerPaused = true;
                    if (learning && interactive != null) interactive.timedOut();
                    if (canPlay() && track == null && state.phase != RelayState.Phase.BUFFERING)
                        publish(RelayState.Phase.BUFFERING, "Waiting for computer audio", "Play a video or music on your computer.");
                    long roamNow = SystemClock.elapsedRealtime();
                    if (roamNow - lastRoamCheckAt >= 2000L) {
                        lastRoamCheckAt = roamNow;
                        long stallMs = (playing && !computerPlayerPaused && lastPacketAtNs != 0L)
                                ? Math.max(0L, (System.nanoTime() - lastPacketAtNs) / 1_000_000L) : 0L;
                        checkAutoRoam(connection, overBluetooth, inbox, stallMs, roamNow);
                    }
                    continue;
                }
                if (!canPlay() || !control.readyForAudio()) { inbox.clear(); continue; }
                activeTransportLabel = (overBluetooth ? "Bluetooth" : "Wi-Fi") + (inbox.opusActive ? " · Opus" : " · TLS");

                if (track == null || packet.rate != rate) {
                    if (track != null) { activeTrack = null; releaseTrack(track); }
                    rate = packet.rate;
                    outputDelayMs = -1; alignmentReport = "STATS ALIGN1 " + minimumCushionMs + " -1\n";
                    try { track = newTrack(rate); }
                    catch (OutputUnavailable unavailable) {
                        requestedMac = false; main.post(this::loseOutput); continue;
                    }
                    policy = new PlaybackBuffer();
                    if (!interactiveMode) {
                        policy.seedInitial(track, selectedDeviceId);
                        routeConfigured = true;
                    } else {
                        routeConfigured = false;
                    }
                    seenGeneration = generation.get();
                    writtenFrames = 0; playing = false; primedFrames = 0; firstPacket = null; trackUnmuted = false; routeMismatchSince = 0; lockedPresentationMs = -1;
                    timing.reset(); videoTiming.reset(); ramp.restart(rate); previousSequence = -1;
                    if (interactive != null) { interactive.resetLearning(); learning = !interactive.fallback(); }
                    if (learning) leadFrames = prepareInteractiveTrack(track, rate);
                    if (interactive != null && leadFrames * 1000.0 / rate > PlayoutTiming.CUSHION_MS) {
                        interactive.useReliable(); continue;
                    }
                }
                if (seenGeneration != generation.get()) {
                    track.pause(); track.flush(); track.setPlaybackRate(rate);
                    writtenFrames = 0; playing = false; primedFrames = 0; firstPacket = null; trackUnmuted = false; routeMismatchSince = 0; lockedPresentationMs = -1;
                    timing.reset(); videoTiming.reset(); ramp.restart(rate); previousSequence = -1;
                    seenGeneration = generation.get(); inbox.clear(); continue;
                }
                if (!canPlay()) continue;
                if (inbox.clockSamples < 3) { inbox.clear(); continue; }
                if (learning) {
                    if (!interactive.observe(packet, leadFrames)) continue;
                    if (interactive.fallback()) { inbox.clear(); continue; }
                    learning = false; interactiveMode = !interactive.fallback();
                    cushionMs = minimumCushionMs = interactive.cushionMs(); timing = new PlayoutTiming(cushionMs);
                    alignmentReport = "STATS ALIGN1 " + minimumCushionMs + " " + outputDelayMs + "\n";
                    inbox.clear(); previousSequence = -1; continue;
                }
                groupTimingStatus = inbox.presentationListeners < 2 ? "" : inbox.presentationCapable < inbox.presentationListeners
                        ? "Update other phones for shared timing" : inbox.presentationTargetMs == 0 || outputDelayMs < 0
                        ? "Learning shared timing…" : "Shared timing adjusted";
                int baseCushion = PresentationTiming.renderDelay(minimumCushionMs, outputDelayMs, inbox.presentationTargetMs);
                int desiredCushion = ("linux".equals(settings.platform()) || "windows".equals(settings.platform()))
                        ? PresentationTiming.correctedDelay(baseCushion, settings.profileCorrection(activeProfileKey)) : baseCushion;
                int correctedTarget = inbox.presentationTargetMs + desiredCushion - baseCushion;
                if (desiredCushion != cushionMs) {
                    cushionMs = desiredCushion;
                    int previousRecoveries = timing.recoveries;
                    timing = new PlayoutTiming(cushionMs); timing.recoveries = previousRecoveries;
                    generation.incrementAndGet();
                    publish(RelayState.Phase.BUFFERING, "Aligning listeners", "Keeping the connection while matching output timing.");
                    continue;
                }

                int currentGeneration = seenGeneration;
                long nowNs = System.nanoTime();
                boolean returningFromIdlePause = playing && (wasComputerPaused || computerPlayerPaused
                        || (lastPacketAtNs != 0L && nowNs - lastPacketAtNs > 250_000_000L));
                lastPacketAtNs = nowNs;
                if (computerPlayerPaused) wasComputerPaused = true;
                else if (returningFromIdlePause) wasComputerPaused = false;

                long seqDelta = previousSequence >= 0 ? ((packet.sequence - previousSequence) & 0xffffffffL) : 1L;
                previousSequence = packet.sequence;

                if (returningFromIdlePause) {
                    // Clean silence-to-audio re-anchor after pausing/seeking video on the computer:
                    // resets AudioTrack's playhead to the exact cushion deadline with zero audible drop
                    // while keeping calibrated videoTiming intact so A/V sync never drifts across pauses.
                    if (inbox.queuedPackets() <= 4) {
                        track.pause(); track.flush(); track.setPlaybackRate(rate);
                        writtenFrames = 0; playing = false; primedFrames = 0; firstPacket = packet;
                        timing.reset();
                    }
                    underruns = track.getUnderrunCount();
                    ramp.restart(rate);
                } else if (playing) {
                    int shed = inbox.queuedPackets() > 4
                            ? inbox.dropStale(nowNs, inbox.clockOffset(), (cushionMs + 180L) * 1_000_000L)
                            : 0;
                    if (shed > 0) ramp.restart(rate);
                    int currentUnderruns = track.getUnderrunCount();
                    boolean majorDiscontinuity = seqDelta == 0 || seqDelta > 6;
                    boolean starved = currentUnderruns > underruns + 1 && inbox.queuedPackets() == 0;
                    if (majorDiscontinuity || starved) {
                        timing.recoveries++;
                        if (overBluetooth) roamer.recordRecovery(SystemClock.elapsedRealtime());
                        if (interactiveMode && interactive != null) interactive.recovery();
                        // Re-anchor smoothly without discarding valid packets unless queue overflowed.
                        track.pause(); track.flush(); track.setPlaybackRate(rate);
                        writtenFrames = 0; playing = false; primedFrames = 0; firstPacket = packet; lockedPresentationMs = -1;
                        timing.reset(); videoTiming.reset(); ramp.restart(rate);
                        if (inbox.queuedPackets() > 24) inbox.clear();
                    } else {
                        underruns = currentUnderruns;
                    }
                }

                if (!playing && firstPacket == null) {
                    firstPacket = packet;
                    publish(RelayState.Phase.BUFFERING, "Getting audio ready", "Preparing " + headphoneName + ".");
                }
                ramp.apply(packet.pcm);
                int offset = 0;
                while (offset < packet.pcm.length && canPlay() && socket == connection && generation.get() == currentGeneration) {
                    int count = track.write(packet.pcm, offset, packet.pcm.length - offset, AudioTrack.WRITE_NON_BLOCKING);
                    if (count < 0) throw new OutputUnavailable("Audio output stopped (" + count + ")");
                    offset += count; writtenFrames += count / 4; primedFrames += count / 4;
                    if (!playing && (count == 0 || primedFrames >= Math.min(track.getBufferSizeInFrames(), (interactiveMode ? leadFrames : rate * 120 / 1000)))) {
                        int ready = timing.start(inbox, firstPacket, inbox.presentationTargetMs > 0 && outputDelayMs >= 0,
                                () -> canPlay() && generation.get() == currentGeneration);
                        if (ready != PlayoutTiming.READY) {
                            Log.i(TAG, "PREFILL restart reason=" + ready + " primedFrames=" + primedFrames + " ageMs=" + (System.nanoTime() - firstPacket.receivedAt) / 1e6);
                            if (ready == PlayoutTiming.TOO_LATE && interactiveMode) { timing.recoveries++; interactive.recovery(); }
                            generation.incrementAndGet(); break;
                        }
                        track.setVolume(0); trackUnmuted = false; track.play(); playing = true; started = SystemClock.elapsedRealtime();
                        underruns = track.getUnderrunCount();
                    }
                    if (count == 0) LockSupport.parkNanos(2_000_000L);
                }
                if (!playing || generation.get() != currentGeneration) continue;
                java.util.List<AudioDeviceInfo> actualRoutes = OutputRoute.actual(track);
                if (!selectedOutput.confirmed(actualRoutes, selectedDeviceId)) {
                    if (trackUnmuted) { track.setVolume(0); trackUnmuted = false; }
                    long nowMismatch = SystemClock.elapsedRealtime();
                    if (routeMismatchSince == 0L) routeMismatchSince = nowMismatch;
                    // Allow AudioFlinger up to 2.2s on startup (or 450ms mid-stream during unlock policy refresh)
                    // while muted before treating a transient route glitch as an output loss.
                    long toleranceMs = (nowMismatch - started <= 2200L) ? 2200L : 450L;
                    if (nowMismatch - routeMismatchSince > toleranceMs) {
                        Log.i(TAG, "Output unconfirmed for " + (nowMismatch - routeMismatchSince) + " ms");
                        requestedMac = false; main.post(this::loseOutput); continue;
                    }
                    continue;
                }
                routeMismatchSince = 0L;
                AudioDeviceInfo route = actualRoutes.get(0);
                headphoneName = OutputRoute.name(route);
                routeKey = route.getType() + ":" + headphoneName;
                activeProfileKey = RelaySettings.profileKey(sessionPin, sessionOverride, routeKey, interactiveMode, overBluetooth);
                timingProfileKey = activeProfileKey; profileReady = true;
                if (!interactiveMode) {
                    if (policy.configure(track, route, rate)) {
                        if (routeConfigured) timing.recoveries++;
                        routeConfigured = true;
                        outputDelayMs = -1; alignmentReport = "STATS ALIGN1 " + minimumCushionMs + " -1\n";
                        generation.incrementAndGet(); continue;
                    }
                } else if (track.getBufferSizeInFrames() != leadFrames) {
                    track.setVolume(0); trackUnmuted = false; track.pause(); track.flush();
                    leadFrames = prepareInteractiveTrack(track, rate);
                    interactive.resetLearning(); learning = true; profileReady = false;
                    generation.incrementAndGet(); continue;
                }
                if (canPlay() && !trackUnmuted) { track.setVolume(1); trackUnmuted = true; }
                String modeLabel = overBluetooth ? "Bluetooth"
                        : (interactiveMode ? "Adaptive latency" : (settings.interactive() ? "Reliable (session fallback)" : "Reliable"));
                if (state.phase != RelayState.Phase.PLAYING) {
                    publish(RelayState.Phase.PLAYING, "Listening to " + settings.computerName(), headphoneName + " · " + modeLabel);
                }
                Integer videoDelay = videoTiming.observe(track, inbox, packet, writtenFrames, started);
                if (videoDelay != null && canPlay() && generation.get() == currentGeneration) {
                    lockedPresentationMs = videoDelay;
                    if (outputDelayMs < 0) {
                        outputDelayMs = PresentationTiming.outputDelay(videoDelay, cushionMs);
                        alignmentReport = "STATS ALIGN1 " + minimumCushionMs + " " + outputDelayMs + "\n";
                    }
                    settings.profileEstimate(activeProfileKey, videoDelay);
                    synchronized (controlWake) { controlWake.notifyAll(); }
                    Log.i(TAG, "VIDEO_TIMING estimateMs=" + videoDelay + " transport=" + (overBluetooth ? "bt" : "wifi") + " correctionMs=" + settings.profileCorrection(activeProfileKey));
                }
                long now = SystemClock.elapsedRealtime();
                if (now - lastRoamCheckAt >= 2000L) {
                    lastRoamCheckAt = now;
                    checkAutoRoam(connection, overBluetooth, inbox, 0L, now);
                }
                if (now - started > 3000 && timing.correctionDue()) {
                    int corrected;
                    if (inbox.presentationTargetMs > 0 && outputDelayMs >= 0) {
                        corrected = timing.correctedPresentationRate(videoTiming.presentationDelay(track, inbox, packet, writtenFrames), correctedTarget, rate);
                    } else if (lockedPresentationMs > 0) {
                        double liveDelay = videoTiming.presentationDelay(track, inbox, packet, writtenFrames);
                        corrected = Double.isFinite(liveDelay)
                                ? timing.correctedSoloRate(liveDelay, lockedPresentationMs, rate)
                                : timing.correctedRate(inbox, packet);
                        if (timing.needsReanchor()) {
                            Log.i(TAG, "SYNC re-anchoring sustained drift liveMs=" + String.format(Locale.US, "%.1f", liveDelay) + " targetMs=" + lockedPresentationMs);
                            track.pause(); track.flush(); track.setPlaybackRate(rate);
                            writtenFrames = 0; playing = false; primedFrames = 0; firstPacket = null;
                            timing.reset(); ramp.restart(rate);
                            inbox.dropStale(System.nanoTime(), inbox.clockOffset(), cushionMs * 1_000_000L);
                            continue;
                        }
                    } else {
                        corrected = timing.correctedRate(inbox, packet);
                    }
                    if (corrected != 0 && corrected != track.getPlaybackRate()) {
                        track.setPlaybackRate(corrected);
                    }
                }
                if (now - lastReport >= 1000) {
                    AudioTimestamp stamp = new AudioTimestamp();
                    String backlog = "unavailable";
                    if (track.getTimestamp(stamp)) {
                        double presented = stamp.framePosition + (System.nanoTime() - stamp.nanoTime) * rate / 1e9;
                        backlog = String.format(Locale.US, "%.1f ms", (writtenFrames - presented) * 1000.0 / rate);
                    }
                    String transportDiag = activeTransportLabel;
                    if (overBluetooth && TransportRoamer.validRssi(roamer.lastRssi())) {
                        transportDiag += " (" + roamer.lastRssi() + " dBm)";
                    }
                    diagnostics = String.format(Locale.US, "Transport: %s\nRoute: %s\nSample rate: %d Hz\nReceived: %.1f s\nSender gaps: %d\nUnderruns: %d\nAutomatic recoveries: %d\nManual refreshes: %d\nConnections: %d\nQueued packets: %d\nDiscarded packets: %d\nArrival variation: %.1f ms\nClock RTT: %.1f ms\nCapture age: %.1f ms\nOutput backlog estimate: %s\nTrack buffer: %d frames\nPlayback rate: %d Hz\nNetwork prefill: %d ms\n\nSoftware counters; not an acoustic latency measurement.",
                            transportDiag, headphoneName, rate, inbox.framesReceived / (double) rate,
                            inbox.sequenceGaps, track.getUnderrunCount(), timing.recoveries, manualResyncs, connections,
                            inbox.queuedPackets(), inbox.discarded, inbox.arrivalVariationMillis(packet), inbox.clockRoundTripMillis(), (System.nanoTime() - packet.capturedAt - inbox.clockOffset()) / 1e6, backlog,
                            track.getBufferSizeInFrames(), track.getPlaybackRate(), cushionMs);
                    lastReport = now;
                }
              } catch (OutputUnavailable | IllegalStateException outputError) {
                requestedMac = false; mute(); main.post(this::loseOutput);
              }
            }
        } finally {
            groupTimingStatus = "";
            activeTrack = null;
            releaseTrack(track);
            try { connection.close(); } finally { reader.interrupt(); reader.join(1500); }
        }
    }

    /** Evaluates Auto mode Bluetooth <-> Wi-Fi roaming without blocking playback. */
    private void checkAutoRoam(Socket connection, boolean overBluetooth, PcmInbox inbox, long activeStallMs, long nowMs) {
        if (!running || userStopped || socket != connection || !canPlay() || computerOutputSelected) return;
        if (settings.transportMode() != RelaySettings.TransportMode.AUTO) return;
        boolean solo = inbox.presentationListeners < 2;
        if (overBluetooth) {
            RelayConnection.requestBluetoothRssi(connection);
            roamer.observeBluetoothRssi(RelayConnection.latestBluetoothRssi(connection), nowMs);
            boolean wifiUp = networkAvailable || hasLocalNetwork(this);
            if (roamer.shouldSwitchToWifi(nowMs, inbox.clockRoundTripMillis(), activeStallMs, wifiUp, solo)
                    && roamProbeActive.compareAndSet(false, true)) {
                final String pin = sessionPin;
                final String candidate = settings.connectionHost(discovery.host);
                final double rtt = inbox.clockRoundTripMillis();
                Thread probe = new Thread(() -> {
                    try {
                        boolean reachable = RelaySettings.validHost(candidate)
                                && RelayConnection.probeAvailable(candidate, pin, 1200);
                        if (reachable && running && !userStopped && socket == connection
                                && settings.transportMode() == RelaySettings.TransportMode.AUTO) {
                            Log.i(TAG, "ROAM BT -> Wi-Fi (rssi=" + roamer.lastRssi() + " dBm, rtt="
                                    + String.format(Locale.US, "%.0f", rtt) + " ms, stall=" + activeStallMs + " ms)");
                            roamer.onSwitchingToWifi(SystemClock.elapsedRealtime());
                            nextTransportOverride = RelaySettings.TransportMode.WIFI;
                            silentTransportSwitch = true;
                            try { connection.close(); } catch (IOException ignored) { }
                        } else {
                            if (discovery.host == null || discovery.host.isEmpty()) {
                                main.post(() -> {
                                    if (liveInstance == this && running && socket == connection && bluetoothSessionActive) {
                                        discovery.start(pin);
                                    }
                                });
                            }
                            roamer.onWifiProbeFailed(SystemClock.elapsedRealtime());
                        }
                    } finally {
                        roamProbeActive.set(false);
                    }
                }, "relay-roam-wifi");
                probe.setDaemon(true);
                probe.start();
            }
        } else if (roamer.shouldProbeBluetooth(nowMs, BluetoothRelayTransport.isAvailable(this), solo)
                && roamProbeActive.compareAndSet(false, true)) {
            final String pin = sessionPin;
            Thread probe = new Thread(() -> {
                try {
                    Integer rssi = BluetoothRelayTransport.probeSignal(RelayService.this, pin, 1100L);
                    boolean ready = roamer.recordBluetoothProbe(rssi, SystemClock.elapsedRealtime());
                    if (ready && running && !userStopped && socket == connection && canPlay()
                            && settings.transportMode() == RelaySettings.TransportMode.AUTO) {
                        Log.i(TAG, "ROAM Wi-Fi -> BT (rssi=" + rssi + " dBm)");
                        nextTransportOverride = RelaySettings.TransportMode.BLUETOOTH;
                        silentTransportSwitch = true;
                        try { connection.close(); } catch (IOException ignored) { }
                    }
                } finally {
                    roamProbeActive.set(false);
                }
            }, "relay-roam-bt");
            probe.setDaemon(true);
            probe.start();
        }
    }

    private static void releaseTrack(AudioTrack track) {
        if (track == null) return;
        try { track.setVolume(0); track.pause(); track.flush(); } catch (IllegalStateException ignored) { }
        finally { track.release(); }
    }

    private void startControl(Socket connection) {
        RelayHandoff control = handoff;
        new Thread(() -> {
            int sentSync = -1, pings = 0, sentVolume = -1;
            String sentAlignment = "";
            try {
                OutputStream output = connection.getOutputStream();
                // STATS OPUS1 enables 48 kHz Fullband Opus (~104 kbps) on updated Macs while Windows/Linux ignore it safely.
                output.write(("HELLO " + settings.installationId() + "\nNAME1 " + PhoneDisplayName.encoded(this)
                        + "\nSTATS CONTROLS1\nSTATS VOLUME1\nSTATS VOLUME2\nSTATS CONTROLS2\nSTATS PLAYER1\nSTATS OPUS1\n").getBytes(StandardCharsets.US_ASCII));
                output.flush();
                while (running && socket == connection) {
                    int sync = profileReady ? settings.profileCompensation(activeProfileKey) : -1;
                    String message = control.nextCommand() + "PING " + System.nanoTime() + "\n";
                    if (canPlay() && pings % 5 == 0) message += "STATS " + state.phase + " " + diagnostics.replace('\n', ' ') + "\n";
                    String alignment = alignmentReport;
                    if (!alignment.equals(sentAlignment)) { message = alignment + message; sentAlignment = alignment; }
                    if (sync >= 0 && sync != sentSync) { message = "SYNC " + sync + "\n" + message; sentSync = sync; }
                    for (String media; (media = mediaCommands.poll()) != null; ) message = media + message;
                    int volume = phoneVolumeLevel();
                    if (volume != sentVolume) { message = "STATS PVOL1 " + volume + "\n" + message; sentVolume = volume; }
                    output.write(message.getBytes(StandardCharsets.UTF_8)); output.flush();
                    long wait = ++pings < 10 || !canPlay() && !control.acknowledged() ? 250 : 1000;
                    synchronized (controlWake) { if (phoneVolumeLevel() == sentVolume && mediaCommands.isEmpty()) controlWake.wait(wait); }
                }
            } catch (IOException | InterruptedException ignored) { }
        }, "relay-control").start();
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        NotificationPlayback controls = new NotificationPlayback(state, requestedMac, computerOutputSelected);
        boolean paused = !requestedMac || computerOutputSelected;
        PendingIntent playback = PendingIntent.getForegroundService(this, 3, new Intent(this, RelayService.class).setAction(controls.action), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent phone = PendingIntent.getForegroundService(this, 1, new Intent(this, RelayService.class).setAction("OUTPUT_COMPUTER"), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, RelayService.class).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE);
        return PlaybackNotification.build(this, settings.computerName(),
                controls.status, controls.label,
                paused, open, playback, outputControlSupported && socket != null ? phone : null, stop);
    }

    @android.annotation.SuppressLint("UnspecifiedImmutableFlag")
    private void setLegacyMediaReceiver() {
        mediaSession.setMediaButtonReceiver(PendingIntent.getBroadcast(this, 24,
                new Intent(this, RelayControlsReceiver.class).setAction(Intent.ACTION_MEDIA_BUTTON), 0));
    }

    @android.annotation.SuppressLint("NotificationPermission")
    static void restoreControlsNotification(Context context) {
        if (liveInstance != null) return;
        RelaySettings saved = new RelaySettings(context);
        if (!saved.paired() || saved.controlsSource().isEmpty()) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("relay", context.getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW));
        NotificationPlayback controls = new NotificationPlayback(state, false, false);
        PendingIntent computer = PendingIntent.getForegroundService(context, 11, new Intent(context, RelayService.class).setAction("PLAY"), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent end = PendingIntent.getBroadcast(context, 12, new Intent(context, RelayControlsReceiver.class).setAction("DISCONNECT"), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        // Dismissible (setOngoing(false)) when no service is running so a ghost notification never gets stuck.
        manager.notify(1, new Notification.Builder(context, "relay").setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(saved.computerName())
                .setContentText(controls.status)
                .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(false)
                .addAction(new Notification.Action.Builder(null, controls.label, computer).build())
                .addAction(new Notification.Action.Builder(null, "Disconnect", end).build()).build());
    }

    @android.annotation.SuppressLint("NotificationPermission")
    private void publish(RelayState.Phase phase, String title, String detail) {
        if ((phase == RelayState.Phase.PLAYING || phase == RelayState.Phase.BUFFERING || phase == RelayState.Phase.RECONNECTING) && !canPlay()) return;
        state = new RelayState(phase, title, detail);
        Log.i(TAG, "STATE " + phase + " " + title);
        main.post(() -> {
            if (phase == RelayState.Phase.RECONNECTING || phase == RelayState.Phase.ERROR || phase == RelayState.Phase.HEADPHONES) endListeningFeedback();
            else if (phase == RelayState.Phase.PLAYING && state.phase == RelayState.Phase.PLAYING) {
                automaticOutputAttempts = 0;
                listeningFeedback.audioStarted();
                acknowledgeConnection(connections, 0);
            }
            updateMediaState();
            if (mediaSession != null && liveInstance == this) getSystemService(NotificationManager.class).notify(1, notification());
        });
    }

    private void endListeningFeedback() {
        if (listeningFeedback.disconnected()) ConnectionChime.disconnected(this, settings);
    }

    private void acknowledgeConnection(int connection, int attempt) {
        if (lastConnectWasSilentSwitch) return;
        if (liveInstance != this || userStopped || connections != connection
                || (state.phase != RelayState.Phase.PLAYING && (handoff == null || !handoff.supported() || !handoff.readyForAudio()))
                || !canPlay()) return;
        ConnectionChime.connected(this, settings);
        if (attempt < 4) main.postDelayed(() -> acknowledgeConnection(connection, attempt + 1), 500);
    }

    private void mediaAction(String action) {
        try { startService(new Intent(this, RelayService.class).setAction(action)); }
        catch (IllegalStateException | SecurityException error) { stopSelf(); }
    }

    static void stopFromUi(Context context) {
        lastManualStopAt = SystemClock.elapsedRealtime();
        new RelaySettings(context).groupGuest(false);
        RelayService current = liveInstance;
        if (current != null) current.requestStop();
        else {
            new RelaySettings(context).outputRecovery(false);
            new RelaySettings(context).controlsSource("");
            context.getSystemService(NotificationManager.class).cancel(1);
            state = new RelayState(RelayState.Phase.IDLE, "Ready when you are", "Choose Computer to listen.");
            context.stopService(new Intent(context, RelayService.class));
        }
    }

    private void requestStop() {
        groupTimingStatus = "";
        cancelOutputRecovery();
        clearBackgroundReconnectTimeout();
        clearParkedIdleTimeout();
        endListeningFeedback();
        ++startTicket; settings.controlsSource(""); main.removeCallbacks(finishPausedService);
        pendingOutputOnConnect = -1;
        userStopped = true; requestedMac = false; focusGranted = false; profileReady = false;
        generation.incrementAndGet(); mute(); locks.release(); discovery.stop(); audio.abandonAudioFocusRequest(focus);
        RelayHandoff control = handoff;
        if (control != null) {
            control.request(RelayHandoff.Intent.RELEASE);
            main.postDelayed(this::finishStop, 1200);
        } else finishStop();
    }

    private void finishStop() { if (!userStopped) return; running = false; closeConnection(); stopSelf(); }

    private void updateMediaState() {
        if (mediaSession == null) return;
        int playback = state.phase == RelayState.Phase.PLAYING && computerPlayerPaused ? PlaybackState.STATE_PAUSED :
                state.phase == RelayState.Phase.PLAYING ? PlaybackState.STATE_PLAYING :
                state.phase == RelayState.Phase.CONNECTING || state.phase == RelayState.Phase.RECONNECTING ? PlaybackState.STATE_CONNECTING :
                state.phase == RelayState.Phase.BUFFERING ? PlaybackState.STATE_BUFFERING :
                state.phase == RelayState.Phase.ERROR ? PlaybackState.STATE_ERROR :
                state.phase == RelayState.Phase.IDLE ? PlaybackState.STATE_STOPPED : PlaybackState.STATE_PAUSED;
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_STOP | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(playback, PlaybackState.PLAYBACK_POSITION_UNKNOWN, playback == PlaybackState.STATE_PLAYING ? 1 : 0, SystemClock.elapsedRealtime()).build());
    }

    private int prepareInteractiveTrack(AudioTrack track, int rate) throws IOException {
        int minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        byte[] silence = new byte[Math.max(4, Math.min(track.getBufferSizeInFrames(), 2048) * 4)];
        track.setVolume(0); track.play();
        long startNs = System.nanoTime();
        long deadline = startNs + 2_200_000_000L;
        while (canPlay() && System.nanoTime() < deadline) {
            if (selectedOutput.confirmed(track, selectedDeviceId)) {
                InteractivePlayback.configure(track, minimum);
                int lead = Math.max((minimum + 3) / 4, track.getBufferSizeInFrames());
                track.pause(); track.flush(); return lead;
            }
            // Wait through transient speaker routing while AudioFlinger opens Bluetooth A2DP.
            if (track.write(silence, 0, silence.length, AudioTrack.WRITE_NON_BLOCKING) < 0) throw new OutputUnavailable("Output stopped");
            LockSupport.parkNanos(5_000_000L);
        }
        throw new OutputUnavailable("Could not confirm the selected output");
    }

    private void closeConnection() {
        Socket pendingOpen = openingSocket.getAndSet(null);
        Socket current = socket; socket = null; bluetoothSessionActive = false; generation.incrementAndGet();
        if (pendingOpen != null || current != null) {
            new Thread(() -> {
                if (pendingOpen != null) try { pendingOpen.close(); } catch (IOException ignored) { }
                if (current != null && current != pendingOpen) try { current.close(); } catch (IOException ignored) { }
            }, "relay-disconnect").start();
        }
    }

    @Override public void onDestroy() {
        endListeningFeedback();
        if (liveInstance == this) liveInstance = null;
        running = false; requestedMac = false; focusGranted = false; outputControlSupported = false; computerOutputSelected = false;
        bluetoothSessionActive = false;
        generation.incrementAndGet(); mute(); closeConnection();
        if (worker != null) { worker.interrupt(); LockSupport.unpark(worker); }
        try { connectivity.unregisterNetworkCallback(networkCallback); } catch (IllegalArgumentException ignored) { }
        main.removeCallbacksAndMessages(null); locks.release(); discovery.stop();
        audio.unregisterAudioDeviceCallback(devices); unregisterReceiver(noisy);
        if (volumeObserver != null) getContentResolver().unregisterContentObserver(volumeObserver);
        audio.abandonAudioFocusRequest(focus);
        PhoneAudioSession.release(this);
        ++startTicket;
        if (userStopped || silentProbeStop || (state.phase != RelayState.Phase.ERROR && state.phase != RelayState.Phase.HEADPHONES && state.phase != RelayState.Phase.PHONE && state.phase != RelayState.Phase.PAUSED)) {
            state = new RelayState(RelayState.Phase.IDLE, "Ready when you are", "Choose Computer to listen through your selected output.");
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (mediaSession != null) { mediaSession.setActive(false); mediaSession.release(); mediaSession = null; }
        if (!userStopped && !silentProbeStop && !settings.controlsSource().isEmpty()) {
            if ("computer".equals(settings.controlsSource())) settings.controlsSource("paused");
            restoreControlsNotification(this);
        }
        BleWakeScanner.sync(this);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
