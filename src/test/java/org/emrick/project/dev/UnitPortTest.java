package org.emrick.project.dev;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The board-type probe's reading of what a unit printed (real captures from units on the bench). */
class UnitPortTest {
    @Test
    void loneReplies() {
        assertEquals(UnitPort.RECEIVER, UnitPort.classify("r"));
        assertEquals(UnitPort.TRANSMITTER, UnitPort.classify("t"));
        assertEquals(UnitPort.UNKNOWN, UnitPort.classify(""));
    }

    @Test
    void receiverWhoseReplySharesTheReadWithErrors() {
        // A unit whose file system won't mount: the 'r' arrives on the same read as an error line
        assertEquals(UnitPort.RECEIVER, UnitPort.classify("5led! Error: -1\r\nr"));
    }

    @Test
    void receiverRecognisedByItsBootText() {
        assertEquals(UnitPort.RECEIVER, UnitPort.classify("\n\n\nrEmrick Receiver firmware 675be1b (12-05-2026)\r\n"));
        assertEquals(UnitPort.RECEIVER, UnitPort.classify("Battery Calibration while ON: maxVoltage: -nan"));
        assertEquals(UnitPort.RECEIVER, UnitPort.classify("Light Boards:\r\nempty\r\n"));
    }

    @Test
    void lettersInsideWordsDontCount() {
        assertEquals(UnitPort.UNKNOWN, UnitPort.classify("open(): File system is not mounted"));
        assertEquals(UnitPort.UNKNOWN, UnitPort.classify("Transmission codes: "));
    }
}
