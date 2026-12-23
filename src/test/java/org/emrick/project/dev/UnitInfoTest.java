package org.emrick.project.dev;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The receiver's "info" reply, including what a unit without battery calibration prints. */
class UnitInfoTest {
    @Test
    void readsANormalReply() {
        UnitInfo i = UnitInfo.parse("@INFO {\"type\":\"receiver\",\"fw\":\"675be1b\",\"id\":150,\"label\":\"C11L\",\"leds\":50,"
                + "\"battery_v\":3.834,\"battery_pct\":100.0,\"state\":\"idle\"}");
        assertNotNull(i);
        assertEquals(150, i.id);
        assertEquals("C11L", i.label);
        assertEquals(100.0, i.batteryPercent);
    }

    @Test
    void nanBatteryReadsAsUnknownInsteadOfFailing() {
        // Real reply from a unit with no battery calibration (it used to throw and leave Designer's windows stuck)
        UnitInfo i = UnitInfo.parse("@INFO {\"type\":\"receiver\",\"fw\":\"675be1b\",\"fw_date\":\"12-05-2026\",\"fw_update\":\"none\","
                + "\"id\":150,\"label\":\"C11L\",\"position\":\"L\",\"leds\":50,\"token\":1533854252,\"packets\":147,"
                + "\"verification_color\":\"0,255,0\",\"battery_v\":1.544,\"battery_pct\":nan,\"state\":\"idle\",\"debug\":false,"
                + "\"mac\":\"48:CA:43:3E:81:04\"}");
        assertNotNull(i);
        assertEquals(150, i.id);
        assertTrue(Double.isNaN(i.batteryPercent));
        assertEquals(1.544, i.batteryVolts);
        assertTrue(Double.isNaN(UnitInfo.parse("@INFO {\"battery_pct\":-nan}").batteryPercent));
        assertTrue(Double.isNaN(UnitInfo.parse("@INFO {\"battery_pct\":inf}").batteryPercent));
        assertTrue(Double.isNaN(UnitInfo.parse("@INFO {\"battery_pct\":null}").batteryPercent));   // firmware from 2026-12-06
    }

    @Test
    void brokenRepliesReadAsNothing() {
        assertNull(UnitInfo.parse(null));
        assertNull(UnitInfo.parse("Voltage: 3.8"));
        assertNull(UnitInfo.parse("@INFO {\"id\":12"));
        assertNull(UnitInfo.parse("@INFO {\"id\":\"twelve\"}"));
    }
}
