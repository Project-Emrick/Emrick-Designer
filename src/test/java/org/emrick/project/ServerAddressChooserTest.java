package org.emrick.project;

import org.emrick.project.ServerAddressChooser.Candidate;
import org.emrick.project.ServerAddressChooser.Kind;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerAddressChooserTest {
    private static final Candidate RS700_CABLE = new Candidate("192.168.1.2", 24, "Intel(R) Ethernet Connection", Kind.WIRED);
    private static final Candidate RS700_WIFI = new Candidate("192.168.1.3", 24, "Intel(R) Wi-Fi 6E AX210", Kind.WIRELESS);
    private static final Candidate HOME_CABLE = new Candidate("192.168.50.178", 24, "Intel(R) Ethernet Connection", Kind.WIRED);
    private static final Candidate EMRICK_WIFI = new Candidate("192.168.1.39", 24, "Intel(R) Wi-Fi 6E AX210", Kind.WIRELESS);
    private static final Candidate USB_MODEM = new Candidate("10.0.0.5", 24, "Some Modem", Kind.OTHER);

    @Test
    void classifiesJava17AndNewerInterfaceNames() {
        assertEquals(Kind.WIRED, ServerAddressChooser.classify("eth3", "Intel(R) Ethernet Connection (14) I219-V"));
        assertEquals(Kind.WIRED, ServerAddressChooser.classify("ethernet_32768", "Intel(R) Ethernet Connection (14) I219-V"));
        assertEquals(Kind.WIRED, ServerAddressChooser.classify("eth5", "Realtek USB GbE Family Controller"));
        assertEquals(Kind.WIRELESS, ServerAddressChooser.classify("wlan1", "Intel(R) Wi-Fi 6E AX210 160MHz"));
        assertEquals(Kind.WIRELESS, ServerAddressChooser.classify("wireless_32768", "Intel(R) Wi-Fi 6E AX210 160MHz"));
        assertEquals(Kind.WIRELESS, ServerAddressChooser.classify("eth9", "Qualcomm Wireless Network Adapter"));
        assertEquals(Kind.OTHER, ServerAddressChooser.classify("net4", "Some Modem"));
    }

    @Test
    void leavesOutVirtualAndVpnAdapters() {
        assertNull(ServerAddressChooser.classify("eth7", "Hyper-V Virtual Ethernet Adapter"));
        assertNull(ServerAddressChooser.classify("eth8", "VirtualBox Host-Only Ethernet Adapter"));
        assertNull(ServerAddressChooser.classify("eth2", "VMware Virtual Ethernet Adapter for VMnet8"));
        assertNull(ServerAddressChooser.classify("net1", "TAP-Windows Adapter V9"));
        assertNull(ServerAddressChooser.classify("eth4", "vEthernet (WSL)"));
        assertNull(ServerAddressChooser.classify("eth6", "Bluetooth Device (Personal Area Network)"));
        assertNull(ServerAddressChooser.classify("net0", "Teredo Tunneling Pseudo-Interface"));
    }

    @Test
    void onSiteTheCableToTheRouterWins() {
        // Laptop cabled to the RS700 and also on its Wi-Fi: the Wi-Fi address is blocked by isolation
        assertEquals(RS700_CABLE, ServerAddressChooser.preselect(List.of(RS700_WIFI, RS700_CABLE), null, "192.168.1.3"));
    }

    @Test
    void aSavedAddressThatIsStillActiveWins() {
        // Home rig: cable to the home network, Wi-Fi on the Emrick router; the user picked the Wi-Fi once
        assertEquals(EMRICK_WIFI, ServerAddressChooser.preselect(List.of(HOME_CABLE, EMRICK_WIFI), "192.168.1.39", "192.168.50.178"));
        assertEquals(EMRICK_WIFI, ServerAddressChooser.preselect(List.of(HOME_CABLE, EMRICK_WIFI), " 192.168.1.39 ", null));
    }

    @Test
    void aSavedAddressNoLongerPresentIsIgnored() {
        assertEquals(RS700_CABLE, ServerAddressChooser.preselect(List.of(RS700_WIFI, RS700_CABLE), "192.168.1.99", null));
    }

    @Test
    void withoutASharedNetworkAWiredAddressIsPreferred() {
        assertEquals(HOME_CABLE, ServerAddressChooser.preselect(List.of(EMRICK_WIFI, HOME_CABLE), null, "192.168.1.39"));
    }

    @Test
    void onlyWiFiPicksTheWiFi() {
        assertEquals(EMRICK_WIFI, ServerAddressChooser.preselect(List.of(EMRICK_WIFI), null, null));
    }

    @Test
    void withNoWiredAddressWindowsChoiceIsUsed() {
        assertEquals(EMRICK_WIFI, ServerAddressChooser.preselect(List.of(USB_MODEM, EMRICK_WIFI), null, "192.168.1.39"));
        assertEquals(USB_MODEM, ServerAddressChooser.preselect(List.of(USB_MODEM, EMRICK_WIFI), null, "8.8.8.8"));
    }

    @Test
    void noAdaptersGivesNull() {
        assertNull(ServerAddressChooser.preselect(List.of(), "192.168.1.2", "192.168.1.2"));
    }

    @Test
    void sameNetworkUsesTheShorterPrefix() {
        assertTrue(ServerAddressChooser.sameNetwork(RS700_CABLE, RS700_WIFI));
        assertFalse(ServerAddressChooser.sameNetwork(HOME_CABLE, EMRICK_WIFI));
        Candidate wide = new Candidate("10.1.200.4", 16, "a", Kind.WIRED);
        Candidate narrow = new Candidate("10.1.3.9", 24, "b", Kind.WIRELESS);
        assertTrue(ServerAddressChooser.sameNetwork(wide, narrow));
        assertFalse(ServerAddressChooser.sameNetwork(new Candidate("1.2.3.4", 0, "a", Kind.WIRED), RS700_WIFI));
        assertFalse(ServerAddressChooser.sameNetwork(new Candidate("not.an.ip.x", 24, "a", Kind.WIRED), RS700_WIFI));
    }

    @Test
    void theDropdownShowsAddressAndAdapter() {
        assertEquals("192.168.1.2 (Intel(R) Ethernet Connection)", RS700_CABLE.toString());
    }

    @Test
    void listsThisPcsAdaptersWithoutLoopback() {
        for (Candidate c : ServerAddressChooser.list()) {
            assertFalse(c.address().startsWith("127."), c.toString());
            assertFalse(c.address().startsWith("169.254."), c.toString());
        }
    }
}
