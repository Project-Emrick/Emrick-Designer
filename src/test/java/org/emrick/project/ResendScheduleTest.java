package org.emrick.project;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResendScheduleTest {
    @Test
    void theIntervalIs30Seconds() {
        assertEquals(30_000, ResendSchedule.RESEND_INTERVAL_MS);
    }

    @Test
    void dueBeforeAnyBroadcast() {
        assertTrue(new ResendSchedule().resendDue(0));
    }

    @Test
    void theFirstBroadcastStartsTheClock() {
        ResendSchedule s = new ResendSchedule();
        s.broadcastSent(1_000_000);

        // Designer's 10 s timer checks: no resend until more than 30 s after the first broadcast
        assertFalse(s.resendDue(1_010_000));
        assertFalse(s.resendDue(1_020_000));
        assertFalse(s.resendDue(1_030_000));
        assertTrue(s.resendDue(1_030_001));
    }

    @Test
    void eachResendRestartsTheClock() {
        ResendSchedule s = new ResendSchedule();
        s.broadcastSent(0);
        assertTrue(s.resendDue(35_000));
        s.broadcastSent(35_000);
        assertFalse(s.resendDue(65_000));
        assertTrue(s.resendDue(65_001));
    }

    @Test
    void aCustomIntervalIsUsed() {
        ResendSchedule s = new ResendSchedule(20_000);
        s.broadcastSent(0);
        assertFalse(s.resendDue(20_000));
        assertTrue(s.resendDue(20_001));
    }
}
