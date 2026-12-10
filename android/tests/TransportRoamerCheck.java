package dev.bluetoothswitch.relay;

public final class TransportRoamerCheck {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        TransportRoamer r = new TransportRoamer();

        // 1. Settle grace period: weak RSSI during first 4 s does not trigger Wi-Fi switch.
        r.onSessionStarted(true, 1_000L);
        r.observeBluetoothRssi(-90, 2_000L);
        r.observeBluetoothRssi(-90, 3_000L);
        require(!r.shouldSwitchToWifi(4_500L, 40.0, 0L, true, true), "must wait through settle grace");

        // 2. Sustained weak RSSI (-85 dBm x3) triggers BT -> Wi-Fi when solo and Wi-Fi available.
        r.observeBluetoothRssi(-85, 6_000L);
        require(!r.shouldSwitchToWifi(6_000L, 40.0, 0L, true, true), "1 weak sample must not switch");
        r.observeBluetoothRssi(-85, 8_000L);
        require(!r.shouldSwitchToWifi(8_000L, 40.0, 0L, true, true), "2 weak samples (-85) must not switch");
        r.observeBluetoothRssi(-85, 10_000L);
        require(!r.shouldSwitchToWifi(10_000L, 40.0, 0L, false, true), "must not switch when Wi-Fi unavailable");
        require(!r.shouldSwitchToWifi(10_000L, 40.0, 0L, true, false), "must not switch during multi-phone group");
        require(r.shouldSwitchToWifi(10_000L, 40.0, 0L, true, true), "3 weak samples must switch to Wi-Fi");
        require(r.preferWifiAfterBluetoothDrop(10_000L), "degraded BT drop should prefer Wi-Fi");

        // 3. Wi-Fi probe failure backs off for 10 s instead of thrashing.
        r.onWifiProbeFailed(10_000L);
        require(!r.shouldSwitchToWifi(15_000L, 40.0, 0L, true, true), "must honor Wi-Fi probe backoff");
        require(r.shouldSwitchToWifi(20_500L, 40.0, 0L, true, true), "may retry after Wi-Fi probe backoff");

        // 4. Severe RSSI (-89 dBm x2) triggers faster handoff.
        r.onSessionStarted(true, 30_000L);
        r.observeBluetoothRssi(-89, 36_000L);
        require(!r.shouldSwitchToWifi(36_000L, 35.0, 0L, true, true), "1 severe sample waits for confirmation");
        r.observeBluetoothRssi(-89, 38_000L);
        require(r.shouldSwitchToWifi(38_000L, 35.0, 0L, true, true), "2 severe samples switch to Wi-Fi");

        // 5. Edge RSSI + RTT spike or stream stall switches to Wi-Fi.
        r.onSessionStarted(true, 50_000L);
        r.observeBluetoothRssi(-81, 56_000L);
        require(!r.shouldSwitchToWifi(56_000L, 45.0, 0L, true, true), "healthy edge link stays on BT");
        require(r.shouldSwitchToWifi(56_000L, 240.0, 0L, true, true), "edge RSSI + high RTT switches to Wi-Fi");

        // 6. Wi-Fi dwell prevents immediate ping-pong back to Bluetooth; 12 dB hysteresis requires >= -72 dBm x2.
        r.onSwitchingToWifi(60_000L);
        r.onSessionStarted(false, 60_500L);
        require(!r.shouldProbeBluetooth(75_000L, true, true), "must dwell at least 20 s on Wi-Fi");
        require(!r.shouldProbeBluetooth(81_000L, false, true), "must not probe when BT unavailable");
        require(!r.shouldProbeBluetooth(81_000L, true, false), "must not probe during group listening");
        require(r.shouldProbeBluetooth(81_000L, true, true), "probe allowed after Wi-Fi dwell");

        // Mid-range (-76 dBm) stays on Wi-Fi (hysteresis band between -84 and -72 dBm).
        require(!r.recordBluetoothProbe(-76, 81_000L), "-76 dBm must not trigger return");
        require(!r.shouldProbeBluetooth(85_000L, true, true), "non-strong hit uses 12 s interval");

        // Strong hit (-66 dBm) requires a 2nd confirmation hit 3 s later.
        require(r.shouldProbeBluetooth(93_500L, true, true), "probe due after 12 s");
        require(!r.recordBluetoothProbe(-66, 93_500L), "1st strong hit arms confirmation, does not switch yet");
        require(!r.shouldProbeBluetooth(95_000L, true, true), "confirmation waits 3 s");
        require(r.shouldProbeBluetooth(96_600L, true, true), "confirmation probe fires after 3 s");
        require(r.recordBluetoothProbe(-68, 96_600L), "2nd strong hit triggers Wi-Fi -> BT return");

        // 7. Failed BT return enforces 30 s Wi-Fi dwell.
        r.onBluetoothReturnFailed(97_000L);
        require(!r.shouldProbeBluetooth(120_000L, true, true), "failed return holds Wi-Fi for 30 s");
        require(r.shouldProbeBluetooth(127_500L, true, true), "may probe again after 30 s backoff");

        System.out.println("PASS: TransportRoamer hysteresis, dwell, backoff and solo-only checks.");
    }
}
