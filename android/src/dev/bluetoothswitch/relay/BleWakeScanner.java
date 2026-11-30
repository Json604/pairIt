package dev.bluetoothswitch.relay;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Registers an OS-managed, hardware-filtered BLE PendingIntent scan for paired Macs' wake beacons.
 * Runs in the Bluetooth controller with no persistent background service or notification, and wakes
 * BleWakeReceiver when the user clicks Connect on their Mac.
 */
final class BleWakeScanner {
    private static final String TAG = "AudioRelayLab";
    static final String ACTION_MAC_WAKE = "dev.bluetoothswitch.relay.ACTION_MAC_WAKE";
    private static final int REQUEST_CODE = 7102;

    private static PendingIntent wakePendingIntent(Context context) {
        Intent intent = new Intent(context.getApplicationContext(), BleWakeReceiver.class);
        intent.setAction(ACTION_MAC_WAKE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE; // Required so BluetoothLeScanner attaches EXTRA_LIST_SCAN_RESULT.
        }
        return PendingIntent.getBroadcast(context.getApplicationContext(), REQUEST_CODE, intent, flags);
    }

    @SuppressLint("MissingPermission")
    static void sync(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 26) return;
        Context app = context.getApplicationContext();
        BluetoothManager manager = app.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled() || !BluetoothRelayTransport.hasPermissions(app)) {
            return;
        }
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;

        RelaySettings settings = new RelaySettings(app);
        String installation = settings.installationId();
        List<PairingCode> computers = settings.savedComputers();
        PendingIntent pi = wakePendingIntent(app);

        if (computers.isEmpty()) {
            try { scanner.stopScan(pi); } catch (RuntimeException ignored) { }
            return;
        }

        List<ScanFilter> filters = new ArrayList<>();
        for (PairingCode computer : computers) {
            if ("windows".equalsIgnoreCase(computer.platform) || "linux".equalsIgnoreCase(computer.platform)) {
                continue;
            }
            try {
                UUID wakeUuid = BleWakeUuid.forComputer(computer.pin, computer.token, installation);
                filters.add(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(wakeUuid)).build());
            } catch (IllegalArgumentException ignored) { }
        }
        if (filters.isEmpty()) {
            try { scanner.stopScan(pi); } catch (RuntimeException ignored) { }
            return;
        }

        ScanSettings scanSettings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build();

        try {
            scanner.stopScan(pi);
        } catch (RuntimeException ignored) { }
        try {
            int result = scanner.startScan(filters, scanSettings, pi);
            if (result != 0) {
                Log.w(TAG, "BLE wake scanner start returned code=" + result);
            } else {
                Log.i(TAG, "BLE wake scanner armed for " + filters.size() + " Mac(s)");
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "BLE wake scanner registration failed", error);
        }
    }

    @SuppressLint("MissingPermission")
    static void stop(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 26) return;
        Context app = context.getApplicationContext();
        BluetoothManager manager = app.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled() || !BluetoothRelayTransport.hasPermissions(app)) return;
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;
        try { scanner.stopScan(wakePendingIntent(app)); } catch (RuntimeException ignored) { }
    }
}
