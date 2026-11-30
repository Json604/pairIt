package dev.bluetoothswitch.relay;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Deterministic, unforgeable 128-bit BLE Service UUID shared between a paired Mac and one phone.
 * Mirrors mac/BluetoothServer.swift#wakeServiceUUID(pin:token:installation:) byte-for-byte.
 */
final class BleWakeUuid {
    static UUID forComputer(String pin, String token, String installation) {
        if (pin == null || token == null || installation == null) {
            throw new IllegalArgumentException("Missing wake UUID input");
        }
        String cleanPin = pin.trim().toLowerCase(Locale.US);
        String cleanToken = token.trim().toLowerCase(Locale.US);
        String cleanInstall = installation.trim().toLowerCase(Locale.US);
        if (cleanPin.isEmpty() || cleanToken.isEmpty() || cleanInstall.isEmpty()) {
            throw new IllegalArgumentException("Empty wake UUID input");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(cleanToken.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(("pairit-wake-v1|" + cleanPin + "|" + cleanInstall).getBytes(StandardCharsets.UTF_8));
            byte[] b = new byte[16];
            System.arraycopy(digest, 0, b, 0, 16);
            b[6] = (byte) ((b[6] & 0x0F) | 0x40); // UUID v4 version nibble
            b[8] = (byte) ((b[8] & 0x3F) | 0x80); // RFC 4122 variant
            long msb = 0L;
            long lsb = 0L;
            for (int i = 0; i < 8; i++) msb = (msb << 8) | (b[i] & 0xFFL);
            for (int i = 8; i < 16; i++) lsb = (lsb << 8) | (b[i] & 0xFFL);
            return new UUID(msb, lsb);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HmacSHA256 unavailable", error);
        }
    }
}
