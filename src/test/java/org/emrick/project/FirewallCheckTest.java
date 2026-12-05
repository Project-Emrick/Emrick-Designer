package org.emrick.project;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FirewallCheckTest {
    private static final String JAVA = "C:\\Program Files\\Java\\bin\\java.exe";

    private static final String NETSH = String.join("\r\n",
            "",
            "Rule Name:                            Emrick Designer 9000",
            "----------------------------------------------------------------------",
            "Enabled:                              Yes",
            "Direction:                            In",
            "Profiles:                             Domain,Private,Public",
            "LocalIP:                              Any",
            "Protocol:                             TCP",
            "LocalPort:                            9000",
            "RemotePort:                           Any",
            "Action:                               Allow",
            "",
            "Rule Name:                            Some game",
            "----------------------------------------------------------------------",
            "Enabled:                              Yes",
            "Direction:                            In",
            "Program:                              C:\\Games\\game.exe",
            "Protocol:                             TCP",
            "LocalPort:                            Any",
            "Action:                               Allow",
            "",
            "Rule Name:                            Blocked thing",
            "----------------------------------------------------------------------",
            "Enabled:                              Yes",
            "Direction:                            In",
            "Protocol:                             TCP",
            "LocalPort:                            8080",
            "Action:                               Block",
            "",
            "Rule Name:                            Old rule",
            "----------------------------------------------------------------------",
            "Enabled:                              No",
            "Direction:                            In",
            "Protocol:                             TCP",
            "LocalPort:                            7000-7010",
            "Action:                               Allow",
            "Ok.",
            "");

    @Test
    void parsesNetshRules() {
        List<Map<String, String>> rules = FirewallCheck.parseRules(NETSH);
        assertEquals(4, rules.size());
        assertEquals("Emrick Designer 9000", rules.get(0).get("Rule Name"));
        assertEquals("9000", rules.get(0).get("LocalPort"));
        assertEquals("C:\\Games\\game.exe", rules.get(1).get("Program"));
    }

    @Test
    void aPortRuleAllowsItsPortOnly() {
        List<Map<String, String>> rules = FirewallCheck.parseRules(NETSH);
        assertTrue(FirewallCheck.allows(rules, 9000, JAVA));
        assertFalse(FirewallCheck.allows(rules, 8080, JAVA));   // only a block rule
        assertFalse(FirewallCheck.allows(rules, 7005, JAVA));   // rule disabled
    }

    @Test
    void anotherProgramsRuleDoesNotCount() {
        List<Map<String, String>> rules = FirewallCheck.parseRules(NETSH);
        assertFalse(FirewallCheck.allows(rules, 1234, JAVA));
        assertTrue(FirewallCheck.allows(rules, 1234, "c:\\games\\GAME.exe"));  // Windows paths ignore case
    }

    @Test
    void unknownOutputIsUnknown() {
        assertNull(FirewallCheck.allows(FirewallCheck.parseRules("Regelname: x\r\nAktiviert: Ja\r\n"), 9000, JAVA));
    }

    @Test
    void portListsAndRanges() {
        assertTrue(FirewallCheck.portInList("80,443,9000", 9000));
        assertTrue(FirewallCheck.portInList("9000-9010", 9005));
        assertFalse(FirewallCheck.portInList("9001-9010", 9000));
        assertFalse(FirewallCheck.portInList("RPC", 9000));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void readsThisPcsFirewall() {
        Boolean p9000 = FirewallCheck.portAllowed(9000);
        Boolean p8080 = FirewallCheck.portAllowed(8080);
        System.out.println("This PC's firewall: 9000 allowed=" + p9000 + ", 8080 allowed=" + p8080);
        assertNotNull(p9000);
    }
}
