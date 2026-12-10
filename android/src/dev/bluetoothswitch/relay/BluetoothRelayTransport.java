package dev.bluetoothswitch.relay;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;
import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * First-principles BLE L2CAP Connection-Oriented Channel client for Android 10+.
 * - Discovers the Mac's live BLE advertisement via a filtered UUID scan (immune to 15-minute BLE
 *   Random Private Address rotation and allowed by Android even while the screen is off).
 * - Stops scanning before GATT connect to avoid 2.4 GHz radio self-contention (GATT status 133).
 * - Requests CONNECTION_PRIORITY_HIGH (11.25-15 ms interval) and 2M PHY, verifies the Mac's 16-byte
 *   SHA-256 certificate pin prefix, opens createInsecureL2capChannel(psm) with zero OS Bluetooth
 *   Settings bonding required, and tears down L2CAP + GATT cleanly on disconnect so "connect again"
 *   works reliably every time.
 */
final class BluetoothRelayTransport {
    private static final String TAG = "AudioRelayLab";
    static final UUID SERVICE_UUID = UUID.fromString("9C9E1D7A-2A8B-4F2D-9C73-6A51E8C4B210");
    static final UUID ENDPOINT_CHAR_UUID = UUID.fromString("9C9E1D7A-2A8B-4F2D-9C73-6A51E8C4B211");
    private static final Object HANDSHAKE_LOCK = new Object();
    private static volatile String hintedPin = "";
    private static volatile BluetoothDevice hintedDevice;
    private static volatile long hintedAtMs;

    static void hintDevice(String pin, BluetoothDevice device) {
        if (pin == null || device == null) return;
        hintedPin = pin;
        hintedDevice = device;
        hintedAtMs = SystemClock.elapsedRealtime();
    }

    private static BluetoothDevice takeFreshHint(String expectedPin) {
        BluetoothDevice dev = hintedDevice;
        if (dev != null && expectedPin.equals(hintedPin) && SystemClock.elapsedRealtime() - hintedAtMs < 18_000L) {
            return dev;
        }
        return null;
    }

    static boolean hasPermissions(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    static String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    static boolean isAvailable(Context context) {
        if (!hasPermissions(context)) return false;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        return adapter != null && adapter.isEnabled();
    }

    /**
     * Brief filtered BLE advertisement probe used by Auto mode while streaming over Wi-Fi
     * to check whether the paired Mac is back within strong Bluetooth range.
     */
    @SuppressLint("MissingPermission")
    static Integer probeSignal(Context context, String expectedPin, long scanMs) {
        if (context == null || expectedPin == null || !expectedPin.matches("[a-f0-9]{64}") || !isAvailable(context)) {
            return null;
        }
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        BluetoothLeScanner scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
        if (scanner == null) return null;

        final String expectedAdvName = "pairit-" + expectedPin.substring(0, 8).toLowerCase(Locale.US);
        final AtomicInteger bestRssi = new AtomicInteger(Integer.MIN_VALUE);
        final AtomicReference<BluetoothDevice> bestDevice = new AtomicReference<>();
        final CountDownLatch exactHit = new CountDownLatch(1);

        ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (result == null || result.getDevice() == null) return;
                int rssi = result.getRssi();
                if (!TransportRoamer.validRssi(rssi)) return;
                ScanRecord record = result.getScanRecord();
                String name = record != null ? record.getDeviceName() : null;
                if (name == null) {
                    try { name = result.getDevice().getName(); } catch (RuntimeException ignored) { }
                }
                if (name == null) return;
                if (!name.trim().toLowerCase(Locale.US).equals(expectedAdvName)) return;
                if (rssi > bestRssi.get()) {
                    bestRssi.set(rssi);
                    bestDevice.set(result.getDevice());
                }
                exactHit.countDown();
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) return;
                for (ScanResult r : results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r);
            }

