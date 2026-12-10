package dev.bluetoothswitch.relay;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Provides a real kernel Socket file descriptor for Android's TLS provider while pumping
 * encrypted TLS records over a BLE L2CAP Connection-Oriented Channel.
 */
final class BluetoothRelayBridge extends Socket {
    interface RadioSession extends Closeable {
        void requestRssi();
        int latestRssi();
    }

    private final Closeable radioSession;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Socket peer;

    BluetoothRelayBridge(Closeable radioSession) {
        this.radioSession = radioSession;
    }

    void requestRssi() {
        if (!closed.get() && radioSession instanceof RadioSession) {
            ((RadioSession) radioSession).requestRssi();
        }
    }

    int latestRssi() {
        if (!closed.get() && radioSession instanceof RadioSession) {
            return ((RadioSession) radioSession).latestRssi();
        }
        return Integer.MIN_VALUE;
    }

    void attach(InputStream radioInput, OutputStream radioOutput) throws IOException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket listener = new ServerSocket(0, 1, loopback)) {
            listener.setSoTimeout(2500);
            connect(new InetSocketAddress(loopback, listener.getLocalPort()), 2500);
            peer = listener.accept();
            if (!peer.getRemoteSocketAddress().equals(getLocalSocketAddress()) || closed.get()) {
                throw new IOException("Bluetooth loopback bridge cancelled");
            }
            setTcpNoDelay(true);
            peer.setTcpNoDelay(true);
            pump(peer.getInputStream(), radioOutput, false, "relay-bt-tx");
            pump(radioInput, peer.getOutputStream(), true, "relay-bt-rx");
        } catch (IOException error) {
            closeQuietly(peer);
            throw error;
        }
    }

    private void pump(InputStream input, OutputStream output, boolean fromRadio, String name) {
        Thread worker = new Thread(() -> {
            try {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    output.flush();
                }
            } catch (IOException ignored) { }
            if (fromRadio) {
                Socket localPeer = peer;
                if (localPeer != null) {
                    try { localPeer.shutdownOutput(); } catch (IOException ignored) { }
                }
            } else {
                closeQuietly(this);
            }
        }, name);
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        try {
            super.close();
        } finally {
            closeQuietly(peer);
            closeQuietly(radioSession);
        }
    }

    private static void closeQuietly(Closeable resource) {
        if (resource != null) {
            try { resource.close(); } catch (IOException ignored) { }
        }
    }
}
