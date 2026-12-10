package dev.bluetoothswitch.relay;

/**
 * Hysteresis-guarded Bluetooth <-> Wi-Fi transport roaming policy for Auto mode.
 *
 * Design invariants:
 * - Never roams unless Auto mode is active, computer is a Mac, and session is solo (< 2 listeners).
 * - Leaving Bluetooth (BT -> Wi-Fi) requires either sustained weak RSSI (<= -84 dBm x3 or <= -88 dBm x2),
 *   weak RSSI combined with RTT/stall/recovery degradation, or repeated active-stream stalls.
 * - Returning to Bluetooth (Wi-Fi -> BT) requires a minimum Wi-Fi dwell (20 s) plus two consecutive
 *   strong BLE RSSI hits (>= -72 dBm) — a 12 dB hysteresis gap that prevents doorway ping-ponging.
 */
final class TransportRoamer {
    static final int BT_WEAK_RSSI_DBM = -84;
    static final int BT_SEVERE_RSSI_DBM = -88;
    static final int BT_EDGE_RSSI_DBM = -80;
    static final int BT_RETURN_STRONG_RSSI_DBM = -72;

    static final long BT_SETTLE_MS = 4_000L;
    static final long WIFI_DWELL_MS = 20_000L;
    static final long WIFI_DWELL_AFTER_BT_FAIL_MS = 30_000L;
    static final long WIFI_PROBE_RETRY_BACKOFF_MS = 10_000L;
    static final long BT_RETURN_SCAN_INTERVAL_MS = 12_000L;
    static final long BT_RETURN_CONFIRM_INTERVAL_MS = 3_000L;
    static final long RECOVERY_WINDOW_MS = 10_000L;

    enum Action {
        NONE,
        SWITCH_TO_WIFI,
        PROBE_BLUETOOTH,
        SWITCH_TO_BLUETOOTH
    }

    private boolean onBluetooth;
    private long sessionStartedAtMs;
    private long wifiDwellUntilMs;
    private long wifiProbeBackoffUntilMs;
    private long lastBtProbeAtMs;
    private int lastRssi = Integer.MIN_VALUE;
    private int weakRssiStreak;
    private int severeRssiStreak;
    private int strongReturnHits;
    private int recentRecoveries;
    private long firstRecoveryAtMs;
    private boolean degradedOnDrop;

    void onSessionStarted(boolean bluetooth, long nowMs) {
        onBluetooth = bluetooth;
        sessionStartedAtMs = nowMs;
        weakRssiStreak = 0;
        severeRssiStreak = 0;
        strongReturnHits = 0;
        recentRecoveries = 0;
        firstRecoveryAtMs = 0L;
        lastRssi = Integer.MIN_VALUE;
        degradedOnDrop = false;
        wifiProbeBackoffUntilMs = 0L;
        if (!bluetooth) {
            wifiDwellUntilMs = Math.max(wifiDwellUntilMs, nowMs + WIFI_DWELL_MS);
            lastBtProbeAtMs = nowMs;
        }
    }

    void recordRecovery(long nowMs) {
        if (firstRecoveryAtMs == 0L || nowMs - firstRecoveryAtMs > RECOVERY_WINDOW_MS) {
            firstRecoveryAtMs = nowMs;
            recentRecoveries = 1;
        } else {
            recentRecoveries++;
        }
    }

    void observeBluetoothRssi(int rssi, long nowMs) {
        if (!onBluetooth || !validRssi(rssi)) return;
        lastRssi = rssi;
        if (nowMs - sessionStartedAtMs < BT_SETTLE_MS) return;
        if (rssi <= BT_SEVERE_RSSI_DBM) {
            severeRssiStreak++;
            weakRssiStreak++;
        } else if (rssi <= BT_WEAK_RSSI_DBM) {
            severeRssiStreak = 0;
            weakRssiStreak++;
        } else {
            severeRssiStreak = 0;
            weakRssiStreak = 0;
        }
    }

    /** Evaluates whether an active Bluetooth link is degrading enough to switch to Wi-Fi. */
    boolean shouldSwitchToWifi(long nowMs, double rttMs, long activeStallMs, boolean wifiAvailable, boolean solo) {
        if (!onBluetooth || !solo || !wifiAvailable) return false;
        if (nowMs - sessionStartedAtMs < BT_SETTLE_MS) return false;
        if (nowMs < wifiProbeBackoffUntilMs) return false;
        int recoveries = activeRecoveries(nowMs);
        boolean rssiWeak = weakRssiStreak >= 3 || severeRssiStreak >= 2;
        boolean edgeDegraded = validRssi(lastRssi) && lastRssi <= BT_EDGE_RSSI_DBM
                && (rttMs >= 200.0 || recoveries >= 1 || activeStallMs >= 900L);
        boolean streamDegraded = recoveries >= 2 || activeStallMs >= 1600L;
        if (rssiWeak || edgeDegraded || streamDegraded) {
            degradedOnDrop = true;
            return true;
        }
        return false;
    }

    /** Called if Bluetooth unexpectedly drops: true when Wi-Fi should be tried first instead of retrying BT. */
    boolean preferWifiAfterBluetoothDrop(long nowMs) {
        if (!onBluetooth) return false;
        return degradedOnDrop
                || (validRssi(lastRssi) && lastRssi <= BT_EDGE_RSSI_DBM)
                || weakRssiStreak >= 1
                || activeRecoveries(nowMs) >= 1;
    }

    void onWifiProbeFailed(long nowMs) {
        wifiProbeBackoffUntilMs = nowMs + WIFI_PROBE_RETRY_BACKOFF_MS;
    }

    void onSwitchingToWifi(long nowMs) {
        wifiDwellUntilMs = nowMs + WIFI_DWELL_MS;
        strongReturnHits = 0;
        lastBtProbeAtMs = nowMs;
    }

    /** Evaluates whether a Wi-Fi session should run a brief BLE range probe. */
    boolean shouldProbeBluetooth(long nowMs, boolean bluetoothAvailable, boolean solo) {
        if (onBluetooth || !solo || !bluetoothAvailable) return false;
        if (nowMs < wifiDwellUntilMs) return false;
        long interval = strongReturnHits > 0 ? BT_RETURN_CONFIRM_INTERVAL_MS : BT_RETURN_SCAN_INTERVAL_MS;
        return nowMs - lastBtProbeAtMs >= interval;
    }

    /** Records the result of a brief BLE probe while on Wi-Fi; returns true when ready to switch back to BT. */
    boolean recordBluetoothProbe(Integer rssi, long nowMs) {
        lastBtProbeAtMs = nowMs;
        if (rssi != null && validRssi(rssi) && rssi >= BT_RETURN_STRONG_RSSI_DBM) {
            strongReturnHits++;
            if (strongReturnHits >= 2) {
                strongReturnHits = 0;
                return true;
            }
            return false;
        }
        strongReturnHits = 0;
        return false;
    }

    void onBluetoothReturnFailed(long nowMs) {
        strongReturnHits = 0;
        wifiDwellUntilMs = nowMs + WIFI_DWELL_AFTER_BT_FAIL_MS;
        lastBtProbeAtMs = nowMs;
    }

    int lastRssi() {
        return lastRssi;
    }

    private int activeRecoveries(long nowMs) {
        if (firstRecoveryAtMs == 0L || nowMs - firstRecoveryAtMs > RECOVERY_WINDOW_MS) return 0;
        return recentRecoveries;
    }

    static boolean validRssi(int rssi) {
        return rssi < 0 && rssi > -115;
    }
}
