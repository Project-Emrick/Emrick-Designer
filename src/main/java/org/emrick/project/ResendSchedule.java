package org.emrick.project;

/**
 * When Wi-Fi programming sends the programming packet again (D3).
 * <p>
 * One programming attempt on a unit can take about 35 s (up to 9.5 s staggered start, up to 20 s
 * to join the Wi-Fi, then the download), so a resend every 20 s landed in the middle of attempts.
 * Resends now come at most every {@link #RESEND_INTERVAL_MS}, timed from the last broadcast,
 * including the first one (before, the clock started when Designer opened, so the first resend
 * came at the first check, about 10 s after the start).
 */
public final class ResendSchedule {
    /** Minimum time between two programming broadcasts. */
    public static final long RESEND_INTERVAL_MS = 45_000;

    private final long intervalMs;
    private long lastBroadcastMs;
    private boolean broadcastSent;

    public ResendSchedule() {
        this(RESEND_INTERVAL_MS);
    }

    public ResendSchedule(long intervalMs) {
        this.intervalMs = intervalMs;
    }

    /** Call after every broadcast, the first one included. */
    public synchronized void broadcastSent(long nowMs) {
        lastBroadcastMs = nowMs;
        broadcastSent = true;
    }

    /** True if a broadcast should go out now: none has yet, or the last was more than the interval ago. */
    public synchronized boolean resendDue(long nowMs) {
        return !broadcastSent || nowMs - lastBroadcastMs > intervalMs;
    }
}
