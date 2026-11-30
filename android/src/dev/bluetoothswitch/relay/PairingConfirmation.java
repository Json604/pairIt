package dev.bluetoothswitch.relay;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.net.Socket;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** A short pinned control exchange; never opens playback or takes an audio lease. */
final class PairingConfirmation {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicReference<Socket> connection = new AtomicReference<>();
    private final Consumer<Boolean> completion;
    private volatile String failureMessage = "";
    private final Runnable timeout = () -> finish(false);

    String failureMessage() { return failureMessage; }

    PairingConfirmation(Context context, PairingCode code, RelaySettings.TransportMode mode, Consumer<Boolean> completion) {
        this.completion = completion;
        Context appContext = context == null ? null : context.getApplicationContext();
        main.postDelayed(timeout, 12000);
        Thread worker = new Thread(() -> {
            boolean confirmed = false;
            try {
                confirmed = RelayConnection.confirmPairing(appContext, code.host, 5002, code.pin, code.token, mode, socket -> {
                    connection.set(socket);
                    if (finished.get()) closeConnection();
                });
            } catch (Exception error) {
                if (error.getMessage() != null && !error.getMessage().isEmpty()) {
                    failureMessage = error.getMessage();
                }
            } // Offline/older companions keep the saved pairing.
            final boolean result = confirmed;
            main.post(() -> finish(result));
        }, "pairing-confirmation");
        worker.setDaemon(true); worker.start();
    }

    PairingConfirmation(PairingCode code, Consumer<Boolean> completion) {
        this(null, code, RelaySettings.TransportMode.WIFI, completion);
    }

    private void finish(boolean confirmed) {
        if (!finished.compareAndSet(false, true)) return;
        main.removeCallbacks(timeout); closeConnection(); completion.accept(confirmed);
    }
    void cancel() { finished.set(true); main.removeCallbacksAndMessages(null); closeConnection(); }
    private void closeConnection() {
        Socket socket = connection.getAndSet(null);
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }
}
