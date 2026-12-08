package org.emrick.project;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.emrick.project.dev.FirmwareRelease;

import javax.swing.*;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * OD1-OD3: updating the units' firmware over Wi-Fi (OTA), one case at a time, like Wi-Fi programming.
 * <p>
 * The firmware is the release on the Emrick Flash site, the same files manual flashing uses
 * ({@link FirmwareRelease}); with no internet, the newest release downloaded before. Units that already
 * run it skip it (they tell Designer once, then stay quiet). The setup steps, the progress window and the
 * resends work as in Wi-Fi programming; the server is a separate one, started only for the update:
 * <ul>
 *   <li>{@code GET /firmware?id=N&ver=C}: the firmware (application image only), with
 *       X-Firmware-Commit and X-Firmware-MD5. At most {@link #MAX_DOWNLOADS} at once; the rest get 503 and
 *       Retry-After, and ask again.</li>
 *   <li>{@code GET /fw-done?id=N&ver=C&how=updated|current}: the unit runs C (restarted on it, or already had it).</li>
 *   <li>{@code GET /fw-failed?id=N&ver=C&why=...}: an attempt failed; the unit tries again on the next resend.</li>
 * </ul>
 * For testing a build that isn't on the flash site yet, the environment variables EMRICK_OTA_FIRMWARE
 * (path to a firmware.bin) and EMRICK_OTA_COMMIT (the version that build reports) replace the release.
 */
final class FirmwareUpdateSession {

    /** What the session needs from Designer's main window. */
    interface Host {
        JFrame frame();

        /** The open show's boards (empty if no project is open). */
        List<LEDStrip> strips();

        /** The transmitter, or null if none is connected. */
        SerialTransmitter transmitter();

        /** Windows Firewall check (D7); false if the user cancels. */
        boolean firewallAllows(int port, WifiProgrammingDialogs.Wizard wizard);

        /** True while Wi-Fi programming's server is running (it may use the same port). */
        boolean programmingRunning();

        void sysMsg(String text);

        /** D8: restart every unit when the session ends (clears failure colors). */
        void massReset();
    }

    static final int MAX_DOWNLOADS = 20;
    private static final int RETRY_AFTER_S = 10;
    private static final String KNOWN_FILE = "firmwareBoards.txt";   // "commit id [label]" per line

    private static FirmwareUpdateSession running;

    /** True while an update is running (Run Web Server must wait: same port). */
    static synchronized boolean isRunning() {
        return running != null;
    }

    // ------------------------------------------------------------------ the firmware to send

    record Firmware(String commit, String version, byte[] image, String md5, String source, boolean stale) {
    }

    /** The firmware has no OTA code: units would flash it but could never confirm or update over Wi-Fi again. */
    static final class NotOtaCapable extends IOException {
        final String version;

        NotOtaCapable(String version) {
            super("Firmware " + version + " cannot update over Wi-Fi");
            this.version = version;
        }
    }

    /** Text every firmware with OTA has (OtaUpdate.cpp builds its done report from it). */
    private static final byte[] OTA_MARKER = "/fw-done?id=".getBytes(StandardCharsets.US_ASCII);

    /** True if the image has the OTA code, so a unit running it can report and update again. */
    static boolean supportsOta(byte[] image) {
        outer:
        for (int i = 0; i + OTA_MARKER.length <= image.length; i++) {
            for (int j = 0; j < OTA_MARKER.length; j++) {
                if (image[i + j] != OTA_MARKER[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static Firmware loadFirmware() throws IOException {
        Firmware fw = loadFirmwareFile();
        if (!supportsOta(fw.image())) {
            ProgrammingLog.log("Firmware " + fw.version() + " has no OTA code (" + fw.source() + "); not sending it");
            throw new NotOtaCapable(fw.version());
        }
        return fw;
    }

    private static Firmware loadFirmwareFile() throws IOException {
        String testFile = System.getenv("EMRICK_OTA_FIRMWARE");
        String testCommit = System.getenv("EMRICK_OTA_COMMIT");
        if (testFile != null && !testFile.isBlank()) {
            if (testCommit == null || testCommit.isBlank()) {
                throw new IOException("EMRICK_OTA_FIRMWARE is set but EMRICK_OTA_COMMIT is not");
            }
            byte[] image = Files.readAllBytes(new File(testFile).toPath());
            return new Firmware(testCommit.trim(), testCommit.trim() + " (test build)", image, md5(image),
                    "TEST BUILD from " + testFile + " (EMRICK_OTA_FIRMWARE), not the flash site", true);
        }
        FirmwareRelease release = FirmwareRelease.fetchLatest();
        FirmwareRelease.Part app = null;
        for (FirmwareRelease.Part p : release.parts()) {
            if (p.path != null && p.path.endsWith("firmware.bin")) {
                app = p;
            }
        }
        if (app == null) {
            throw new IOException("The release has no firmware.bin");
        }
        byte[] image = Files.readAllBytes(release.file(app).toPath());
        String source = release.isFromCacheOnly()
                ? "Newest downloaded release. The flash site could not be checked"
                  + (FirmwareRelease.lastProblem() != null ? " (" + FirmwareRelease.lastProblem() + ")" : "")
                  + ", so there may be a newer one."
                : "Latest release on the Emrick Flash site.";
        return new Firmware(release.commit(), release.version(), image, md5(image), source, release.isFromCacheOnly());
    }

    private static String md5(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ starting

    /** Run > Update Firmware over Wi-Fi. On the Swing thread. */
    static void start(Host host) {
        if (isRunning()) {
            running.window.toFront();
            return;
        }
        if (host.programmingRunning()) {
            WifiProgrammingDialogs.message(host.frame(), "Firmware Update", "A show offload is running",
                    "Stop the show offload first: both use the same port.", WifiProgrammingDialogs.Tone.WARNING);
            return;
        }
        if (BoardIdSession.isRunning()) {
            WifiProgrammingDialogs.message(host.frame(), "Firmware Update", "Board ID assignment is running",
                    "Stop the board ID assignment first: both use the same port.", WifiProgrammingDialogs.Tone.WARNING);
            return;
        }
        ThemedLoadingDialog loading = new ThemedLoadingDialog(host.frame(), "Firmware Update", "FIRMWARE UPDATE",
                "Getting the firmware...", "Checking the Emrick Flash site for the latest release.",
                "The Wi-Fi settings open as soon as this is done.");
        boolean[] cancelled = {false};
        SwingWorker<Firmware, Void> worker = new SwingWorker<>() {
            @Override
            protected Firmware doInBackground() throws Exception {
                ProgrammingLog.start("Firmware update over Wi-Fi");
                return loadFirmware();
            }

            @Override
            protected void done() {
                loading.dispose();
                Firmware fw;
                try {
                    fw = get();
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    ProgrammingLog.log("FAILED to get the firmware: " + cause);
                    ProgrammingLog.end();
                    if (cause instanceof NotOtaCapable n && !cancelled[0]) {
                        WifiProgrammingDialogs.message(host.frame(), "Firmware Update", "This firmware can't update over Wi-Fi",
                                "Firmware " + n.version + " was built before Wi-Fi updates existed. Units that took it "
                                        + "could never confirm it, or update over Wi-Fi again. Nothing was sent. "
                                        + "Wi-Fi updates work once a release with them is on the Emrick Flash site; "
                                        + "until then, flash units over USB.",
                                WifiProgrammingDialogs.Tone.WARNING);
                    } else if (!cancelled[0]) {
                        WifiProgrammingDialogs.message(host.frame(), "Firmware Update", "No firmware to send",
                                "Could not get the firmware from the Emrick Flash site, and none was downloaded before. "
                                        + "Connect to the internet and try again. (" + cause.getMessage() + ")",
                                WifiProgrammingDialogs.Tone.DANGER);
                    }
                    return;
                }
                if (cancelled[0]) {
                    ProgrammingLog.log("Cancelled");
                    ProgrammingLog.end();
                    return;
                }
                ProgrammingLog.log("Firmware " + fw.version() + ": " + fw.image().length + " bytes, MD5 " + fw.md5() + ". " + fw.source());
                SwingUtilities.invokeLater(() -> setUpAndStart(host, fw));
            }
        };
        loading.setCancelAction(() -> cancelled[0] = true);
        worker.execute();
        loading.setVisible(true);
    }

    /** What the network, firewall and transmitter pages chose. */
    record NetworkSetup(String address, int port, String ssid, String password, SerialTransmitter transmitter) {
    }

    /**
     * The network page (as Wi-Fi programming, filled with the saved settings), the firewall check and the
     * transmitter check. Null if the user cancelled or there is no transmitter (already told). Shared with
     * board ID assignment.
     */
    static NetworkSetup askNetwork(Host host, WifiProgrammingDialogs.Wizard wizard) {
        // The same network page as Wi-Fi programming, filled with the saved settings
        JTextField ssidField = new JTextField();
        JPasswordField passwordField = new JPasswordField();
        JTextField portField = new JTextField("8080");
        JCheckBox remember = new JCheckBox("Remember these settings");
        remember.setSelected(true);
        File savedCred = new File(PathConverter.pathConverter("wifiConfig.txt", false));
        String savedAddress = null;
        if (savedCred.exists()) {
            try {
                WifiCredentialsFile.Credentials saved = WifiCredentialsFile.read(savedCred);
                if (saved.ssid() != null) ssidField.setText(saved.ssid());
                if (saved.password() != null) passwordField.setText(saved.password());
                if (saved.port() != null && !saved.port().isBlank()) portField.setText(saved.port().trim());
                savedAddress = saved.serverAddress();
            } catch (Exception ex) {
                System.out.println("Could not read saved Wi-Fi settings: " + ex);
            }
        }
        List<ServerAddressChooser.Candidate> addresses = ServerAddressChooser.list();
        String localHost = ServerAddressChooser.localHost();
        if (addresses.isEmpty() && localHost != null) {
            addresses.add(new ServerAddressChooser.Candidate(localHost, 0, "this PC", ServerAddressChooser.Kind.OTHER));
        }
        Map<String, String> ssidByAdapter = ServerAddressChooser.connectedSsids();
        ProgrammingLog.log("This PC's addresses: " + addresses + "; Wi-Fi networks joined: " + ssidByAdapter);
        JComboBox<Object> addressBox = new JComboBox<>(addresses.toArray());
        addressBox.setEditable(true);
        String savedAddressFinal = savedAddress;
        boolean[] pickedByHand = {false};
        boolean[] selecting = {false};
        Runnable preselect = () -> {
            if (pickedByHand[0]) {
                return;
            }
            ServerAddressChooser.Candidate pick = ServerAddressChooser.preselect(
                    addresses, savedAddressFinal, localHost, ssidField.getText(), ssidByAdapter);
            if (pick != null) {
                selecting[0] = true;
                addressBox.setSelectedItem(pick);
                selecting[0] = false;
            }
        };
        preselect.run();
        addressBox.addActionListener(e -> {
            if (!selecting[0]) {
                pickedByHand[0] = true;
            }
        });
        ssidField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { preselect.run(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { preselect.run(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { preselect.run(); }
        });
        String[] chosen = new String[2];
        java.util.function.Supplier<String> validate = () -> {
            Object item = addressBox.getEditor().getItem();
            if (item == null || item.toString().isBlank()) {
                item = addressBox.getSelectedItem();
            }
            String address = item == null ? "" : item.toString().trim().split("\\s+")[0];
            String portText = portField.getText().trim();
            if (!address.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
                return "\"" + address + "\" is not a server address. Pick one of this PC's addresses from the list.";
            } else if (!portText.matches("\\d{1,5}") || Integer.parseInt(portText) < 1 || Integer.parseInt(portText) > 65535) {
                return "\"" + portText + "\" is not a port number (1 to 65535).";
            } else if (ssidField.getText().isBlank()) {
                return "Enter the Wi-Fi network (SSID) the units should join.";
            } else if (ssidField.getText().contains(",")) {
                return "The network name can't contain a comma.";
            }
            chosen[0] = address;
            chosen[1] = portText;
            return null;
        };
        if (!wizard.network(ssidField, passwordField, portField, addressBox, remember, validate)) {
            ProgrammingLog.log("Cancelled at the network page");
            return null;
        }
        String address = chosen[0];
        int port = Integer.parseInt(chosen[1]);
        String ssid = ssidField.getText();
        String password = new String(passwordField.getPassword());
        if (remember.isSelected()) {
            try {
                WifiCredentialsFile.write(savedCred, ssid, passwordField.getPassword(), chosen[1], address);
            } catch (IOException ex) {
                System.out.println("Could not save Wi-Fi settings: " + ex);
            }
        }
        ProgrammingLog.log("Settings: SSID \"" + ssid + "\", password " + ProgrammingLog.describePassword(password)
                + ", server " + address + ":" + port);

        if (!host.firewallAllows(port, wizard)) {
            return null;
        }

        SerialTransmitter st;
        try {
            st = host.transmitter();
        } catch (Exception ex) {
            st = null;
        }
        ProgrammingLog.log("Transmitter: " + (st == null ? "none" : st.getType() + " on " + st.getPortName()));
        if (st == null || !"Transmitter".equals(st.getType())) {
            wizard.message(st == null ? "No transmitter" : "That board is a receiver",
                    "Plug in a transmitter and try again.", WifiProgrammingDialogs.Tone.DANGER);
            return null;
        }
        return new NetworkSetup(address, port, ssid, password, st);
    }

    private static void setUpAndStart(Host host, Firmware fw) {
        WifiProgrammingDialogs.Wizard wizard = new WifiProgrammingDialogs.Wizard(host.frame(), "Firmware Update", 2);
        boolean started = false;
        try {
            WifiProgrammingDialogs.Tone tone = fw.stale() ? WifiProgrammingDialogs.Tone.WARNING : WifiProgrammingDialogs.Tone.INFO;
            if (!wizard.confirm("Firmware " + fw.version(), fw.source() + " Units already on it skip it.", tone, "Continue")) {
                ProgrammingLog.log("Cancelled at the firmware page");
                return;
            }

            NetworkSetup net = askNetwork(host, wizard);
            if (net == null) {
                return;
            }
            String address = net.address();
            int port = net.port();
            String ssid = net.ssid();
            String password = net.password();
            SerialTransmitter st = net.transmitter();
            wizard.close();

            FirmwareUpdateSession session = new FirmwareUpdateSession(host, fw, st, ssid, password, address, port);
            try {
                session.startServer();
            } catch (IOException ex) {
                ProgrammingLog.log("FAILED to start the server on port " + port + ": " + ex);
                WifiProgrammingDialogs.message(host.frame(), "Firmware Update", "Could not start the server",
                        "Port " + port + " could not be used (" + ex.getMessage() + "). Is another copy of Emrick Designer "
                                + "running? Close it, or choose another port.", WifiProgrammingDialogs.Tone.DANGER);
                return;
            }
            started = true;
        } finally {
            wizard.close();
            if (!started) {
                ProgrammingLog.log("Firmware update not started");
                ProgrammingLog.end();
            }
        }
    }

    // ------------------------------------------------------------------ the running session

    private final Host host;
    private final Firmware fw;
    private final SerialTransmitter transmitter;
    private final String ssid;
    private final String password;
    private final String address;
    private final int port;
    private final long token = new SecureRandom().nextInt(Integer.MAX_VALUE - 1) + 1;
    private final Map<Integer, String> labels = new HashMap<>();
    private final Map<String, Integer> showIdByLabel = new HashMap<>();   // the open show's boards by label
    private final Map<Integer, Integer> failures = new ConcurrentHashMap<>();
    final Semaphore downloadSlots = new Semaphore(MAX_DOWNLOADS);   // package-private for the test
    private final File knownFile;
    private final ExecutorService broadcaster = Executors.newSingleThreadExecutor();
    /** A broadcast is still being sent to the transmitter: the next one waits for it rather than queueing up. */
    private final java.util.concurrent.atomic.AtomicBoolean sending = new java.util.concurrent.atomic.AtomicBoolean();
    private final ResendSchedule resends = new ResendSchedule();
    private HttpServer server;
    private ProgrammingTrackerWindow window;
    private javax.swing.Timer ticker;
    private boolean ended;

    private FirmwareUpdateSession(Host host, Firmware fw, SerialTransmitter transmitter, String ssid, String password,
                                  String address, int port) {
        this(host, fw, transmitter, ssid, password, address, port, new File(PathConverter.pathConverter(KNOWN_FILE, false)));
    }

    /** For the test: no transmitter or window is needed to run the server ({@link #startHttp}). */
    FirmwareUpdateSession(Host host, Firmware fw, SerialTransmitter transmitter, String ssid, String password,
                          String address, int port, File knownFile) {
        this.knownFile = knownFile;
        this.host = host;
        this.fw = fw;
        this.transmitter = transmitter;
        this.ssid = ssid;
        this.password = password;
        this.address = address;
        this.port = port;
        for (LEDStrip l : host.strips()) {
            labels.put(l.getId(), l.getLabel());
            showIdByLabel.put(l.getLabel().trim().toUpperCase(Locale.ROOT), l.getId());
        }
    }

    /** The HTTP server alone (the test uses this). */
    void startHttp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 250);
        server.createContext("/", this::handle);
        server.setExecutor(new ServerExecutor());
        server.start();
    }

    void stopHttp() {
        server.stop(0);
    }

    java.util.Set<Integer> knownCurrentForTest() {
        return knownCurrent();
    }

    private void startServer() throws IOException {
        startHttp();
        ProgrammingLog.log("Server listening on port " + port + "; at most " + MAX_DOWNLOADS + " downloads at once");
        host.sysMsg("Firmware update: server started at " + port);

        java.util.Set<Integer> current = knownCurrent();
        current.retainAll(labels.keySet());
        ProgrammingLog.log("Boards in the show: " + labels.size() + "; already known to run " + fw.commit() + ": " + current.size());
        window = ProgrammingTrackerWindow.forFirmwareUpdate(host.frame(), ssid, host.strips(), current, fw.version(), this::stopByUser);
        window.setLogFile(ProgrammingLog.file());
        if (host.strips().isEmpty()) {
            // No show open: list the units this PC already knows run it. They told Designer once and now
            // stay off Wi-Fi (so a restarted update doesn't send every unit already done to the router).
            List<Known> known = knownEntries();
            ProgrammingLog.log("No show open; units known to run " + fw.commit() + ": " + known.size());
            for (Known k : known) {
                String label = k.label().isEmpty() ? "#" + k.id() : k.label();
                labels.put(k.id(), label);
                window.addBoard(k.id(), label);
                window.markPrevious(k.id());
                window.setNote(k.id(), "Known from an earlier update on this PC");
            }
        }
        window.setVisible(true);
        synchronized (FirmwareUpdateSession.class) {
            running = this;
        }

        broadcast("Broadcast 1");
        ticker = new javax.swing.Timer(5000, e -> tick());
        ticker.start();
    }

    /**
     * Every 5 s: finish when every board is up to date, otherwise resend when due (D3 timing). Only a show's
     * board list says which units to expect: with no show open, the units that have asked so far are not all
     * of them, so the update runs until it is stopped.
     */
    private void tick() {
        if (ended) {
            return;
        }
        if (!host.strips().isEmpty() && window.allDone()) {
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
                if (transmitter.sendFirmwareUpdate(address, ssid, password, port, token, fw.commit())) {
                    ProgrammingLog.log(what + " sent: update to " + fw.commit() + ", token " + token + ", from " + address + ":" + port);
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
        ProgrammingLog.log("Every board runs " + fw.commit() + ". Stopping the server in 2 s.");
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
        synchronized (FirmwareUpdateSession.class) {
            running = null;
        }
        host.sysMsg("Firmware update ended");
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
            int id = parseInt(q.get("id"), Integer.MIN_VALUE);
            String remote = ex.getRemoteAddress() == null ? "?" : ex.getRemoteAddress().getAddress().getHostAddress();
            switch (path) {
                case "/firmware" -> serveFirmware(ex, id, q.get("ver"), remote);
                case "/fw-done" -> {
                    reply(ex, 200, "OK\n");
                    String label = q.getOrDefault("label", "").trim();
                    noteUnit(id, label);
                    onDone(id, label, q.getOrDefault("ver", ""), q.getOrDefault("how", ""), remote);
                }
                case "/fw-failed" -> {
                    reply(ex, 200, "OK\n");
                    onFailed(id, q.getOrDefault("why", "?"), remote);
                }
                default -> {
                    ProgrammingLog.log("404 for " + ex.getRequestURI() + " from " + remote
                            + " (a unit on older firmware asking for a show?)");
                    reply(ex, 404, "Not found\n");
                }
            }
        } finally {
            ex.close();
        }
    }

    private void serveFirmware(HttpExchange ex, int id, String ver, String remote) throws IOException {
        if (id == Integer.MIN_VALUE) {
            reply(ex, 400, "id missing\n");
            return;
        }
        noteUnit(id);
        if (!downloadSlots.tryAcquire()) {
            int wait = RETRY_AFTER_S + new Random().nextInt(RETRY_AFTER_S);
            ex.getResponseHeaders().set("Retry-After", String.valueOf(wait));
            ex.sendResponseHeaders(503, -1);
            ProgrammingLog.log(name(id) + " (" + remote + "): busy, asked to come back in " + wait + " s");
            ui(w -> w.setNote(id, "Waiting for a free download slot"));
            return;
        }
        long t0 = System.currentTimeMillis();
        try {
            if (ver != null && !ver.equalsIgnoreCase(fw.commit())) {
                ProgrammingLog.log(name(id) + " asked for " + ver + " but this session sends " + fw.commit());
            }
            ui(w -> w.markDownloading(id));
            ui(w -> w.setNote(id, "Downloading " + fw.image().length / 1024 + " KB"));
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            ex.getResponseHeaders().set("X-Firmware-Commit", fw.commit());
            ex.getResponseHeaders().set("X-Firmware-MD5", fw.md5());
            ex.sendResponseHeaders(200, fw.image().length);
            try (OutputStream os = ex.getResponseBody()) {
                byte[] image = fw.image();
                for (int off = 0; off < image.length; off += 16384) {
                    os.write(image, off, Math.min(16384, image.length - off));
                }
            }
            ProgrammingLog.log("Sent firmware to " + name(id) + " (" + remote + "): " + fw.image().length + " bytes in "
                    + (System.currentTimeMillis() - t0) + " ms; waiting for it to restart and confirm");
            ui(w -> w.setNote(id, "Firmware sent; restarting on it"));
        } catch (IOException e) {
            ProgrammingLog.log("Sending firmware to " + name(id) + " (" + remote + ") FAILED after "
                    + (System.currentTimeMillis() - t0) + " ms: " + e);
            ui(w -> w.setNote(id, "Download broke off; it tries again"));
            throw e;
        } finally {
            downloadSlots.release();
        }
    }

    private void onDone(int id, String label, String ver, String how, String remote) {
        if (id == Integer.MIN_VALUE) {
            return;
        }
        noteUnit(id);
        if (!ver.equalsIgnoreCase(fw.commit())) {
            ProgrammingLog.log(name(id) + " (" + remote + ") reports it runs " + ver + ", not " + fw.commit());
            ui(w -> w.markIncomplete(id));
            ui(w -> w.setNote(id, "Runs " + ver + ", not " + fw.commit()));
            return;
        }
        rememberCurrent(id, label);
        if ("updated".equals(how)) {
            ProgrammingLog.log(name(id) + " (" + remote + "): UPDATED, now running " + ver);
            ui(w -> w.markConfirmed(id));
            ui(w -> w.setNote(id, null));
        } else {
            ProgrammingLog.log(name(id) + " (" + remote + "): already running " + ver);
            ui(w -> w.markPrevious(id));
            ui(w -> w.setNote(id, null));
        }
    }

    private void onFailed(int id, String why, String remote) {
        if (id == Integer.MIN_VALUE) {
            return;
        }
        noteUnit(id);
        int n = failures.merge(id, 1, Integer::sum);
        ProgrammingLog.log(name(id) + " (" + remote + "): update FAILED (" + why + "), " + n + (n == 1 ? " failure" : " failures")
                + " this session");
        ui(w -> w.markIncomplete(id));
        ui(w -> w.setNote(id, "Failed " + n + (n == 1 ? " time" : " times") + "; last: " + describeWhy(why)));
    }

    private static String describeWhy(String why) {
        if (why.startsWith("restarted-")) {
            String r = why.substring("restarted-".length());
            return "the unit restarted during the download (" + switch (r) {
                case "brownout" -> "its power dipped: a low battery, or too much drawn at once";
                case "crash" -> "its firmware crashed";
                case "watchdog" -> "its firmware stopped responding";
                case "power-off" -> "it was switched off";
                case "restart" -> "a restart command, such as Mass Reset";
                case "reset-button" -> "its reset button, or it was plugged into USB";
                default -> r;
            } + ")";
        }
        return switch (why) {
            case "cut-off" -> "the download broke off";
            case "bad-md5" -> "the download was corrupted";
            case "bad-image" -> "not a valid firmware image";
            case "busy" -> "Designer stayed busy too long";
            case "no-server" -> "could not reach this PC";
            case "wifi-lost" -> "lost Wi-Fi";
            case "wrong-version" -> "another version was sent";
            case "rolled-back" -> "the new firmware failed its self-test and the unit went back to its old firmware";
            case "gave-up" -> "gave up after 3 tries this session; it tries again when the update is restarted";
            case "no-space", "flash-write" -> "could not write the flash (" + why + ")";
            default -> why;
        };
    }

    /** A unit not in the open show (or no show open) gets a tile when it first asks. */
    private void noteUnit(int id) {
        noteUnit(id, "");
    }

    /** As above, named by the label the unit reports (firmware from the board ID work on sends it). */
    private synchronized void noteUnit(int id, String reportedLabel) {
        if (id == Integer.MIN_VALUE) {
            return;
        }
        String label = reportedLabel == null || reportedLabel.isBlank() ? "#" + id : reportedLabel.trim();
        String had = labels.get(id);
        if (had == null) {
            labels.put(id, label);
            ui(w -> w.addBoard(id, label));
        } else if (had.startsWith("#") && !label.startsWith("#")) {
            labels.put(id, label);   // a "#52" tile learns it is C11L
            ui(w -> w.renameBoard(id, label));
        }
    }

    /** The window may be missing (the test runs the server alone). */
    private void ui(java.util.function.Consumer<ProgrammingTrackerWindow> call) {
        ProgrammingTrackerWindow w = window;
        if (w != null) {
            call.accept(w);
        }
    }

    private String name(int id) {
        String label = labels.get(id);
        return (label == null ? "?" : label) + " (ID " + id + ")";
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
            m.put(java.net.URLDecoder.decode(k, StandardCharsets.UTF_8), java.net.URLDecoder.decode(v, StandardCharsets.UTF_8));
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

    // ------------------------------------------------------------------ which units run which firmware

    /** One line of the known file: a unit that reported it runs this firmware; label empty if it didn't send one. */
    record Known(int id, String label) {
    }

    /** Units that told Designer they run this firmware (in this or an earlier session): they stay quiet now. */
    private List<Known> knownEntries() {
        List<Known> known = new ArrayList<>();
        File f = knownFile;
        if (!f.exists()) {
            return known;
        }
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String[] parts = line.trim().split("\\s+");
                if ((parts.length == 2 || parts.length == 3) && parts[0].equalsIgnoreCase(fw.commit())) {
                    int id = parseInt(parts[1], Integer.MIN_VALUE);
                    if (id != Integer.MIN_VALUE) {
                        known.add(new Known(id, parts.length == 3 ? parts[2] : ""));
                    }
                }
            }
        } catch (IOException e) {
            System.out.println("Could not read " + KNOWN_FILE + ": " + e);
        }
        return known;
    }

    /**
     * The board IDs to show as already up to date. A unit remembered with its label is matched by label,
     * because board IDs change between seasons (board ID assignment) while labels stay; one remembered
     * without a label (older firmware) by its ID. With no show open, every known unit by its ID.
     */
    private java.util.Set<Integer> knownCurrent() {
        java.util.Set<Integer> ids = new HashSet<>();
        for (Known k : knownEntries()) {
            if (k.label().isEmpty() || showIdByLabel.isEmpty()) {
                ids.add(k.id());
            } else {
                Integer showId = showIdByLabel.get(k.label().toUpperCase(Locale.ROOT));
                if (showId != null) {
                    ids.add(showId);
                }
            }
        }
        return ids;
    }

    private synchronized void rememberCurrent(int id, String label) {
        File f = knownFile;
        String clean = label == null ? "" : label.trim().replaceAll("\\s+", "");
        try {
            // keep one line per unit (by ID, and by label when there is one): its latest firmware
            List<String> keep = new ArrayList<>();
            if (f.exists()) {
                for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                    String[] parts = line.trim().split("\\s+");
                    boolean sameId = parts.length >= 2 && parseInt(parts[1], Integer.MIN_VALUE) == id;
                    boolean sameLabel = parts.length == 3 && !clean.isEmpty() && parts[2].equalsIgnoreCase(clean);
                    if ((parts.length == 2 || parts.length == 3) && !sameId && !sameLabel) {
                        keep.add(line.trim());
                    }
                }
            }
            keep.add(fw.commit() + " " + id + (clean.isEmpty() ? "" : " " + clean));
            Files.write(f.toPath(), keep, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("Could not write " + KNOWN_FILE + ": " + e);
        }
    }
}
