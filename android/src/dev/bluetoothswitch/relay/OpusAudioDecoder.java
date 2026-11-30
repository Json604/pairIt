package dev.bluetoothswitch.relay;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Decodes 48 kHz stereo RFC 6716 Opus frames (BSA2 / 0x32415342) into 16-bit signed LE PCM
 * using Android's standard platform Opus decoder (c2.android.opus.decoder, API 29+).
 */
final class OpusAudioDecoder implements PcmInbox.FrameDecoder {
    private static final String TAG = "AudioRelayLab";
    private static final int SAMPLE_RATE = 48_000;
    private static final int CHANNELS = 2;
    private MediaCodec codec;
    private boolean outputFloat;
    private long presentationUs;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private final ByteArrayOutputStream pcmOut = new ByteArrayOutputStream(4096);

    OpusAudioDecoder() { }

    private void ensureStarted() throws IOException {
        if (codec != null) return;
        MediaCodec instance = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        try {
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, CHANNELS);
            // RFC 7845 19-byte OpusHead header (csd-0), 0 ns codec delay (csd-1), 80 ms seek pre-roll (csd-2).
            ByteBuffer csd0 = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
            csd0.put(new byte[]{'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'});
            csd0.put((byte) 1); // version
            csd0.put((byte) CHANNELS);
            csd0.putShort((short) 0); // pre-skip = 0 so every frame's PCM is delivered
            csd0.putInt(SAMPLE_RATE);
            csd0.putShort((short) 0); // output gain
            csd0.put((byte) 0); // channel mapping family 0 (L/R stereo)
            csd0.flip();

            ByteBuffer csd1 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0L);
            csd1.flip();
            ByteBuffer csd2 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000L);
            csd2.flip();

            format.setByteBuffer("csd-0", csd0);
            format.setByteBuffer("csd-1", csd1);
            format.setByteBuffer("csd-2", csd2);
            if (Build.VERSION.SDK_INT >= 29) {
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            }
            instance.configure(format, null, null, 0);
            instance.start();
            codec = instance;
        } catch (RuntimeException error) {
            try { instance.release(); } catch (RuntimeException ignored) { }
            throw new IOException("Opus decoder unavailable", error);
        }
    }

    @Override
    public byte[] decode(byte[] payload, int frames) throws IOException {
        ensureStarted();
        pcmOut.reset();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                int inIndex = dequeueInputWithDrain();
                if (inIndex < 0) {
                    if (attempt == 0) {
                        Log.w(TAG, "Opus decoder input stalled; recreating decoder locally");
                        close();
                        ensureStarted();
                        continue;
                    }
                    Log.w(TAG, "Opus decoder still busy after reset; dropping 1 frame");
                    return new byte[0];
                }
                ByteBuffer inBuf = codec.getInputBuffer(inIndex);
                if (inBuf == null) {
                    if (attempt == 0) {
                        close();
                        ensureStarted();
                        continue;
                    }
                    return new byte[0];
                }
                inBuf.clear();
                inBuf.put(payload);
                long durationUs = Math.max(2_500L, frames * 1_000_000L / SAMPLE_RATE);
                codec.queueInputBuffer(inIndex, 0, payload.length, presentationUs, 0);
                presentationUs += durationUs;

                drainOutput(10_000);
                return pcmOut.toByteArray();
            } catch (IllegalStateException error) {
                Log.w(TAG, "Opus decoder reset after transient MediaCodec state error", error);
                close();
                if (attempt == 0) {
                    ensureStarted();
                    pcmOut.reset();
                    continue;
                }
                return new byte[0];
            }
        }
        return new byte[0];
    }

    /**
     * Tolerates brief media.swcodec scheduling spikes (e.g., screen unlock / Doze exit)
     * by alternating output drains and input waits up to ~300 ms instead of aborting the transport.
     */
    private int dequeueInputWithDrain() {
        for (int i = 0; i < 10; i++) {
            int inIndex = codec.dequeueInputBuffer(i == 0 ? 15_000 : 20_000);
            if (inIndex >= 0) return inIndex;
            drainOutput(10_000);
        }
        return -1;
    }

    private void drainOutput(long firstTimeoutUs) {
        long timeout = firstTimeoutUs;
        while (true) {
            int outIndex = codec.dequeueOutputBuffer(bufferInfo, timeout);
            timeout = 0;
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat outFormat = codec.getOutputFormat();
                if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    outputFloat = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT;
                }
            } else if (outIndex >= 0) {
                try {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset);
                        outBuf.limit(bufferInfo.offset + bufferInfo.size);
                        if (outputFloat) {
                            outBuf.order(ByteOrder.nativeOrder());
                            int sampleCount = bufferInfo.size / 4;
                            byte[] converted = new byte[sampleCount * 2];
                            ByteBuffer le = ByteBuffer.wrap(converted).order(ByteOrder.LITTLE_ENDIAN);
                            for (int i = 0; i < sampleCount; i++) {
                                float f = outBuf.getFloat();
                                if (Float.isNaN(f)) f = 0f;
                                else if (f > 1f) f = 1f;
                                else if (f < -1f) f = -1f;
                                le.putShort((short) Math.round(f * 32767f));
                            }
                            pcmOut.write(converted, 0, converted.length);
                        } else {
                            byte[] chunk = new byte[bufferInfo.size];
                            outBuf.get(chunk);
                            pcmOut.write(chunk, 0, chunk.length);
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(outIndex, false);
                }
            } else {
                break;
            }
        }
    }

    @Override
    public void close() {
        MediaCodec current = codec;
        codec = null;
        if (current != null) {
            try { current.stop(); } catch (RuntimeException ignored) { }
            try { current.release(); } catch (RuntimeException ignored) { }
        }
    }
}
