package org.emrick.project;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResendScheduleTest {
    @Test
    void theIntervalIs45Seconds() {
        assertEquals(45_000, ResendSchedule.RESEND_INTERVAL_MS);
    }

    @Test
    void dueBeforeAnyBroadcast() {
        assertTrue(new ResendSchedule().resendDue(0));
    }

    @Test
    void theFirstBroadcastStartsTheClock() {
        ResendSchedule s = new ResendSchedule();
        s.broadcastSent(1_000_000);

        // Designer's 10 s timer checks: no resend until more than 45 s after the first broadcast
        assertFalse(s.resendDue(1_010_000));
        assertFalse(s.resendDue(1_040_000));
        assertFalse(s.resendDue(1_045_000));
        assertTrue(s.resendDue(1_045_001));
    }

    @Test
    void eachResendRestartsTheClock() {
        ResendSchedule s = new ResendSchedule();
        s.broadcastSent(0);
        assertTrue(s.resendDue(50_000));
        s.broadcastSent(50_000);
        assertFalse(s.resendDue(90_000));
        assertTrue(s.resendDue(95_001));
    }

    @Test
    void aCustomIntervalIsUsed() {
        ResendSchedule s = new ResendSchedule(20_000);
        s.broadcastSent(0);
        assertFalse(s.resendDue(20_000));
        assertTrue(s.resendDue(20_001));
    }
}