            @Override
            public void onScanFailed(int errorCode) {
                exactHit.countDown();
            }
        };

        ScanFilter filter = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(SERVICE_UUID))
                .build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build();
        try {
            scanner.startScan(Collections.singletonList(filter), settings, callback);
            exactHit.await(Math.max(400L, Math.min(2000L, scanMs)), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
        } finally {
            try { scanner.stopScan(callback); } catch (RuntimeException ignored) { }
        }
        BluetoothDevice found = bestDevice.get();
        int rssi = bestRssi.get();
        if (found != null && TransportRoamer.validRssi(rssi)) {
            hintDevice(expectedPin, found);
            return rssi;
        }
        return null;
    }

    @SuppressLint("MissingPermission")
    static Socket open(Context context, String expectedPin, int timeoutMs, Consumer<Socket> opened) throws IOException {
        return open(context, expectedPin, timeoutMs, false, opened);
    }

    @SuppressLint("MissingPermission")
    static Socket open(Context context, String expectedPin, int timeoutMs, boolean fastFallbackWhenUnseen, Consumer<Socket> opened) throws IOException {
        if (context == null || expectedPin == null || !expectedPin.matches("[a-f0-9]{64}")) {
            throw new IOException("Invalid computer identity");
        }
        if (!hasPermissions(context)) {
            throw new IOException("Allow Nearby devices permission for Bluetooth audio");
        }
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            throw new IOException("Turn on Bluetooth");
        }

        byte[] expectedPrefix = hexToBytes(expectedPin.substring(0, 32));
        String expectedAdvName = "pairit-" + expectedPin.substring(0, 8).toLowerCase(Locale.US);
        long overallDeadline = SystemClock.elapsedRealtime() + Math.max(2200, timeoutMs);

        synchronized (HANDSHAKE_LOCK) {
            IOException lastFailure = null;
            BluetoothDevice directHint = takeFreshHint(expectedPin);
            if (directHint != null) {
                long remaining = overallDeadline - SystemClock.elapsedRealtime();
                if (remaining >= 1400L) {
                    try {
                        return connectCandidate(context.getApplicationContext(), directHint, expectedPrefix,
                                (int) Math.min(remaining, 3600L), opened);
                    } catch (IOException error) {
                        Log.w(TAG, "BT direct hinted connect fell back to scan: " + error.getMessage());
                        lastFailure = error;
                        hintedDevice = null;
                    }
                }
            }
            for (int round = 0; round < 2; round++) {
                long remaining = overallDeadline - SystemClock.elapsedRealtime();
                if (remaining < 900L) break;
                long scanBudget = Math.min(round == 0 ? 2200L : (fastFallbackWhenUnseen ? 1200L : 1800L), Math.max(700L, remaining / 3));
                List<BluetoothDevice> candidates = scanCandidates(adapter, expectedAdvName, scanBudget);
                if (candidates.isEmpty()) {
                    if (lastFailure == null) {
                        lastFailure = new IOException("Mac Bluetooth not found — turn on Bluetooth and PairIt on your Mac");
                    }
                    if (round == 0 && overallDeadline - SystemClock.elapsedRealtime() > 1600L) {
                        SystemClock.sleep(fastFallbackWhenUnseen ? 250 : 350);
                        continue;
                    }
                    break;
                }

                boolean shouldRescan = false;
                for (BluetoothDevice candidate : candidates) {
                    long attemptRemaining = overallDeadline - SystemClock.elapsedRealtime();
                    if (attemptRemaining < 900L) break;
                    try {
                        return connectCandidate(context.getApplicationContext(), candidate, expectedPrefix, (int) attemptRemaining, opened);
                    } catch (L2capTransientException l2capRetry) {
                        Log.w(TAG, "BT L2CAP transient failure (round " + round + "): " + l2capRetry.getMessage());
                        lastFailure = l2capRetry;
                        // Give Mac's self-healing peripheral recycle (1.1 s + 0.3 s) time to publish a fresh PSM, then re-scan.
                        long pauseMs = Math.min(1650L, Math.max(0L, (overallDeadline - SystemClock.elapsedRealtime()) - 1800L));
                        if (round == 0 && pauseMs >= 900L) {
                            SystemClock.sleep(pauseMs);
                            shouldRescan = true;
                        }
                        break;
                    } catch (GattTransientException retryable) {
                        Log.w(TAG, "BT GATT transient failure (round " + round + "): " + retryable.getMessage());
                        lastFailure = retryable;
                        if (round == 0 && overallDeadline - SystemClock.elapsedRealtime() > 1500L) {
                            SystemClock.sleep(220);
                            shouldRescan = true;
                        }
                        break;
                    } catch (PinMismatchException mismatch) {
                        lastFailure = mismatch;
                    } catch (IOException error) {
                        lastFailure = error;
                        break;
                    }
                }
                if (!shouldRescan) break;
            }
            throw lastFailure != null ? lastFailure : new IOException("Bluetooth connection to Mac failed");
        }
    }

    @SuppressLint("MissingPermission")
    private static List<BluetoothDevice> scanCandidates(BluetoothAdapter adapter, String expectedAdvName, long scanMs) throws IOException {
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) throw new IOException("Bluetooth LE scanner unavailable");

        final List<BluetoothDevice> exactMatches = Collections.synchronizedList(new ArrayList<BluetoothDevice>());
        final List<BluetoothDevice> unnamedMatches = Collections.synchronizedList(new ArrayList<BluetoothDevice>());
        final CountDownLatch foundExact = new CountDownLatch(1);

        ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (result == null || result.getDevice() == null) return;
                BluetoothDevice dev = result.getDevice();
                ScanRecord record = result.getScanRecord();
                String name = record != null ? record.getDeviceName() : null;
                if (name == null) {
                    try { name = dev.getName(); } catch (RuntimeException ignored) { }
                }
                if (name != null) {
                    String lower = name.trim().toLowerCase(Locale.US);
                    if (lower.equals(expectedAdvName)) {
                        addUnique(exactMatches, dev);
                        foundExact.countDown();
                        return;
                    }
                    if (lower.startsWith("pairit-") && lower.length() >= 15) {
                        return; // Different paired Mac; skip immediately.
                    }
                }
                addUnique(unnamedMatches, dev);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) return;
                for (ScanResult r : results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r);
            }

            @Override
            public void onScanFailed(int errorCode) {
                Log.w(TAG, "BT LE scan failed code=" + errorCode);
                foundExact.countDown();
            }
        };

        ScanFilter filter = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(SERVICE_UUID))
                .build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build();

        try {
            scanner.startScan(Collections.singletonList(filter), settings, callback);
        } catch (RuntimeException error) {
            throw new IOException("Bluetooth scan blocked", error);
        }

        try {
            long deadline = SystemClock.elapsedRealtime() + scanMs;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (foundExact.await(150, TimeUnit.MILLISECONDS)) break;
                if (!unnamedMatches.isEmpty() && SystemClock.elapsedRealtime() + 350 >= deadline) break;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            // CRITICAL: always stop BLE scanning before opening GATT/L2CAP.
            try { scanner.stopScan(callback); } catch (RuntimeException ignored) { }
        }

        List<BluetoothDevice> ordered = new ArrayList<>(exactMatches);
        for (BluetoothDevice dev : unnamedMatches) addUnique(ordered, dev);
        return ordered;
    }

    @SuppressLint("MissingPermission")
    private static Socket connectCandidate(Context appContext, BluetoothDevice device, byte[] expectedPrefix,
                                           int budgetMs, Consumer<Socket> opened) throws IOException {
        final CountDownLatch endpointLatch = new CountDownLatch(1);
        final CountDownLatch disconnectedLatch = new CountDownLatch(1);
        final AtomicInteger resolvedPsm = new AtomicInteger(-1);
        final AtomicReference<IOException> gattFailure = new AtomicReference<>();
        final AtomicReference<GattAndL2capCloser> closerRef = new AtomicReference<>();

        BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
            @Override
            public void onReadRemoteRssi(BluetoothGatt g, int rssi, int status) {
                if (status == BluetoothGatt.GATT_SUCCESS && TransportRoamer.validRssi(rssi)) {
                    GattAndL2capCloser closer = closerRef.get();
                    if (closer != null) closer.updateRssi(rssi);
                }
            }
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    try {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                        g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED);
                    } catch (RuntimeException ignored) { }
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    disconnectedLatch.countDown();
                    if (resolvedPsm.get() < 0 && gattFailure.get() == null) {
                        gattFailure.set(status == 133 || status == 8 || status == 62
                                ? new GattTransientException("GATT transient status " + status)
                                : new IOException("Bluetooth GATT disconnected (" + status + ")"));
                    }
                    endpointLatch.countDown();
                } else if (status != BluetoothGatt.GATT_SUCCESS) {
                    gattFailure.set(new GattTransientException("GATT status " + status));
                    endpointLatch.countDown();
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    gattFailure.set(new GattTransientException("Service discovery failed (" + status + ")"));
                    endpointLatch.countDown();
                    return;
                }
                BluetoothGattService service = g.getService(SERVICE_UUID);
                BluetoothGattCharacteristic endpoint = service == null ? null : service.getCharacteristic(ENDPOINT_CHAR_UUID);
                if (endpoint == null || !g.readCharacteristic(endpoint)) {
                    gattFailure.set(new GattTransientException("Mac Bluetooth endpoint missing"));
                    endpointLatch.countDown();
                }
            }

            @Override
            public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic characteristic, byte[] value, int status) {
                handleEndpointValue(status, value);
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic characteristic, int status) {
                if (Build.VERSION.SDK_INT < 33) {
                    handleEndpointValue(status, characteristic.getValue());
                }
            }

            private void handleEndpointValue(int status, byte[] value) {
                if (status != BluetoothGatt.GATT_SUCCESS || value == null || value.length < 2 + expectedPrefix.length) {
                    gattFailure.set(new GattTransientException("Could not read Mac Bluetooth channel (" + status + ")"));
                    endpointLatch.countDown();
                    return;
                }
                byte[] advertisedPrefix = new byte[expectedPrefix.length];
                System.arraycopy(value, 2, advertisedPrefix, 0, expectedPrefix.length);
                if (!MessageDigest.isEqual(advertisedPrefix, expectedPrefix)) {
                    gattFailure.set(new PinMismatchException());
                    endpointLatch.countDown();
                    return;
                }
                int psm = (value[0] & 0xFF) | ((value[1] & 0xFF) << 8);
                if (psm <= 0 || psm > 0xFFFF) {
                    gattFailure.set(new IOException("Invalid Mac Bluetooth PSM"));
                    endpointLatch.countDown();
                    return;
                }
                resolvedPsm.set(psm);
                endpointLatch.countDown();
            }
        };

        BluetoothGatt gatt;
        try {
            gatt = device.connectGatt(appContext, false, gattCallback,
                    BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_2M_MASK | BluetoothDevice.PHY_LE_1M_MASK);
        } catch (RuntimeException error) {
            throw new IOException("Bluetooth GATT open failed", error);
        }
        if (gatt == null) throw new IOException("Bluetooth GATT unavailable");

        GattAndL2capCloser sessionCloser = new GattAndL2capCloser(gatt, disconnectedLatch);
        closerRef.set(sessionCloser);
        long attemptDeadline = SystemClock.elapsedRealtime() + Math.max(1800, budgetMs);
        try {
            long gattWait = Math.min(2800L, Math.max(1000L, (attemptDeadline - SystemClock.elapsedRealtime()) - 1000L));
            if (!endpointLatch.await(gattWait, TimeUnit.MILLISECONDS)) {
                refreshGattCache(gatt);
                throw new GattTransientException("Bluetooth GATT timed out");
            }
            IOException err = gattFailure.get();
            if (err != null) {
                refreshGattCache(gatt);
                throw err;
            }
            int psm = resolvedPsm.get();
            if (psm <= 0) {
                refreshGattCache(gatt);
                throw new GattTransientException("Bluetooth PSM missing");
            }

            BluetoothSocket l2cap = device.createInsecureL2capChannel(psm);
            sessionCloser.attachSocket(l2cap);
            BluetoothRelayBridge bridge = new BluetoothRelayBridge(sessionCloser);
            opened.accept(bridge);

            long connectBudget = Math.max(1500L, attemptDeadline - SystemClock.elapsedRealtime());
            Thread watchdog = new Thread(() -> {
                try {
                    Thread.sleep(connectBudget);
                    bridge.close();
                } catch (InterruptedException | IOException ignored) { }
            }, "relay-bt-l2cap-timeout");
            watchdog.setDaemon(true);
            watchdog.start();
            try {
                l2cap.connect();
            } catch (IOException connectError) {
                refreshGattCache(gatt);
                throw new L2capTransientException("Bluetooth audio channel rejected (PSM " + psm + ")", connectError);
            } finally {
                watchdog.interrupt();
            }
            bridge.attach(l2cap.getInputStream(), l2cap.getOutputStream());
            Log.i(TAG, "BT L2CAP connected PSM=" + psm);
            return bridge;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            sessionCloser.close();
            throw new IOException("Bluetooth connection interrupted", interrupted);
        } catch (IOException | RuntimeException error) {
            sessionCloser.close();
            throw error instanceof IOException ? (IOException) error : new IOException("Bluetooth L2CAP failed", error);
        }
    }

    /** Clears Android's cached GATT service table after a failed connect or OS Bluetooth unpair. */
    private static void refreshGattCache(BluetoothGatt gatt) {
        if (gatt == null) return;
        try {
            java.lang.reflect.Method refresh = gatt.getClass().getMethod("refresh");
            refresh.invoke(gatt);
        } catch (Throwable ignored) { }
    }

    private static void addUnique(List<BluetoothDevice> list, BluetoothDevice device) {
        synchronized (list) {
            String addr = device.getAddress();
            for (BluetoothDevice existing : list) {
                if (existing.getAddress().equals(addr)) return;
            }
            list.add(device);
        }
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static final class GattTransientException extends IOException {
        GattTransientException(String message) { super(message); }
    }

    private static final class L2capTransientException extends IOException {
        L2capTransientException(String message, Throwable cause) { super(message, cause); }
    }

    private static final class PinMismatchException extends IOException {
        PinMismatchException() { super("Different paired Mac"); }
    }

    @SuppressLint("MissingPermission")
    private static final class GattAndL2capCloser implements BluetoothRelayBridge.RadioSession {
        private final BluetoothGatt gatt;
        private final CountDownLatch disconnectedLatch;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile BluetoothSocket socket;
        private volatile int latestRssi = Integer.MIN_VALUE;

        GattAndL2capCloser(BluetoothGatt gatt, CountDownLatch disconnectedLatch) {
            this.gatt = gatt;
            this.disconnectedLatch = disconnectedLatch;
        }

        void attachSocket(BluetoothSocket l2cap) {
            this.socket = l2cap;
        }

        void updateRssi(int rssi) {
            this.latestRssi = rssi;
        }

        @Override
        public void requestRssi() {
            if (closed.get()) return;
            try { gatt.readRemoteRssi(); } catch (RuntimeException ignored) { }
        }

        @Override
        public int latestRssi() {
            return closed.get() ? Integer.MIN_VALUE : latestRssi;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            BluetoothSocket currentSocket = socket;
            if (currentSocket != null) {
                try { currentSocket.close(); } catch (IOException ignored) { }
            }
            try {
                gatt.disconnect();
                disconnectedLatch.await(350, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException ignored) {
            } finally {
                try { gatt.close(); } catch (RuntimeException ignored) { }
            }
        }
    }
}
