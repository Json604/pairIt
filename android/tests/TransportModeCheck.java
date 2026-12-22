package dev.bluetoothswitch.relay;

public final class TransportModeCheck {
    public static void main(String[] args) {
        TransportMode[] all = TransportMode.values();
        if (all.length != 4
                || all[0] != TransportMode.AUTO
                || all[1] != TransportMode.AUTO_WIFI
                || all[2] != TransportMode.BLUETOOTH
                || all[3] != TransportMode.WIFI) {
            throw new AssertionError("Expected exact 4 main-screen modes in order: AUTO (BLE->Wi-Fi), AUTO_WIFI (Wi-Fi->BLE), BLUETOOTH, WIFI");
        }

        // Capabilities & ordering
        check(TransportMode.AUTO.allowsBluetooth() && TransportMode.AUTO.allowsWifi(), "AUTO allows both BLE and Wi-Fi");
        check(TransportMode.AUTO.prefersBluetoothFirst() && !TransportMode.AUTO.prefersWifiFirst() && TransportMode.AUTO.hasFallback(),
                "AUTO tries BLE first then falls back to Wi-Fi");

        check(TransportMode.AUTO_WIFI.allowsBluetooth() && TransportMode.AUTO_WIFI.allowsWifi(), "AUTO_WIFI allows both Wi-Fi and BLE");
        check(TransportMode.AUTO_WIFI.prefersWifiFirst() && !TransportMode.AUTO_WIFI.prefersBluetoothFirst() && TransportMode.AUTO_WIFI.hasFallback(),
                "AUTO_WIFI tries Wi-Fi first then falls back to BLE");

        check(TransportMode.BLUETOOTH.allowsBluetooth() && !TransportMode.BLUETOOTH.allowsWifi(), "BLUETOOTH is BLE only");
        check(TransportMode.BLUETOOTH.prefersBluetoothFirst() && !TransportMode.BLUETOOTH.hasFallback(), "BLUETOOTH has no Wi-Fi fallback");

        check(!TransportMode.WIFI.allowsBluetooth() && TransportMode.WIFI.allowsWifi(), "WIFI is Wi-Fi only");
        check(TransportMode.WIFI.prefersWifiFirst() && !TransportMode.WIFI.hasFallback(), "WIFI has no BLE fallback");

        for (TransportMode mode : all) {
            check(BleDiscovery.eligible(true, false, mode) == (mode != TransportMode.WIFI), "Connect scan " + mode);
            check(!BleDiscovery.eligible(false, false, mode), "Stopped scan " + mode);
            check(!BleDiscovery.eligible(true, true, mode), "Together scan " + mode);
        }
        String pin = "abcdef01" + "0".repeat(56);
        check(BleDiscovery.matches("PairIt-ABCDEF01", pin), "Full advertised name");
        check(BleDiscovery.matches("PairIt-abc", pin), "Shortened scan response");
        check(BleDiscovery.matches("PairIt", pin) && BleDiscovery.matches("", pin), "Missing suffix");
        check(!BleDiscovery.matches("PairIt-abcdef02", pin), "Different Mac");
        check(!BleDiscovery.matches("Other", pin), "Other service name");

        // Persistence & migration from existing saved preferences
        check(TransportMode.from("AUTO") == TransportMode.AUTO, "Legacy AUTO migrates to Auto (BLE -> Wi-Fi)");
        check(TransportMode.from("auto_wifi") == TransportMode.AUTO_WIFI, "Case-insensitive AUTO_WIFI parses");
        check(TransportMode.from("BLUETOOTH") == TransportMode.BLUETOOTH, "Legacy BLUETOOTH parses");
        check(TransportMode.from("WIFI") == TransportMode.WIFI, "Legacy WIFI parses");
        check(TransportMode.from(null) == TransportMode.AUTO && TransportMode.from("unknown") == TransportMode.AUTO,
                "Invalid or missing preference defaults to AUTO");

        // Platform resolution: Windows/Linux use Wi-Fi; macOS respects all 4 modes
        for (TransportMode mode : all) {
            check(mode.effectiveForPlatform("macos") == mode, "macOS preserves " + mode);
            check(mode.effectiveForPlatform("") == mode, "Unknown/legacy Mac pairing preserves " + mode);
            check(mode.effectiveForPlatform("windows") == TransportMode.WIFI, "Windows resolves to WIFI");
            check(mode.effectiveForPlatform("linux") == TransportMode.WIFI, "Linux resolves to WIFI");
        }

        System.out.println("PASS: 4-mode transport ordering, capabilities, migration and platform resolution");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
