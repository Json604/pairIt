package dev.bluetoothswitch.relay;

import android.content.Context;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import java.util.function.Consumer;
import javax.net.ssl.*;

final class RelayConnection {
    private static final int STREAM_SO_TIMEOUT_MS = 16_000;

    static boolean isBluetoothSocket(Socket socket) {
        return socket instanceof PinnedSocket && ((PinnedSocket) socket).bluetooth;
    }

    static Socket open(Context context, String host, RelaySettings settings, boolean microphone,
                       Consumer<Socket> opened) throws Exception {
        if (!settings.paired()) throw new IOException("Pair a computer first");
        String role = microphone ? " MIC1" : "";
        TransportMode mode = microphone ? TransportMode.WIFI : settings.transportMode();
        return openWithTransport(context, host, 5002, settings.pin(), settings.token() + role, mode, 4500, true, opened);
    }

    static Socket open(String host, RelaySettings settings, boolean microphone) throws Exception {
        if (!settings.paired() || !RelaySettings.validHost(host)) throw new IOException("Pair a computer first");
        return openPinned(host, 5002, settings.pin(), settings.token() + (microphone ? " MIC1" : ""), 4000, true, socket -> { });
    }

    static boolean confirmPairing(Context context, String host, int port, String pin, String token,
                                  TransportMode mode, Consumer<Socket> opened) throws Exception {
        try (Socket connection = openWithTransport(context, host, port, pin, token + " PAIR1", mode, 4500, false, opened)) {
            return "OK PAIR1".equals(readLine(connection, 64, 2500));
        }
    }

    static boolean confirmPairing(String host, int port, String pin, String token,
                                  Consumer<Socket> opened) throws Exception {
        try (Socket connection = open(host, port, pin, token, " PAIR1", opened)) {
            return "OK PAIR1".equals(readLine(connection, 64, 2500));
        }
    }

    /** Asks the pinned computer whether it really requested this installation to connect. */
    static boolean confirmConnectRequest(String host, String pin, String token, String installation) throws Exception {
        return confirmConnectRequest(null, host, pin, token, installation, TransportMode.WIFI);
    }

    static boolean confirmConnectRequest(Context context, String host, String pin, String token,
                                         String installation, TransportMode mode) throws Exception {
        if (installation == null || !installation.matches("[a-f0-9]{32}")) return false;
        if (pin == null || !pin.matches("[a-f0-9]{64}") || token == null || !token.matches("[a-f0-9]{64}")) return false;
        try (Socket connection = openWithTransport(context, host, 5002, pin, token + " WANT1 " + installation,
                mode == null ? TransportMode.AUTO : mode, 4500, false, socket -> { })) {
            return "OK WANT1".equals(readLine(connection, 64, 2500));
        }
    }

    /** Read-only pinned-TLS check that the computer is awake, sharing, and has an open listener slot. */
    static boolean probeAvailable(Context context, String host, String expectedPin,
                                  TransportMode mode, int timeoutMs) {
        if (expectedPin == null || !expectedPin.matches("[a-f0-9]{64}")) return false;
        TransportMode resolved = mode == null ? TransportMode.AUTO : mode;
        if (resolved.prefersWifiFirst()) {
            if (resolved.allowsWifi() && probeAvailable(host, expectedPin, timeoutMs)) {
                return true;
            }
            if (!resolved.allowsBluetooth() || !BluetoothRelayTransport.isAvailable(context)) {
                return false;
            }
            try (Socket connection = openPinnedBluetooth(context, expectedPin, "STATUS1", Math.max(4500, timeoutMs), false, false, s -> { })) {
                return checkStatusReply(connection, 1800);
            } catch (Exception ignored) {
                return false;
            }
        }
        if (resolved.allowsBluetooth() && BluetoothRelayTransport.isAvailable(context)) {
            try (Socket connection = openPinnedBluetooth(context, expectedPin, "STATUS1", Math.max(4500, timeoutMs), false, resolved.hasFallback(), s -> { })) {
                if (checkStatusReply(connection, 1800)) return true;
            } catch (Exception ignored) { }
            if (!resolved.allowsWifi()) return false;
        }
        return resolved.allowsWifi() && probeAvailable(host, expectedPin, timeoutMs);
    }

