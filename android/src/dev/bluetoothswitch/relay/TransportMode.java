package dev.bluetoothswitch.relay;

import java.util.Locale;

/**
 * User-selectable connection transport priority between phone and computer.
 * Pure domain enum with zero Android runtime dependencies so ordering and fallback
 * invariants are tested directly.
 */
enum TransportMode {
    AUTO("Auto (BLE → Wi-Fi)", "Auto\nBLE → Wi-Fi"),
    AUTO_WIFI("Auto (Wi-Fi → BLE)", "Auto\nWi-Fi → BLE"),
    BLUETOOTH("BLE only", "BLE\nonly"),
    WIFI("Wi-Fi only", "Wi-Fi\nonly");

    final String label;
    final String chipLabel;

    TransportMode(String label, String chipLabel) {
        this.label = label;
        this.chipLabel = chipLabel;
    }

    boolean allowsBluetooth() {
        return this == AUTO || this == AUTO_WIFI || this == BLUETOOTH;
    }

    boolean allowsWifi() {
        return this == AUTO || this == AUTO_WIFI || this == WIFI;
    }

    boolean prefersBluetoothFirst() {
        return this == AUTO || this == BLUETOOTH;
    }

    boolean prefersWifiFirst() {
        return this == AUTO_WIFI || this == WIFI;
    }

    boolean hasFallback() {
        return this == AUTO || this == AUTO_WIFI;
    }

    TransportMode effectiveForPlatform(String platform) {
        if (platform != null) {
            String lower = platform.trim().toLowerCase(Locale.US);
            if ("windows".equals(lower) || "linux".equals(lower)) {
                return WIFI;
            }
        }
        return this;
    }

    static TransportMode from(String raw) {
        if (raw != null) {
            String trimmed = raw.trim();
            for (TransportMode mode : values()) {
                if (mode.name().equalsIgnoreCase(trimmed)) {
                    return mode;
                }
            }
            if ("AUTO_BLE".equalsIgnoreCase(trimmed)) {
                return AUTO;
            }
        }
        return AUTO;
    }
}
