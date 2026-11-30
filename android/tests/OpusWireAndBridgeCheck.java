package dev.bluetoothswitch.relay;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/** Verifies BSA2 (0x32415342) Opus wire framing in PcmInbox and multi-reconnect BluetoothRelayBridge lifecycle. */
public final class OpusWireAndBridgeCheck {
    private static void require(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. Verify BSA2 (0x32415342) Opus packet parsing, sequence tracking, and decoder teardown.
        AtomicInteger closedCount = new AtomicInteger();
        PcmInbox inbox = new PcmInbox(() -> new PcmInbox.FrameDecoder() {
            @Override
            public byte[] decode(byte[] payload, int frames) throws IOException {
                require(payload.length == 260 && payload[0] == (byte) 0xFC, "Expected RFC 6716 Opus payload");
                return new byte[frames * 4];
            }
            @Override
            public void close() {
                closedCount.incrementAndGet();
            }
        });

        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        for (int seq = 0; seq < 4; seq++) {
            ByteBuffer header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(0x32415342); // BSA2
            header.putInt(seq == 3 ? 5 : seq); // intentional 2-packet gap before seq 5
            header.putInt(48000);
            header.putShort((short) 960);
            header.putShort((short) 260);
            header.putLong(1_000_000L + seq * 20_000_000L);
            wire.write(header.array());
            byte[] fakeOpus = new byte[260];
            fakeOpus[0] = (byte) 0xFC;
            wire.write(fakeOpus);
        }
        inbox.read(new ByteArrayInputStream(wire.toByteArray()));
        require(inbox.opusActive, "BSA2 activates Opus mode");
        require(inbox.framesReceived == 960 * 4, "Decoded frame count matches 4 x 960");
        require(inbox.sequenceGaps == 2, "Sequence gap counter tracks skipped Opus packets");
        require(closedCount.get() == 1, "Opus decoder closes deterministically when stream ends");
        for (int i = 0; i < 4; i++) {
            PcmInbox.Packet pkt = inbox.next();
            require(pkt != null && pkt.frames == 960 && pkt.pcm.length == 3840, "Queued PCM packet matches decoded stereo frames");
        }

        // 2. Verify 10 consecutive BluetoothRelayBridge open -> bidirectional exchange -> close cycles ("connect again").
        AtomicInteger radioClosed = new AtomicInteger();
        for (int cycle = 0; cycle < 10; cycle++) {
            PipedOutputStream appToRadioOut = new PipedOutputStream();
            PipedInputStream radioReadsFromApp = new PipedInputStream(appToRadioOut, 16384);
            PipedOutputStream radioToAppOut = new PipedOutputStream();
            PipedInputStream appReadsFromRadio = new PipedInputStream(radioToAppOut, 16384);

            BluetoothRelayBridge bridge = new BluetoothRelayBridge(() -> {
                radioClosed.incrementAndGet();
                try { radioReadsFromApp.close(); } catch (IOException ignored) { }
                try { radioToAppOut.close(); } catch (IOException ignored) { }
            });
            bridge.attach(appReadsFromRadio, appToRadioOut);

            byte[] tx = ("PING-BT-" + cycle + "\n").getBytes(StandardCharsets.US_ASCII);
            bridge.getOutputStream().write(tx);
            bridge.getOutputStream().flush();

            byte[] rxOnRadio = new byte[tx.length];
            new DataInputStream(radioReadsFromApp).readFully(rxOnRadio);
            require(java.util.Arrays.equals(tx, rxOnRadio), "Phone -> Mac L2CAP bridge roundtrip #" + cycle);

            byte[] reply = ("OK-BT-" + cycle + "\n").getBytes(StandardCharsets.US_ASCII);
            radioToAppOut.write(reply);
            radioToAppOut.flush();

            byte[] rxOnApp = new byte[reply.length];
            new DataInputStream(bridge.getInputStream()).readFully(rxOnApp);
            require(java.util.Arrays.equals(reply, rxOnApp), "Mac -> Phone L2CAP bridge roundtrip #" + cycle);

            bridge.close();
        }
        require(radioClosed.get() == 10, "Every Bluetooth session closed its underlying GATT+L2CAP handle exactly once");

        // 3. Verify deterministic cross-platform BLE wake UUID matches mac/BluetoothServer.swift byte-for-byte.
        String pin = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String token = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        String inst = "abcdef0123456789abcdef0123456789";
        String wakeUuid = BleWakeUuid.forComputer(pin.toUpperCase(java.util.Locale.US), token, inst).toString();
        require("a09e1162-ae7b-4b2f-a198-01da5addd08b".equals(wakeUuid), "Unexpected BLE wake UUID: " + wakeUuid);
        require(!wakeUuid.equals(BleWakeUuid.forComputer(pin, token, "00000000000000000000000000000000").toString()),
                "Different installation IDs must produce distinct BLE wake UUIDs");

        System.out.println("PASS: BSA2 Opus framing, BLE wake UUID vector, and 10x consecutive Bluetooth bridge reconnect cycles");
    }
}
