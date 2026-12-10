package dev.bluetoothswitch.relay;

import java.io.*;
import java.nio.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Network reception must keep draining while Android initializes or blocks in AudioTrack. */
final class PcmInbox {
    interface FrameDecoder extends Closeable {
        byte[] decode(byte[] payload, int frames) throws IOException;
        @Override default void close() throws IOException { }
    }

    static final class GroupFull extends IOException { GroupFull() { super("Listening group is full"); } }
    static final class Packet {
        final int rate, frames;
        final byte[] pcm;
        final long capturedAt, receivedAt = System.nanoTime(), sequence;
        Packet(int rate, int frames, long capturedAt, long sequence, byte[] pcm) {
            this.rate = rate; this.frames = frames; this.capturedAt = capturedAt; this.sequence = sequence; this.pcm = pcm;
        }
    }

    // About 1.4 seconds at 256 frames (5.1 seconds at 960-frame Opus). A ceiling, never a prefill target.
    private final ArrayBlockingQueue<Packet> queue = new ArrayBlockingQueue<>(256);
    private final Supplier<FrameDecoder> opusDecoderFactory;
    private volatile IOException failure;
    volatile boolean opusActive;
    java.util.function.IntConsumer onControlStatus, onDesktopRequest, onComputerVolume, onVolumeSet, onPlayerState;
    Runnable onHeartbeat;
    volatile long framesReceived, sequenceGaps, discarded;
    private volatile long bestClockOffset = Long.MAX_VALUE;
    private volatile long synchronizedOffset;
    private volatile long bestRoundTrip = Long.MAX_VALUE;
    private volatile long previousBestRoundTrip = Long.MAX_VALUE;
    volatile int clockSamples;
    volatile int presentationTargetMs, presentationListeners, presentationCapable;
    private volatile long clockWindow;
    private volatile int windowSamples;

    PcmInbox() { this(null); }
    PcmInbox(Supplier<FrameDecoder> opusDecoderFactory) { this.opusDecoderFactory = opusDecoderFactory; }

    private void clockSample(long sent, long server, long received) {
        if (sent < 0 || server < 0) return;
        long roundTrip = received - sent;
        if (roundTrip < 0 || roundTrip > 1_000_000_000L) return;
        if (received - clockWindow > 30_000_000_000L) {
            if (bestRoundTrip != Long.MAX_VALUE) previousBestRoundTrip = bestRoundTrip;
            bestRoundTrip = Long.MAX_VALUE;
            windowSamples = 0;
            clockWindow = received;
        }
        windowSamples++;
        boolean acceptAfterRollover = previousBestRoundTrip == Long.MAX_VALUE
                || roundTrip <= previousBestRoundTrip + 12_000_000L
                || windowSamples >= 5;
        if (roundTrip < bestRoundTrip && acceptAfterRollover) {
            bestRoundTrip = roundTrip;
            synchronizedOffset = sent + roundTrip / 2 - server;
        }
        clockSamples++;
    }
    long clockOffset() { return clockSamples > 0 ? synchronizedOffset : bestClockOffset; }
    double clockRoundTripMillis() { return clockSamples > 0 ? bestRoundTrip / 1e6 : -1; }

