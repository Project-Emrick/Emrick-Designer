package org.emrick.project;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Whether Windows Firewall lets units connect to Designer's programming server (D7).
 * <p>
 * Each PC needs an inbound rule for the server's TCP port; without one the units' connections are
 * silently dropped and they show yellow. Designer checks for a rule when the server starts and offers
 * to add one (Windows asks for administrator permission). Reading the rules needs no administrator
 * rights. Only Windows Firewall is checked; other firewalls are not seen.
 */
final class FirewallCheck {

    /** Name of the rule Designer adds for a port (no spaces, so it needs no quoting on the command line). */
    static String ruleName(int port) {
        return "Emrick-Designer-TCP-" + port;
    }

    private FirewallCheck() {}

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * True if an enabled inbound allow rule covers TCP on this port (for any program, or for this Java),
     * or the firewall is off; false if not; null if it could not be checked (not Windows, netsh failed,
     * or output in a language this parser doesn't know).
     */
    static Boolean portAllowed(int port) {
        if (!isWindows()) {
            return null;
        }
        String state = run(10, "netsh", "advfirewall", "show", "currentprofile", "state");
        if (state == null) {
            return null;
        }
        if (!state.toUpperCase(Locale.ROOT).contains("ON")) {
            return state.toUpperCase(Locale.ROOT).contains("OFF") ? Boolean.TRUE : null;
        }
        String rules = run(20, "netsh", "advfirewall", "firewall", "show", "rule", "name=all", "dir=in", "verbose");
        if (rules == null) {
            return null;
        }
        String java = ProcessHandle.current().info().command().orElse("");
        return allows(parseRules(rules), port, java);
    }

    /** Adds the inbound rule for this port. Windows shows its administrator prompt. True if the rule is then in place. */
    static boolean addRule(int port) {
        String netshArgs = "advfirewall firewall add rule name=" + ruleName(port)
                + " dir=in action=allow protocol=TCP localport=" + port + " profile=any";
        String ps = "Start-Process -FilePath netsh -ArgumentList '" + netshArgs
                + "' -Verb RunAs -WindowStyle Hidden -Wait";
        run(120, "powershell", "-NoProfile", "-NonInteractive", "-Command", ps);
        return Boolean.TRUE.equals(portAllowed(port));
    }

    /** Parsed rules from "netsh advfirewall firewall show rule ... verbose": one map of field to value per rule. */
    static List<Map<String, String>> parseRules(String out) {
        List<Map<String, String>> rules = new ArrayList<>();
        Map<String, String> current = null;
        for (String line : out.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (key.equals("Rule Name")) {
                current = new LinkedHashMap<>();
                rules.add(current);
            }
            if (current != null) {
                current.put(key, value);
            }
        }
        return rules;
    }

    /** Null if no rule could be read (unknown format), else whether one of them allows the port. */
    static Boolean allows(List<Map<String, String>> rules, int port, String javaPath) {
        if (rules.isEmpty()) {
            return null;
        }
        for (Map<String, String> r : rules) {
            if (!"Yes".equalsIgnoreCase(r.get("Enabled")) || !"In".equalsIgnoreCase(r.get("Direction"))
                    || !"Allow".equalsIgnoreCase(r.get("Action"))) {
                continue;
            }
            String protocol = r.getOrDefault("Protocol", "Any");
            if (!protocol.equalsIgnoreCase("TCP") && !protocol.equalsIgnoreCase("Any")) {
                continue;
            }
            String program = r.getOrDefault("Program", "Any");
            boolean anyProgram = program.equalsIgnoreCase("Any") || program.isBlank();
            if (!anyProgram && !program.equalsIgnoreCase(javaPath)) {
                continue;
            }
            String ports = r.getOrDefault("LocalPort", "Any");
            if (ports.equalsIgnoreCase("Any")) {
                if (!anyProgram) {
                    return true;   // a rule for this Java on every port
                }
                continue;          // "every program on every port" rules are rare and usually not meant for this
            }
            if (portInList(ports, port)) {
                return true;
            }
        }
        return false;
    }

    /** "9000", "80,443,9000" or "9000-9010". */
    static boolean portInList(String ports, int port) {
        for (String part : ports.split(",")) {
            String p = part.trim();
            try {
                int dash = p.indexOf('-');
                if (dash > 0) {
                    int lo = Integer.parseInt(p.substring(0, dash).trim());
                    int hi = Integer.parseInt(p.substring(dash + 1).trim());
                    if (port >= lo && port <= hi) {
                        return true;
                    }
                } else if (Integer.parseInt(p) == port) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
                // names such as "RPC" or "IPHTTPSIn"
            }
        }
        return false;
    }

    private static String run(int timeoutSeconds, String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroy();
                return null;
            }
            return new String(out, Charset.defaultCharset());
        } catch (Exception e) {
            return null;
        }
    }
}
