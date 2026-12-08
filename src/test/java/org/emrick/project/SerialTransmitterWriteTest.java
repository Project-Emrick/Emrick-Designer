package org.emrick.project;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Writing a broadcast to the transmitter. Before, a port that kept taking 0 bytes (the transmitter stopped
 * reading USB) made the write loop forever, and every later resend waited behind it without going out.
 */
class SerialTransmitterWriteTest {

    @Test
    void writesEverythingInPieces() {
        byte[] data = new byte[100];
        int[] calls = {0};
        int n = SerialTransmitter.writeFully((d, count, off) -> {
            calls[0]++;
            return Math.min(count, 30);
        }, data, 1000, System::currentTimeMillis);
        assertEquals(100, n);
        assertEquals(4, calls[0]);
    }

    @Test
    void aFailedWriteFails() {
        assertEquals(-1, SerialTransmitter.writeFully((d, count, off) -> -1, new byte[10], 1000, System::currentTimeMillis));
    }

    @Test
    void aPortThatStopsTakingBytesGivesUpInsteadOfLoopingForever() {
        AtomicLong now = new AtomicLong();
        int n = SerialTransmitter.writeFully((d, count, off) -> {
            now.addAndGet(500);       // each call: half a second passes
            return off == 0 ? 4 : 0;  // 4 bytes go out, then nothing
        }, new byte[10], 3000, now::get);
        assertEquals(-1, n);
        assertEquals(500 + 3000, now.get(), "gave up 3 s after the last byte went out");
    }

    @Test
    void aSlowPortThatKeepsGoingIsNotCutOff() {
        AtomicLong now = new AtomicLong();
        int n = SerialTransmitter.writeFully((d, count, off) -> {
            now.addAndGet(2000);                     // 2 s between bytes: slow, but under the 3 s limit
            return now.get() % 4000 == 0 ? 1 : 0;
        }, new byte[5], 3000, now::get);
        assertEquals(5, n);
    }
}
