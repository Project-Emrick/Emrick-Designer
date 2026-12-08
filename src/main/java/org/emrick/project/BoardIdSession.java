package org.emrick.project;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Board IDs over Wi-Fi: every unit gets the board ID and position the open show gives its label (the label
 * on the case, stored on the unit with Modify Board). Board IDs change from season to season; the labels
 * stay, so this replaces writing IDs to each unit by hand.
 * <p>
 * One LoRa broadcast (resent like Wi-Fi programming); each unit joins Wi-Fi and asks this server:
 * <ul>
 *   <li>{@code GET /assign?label=T10L&id=CUR&pos=CUR&mac=MAC&ver=FW}: 200 "ID,POSITION" for a label in the
 *       show; 404 "no-label" or "not-in-show" (the unit is left as it is and listed here); 409 "duplicate"
 *       when another unit already has this label (the first unit to ask keeps it), or "show-duplicate" when
 *       the show itself has two boards with the label.</li>
 *   <li>{@code GET /assign-done?label=T10L&id=NEW&old=OLD&how=changed|unchanged&mac=MAC}: the unit saved it.</li>
 * </ul>
 * A unit whose ID changes keeps its stored show; its show token goes to 0, so the next Wi-Fi programming loads
 * the show for its new ID.
 * <p>
 * Units stay on from case to case, and the server may be restarted halfway through a show. So that a restart
 * doesn't send every unit already done to the router at once, the broadcast token comes from the show's
 * label -> ID map ({@link #tokenFor}): the same show always sends the same token, and a unit that finished
 * that assignment (or was told its label isn't in the show) keeps the token and stays off Wi-Fi for it.
 * A show edited after units finished (a performer added at the end, colors, ...) keeps the last session's
 * token when every unit that finished still gets the same ID and position ({@link #chooseToken}), so only the
 * units that haven't finished ask; when any of them would get another ID or position, every unit asks again.
 * Designer remembers those units in {@value #KNOWN_FILE} to show them as done.
 */
final class BoardIdSession {

    private static BoardIdSession running;

    /**
     * "token state label mac id position" per line, state done / not-in-show / no-label (id and position "-"
     * unless done): units that stay quiet for that token. The newest line is last.
     */
    static final String KNOWN_FILE = "assignedBoards.txt";

    /**
     * The broadcast token for assigning IDs from these boards: the same for the same labels, IDs and positions
     * (whatever the order), different when any of them changes. 1 .. Integer.MAX_VALUE.
     */
    /**
     * The token for a session: the last session's (the newest line of {@value #KNOWN_FILE}) if every unit that
     * finished it would get the same ID and position from these boards, and every unit told its label isn't in
     * the show still isn't in it; otherwise {@link #tokenFor}. Only units remembered on this PC are checked.
     */
    static long chooseToken(List<LEDStrip> strips, List<String> knownLines) {
        long fresh = tokenFor(strips);
        String last = null;
        for (String line : knownLines) {
            String[] p = line.trim().split("\\s+");
            if (p.length == 6) {
                last = p[0];
            }
        }
        if (last == null || last.equals(String.valueOf(fresh))) {
            return fresh;
        }
        Map<String, LEDStrip> byLabel = new HashMap<>();
        for (LEDStrip s : strips) {
            byLabel.put(key(s.getLabel()), s);
        }
        if (duplicateLabels(strips).size() > 0) {
            return fresh;
        }
        for (String line : knownLines) {
            String[] p = line.trim().split("\\s+");
            if (p.length != 6 || !p[0].equals(last)) {
                continue;
            }
            LEDStrip s = byLabel.get(key(p[2]));
            if ("done".equals(p[1])) {
                if (s == null || !String.valueOf(s.getId()).equals(p[4]) || !positionFor(s).equals(p[5])) {
                    return fresh;   // this unit would get another ID or position (or was taken out of the show)
                }
            } else if ("not-in-show".equals(p[1]) && s != null) {
                return fresh;       // its label is in the show now
            }
        }
        try {
            return Long.parseLong(last);
        } catch (NumberFormatException e) {
            return fresh;
        }
    }

    static long tokenFor(List<LEDStrip> strips) {
        List<String> lines = new ArrayList<>();
        for (LEDStrip s : strips) {
            lines.add(key(s.getLabel()) + "=" + s.getId() + "," + positionFor(s));
        }
        Collections.sort(lines);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
        long token = crc.getValue() & 0x7FFFFFFFL;
        return token == 0 ? 1 : token;
    }

    /** True while an assignment is running (Wi-Fi programming and firmware updates must wait: same port). */
    static synchronized boolean isRunning() {
        return running != null;
    }

    /** The position a unit gets for a board: the show's L/R, as Modify Board writes it ("L" if the show has none). */
    static String positionFor(LEDStrip strip) {
        String p = strip.getLedConfig() == null ? null : strip.getLedConfig().getLabel();
        p = p == null ? "" : p.trim();
        return p.matches("[A-Za-z0-9]{1,8}") ? p : "L";
    }

    // ------------------------------------------------------------------ starting

    /** Run > Assign Board IDs over Wi-Fi. On the Swing thread. */
    static void start(FirmwareUpdateSession.Host host) {
        if (isRunning()) {
            running.window.toFront();
            return;
        }
        String title = "Board ID Assignment";
        if (host.programmingRunning() || FirmwareUpdateSession.isRunning()) {
            WifiProgrammingDialogs.message(host.frame(), title,
                    host.programmingRunning() ? "A show offload is running" : "A firmware update is running",
                    (host.programmingRunning() ? "Stop the show offload" : "Stop the firmware update")
                            + " first: both use the same port.", WifiProgrammingDialogs.Tone.WARNING);
            return;
        }
        List<LEDStrip> strips = host.strips();
        if (strips.isEmpty()) {
            WifiProgrammingDialogs.message(host.frame(), title, "Open the show first",
                    "Units get the board ID their label has in the open show. Open the show for this season, "
                            + "then try again.", WifiProgrammingDialogs.Tone.WARNING);
            return;
        }
        java.util.Set<String> showDuplicates = duplicateLabels(strips);

        ProgrammingLog.start("Board ID assignment over Wi-Fi");
        WifiProgrammingDialogs.Wizard wizard = new WifiProgrammingDialogs.Wizard(host.frame(), title, 2);
        boolean started = false;
        try {
            String text = "Each unit asks for the board ID and position its label has in this show ("
                    + strips.size() + " boards). Units whose label isn't in the show are left as they are and listed. "
                    + "A unit whose ID changes keeps its show until the next Wi-Fi programming.";
            WifiProgrammingDialogs.Tone tone = WifiProgrammingDialogs.Tone.INFO;
            if (!showDuplicates.isEmpty()) {
                text += " This show has more than one board labelled " + String.join(", ", showDuplicates)
                        + ": units with those labels are left as they are.";
                tone = WifiProgrammingDialogs.Tone.WARNING;
            }
            ProgrammingLog.log("Boards in the show: " + strips.size() + "; labels on more than one board: " + showDuplicates);
            if (!wizard.confirm("Assign board IDs", text, tone, "Continue")) {
                ProgrammingLog.log("Cancelled at the first page");
                return;
            }
            FirmwareUpdateSession.NetworkSetup net = FirmwareUpdateSession.askNetwork(host, wizard);
            if (net == null) {
                return;
            }
            wizard.close();

            BoardIdSession session = new BoardIdSession(host, net.transmitter(), net.ssid(), net.password(), net.address(), net.port());
            try {
                session.startServer();
            } catch (IOException ex) {
                ProgrammingLog.log("FAILED to start the server on port " + net.port() + ": " + ex);
                WifiProgrammingDialogs.message(host.frame(), title, "Could not start the server",
                        "Port " + net.port() + " could not be used (" + ex.getMessage() + "). Is another copy of Emrick "
                                + "Designer running? Close it, or choose another port.", WifiProgrammingDialogs.Tone.DANGER);
                return;
            }
            started = true;
        } finally {
            wizard.close();
            if (!started) {
                ProgrammingLog.log("Board ID assignment not started");
                ProgrammingLog.end();
            }
        }
    }

    /** Labels (any case) that more than one board in the show has. */
    static java.util.Set<String> duplicateLabels(List<LEDStrip> strips) {
        Map<String, Integer> count = new HashMap<>();
        for (LEDStrip s : strips) {
            count.merge(key(s.getLabel()), 1, Integer::sum);
        }
        java.util.Set<String> dups = new TreeSet<>();
        count.forEach((k, n) -> {
            if (n > 1 && !k.isEmpty()) {
                dups.add(k);
            }
        });
        return dups;
    }

    private static String key(String label) {
        return label == null ? "" : label.trim().toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ the running session

    private final FirmwareUpdateSession.Host host;
    private final SerialTransmitter transmitter;
    private final String ssid;
    private final String password;
    private final String address;
    private final int port;
    private final long token;
    private final java.io.File knownFile;
    private final List<LEDStrip> strips;
    private final Map<String, LEDStrip> byLabel = new HashMap<>();
    private final java.util.Set<String> showDuplicates;
    private final Map<String, String> claimedBy = new HashMap<>();      // label -> MAC of the unit that has it
    private final Map<String, Integer> firstOldId = new HashMap<>();    // label -> ID the unit had when it first asked
    private final java.util.Set<Integer> done = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> extraTiles = new HashMap<>();    // MAC -> tile of a unit left as it is
    private int nextExtraTile = -1;
    private final ExecutorService broadcaster = Executors.newSingleThreadExecutor();
    /** A broadcast is still being sent to the transmitter: the next one waits for it rather than queueing up. */
    private final java.util.concurrent.atomic.AtomicBoolean sending = new java.util.concurrent.atomic.AtomicBoolean();
    private final ResendSchedule resends = new ResendSchedule();
    private HttpServer server;
    private ProgrammingTrackerWindow window;
    private javax.swing.Timer ticker;
    private boolean ended;

    private BoardIdSession(FirmwareUpdateSession.Host host, SerialTransmitter transmitter, String ssid, String password,
                           String address, int port) {
        this(host, transmitter, ssid, password, address, port, new java.io.File(PathConverter.pathConverter(KNOWN_FILE, false)));
    }

    /** Package-private for the test: transmitter may be null when only the server runs ({@link #startHttp}). */
    BoardIdSession(FirmwareUpdateSession.Host host, SerialTransmitter transmitter, String ssid, String password,
                   String address, int port, java.io.File knownFile) {
        this.host = host;
        this.knownFile = knownFile;
        this.transmitter = transmitter;
        this.ssid = ssid;
        this.password = password;
        this.address = address;
        this.port = port;
        this.strips = new ArrayList<>(host.strips());
        this.showDuplicates = duplicateLabels(strips);
        for (LEDStrip s : strips) {
            byLabel.put(key(s.getLabel()), s);
        }
        this.token = chooseToken(strips, readKnownLines(knownFile));
    }

    long tokenForTest() {
        return token;
    }

    void startHttp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 250);
        server.createContext("/", this::handle);
        server.setExecutor(new ServerExecutor());
        server.start();
    }

    void stopHttp() {
        server.stop(0);
    }

    /** For the test: every board in the show has confirmed. */
    boolean allDone() {
        for (LEDStrip s : strips) {
            if (!done.contains(s.getId()) && !showDuplicates.contains(key(s.getLabel()))) {
                return false;
            }
        }
        return true;
    }

    private void startServer() throws IOException {
        startHttp();
        ProgrammingLog.log("Server listening on port " + port);
        host.sysMsg("Board ID assignment: server started at " + port);
        window = ProgrammingTrackerWindow.forBoardIds(host.frame(), ssid, strips, this::stopByUser);
        window.setLogFile(ProgrammingLog.file());
        for (LEDStrip s : strips) {
            if (showDuplicates.contains(key(s.getLabel()))) {
                window.markIncomplete(s.getId());
                window.setNote(s.getId(), "The show has more than one board with this label");
            }
        }
        List<String[]> known = knownForThisShow();
        ProgrammingLog.log("Token " + token + (token == tokenFor(strips) ? " (from the show's labels and IDs)"
                : " (the last session's: every unit that finished it keeps its ID and position)")
                + "; units already done with it: " + known.size());
        for (String[] k : known) {
            String state = k[1], label = k[2], mac = k[3];
            LEDStrip s = byLabel.get(key(label));
            if ("done".equals(state) && s != null) {
                done.add(s.getId());
                claimedBy.putIfAbsent(key(label), mac);
                window.markPrevious(s.getId());
                window.setNote(s.getId(), "Done in an earlier session; the unit stays off Wi-Fi for this show");
            } else if ("not-in-show".equals(state)) {
                extraTile(mac, label, "Not in show", "No board in this show is labelled " + label
                        + " (found in an earlier session). Left as it is.");
            } else if ("no-label".equals(state)) {
                extraTile(mac, "No label", "MAC " + shortMac(mac),
                        "Has no label (found in an earlier session). Give it one with Modify Board.");
            }
        }
        window.setVisible(true);
        synchronized (BoardIdSession.class) {
            running = this;
        }
        broadcast("Broadcast 1");
        ticker = new javax.swing.Timer(5000, e -> tick());
        ticker.start();
    }

    /** Every 5 s: finish when every board in the show has its ID, otherwise resend when due (D3 timing). */
    private void tick() {
        if (ended) {
            return;
        }
        if (allDone()) {
            finish();
        } else if (resends.resendDue(System.currentTimeMillis())) {
            broadcast("Resend");
        }
    }

    private void broadcast(String what) {
        resends.broadcastSent(System.currentTimeMillis());
        boolean active = ServerAddressChooser.isActive(address);
        window.setServerAddress(address, port, active);
        if (!active) {
            ProgrammingLog.log("WARNING: server address " + address + " is not on an active network adapter of this PC");
        }
        if (!sending.compareAndSet(false, true)) {
            ProgrammingLog.log(what + " skipped: the last broadcast is still being sent to the transmitter");
            return;
        }
        window.broadcastSent();
        broadcaster.execute(() -> {
            try {
                if (transmitter.sendAssignIds(address, ssid, password, port, token)) {
                    ProgrammingLog.log(what + " sent: assign board IDs, token " + token + ", from " + address + ":" + port);
                } else {
                    ProgrammingLog.log(what + " FAILED: could not write to the transmitter (unplugged, or it stopped"
                            + " responding?); tried again on the next resend");
                }
            } catch (Exception ex) {
                ProgrammingLog.log(what + " FAILED: " + ex);
            } finally {
                sending.set(false);
            }
        });
    }

    private void stopByUser() {
        ProgrammingLog.log("Stopped by the user");
        end(true);
        window.dispose();
    }

    private void finish() {
        ProgrammingLog.log("Every board in the show has its ID. Stopping the server in 2 s.");
        window.markFinished();
        javax.swing.Timer later = new javax.swing.Timer(2000, e -> end(true));
        later.setRepeats(false);
        later.start();
        ticker.stop();
    }

    private void end(boolean massReset) {
        if (ended) {
            return;
        }
        ended = true;
        if (ticker != null) {
            ticker.stop();
        }
        if (server != null) {
            server.stop(0);
        }
        broadcaster.shutdown();
        synchronized (BoardIdSession.class) {
            running = null;
        }
        host.sysMsg("Board ID assignment ended");
        if (massReset) {
            host.massReset();
        }
        ProgrammingLog.end();
    }

    // ------------------------------------------------------------------ HTTP (server threads)

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            String remote = ex.getRemoteAddress() == null ? "?" : ex.getRemoteAddress().getAddress().getHostAddress();
            String label = q.getOrDefault("label", "").trim();
            String mac = q.getOrDefault("mac", "").trim().toUpperCase(Locale.ROOT);
            switch (path) {
                case "/assign" -> {
                    String[] answer = assign(label, mac, parseInt(q.get("id"), Integer.MIN_VALUE), q.getOrDefault("pos", ""), remote);
                    reply(ex, Integer.parseInt(answer[0]), answer[1] + "\n");
                }
                case "/assign-done" -> {
                    reply(ex, 200, "OK\n");
                    onDone(label, mac, parseInt(q.get("id"), Integer.MIN_VALUE), parseInt(q.get("old"), Integer.MIN_VALUE),
                            q.getOrDefault("how", ""), remote);
                }
                default -> {
                    ProgrammingLog.log("404 for " + ex.getRequestURI() + " from " + remote
                            + " (a unit on older firmware, or another Wi-Fi job?)");
                    reply(ex, 404, "Not found\n");
                }
            }
        } finally {
            ex.close();
        }
    }

    /** {HTTP code, body} for a unit asking for its ID. */
    private synchronized String[] assign(String label, String mac, int curId, String curPos, String remote) {
        String who = (label.isEmpty() ? "(no label)" : label) + " [" + mac + ", " + remote + ", now ID " + curId + " " + curPos + "]";
        if (label.isEmpty()) {
            ProgrammingLog.log(who + ": has no label; left as it is");
            extraTile(mac, "No label", "MAC " + shortMac(mac),
                    "Has no label, so it can't be matched to a board. Give it one with Modify Board. Board ID now: " + curId);
            remember("no-label", "-", mac, "-", "-");
            return new String[] {"404", "no-label"};
        }
        String k = key(label);
        LEDStrip s = byLabel.get(k);
        if (s == null) {
            ProgrammingLog.log(who + ": label not in this show; left as it is");
            extraTile(mac, label, "Not in show",
                    "No board in this show is labelled " + label + ". Left as it is (board ID " + curId + ").");
            remember("not-in-show", label, mac, "-", "-");
            return new String[] {"404", "not-in-show"};
        }
        if (showDuplicates.contains(k)) {
            ProgrammingLog.log(who + ": the show has more than one board labelled " + label + "; left as it is");
            return new String[] {"409", "show-duplicate"};
        }
        String owner = claimedBy.putIfAbsent(k, mac);
        if (owner != null && !owner.equals(mac)) {
            ProgrammingLog.log(who + ": DUPLICATE: unit " + owner + " already has label " + label + "; left as it is");
            extraTile(mac, label, "Duplicate label",
                    "Another unit (MAC " + shortMac(owner) + ") already has this label and got board ID " + s.getId()
                            + ". This one was left as it is (board ID " + curId + "). Relabel one with Modify Board.");
            ui(w -> w.setNote(s.getId(), "Two units have this label: MAC " + shortMac(owner) + " (got the ID) and "
                    + shortMac(mac)));
            return new String[] {"409", "duplicate"};
        }
        if (curId != Integer.MIN_VALUE) {
            firstOldId.putIfAbsent(k, curId);
        }
        String pos = positionFor(s);
        ProgrammingLog.log(who + ": gets ID " + s.getId() + " " + pos);
        if (!done.contains(s.getId())) {
            ui(w -> w.markDownloading(s.getId()));
            ui(w -> w.setNote(s.getId(), curId == s.getId() ? null : "Was ID " + curId));
        }
        return new String[] {"200", s.getId() + "," + pos};
    }

    private synchronized void onDone(String label, String mac, int id, int old, String how, String remote) {
        String k = key(label);
        LEDStrip s = byLabel.get(k);
        if (s == null) {
            ProgrammingLog.log("Done report for unknown label \"" + label + "\" from " + remote + "; ignored");
            return;
        }
        if (id != s.getId()) {
            ProgrammingLog.log(label + " [" + mac + "] reports ID " + id + ", not " + s.getId());
            ui(w -> w.markIncomplete(s.getId()));
            ui(w -> w.setNote(s.getId(), "Reported ID " + id + " instead of " + s.getId()));
            return;
        }
        Integer first = firstOldId.get(k);
        boolean changed = "changed".equals(how) || (first != null && first != s.getId());
        done.add(s.getId());
        remember("done", key(label), mac, String.valueOf(s.getId()), positionFor(s));
        int was = first != null ? first : old;
        ProgrammingLog.log(label + " [" + mac + ", " + remote + "]: " + (changed ? "SAVED ID " + id + " (was " + was + ")" : "already had ID " + id));
        if (changed) {
            ui(w -> w.markConfirmed(s.getId()));
            ui(w -> w.setNote(s.getId(), was == s.getId() ? "Position updated" : "Was ID " + was));
        } else {
            ui(w -> w.markPrevious(s.getId()));
            ui(w -> w.setNote(s.getId(), null));
        }
    }

    /** A tile for a unit that was left as it is (not in the show, no label, duplicate), one per unit. */
    private void extraTile(String mac, String label, String idText, String note) {
        Integer tile = extraTiles.get(mac);
        if (tile == null) {
            tile = nextExtraTile--;
            extraTiles.put(mac, tile);
            int t = tile;
            ui(w -> w.addBoard(t, label));
        }
        int t = tile;
        ui(w -> w.markIncomplete(t));
        ui(w -> w.setIdText(t, idText));
        ui(w -> w.setNote(t, note));
    }

    // ------------------------------------------------------------------ units done with this token (assignedBoards.txt)

    private static List<String> readKnownLines(java.io.File file) {
        if (file == null || !file.exists()) {
            return new ArrayList<>();
        }
        try {
            return java.nio.file.Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("Could not read " + KNOWN_FILE + ": " + e);
            return new ArrayList<>();
        }
    }

    /** {token, state, label, mac, id, position} of the lines for this session's token. */
    private List<String[]> knownForThisShow() {
        List<String[]> out = new ArrayList<>();
        for (String line : readKnownLines(knownFile)) {
            String[] p = line.trim().split("\\s+");
            if (p.length == 6 && p[0].equals(String.valueOf(token))) {
                out.add(p);
            }
        }
        return out;
    }

    /** One line per unit (by MAC): what it last finished. Lines for other tokens (other shows) are kept. */
    private synchronized void remember(String state, String label, String mac, String id, String position) {
        if (knownFile == null || mac.isEmpty()) {
            return;
        }
        String cleanLabel = label.isEmpty() ? "-" : label.replaceAll("\\s+", "");
        try {
            List<String> keep = new ArrayList<>();
            if (knownFile.exists()) {
                for (String line : java.nio.file.Files.readAllLines(knownFile.toPath(), StandardCharsets.UTF_8)) {
                    String[] p = line.trim().split("\\s+");
                    if (p.length == 6 && !(p[0].equals(String.valueOf(token)) && p[3].equalsIgnoreCase(mac))) {
                        keep.add(line.trim());
                    }
                }
            }
            keep.add(token + " " + state + " " + cleanLabel + " " + mac + " " + id + " " + position);
            java.nio.file.Files.write(knownFile.toPath(), keep, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("Could not write " + KNOWN_FILE + ": " + e);
        }
    }

    /** Units left as they are this session, for the test: tile count. */
    synchronized int leftAsTheyAre() {
        return extraTiles.size();
    }

    private static String shortMac(String mac) {
        return mac.length() > 8 ? mac.substring(mac.length() - 8) : mac;
    }

    /** The window may be missing (the test runs the server alone). */
    private void ui(java.util.function.Consumer<ProgrammingTrackerWindow> call) {
        ProgrammingTrackerWindow w = window;
        if (w != null) {
            call.accept(w);
        }
    }

    private static void reply(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) {
            return m;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                m.put(java.net.URLDecoder.decode(k, StandardCharsets.UTF_8), java.net.URLDecoder.decode(v, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                m.put(k, v);   // a stray '%': keep it as sent
            }
        }
        return m;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return s == null ? fallback : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
