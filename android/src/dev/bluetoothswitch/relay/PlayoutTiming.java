package dev.bluetoothswitch.relay;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.concurrent.locks.LockSupport;

/** One clock anchor per playback epoch. Network jitter never moves its deadlines. */
final class PlayoutTiming {
    static final int CUSHION_MS = 320;
    static final int CANCELLED = 0, READY = 1, TOO_LATE = 2;
    private long clockOffset = Long.MIN_VALUE;
    private long lastCorrection;
    private double filteredError;
    private double submissionTarget = Double.NaN;
    private int sustainedDriftCount;
    private final int cushionMs;
    private final LongSupplier clock;
    int recoveries;
    long latePackets;
    PlayoutTiming() { this(CUSHION_MS); }
    PlayoutTiming(int cushionMs) { this(cushionMs, System::nanoTime); }
    PlayoutTiming(int cushionMs, LongSupplier clock) { this.cushionMs = cushionMs; this.clock = clock; }

    void reset() { clockOffset = Long.MIN_VALUE; lastCorrection = 0; filteredError = 0; submissionTarget = Double.NaN; sustainedDriftCount = 0; }

    int start(PcmInbox inbox, PcmInbox.Packet packet, boolean shared, BooleanSupplier active) {
        clockOffset = inbox.clockOffset();
        long deadline = packet.capturedAt + clockOffset + cushionMs * 1_000_000L;
        // Only startup waits on a timer. Once primed, AudioTrack drives the clock.
        while (active.getAsBoolean()) {
            long remaining = deadline - clock.getAsLong();
            if (remaining < -(shared ? 10_000_000L : 100_000_000L)) { latePackets++; reset(); return TOO_LATE; }
            if (remaining <= 0) return READY;
            LockSupport.parkNanos(Math.min(remaining, 5_000_000L));
            if (Thread.currentThread().isInterrupted()) return CANCELLED;
        }
        return CANCELLED;
    }

    double submissionErrorMillis(PcmInbox.Packet packet) {
        return (clock.getAsLong() - packet.capturedAt - clockOffset) / 1e6 - cushionMs;
    }

    boolean correctionDue() { return clock.getAsLong() - lastCorrection >= 1_500_000_000L; }

    boolean needsReanchor() { return sustainedDriftCount >= 3; }

    int correctedPresentationRate(double measuredMs, int targetMs, int rate) {
        long now = clock.getAsLong();
        if (!Double.isFinite(measuredMs) || now - lastCorrection < 2_000_000_000L) return 0;
        lastCorrection = now;
        filteredError = filteredError * 0.8 + (measuredMs - targetMs) * 0.2;
        return (int)Math.round(rate * (1 + PresentationTiming.rateCorrection(filteredError)));
    }

    /**
     * Smooth solo A/V sync servo against the locked presentation latency sent to the computer's video player.
     * Uses up to ±0.5% pitch-imperceptible rate adjustment so Wi-Fi micro-stalls and crystal skew converge
     * back to 0 ms drift without audible audio drops.
     */
    int correctedSoloRate(double measuredPresentationMs, int targetPresentationMs, int rate) {
        long now = clock.getAsLong();
        if (!Double.isFinite(measuredPresentationMs) || targetPresentationMs <= 0 || now - lastCorrection < 1_500_000_000L) return 0;
        lastCorrection = now;
        double error = measuredPresentationMs - targetPresentationMs;
        filteredError = filteredError * 0.65 + error * 0.35;
        if (Math.abs(filteredError) > 120.0) sustainedDriftCount++;
        else sustainedDriftCount = 0;
        double correction = Math.abs(filteredError) < 2.0 ? 0.0 : Math.max(-0.005, Math.min(0.005, filteredError / 10000.0));
        return (int)Math.round(rate * (1.0 + correction));
    }

    // Bounded, slow correction for independent source/output crystal clocks.
    // Never speed through a network stall or repeatedly flush small jitter.
    int correctedRate(PcmInbox.Packet packet) {
        return correctedRate(clockOffset, packet);
    }

    int correctedRate(PcmInbox inbox, PcmInbox.Packet packet) {
        return correctedRate(inbox.clockOffset(), packet);
    }

    private int correctedRate(long offset, PcmInbox.Packet packet) {
        long now = clock.getAsLong();
        if (now - lastCorrection < 2_000_000_000L) return 0;
        lastCorrection = now;
        double age = (now - packet.capturedAt - offset) / 1e6 - cushionMs;
        if (Double.isNaN(submissionTarget)) submissionTarget = age;
        double error = age - submissionTarget;
        filteredError = filteredError * 0.8 + error * 0.2;
        double correction = Math.abs(filteredError) < 3 ? 0 : Math.max(-0.003, Math.min(0.003, filteredError / 15000));
        return (int)Math.round(packet.rate * (1 + correction));
    }
}
