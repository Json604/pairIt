package dev.bluetoothswitch.relay;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import java.util.*;

/** Discovery is an untrusted display hint, never a source of pairing credentials. */
final class NearbyDevices {
    private static final long BLE_STALE_MS = 12_000L;

    static final class Device {
        final String name, platform, pin, host;
        int invitationPort;
        boolean occupancySupported;
        boolean viaWifi;
        boolean viaBluetooth;
        String connectedNames = "";
        private Device(String name, String platform, String pin, String host) {
            this.name = name;
            this.platform = platform;
            this.pin = pin;
            this.host = host;
        }
        Device(PairingCode code) {
            this(code.name, code.platform, code.pin, code.host);
        }
        Device(DiscoveryRecord record, String host) {
            this(record.name, record.platform, record.pin, host);
            viaWifi = true;
        }
        Device copyWithTransports(boolean wifi, boolean bluetooth) {
            Device copy = new Device(name, platform, pin, host);
            copy.invitationPort = invitationPort;
            copy.occupancySupported = occupancySupported;
            copy.viaWifi = wifi;
            copy.viaBluetooth = bluetooth;
            copy.connectedNames = connectedNames;
            return copy;
        }
    }

    private static final class BleHit {
        final PairingCode saved;
        long lastSeenMs;
        BleHit(PairingCode saved, long lastSeenMs) {
            this.saved = saved;
            this.lastSeenMs = lastSeenMs;
        }
    }

    private final Context appContext;
    private final NsdManager manager;
    private final String displayName;
    private final RelaySettings settings;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed;
    private final Map<String, Device> devices = new LinkedHashMap<>();
    private final Map<String, BleHit> bleDevices = new LinkedHashMap<>();
    private final Set<String> pending = new HashSet<>();
    private final ArrayDeque<NsdServiceInfo> queue = new ArrayDeque<>();
    private NsdManager.DiscoveryListener listener;
    private NsdManager.RegistrationListener registration;
    private BluetoothLeScanner bleScanner;
    private ScanCallback bleCallback;
    private String ownName;
    private final String presenceId = UUID.randomUUID().toString();
    private int generation;
    int invitationPort;
    private boolean resolving, phones, running;
    private TransportMode mode = TransportMode.AUTO;

    private long retryBleAt;

    private final Runnable pruneBle = new Runnable() {
        @Override public void run() {
            if (!BleDiscovery.eligible(running, phones, mode)) return;
            ensureBleScan();
            long now = SystemClock.elapsedRealtime();
            boolean removed = false;
            Iterator<Map.Entry<String, BleHit>> it = bleDevices.entrySet().iterator();
            while (it.hasNext()) {
                if (now - it.next().getValue().lastSeenMs > BLE_STALE_MS || bleCallback == null) {
                    it.remove();
                    removed = true;
                }
            }
            if (removed) changed.run();
            main.postDelayed(this, 3000);
        }
    };

    NearbyDevices(Context context, Runnable changed) {
        appContext = context.getApplicationContext();
        displayName = PhoneDisplayName.get(context);
        settings = new RelaySettings(context);
        manager = context.getSystemService(NsdManager.class);
        this.changed = changed;
    }

