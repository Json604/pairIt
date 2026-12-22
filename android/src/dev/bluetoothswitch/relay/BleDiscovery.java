package dev.bluetoothswitch.relay;

import java.util.Locale;

/** The service UUID is filtered by Android. Names are display hints only. */
final class BleDiscovery {
    private BleDiscovery() {}

    static boolean eligible(boolean running, boolean phones, TransportMode mode) {
        return running && !phones && mode.allowsBluetooth();
    }

    // A scan response may shorten PairIt-<8 hex digits> or omit it entirely.
    // In either case the caller requires exactly one eligible saved Mac.
    static boolean matches(String name, String pin) {
        String value = name.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty() || value.equals("pairit")) return true;
        if (!value.startsWith("pairit-") || value.length() > 15) return false;
        return pin.startsWith(value.substring(7));
    }
}
