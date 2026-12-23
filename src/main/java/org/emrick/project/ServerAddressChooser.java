package org.emrick.project;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Which address of this PC the units are told to download their show from (D2).
 * <p>
 * Before, units were sent {@code InetAddress.getLocalHost()}, which Windows picks among all adapters.
 * With Ethernet and Wi-Fi both active that can be an address the units can't reach (for example the
 * Wi-Fi address on a network that blocks Wi-Fi-to-Wi-Fi traffic). The Wi-Fi dialog now lists the
 * adapters and pre-selects one with {@link #preselect}.
 */
final class ServerAddressChooser {

    /** One IPv4 address of an active adapter. */
    record Candidate(String address, int prefixLength, String adapterName, Kind kind) {
        /** As shown in the dropdown, for example "192.168.1.2 (Intel(R) Ethernet Connection)". */
        @Override
        public String toString() {
            return address + " (" + adapterName + ")";
        }
    }

    enum Kind { WIRED, WIRELESS, OTHER }

    // Display names of adapters that are not a real network the units could be on
    private static final String[] VIRTUAL_HINTS = {
            "virtual", "hyper-v", "vmware", "virtualbox", "vbox", "tap-", "tap adapter", "vpn", "wsl",
            "loopback", "bluetooth", "wan miniport", "npcap", "tunnel", "teredo", "zerotier", "tailscale",
            "wireguard", "docker", "pseudo"
    };

    private ServerAddressChooser() {}

    /** Every IPv4 address of an adapter that is up and not loopback, virtual or a VPN, wired first. */
    static List<Candidate> list() {
        List<Candidate> out = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isVirtual() || n.isPointToPoint()) {
                    continue;
                }
                String display = n.getDisplayName() != null ? n.getDisplayName() : n.getName();
                Kind kind = classify(n.getName(), display);
                if (kind == null) {
                    continue;
                }
                for (InterfaceAddress ia : n.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress() && !a.isLoopbackAddress()) {
                        out.add(new Candidate(a.getHostAddress(), ia.getNetworkPrefixLength(), display, kind));
                    }
                }
            }
        } catch (SocketException e) {
            System.out.println("Could not list network adapters: " + e.getMessage());
        }
        out.sort((x, y) -> Integer.compare(x.kind().ordinal(), y.kind().ordinal()));
        return out;
    }

    /**
     * The kind of adapter from Java's interface name ("eth3"/"wlan1" in Java 17, "ethernet_32768"/
     * "wireless_32768" in newer Javas) and its display name, or null for a virtual adapter.
     */
    static Kind classify(String name, String displayName) {
        String d = displayName.toLowerCase(Locale.ROOT);
        for (String hint : VIRTUAL_HINTS) {
            if (d.contains(hint)) {
                return null;
            }
        }
        String n = name.toLowerCase(Locale.ROOT);
        if (n.startsWith("wlan") || n.startsWith("wireless") || d.contains("wi-fi") || d.contains("wireless")
                || d.contains("802.11")) {
            return Kind.WIRELESS;
        }
        if (n.startsWith("eth")) {
            return Kind.WIRED;
        }
        return Kind.OTHER;
    }

    /**
     * The address to pre-select:
     * <ol>
     * <li>the saved address, if an active adapter still has it;</li>
     * <li>else a wired address on the same network as a Wi-Fi address (the laptop is cabled to the
     *     router whose Wi-Fi it is also on: the cable avoids Wi-Fi isolation);</li>
     * <li>else a wired address;</li>
     * <li>else what Windows reports as this PC's address (the old behaviour);</li>
     * <li>else the first in the list, or null if the list is empty.</li>
     * </ol>
     */
    static Candidate preselect(List<Candidate> candidates, String saved, String localHost) {
        return preselect(candidates, saved, localHost, null, Map.of());
    }

    /**
     * As {@link #preselect(List, String, String)}, but first: if a Wi-Fi adapter of this PC is connected to
     * the network the units will join (programmingSsid), the units are on that adapter's network. Pick a
     * wired address on the same network if there is one (avoids Wi-Fi isolation), else that Wi-Fi address.
     *
     * @param ssidByAdapter connected SSID per adapter display name, from {@link #connectedSsids()}
     */
    static Candidate preselect(List<Candidate> candidates, String saved, String localHost,
                               String programmingSsid, Map<String, String> ssidByAdapter) {
        if (programmingSsid != null && !programmingSsid.isBlank()) {
            for (Candidate wifi : candidates) {
                if (wifi.kind() != Kind.WIRELESS || !programmingSsid.trim().equals(ssidOf(wifi, ssidByAdapter))) {
                    continue;
                }
                for (Candidate wired : candidates) {
                    if (wired.kind() == Kind.WIRED && sameNetwork(wired, wifi)) {
                        return wired;
                    }
                }
                return wifi;
            }
        }
        if (saved != null && !saved.isBlank()) {
            for (Candidate c : candidates) {
                if (c.address().equals(saved.trim())) {
                    return c;
                }
            }
        }
        for (Candidate wired : candidates) {
            if (wired.kind() != Kind.WIRED) {
                continue;
            }
            for (Candidate wifi : candidates) {
                if (wifi.kind() == Kind.WIRELESS && sameNetwork(wired, wifi)) {
                    return wired;
                }
            }
        }
        for (Candidate c : candidates) {
            if (c.kind() == Kind.WIRED) {
                return c;
            }
        }
        for (Candidate c : candidates) {
            if (c.address().equals(localHost)) {
                return c;
            }
        }
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /** True if both addresses are in the same IPv4 network, using the shorter of the two prefixes. */
    static boolean sameNetwork(Candidate a, Candidate b) {
        int prefix = Math.min(a.prefixLength(), b.prefixLength());
        if (prefix <= 0 || prefix > 32) {
            return false;
        }
        long mask = prefix == 32 ? 0xFFFFFFFFL : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        Long x = toLong(a.address());
        Long y = toLong(b.address());
        return x != null && y != null && (x & mask) == (y & mask);
    }

    private static Long toLong(String ipv4) {
        String[] p = ipv4.split("\\.");
        if (p.length != 4) {
            return null;
        }
        long v = 0;
        try {
            for (String s : p) {
                int b = Integer.parseInt(s);
                if (b < 0 || b > 255) {
                    return null;
                }
                v = (v << 8) | b;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return v;
    }

    private static String ssidOf(Candidate wifi, Map<String, String> ssidByAdapter) {
        String ssid = ssidByAdapter.get(wifi.adapterName());
        if (ssid == null && ssidByAdapter.size() == 1) {
            ssid = ssidByAdapter.values().iterator().next();  // one Wi-Fi adapter: no need to match names
        }
        return ssid;
    }

    /**
     * The network each connected Wi-Fi adapter is on (adapter description to SSID), from
     * "netsh wlan show interfaces". Empty if that fails or this isn't Windows. Takes about 0.1 s.
     */
    static Map<String, String> connectedSsids() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return Map.of();
        }
        try {
            Process p = new ProcessBuilder("netsh", "wlan", "show", "interfaces").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            return parseNetshInterfaces(out);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** Parses "netsh wlan show interfaces": each adapter block has "Description : ..." and, if connected, "SSID : ...". */
    static Map<String, String> parseNetshInterfaces(String out) {
        Map<String, String> result = new LinkedHashMap<>();
        String description = "";
        for (String line : out.split("\\r?\\n")) {
            String t = line.trim();
            int colon = t.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = t.substring(0, colon).trim();
            String value = t.substring(colon + 1).trim();
            if (key.equals("Name")) {
                description = "";
            } else if (key.equals("Description")) {
                description = value;
            } else if (key.equals("SSID") && !value.isEmpty()) {
                result.put(description, value);
            }
        }
        return result;
    }

    /** True if an active adapter of this PC still has this address. */
    static boolean isActive(String address) {
        for (Candidate c : list()) {
            if (c.address().equals(address)) {
                return true;
            }
        }
        return false;
    }

    /** What Windows reports as this PC's address (the old behaviour), or null. */
    static String localHost() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