    static boolean probeAvailable(String host, String expectedPin, int timeoutMs) {
        if (!RelaySettings.validHost(host) || !expectedPin.matches("[a-f0-9]{64}")) return false;
        int stageMs = Math.max(900, Math.min(2000, timeoutMs));
        try (Socket connection = openPinned(host, 5002, expectedPin, "STATUS1", stageMs, false, socket -> { })) {
            return checkStatusReply(connection, stageMs);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean checkStatusReply(Socket connection, int timeoutMs) throws IOException {
        String line = readLine(connection, 256, timeoutMs);
        if (!line.startsWith("OK STATUS1 ")) return false;
        String rest = line.substring(11);
        int space = rest.indexOf(' ');
        int count = Integer.parseInt(space < 0 ? rest : rest.substring(0, space));
        return count >= 0 && count < 4;
    }

    static Socket openWithTransport(Context context, String host, int port, String expectedPin, String message,
                                    TransportMode mode, int timeoutMs, boolean streaming,
                                    Consumer<Socket> opened) throws Exception {
        if (expectedPin == null || !expectedPin.matches("[a-f0-9]{64}")) {
            throw new IOException("Invalid computer identity");
        }
        TransportMode resolved = mode == null ? TransportMode.AUTO : mode;
        if (resolved.prefersWifiFirst()) {
            Exception wifiError = null;
            if (resolved.allowsWifi() && RelaySettings.validHost(host)) {
                try {
                    int wifiBudget = resolved.hasFallback() ? Math.min(timeoutMs, 2800) : timeoutMs;
                    return openPinned(host, port, expectedPin, message, wifiBudget, streaming, opened);
                } catch (Exception error) {
                    if (ConnectionHealth.identityRejected(error)) throw error;
                    wifiError = error;
                    if (!resolved.allowsBluetooth()) throw error;
                }
            } else if (!resolved.allowsBluetooth()) {
                throw new IOException("Computer address unavailable");
            }
            if (context != null && BluetoothRelayTransport.isAvailable(context)) {
                return openPinnedBluetooth(context, expectedPin, message,
                        Math.max(8500, timeoutMs), streaming, false, opened);
            }
            if (wifiError != null) throw wifiError;
            throw new IOException(context != null && !BluetoothRelayTransport.hasPermissions(context)
                    ? "Computer Wi-Fi unavailable — allow Nearby devices for BLE fallback"
                    : "Computer unreachable on Wi-Fi and Bluetooth is off");
        }

        Exception btError = null;
        if (resolved.allowsBluetooth() && context != null && BluetoothRelayTransport.isAvailable(context)) {
            try {
                // Give Auto (BLE -> Wi-Fi) the full Bluetooth budget (8.5 s) once the Mac is visible over BLE
                // so transient GATT/L2CAP retries succeed over Bluetooth instead of falling back to Wi-Fi,
                // while still failing fast (~3.6 s) to Wi-Fi if no Mac BLE beacon is nearby.
                return openPinnedBluetooth(context, expectedPin, message,
                        Math.max(8500, timeoutMs),
                        streaming, resolved.hasFallback(), opened);
            } catch (Exception error) {
                if (ConnectionHealth.identityRejected(error)) throw error;
                btError = error;
                if (!resolved.allowsWifi()) throw error;
            }
        } else if (resolved == TransportMode.BLUETOOTH) {
            throw new IOException(context != null && !BluetoothRelayTransport.hasPermissions(context)
                    ? "Allow Nearby devices permission for Bluetooth audio"
                    : "Turn on Bluetooth on both devices");
        }
        if (!RelaySettings.validHost(host)) {
            if (btError != null) throw btError;
            throw new IOException("Computer address unavailable");
        }
        return openPinned(host, port, expectedPin, message, timeoutMs, streaming, opened);
    }

    private static Socket open(String host, int port, String expectedPin, String token, String role,
                               Consumer<Socket> opened) throws Exception {
        if (!RelaySettings.validHost(host) || !expectedPin.matches("[a-f0-9]{64}") || !token.matches("[a-f0-9]{64}"))
            throw new IOException("Invalid pairing credentials");
        return openPinned(host, port, expectedPin, token + role, 4000, false, opened);
    }

    static Socket openPinned(String host, int port, String expectedPin, String message,
                             Consumer<Socket> opened) throws Exception {
        return openPinned(host, port, expectedPin, message, 4000, false, opened);
    }

    static Socket openPinned(String host, int port, String expectedPin, String message, int timeoutMs,
                             Consumer<Socket> opened) throws Exception {
        return openPinned(host, port, expectedPin, message, timeoutMs, false, opened);
    }

    private static Socket openPinnedBluetooth(Context context, String expectedPin, String message, int timeoutMs,
                                              boolean streaming, boolean fastFallbackWhenUnseen, Consumer<Socket> opened) throws Exception {
        Socket raw = BluetoothRelayTransport.open(context, expectedPin, timeoutMs, fastFallbackWhenUnseen, opened);
        try {
            raw.setSoTimeout(Math.max(2500, timeoutMs));
            return wrapPinnedTls(raw, "127.0.0.1", 5002, expectedPin, message, streaming, true);
        } catch (Exception error) {
            try { raw.close(); } catch (IOException ignored) { }
            throw error;
        }
    }

    private static Socket openPinned(String host, int port, String expectedPin, String message, int timeoutMs,
                                     boolean streaming, Consumer<Socket> opened) throws Exception {
        if (!RelaySettings.validHost(host) || !expectedPin.matches("[a-f0-9]{64}"))
            throw new IOException("Invalid computer identity");
        Socket raw = new Socket();
        opened.accept(raw);
        try {
            raw.setTcpNoDelay(true);
            raw.setReceiveBufferSize(65536);
            try { raw.setTrafficClass(0xB8); } catch (SocketException ignored) { } // DSCP EF (WMM Voice/Video)
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
            raw.setSoTimeout(timeoutMs);
            raw.setKeepAlive(true);
            return wrapPinnedTls(raw, host, port, expectedPin, message, streaming, false);
        } catch (Exception e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    private static Socket wrapPinnedTls(Socket raw, String host, int port, String expectedPin,
                                        String message, boolean streaming, boolean bluetooth) throws Exception {
        X509TrustManager pinned = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client certificates unsupported");
            }
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing server identity");
                chain[0].checkValidity();
                try {
                    byte[] digest = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    StringBuilder fingerprint = new StringBuilder();
                    for (byte b : digest) fingerprint.append(String.format(java.util.Locale.US, "%02x", b & 255));
                    if (!MessageDigest.isEqual(fingerprint.toString().getBytes(StandardCharsets.US_ASCII),
                            expectedPin.getBytes(StandardCharsets.US_ASCII)))
                        throw new CertificateException("Computer identity changed. Pair this phone again");
                } catch (NoSuchAlgorithmException e) {
                    throw new CertificateException(e);
                }
            }
        };
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[]{pinned}, null);
        SSLSocket tls = (SSLSocket) sslContext.getSocketFactory().createSocket(raw, host, port, true);
        tls.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
        tls.startHandshake();
        if (streaming) {
            // Allow screen-off Doze timer coalescing without throwing a premature 4s SocketTimeoutException.
            tls.setSoTimeout(STREAM_SO_TIMEOUT_MS);
        }
        tls.getOutputStream().write((message + "\n").getBytes(StandardCharsets.US_ASCII));
        tls.getOutputStream().flush();
        return new PinnedSocket(raw, tls, bluetooth);
    }