    List<Device> snapshot() {
        if (phones) return new ArrayList<>(devices.values());
        Map<String, Device> merged = new LinkedHashMap<>();
        if (mode.allowsWifi()) {
            for (Device wifi : devices.values()) {
                Device copy = wifi.copyWithTransports(true, false);
                merged.put(copy.pin, copy);
            }
        }
        if (mode.allowsBluetooth()) {
            long now = SystemClock.elapsedRealtime();
            for (BleHit hit : bleDevices.values()) {
                if (now - hit.lastSeenMs > BLE_STALE_MS) continue;
                Device existing = merged.get(hit.saved.pin);
                if (existing != null) {
                    existing.viaBluetooth = true;
                } else {
                    Device bt = new Device(hit.saved);
                    bt.viaBluetooth = true;
                    bt.viaWifi = false;
                    merged.put(hit.saved.pin, bt);
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    boolean isRunning(boolean phones) {
        return isRunning(phones, settings.configuredTransportMode());
    }

    boolean isRunning(boolean phones, TransportMode mode) {
        return running && this.phones == phones && (phones || this.mode == mode);
    }

    void ensureStarted(boolean phones) {
        ensureStarted(phones, settings.configuredTransportMode());
    }

    void ensureStarted(boolean phones, TransportMode mode) {
        if (!isRunning(phones, mode)) start(phones, mode);
    }

    void start(boolean phones) {
        stop(); // Explicit refresh also recovers a silently stalled scanner.
        start(phones, settings.configuredTransportMode());
    }

    void start(boolean phones, TransportMode mode) {
        // Switching priority must not consume another Android BLE scan registration.
        boolean keepScan = BleDiscovery.eligible(running, this.phones, this.mode)
                && BleDiscovery.eligible(true, phones, mode == null ? TransportMode.AUTO : mode);
        stop(keepScan);
        this.phones = phones;
        this.mode = mode == null ? TransportMode.AUTO : mode;
        this.running = true;
        final int session = generation;
        if (phones || this.mode.allowsWifi()) {
            discover(session);
        }
        if (!phones && this.mode.allowsBluetooth()) {
            ensureBleScan();
            main.postDelayed(pruneBle, 3000);
        }
        advertise(session);
    }

    @SuppressLint("MissingPermission")
    private void ensureBleScan() {
        try {
            if (!BluetoothRelayTransport.isAvailable(appContext)) {
                stopBleScan();
                return;
            }
            if (bleCallback == null && SystemClock.elapsedRealtime() >= retryBleAt) {
                startBleDiscovery();
            }
        } catch (RuntimeException unavailable) {
            stopBleScan();
            retryBleAt = SystemClock.elapsedRealtime() + 10_000L;
        }
    }

    @SuppressLint("MissingPermission")
    private void startBleDiscovery() {
        BluetoothManager btManager = appContext.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = btManager == null ? null : btManager.getAdapter();
        BluetoothLeScanner scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
        if (scanner == null) return;

        ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (result == null || result.getDevice() == null) return;
                BluetoothDevice dev = result.getDevice();
                ScanRecord record = result.getScanRecord();
                String rawName = record != null ? record.getDeviceName() : null;
                // A cached system name can describe the Mac instead of its PairIt service.
                main.post(() -> {
                    if (bleCallback == this) handleBleDiscovery(dev, rawName == null ? "" : rawName);
                });
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) return;
                for (ScanResult r : results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r);
            }

            @Override
            public void onScanFailed(int errorCode) {
                main.post(() -> {
                    if (bleCallback == this) {
                        retryBleAt = SystemClock.elapsedRealtime() + 10_000L;
                        bleCallback = null;
                        bleScanner = null;
                    }
                });
            }
        };

        ScanFilter filter = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(BluetoothRelayTransport.SERVICE_UUID))
                .build();
        ScanSettings scanSettings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build();
        scanner.startScan(Collections.singletonList(filter), scanSettings, callback);
        bleScanner = scanner;
        bleCallback = callback;
    }

    private void handleBleDiscovery(BluetoothDevice dev, String advName) {
        PairingCode matched = matchSavedMac(advName);
        if (matched == null) return;
        BluetoothRelayTransport.hintDevice(matched.pin, dev);
        long now = SystemClock.elapsedRealtime();
        BleHit existing = bleDevices.get(matched.pin);
        if (existing != null) {
            existing.lastSeenMs = now;
            return;
        }
        bleDevices.put(matched.pin, new BleHit(matched, now));
        changed.run();
    }

    private PairingCode matchSavedMac(String advName) {
        PairingCode match = null;
        for (PairingCode code : settings.savedComputers()) {
            if (!isMacPlatform(code.platform) || !BleDiscovery.matches(advName, code.pin)) continue;
            if (match != null) return null;
            match = code;
        }
        return match;
    }

    private static boolean isMacPlatform(String platform) {
        if (platform == null || platform.isEmpty()) return true;
        String lower = platform.toLowerCase(Locale.US);
        return "macos".equals(lower) || "mac".equals(lower);
    }

