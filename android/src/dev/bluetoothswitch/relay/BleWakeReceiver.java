package dev.bluetoothswitch.relay;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Receives hardware-filtered BLE wake beacons sent when the user clicks Connect on a paired Mac,
 * and re-arms the wake scanner after Bluetooth toggles, reboots, or app updates.
 */
public final class BleWakeReceiver extends BroadcastReceiver {
    private static final String TAG = "AudioRelayLab";
    private static volatile long lastWakeAt;
    private static volatile String lastWakePin = "";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) {
                BleWakeScanner.sync(context);
            }
            return;
        }
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            BleWakeScanner.sync(context);
            return;
        }
        if (!BleWakeScanner.ACTION_MAC_WAKE.equals(action)) return;

        List<ScanResult> results = extractResults(intent);
        if (results == null || results.isEmpty()) return;

        RelaySettings settings = new RelaySettings(context);
        String installation = settings.installationId();
        List<PairingCode> computers = settings.savedComputers();
        if (computers.isEmpty()) return;

        Map<UUID, PairingCode> byWakeUuid = new HashMap<>();
        for (PairingCode computer : computers) {
            try {
                byWakeUuid.put(BleWakeUuid.forComputer(computer.pin, computer.token, installation), computer);
            } catch (IllegalArgumentException ignored) { }
        }

        PairingCode matched = null;
        BluetoothDevice matchedDevice = null;
        for (ScanResult result : results) {
            if (result == null) continue;
            ScanRecord record = result.getScanRecord();
            List<ParcelUuid> uuids = record == null ? null : record.getServiceUuids();
            if (uuids == null) continue;
            for (ParcelUuid parcelUuid : uuids) {
                if (parcelUuid == null) continue;
                PairingCode candidate = byWakeUuid.get(parcelUuid.getUuid());
                if (candidate != null) {
                    matched = candidate;
                    matchedDevice = result.getDevice();
                    break;
                }
            }
            if (matched != null) break;
        }
        if (matched == null) return;

        long now = SystemClock.elapsedRealtime();
        if (matched.pin.equals(lastWakePin) && now - lastWakeAt < 6_000L) {
            return;
        }
        lastWakePin = matched.pin;
        lastWakeAt = now;

        Log.i(TAG, "BLE wake signal received from " + matched.name);
        if (matchedDevice != null) {
            BluetoothRelayTransport.hintDevice(matched.pin, matchedDevice);
        }
        PendingResult async = goAsync();
        RelayService.onMacWakeSignal(context.getApplicationContext(), matched, matchedDevice, async);
    }

    @SuppressWarnings("deprecation")
    private static List<ScanResult> extractResults(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult.class);
        }
        return intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
    }
}