    void read(InputStream stream) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        DataInputStream input = new DataInputStream(new BufferedInputStream(stream, 16384));
        long previous = -1;
        int streamMagic = 0;
        byte[] header = new byte[24];
        ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        FrameDecoder opusDecoder = null;
        try {
            while (true) {
                input.readFully(header);
                h.clear();
                int magic = h.getInt();
                if (magic == 0x34435342) {
                    int target = h.getInt();
                    if (target < 0 || target > 2000) throw new IOException("Invalid presentation target");
                    int listeners = h.getInt(), capable = h.getInt();
                    if (listeners < 0 || listeners > 4 || capable < 0 || capable > listeners) throw new IOException("Invalid presentation group");
                    presentationListeners = listeners; presentationCapable = capable;
                    presentationTargetMs = target; continue;
                }
                if (magic == 0x31455342 && h.getInt() == 1) throw new GroupFull();
                if (magic == 0x33435342) {
                    int volume = h.getInt();
                    // 0x20000 is sent only to STATS VOLUME2 phones: the computer no longer attenuates them.
                    if ((volume & ~0x303FF) != 0 || (volume & 0x3FF) > 1000) throw new IOException("Invalid computer volume");
                    if (onComputerVolume != null) onComputerVolume.accept(volume);
                    continue;
                }
                if (magic == 0x36435342) {
                    // Sent only after STATS PLAYER1: bit 0 means the computer is producing sound.
                    int playing = h.getInt();
                    if ((playing & ~1) != 0) throw new IOException("Invalid player state");
                    if (onPlayerState != null) onPlayerState.accept(playing);
                    continue;
                }
                if (magic == 0x35435342) {
                    // Sent only after this phone advertises STATS VOLUME2: set the phone's own media volume.
                    int level = h.getInt();
                    if (level < 0 || level > 1000) throw new IOException("Invalid phone volume request");
                    if (onVolumeSet != null) onVolumeSet.accept(level);
                    continue;
                }
                if (magic == 0x32435342) {
                    int command = h.getInt();
                    if (onDesktopRequest != null) onDesktopRequest.accept(command);
                    continue;
                }
                if (magic == 0x31435342) {
                    int controlStatus = h.getInt(); long sent = h.getLong(), server = h.getLong();
                    if (onHeartbeat != null) onHeartbeat.run();
                    if (onControlStatus != null) onControlStatus.accept(controlStatus);
                    clockSample(sent, server, System.nanoTime()); continue;
                }
                if (magic == 0x32415342) {
                    // BSA2: 48 kHz stereo Opus packet (sent only when phone advertised STATS OPUS1).
                    long sequence = Integer.toUnsignedLong(h.getInt());
                    int rate = h.getInt();
                    int expectedFrames = Short.toUnsignedInt(h.getShort());
                    int payloadBytes = Short.toUnsignedInt(h.getShort());
                    long capturedAt = h.getLong();
                    if (rate != 48000 || expectedFrames < 120 || expectedFrames > 2880
                            || payloadBytes < 1 || payloadBytes > 1500 || capturedAt < 0) {
                        throw new IOException("Unsupported Opus packet format");
                    }
                    byte[] payload = new byte[payloadBytes];
                    input.readFully(payload);
                    if (onHeartbeat != null) onHeartbeat.run();
                    if (opusDecoder == null) {
                        if (opusDecoderFactory == null) throw new IOException("Opus decoder unavailable");
                        opusDecoder = opusDecoderFactory.get();
                    }
                    opusActive = true;
                    if (streamMagic != magic) { previous = -1; streamMagic = magic; }
                    if (previous >= 0) sequenceGaps += (sequence - previous - 1) & 0xffffffffL;
                    previous = sequence;
                    byte[] pcm = opusDecoder.decode(payload, expectedFrames);
                    int actualFrames = pcm.length / 4;
                    if (actualFrames <= 0) continue;
                    framesReceived += actualFrames;
                    Packet packet = new Packet(rate, actualFrames, capturedAt, sequence, pcm);
                    bestClockOffset = Math.min(bestClockOffset, packet.receivedAt - capturedAt);
                    if (!queue.offer(packet)) {
                        if (queue.poll() != null) discarded++;
                        queue.offer(packet);
                    }
                    continue;
                }
                if (magic != 0x31415342) throw new IOException("Bad stream header");
                long sequence = Integer.toUnsignedLong(h.getInt());
                int rate = h.getInt(), frames = h.getInt();
                long capturedAt = h.getLong();
                if (frames == 0 && capturedAt == 0 && rate == 48000) {
                    if (onHeartbeat != null) onHeartbeat.run();
                    continue; // Idle sender heartbeat.
                }
                if ((rate != 48000 && rate != 44100) || frames < 1 || frames > 8192 || capturedAt < 0)
                    throw new IOException("Unsupported packet format");
                byte[] pcm = new byte[frames * 4];
                input.readFully(pcm);
                if (onHeartbeat != null) onHeartbeat.run();
                opusActive = false;
                if (streamMagic != magic) { previous = -1; streamMagic = magic; }
                if (previous >= 0) sequenceGaps += (sequence - previous - 1) & 0xffffffffL;
                previous = sequence; framesReceived += frames;
                Packet packet = new Packet(rate, frames, capturedAt, sequence, pcm);
                bestClockOffset = Math.min(bestClockOffset, packet.receivedAt - capturedAt);
                if (!queue.offer(packet)) {
                    if (queue.poll() != null) discarded++;
                    queue.offer(packet);
                }
            }
        } catch (IOException e) {
            failure = e;
        } finally {
            if (opusDecoder != null) {
                try { opusDecoder.close(); } catch (IOException ignored) { }
            }
        }
    }
    Packet next() throws IOException, InterruptedException {
        Packet packet = queue.poll(100, TimeUnit.MILLISECONDS);
        if (packet == null && failure != null) throw failure;
        return packet;
    }
    void clear() { discarded += queue.size(); queue.clear(); }

    /** Drops packets queued far past their playout deadline after a network burst so A/V sync recovers cleanly. */
    int dropStale(long nowNs, long clockOffset, long maxAgeNs) {
        int dropped = 0;
        while (queue.size() > 2) {
            Packet head = queue.peek();
            if (head == null || nowNs - head.capturedAt - clockOffset <= maxAgeNs) break;
            if (queue.poll() != null) { discarded++; dropped++; }
        }
        return dropped;
    }

    // Clocks are not synchronized: only variation above the session's best arrival
    // is observable here. Includes relative clock drift; never label it one-way latency.
    double arrivalVariationMillis(Packet packet) {
        return Math.max(0, packet.receivedAt - packet.capturedAt - bestClockOffset) / 1e6;
    }

    long bestClockOffset() { return bestClockOffset; }
    int queuedPackets() { return queue.size(); }
}
