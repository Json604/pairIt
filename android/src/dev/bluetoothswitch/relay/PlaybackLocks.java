package dev.bluetoothswitch.relay;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;

final class PlaybackLocks {
    private final PowerManager.WakeLock cpu;
    private final WifiManager.WifiLock wifiLowLatency;
    private final WifiManager.WifiLock wifiHighPerf;
    private final WifiManager.MulticastLock multicast;

    @SuppressWarnings("deprecation")
    PlaybackLocks(Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioRelay:playback");
        cpu.setReferenceCounted(false);

        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        wifiLowLatency = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "AudioRelay:stream");
        wifiLowLatency.setReferenceCounted(false);
        // WIFI_MODE_FULL_LOW_LATENCY is disabled by Android as soon as the screen turns off;
        // WIFI_MODE_FULL_HIGH_PERF keeps Wi-Fi out of 200 ms DTIM power-save during screen-off playback.
        wifiHighPerf = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AudioRelay:screenoff");
        wifiHighPerf.setReferenceCounted(false);
        multicast = wm.createMulticastLock("AudioRelay:mdns");
        multicast.setReferenceCounted(false);
    }

    void acquire(boolean network) {
        cpu.acquire(120_000L); // Renew while actually playing; never retain an unbounded CPU lock.
        if (multicast.isHeld()) {
            try { multicast.release(); } catch (RuntimeException ignored) { }
        }
        if (network) {
            if (!wifiLowLatency.isHeld()) wifiLowLatency.acquire();
            if (!wifiHighPerf.isHeld()) wifiHighPerf.acquire();
        } else {
            if (wifiLowLatency.isHeld()) wifiLowLatency.release();
            if (wifiHighPerf.isHeld()) wifiHighPerf.release();
        }
    }

    /** Short bounded wake window so screen-off Bluetooth wake probes can run mDNS/TLS without Doze drops. */
    void probeWindow(boolean needNetwork) {
        cpu.acquire(8_000L);
        if (needNetwork) {
            if (!wifiHighPerf.isHeld()) wifiHighPerf.acquire();
            if (!multicast.isHeld()) {
                try { multicast.acquire(); } catch (RuntimeException ignored) { }
            }
        }
    }

    void releaseMulticast() {
        if (multicast.isHeld()) {
            try { multicast.release(); } catch (RuntimeException ignored) { }
        }
    }

    void reconnectWindow() {
        cpu.acquire(10_000L);
    }

    void release() {
        if (cpu.isHeld()) cpu.release();
        if (wifiLowLatency.isHeld()) wifiLowLatency.release();
        if (wifiHighPerf.isHeld()) wifiHighPerf.release();
        if (multicast.isHeld()) {
            try { multicast.release(); } catch (RuntimeException ignored) { }
        }
    }
}