    static String readLine(Socket socket, int limit, int timeoutMs) throws IOException {
        InputStream input = socket.getInputStream();
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int i = 0; i < limit; i++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("Computer response timed out");
            socket.setSoTimeout(Math.max(1, (int) (remaining / 1_000_000L)));
            int next = input.read();
            if (next < 0) throw new EOFException("Computer closed the connection");
            if (next == '\n') return line.toString(StandardCharsets.US_ASCII.name());
            if (next < 32 || next > 126) throw new IOException("Invalid computer response");
            line.write(next);
        }
        throw new IOException("Computer response is too long");
    }

    /** Abort the underlying transport descriptor before TLS cleanup, including a stalled TLS writer. */
    private static final class PinnedSocket extends Socket {
        private final Socket raw;
        private final SSLSocket tls;
        final boolean bluetooth;
        PinnedSocket(Socket raw, SSLSocket tls, boolean bluetooth) {
            this.raw = raw;
            this.tls = tls;
            this.bluetooth = bluetooth;
        }
        @Override public InputStream getInputStream() throws IOException { return tls.getInputStream(); }
        @Override public OutputStream getOutputStream() throws IOException { return tls.getOutputStream(); }
        @Override public void setSoTimeout(int timeout) throws SocketException { tls.setSoTimeout(timeout); }
        @Override public boolean isClosed() { return raw.isClosed(); }
        @Override public void close() throws IOException {
            try { raw.close(); } finally { tls.close(); }
        }
    }
}
