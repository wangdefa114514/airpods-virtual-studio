package com.airpodsvirtualstudio;

import android.os.ParcelFileDescriptor;

interface ILoopbackService {
    /**
     * Registers a pure ROUTE_FLAG_LOOP_BACK AudioPolicy (excluding excludeUid so our own AudioTrack
     * renders normally without feedback) and streams 48 kHz stereo float32 PCM into writePipe.
     * Returns "OK" on success, or an error description string on failure.
     */
    String startLoopback(in ParcelFileDescriptor writePipe, int excludeUid, int sampleRate);

    /** Stops AudioRecord and unregisters AudioPolicy cleanly so Spotify returns to normal output. */
    void stopLoopback();

    /** Returns true if loopback capture is actively running. */
    boolean isRunning();

    /** Terminates the Shizuku UserService cleanly. */
    void destroy();
}