    /** Discovery retries never touch the advertisement: re-registering under a new name
     * makes this phone flicker in and out for computers and other phones. */
    private void discover(int session) {
        if (session != generation) return;
        if (listener != null) {
            try { manager.stopServiceDiscovery(listener); } catch (RuntimeException ignored) { }
            listener = null;
        }
        listener = new NsdManager.DiscoveryListener() {
            public void onDiscoveryStarted(String t) { }
            public void onDiscoveryStopped(String t) { }
            public void onStartDiscoveryFailed(String t, int e) { retry(session); }
            public void onStopDiscoveryFailed(String t, int e) { }
            public void onServiceLost(NsdServiceInfo info) {
                main.post(() -> {
                    if (session == generation) {
                        String key = info.getServiceName();
                        devices.remove(key);
                        pending.remove(key);
                        queue.removeIf(s -> s.getServiceName().equals(key));
                        changed.run();
                    }
                });
            }
            public void onServiceFound(NsdServiceInfo info) {
                main.post(() -> {
                    String key = info.getServiceName();
                    if (session != generation || key.equals(ownName) || devices.containsKey(key)
                            || devices.size() + pending.size() >= 24 || !pending.add(key)) return;
                    queue.add(info);
                    resolveNext(session);
                });
            }
        };
        try {
            manager.discoverServices(phones ? "_pairit-phone._tcp." : "_audiorelay._tcp.", NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException ignored) {
            listener = null;
            retry(session);
        }
    }

    private void retry(int session) {
        main.postDelayed(() -> { if (session == generation) discover(session); }, 2000);
    }

    private void resolveNext(int session) {
        if (session != generation || resolving || queue.isEmpty()) return;
        NsdServiceInfo info = queue.remove();
        String key = info.getServiceName();
        resolving = true;
        try {
            manager.resolveService(info, new NsdManager.ResolveListener() {
                public void onResolveFailed(NsdServiceInfo service, int error) { main.post(() -> finish(null)); }
                public void onServiceResolved(NsdServiceInfo service) { main.post(() -> finish(service)); }
                private void finish(NsdServiceInfo service) {
                    if (session != generation) return;
                    resolving = false;
                    boolean present = pending.remove(key);
                    if (present && service != null && !key.equals(ownName) && !(phones && isThisPhone(service.getHost()))) {
                        byte[] identity = service.getAttributes().get("id");
                        if (identity != null && presenceId.equals(new String(identity, java.nio.charset.StandardCharsets.UTF_8))) {
                            resolveNext(session);
                            return;
                        }
                        DiscoveryRecord record = DiscoveryRecord.parse(service.getAttributes(), phones);
                        if (record != null && (phones || service.getPort() == 5002) && service.getHost() != null) {
                            Device device = new Device(record, service.getHost().getHostAddress());
                            byte[] invite = service.getAttributes().get("invite");
                            if (phones && invite != null && new String(invite, java.nio.charset.StandardCharsets.US_ASCII).equals("1")
                                    && service.getPort() > 0) {
                                device.invitationPort = service.getPort();
                            }
                            devices.put(key, device);
                            changed.run();
                        }
                    }
                    resolveNext(session);
                }
            });
        } catch (RuntimeException ignored) {
            resolving = false;
            pending.remove(key);
            resolveNext(session);
        }
    }

    private boolean isThisPhone(java.net.InetAddress address) {
        if (address == null) return false;
        if (address.isAnyLocalAddress() || address.isLoopbackAddress()) return true;
        try { return java.net.NetworkInterface.getByInetAddress(address) != null; }
        catch (java.net.SocketException ignored) { return false; }
    }

    private void advertise(int session) {
        ownName = "PairIt-" + UUID.randomUUID().toString().substring(0, 8);
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(ownName);
        info.setServiceType("_pairit-phone._tcp.");
        // Invitation endpoint carries an ephemeral, user-approved encrypted exchange.
        info.setAttribute("id", presenceId);
        info.setPort(invitationPort > 0 ? invitationPort : 9);
        if (invitationPort > 0) info.setAttribute("invite", "1");
        info.setAttribute("role", "phone");
        info.setAttribute("v", "1");
        info.setAttribute("platform", "android");
        info.setAttribute("name", displayName);
        String tags = computerTags();
        if (!tags.isEmpty()) info.setAttribute("c", tags);
        registration = new NsdManager.RegistrationListener() {
            public void onRegistrationFailed(NsdServiceInfo i, int e) { }
            public void onUnregistrationFailed(NsdServiceInfo i, int e) { }
            public void onServiceUnregistered(NsdServiceInfo i) { }
            public void onServiceRegistered(NsdServiceInfo i) {
                main.post(() -> {
                    if (session == generation) {
                        ownName = i.getServiceName();
                        devices.remove(ownName);
                        changed.run();
                    }
                });
            }
        };
        try { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration); }
        catch (RuntimeException ignored) { registration = null; }
    }

    /** One daily-rotating tag per saved computer: SHA-256(token:installation:day). Only a
     * computer holding that pairing token can recognise (and offer to connect) this phone. */
    private String computerTags() {
        StringBuilder tags = new StringBuilder();
        long day = System.currentTimeMillis() / 86_400_000L;
        String installation = settings.installationId();
        for (PairingCode saved : settings.savedComputers()) {
            if (tags.length() >= 13 * 8) break;
            String tag = tag(saved.token, installation, day);
            if (tag.isEmpty()) continue;
            if (tags.length() > 0) tags.append(',');
            tags.append(tag);
        }
        return tags.toString();
    }

    static String tag(String token, String installation, long day) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((token + ":" + installation + ":" + day).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) hex.append(String.format(java.util.Locale.ROOT, "%02x", hash[i] & 0xff));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { return ""; }
    }

    @SuppressLint("MissingPermission")
    private void stopBleScan() {
        if (bleScanner != null && bleCallback != null) {
            try { bleScanner.stopScan(bleCallback); } catch (RuntimeException ignored) { }
        }
        bleScanner = null;
        bleCallback = null;
    }

    void stop() { stop(false); }

    private void stop(boolean keepScan) {
        generation++;
        running = false;
        main.removeCallbacks(pruneBle);
        if (!keepScan) {
            stopBleScan();
            bleDevices.clear();
        }
        if (listener != null) try { manager.stopServiceDiscovery(listener); } catch (RuntimeException ignored) { }
        if (registration != null) try { manager.unregisterService(registration); } catch (RuntimeException ignored) { }
        listener = null;
        registration = null;
        ownName = null;
        devices.clear();
        pending.clear();
        queue.clear();
        resolving = false;
    }
}
