package org.emrick.project;

import com.fazecast.jSerialComm.SerialPort;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.FileWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Runs Designer's Wi-Fi programming without its window, for desk and load testing.
 * <p>
 * The server is set up exactly as MediaEditorGUI.runServer() does it (GetHandler on "/", one thread per
 * request, backlog 250). With --transmitter it also sends the programming broadcast through the
 * transmitter and resends it the way MediaEditorGUI.onRequestComplete() does: checked on every served
 * request and every 10 s, resent once the ResendSchedule interval has passed since the last broadcast.
 * <p>
 * Run with: gradlew programmingHarness --args="--pkt 'C:/path/show.pkt' --port 9000"
 * (quote values that contain spaces with single quotes). Options:
 * <pre>
 *   --pkt FILE            exported .pkt to serve (required)
 *   --port N              server port (default 9000)
 *   --bind ADDR           address to listen on (default 0.0.0.0, all adapters)
 *   --expect all|ID,ID    stop once these units have downloaded (default: all units in the .pkt)
 *   --max-seconds N       give up after N seconds (default 600)
 *   --transmitter COMx    send the programming broadcast through this transmitter
 *   --address IP          server address sent to units
 *   --ssid NAME           Wi-Fi network units join
 *   --password-env VAR    environment variable holding the Wi-Fi password (default EMRICK_WIFI_PASSWORD;
 *                         unset or empty means an open network)
 *   --token N             programming token (default: random, as Designer does)
 *   --color R,G,B         verification colour (default 0,255,0)
 *   --resend-ms N         minimum time between broadcasts (default: ResendSchedule's 45000, as Designer)
 *   --resend-before-d3    resend the way Designer did before D3: every 20 s (unless --resend-ms), and the
 *                         first broadcast does not start the clock (which started when Designer opened),
 *                         so the first resend comes at the first check (~10 s)
 *   --server-delay-ms N   broadcast first and start the server N ms later (a stopped server)
 *   --reply-delay-ms N    hold every reply back N ms (a busy Designer)
 *   --header-gap-ms N     send the HTTP headers, then the body N ms later (a reply arriving in pieces)
 *   --count confirmed|served
 *                         when a unit counts as done: when it reports it saved its show (default, as Designer
 *                         since D6; needs firmware F11) or when the server has sent it (Designer before D6)
 *   --cut-first N        the first N downloads get half the reply, then the connection drops
 *                         (a server crash mid-download)
 *   --log FILE            also append the log to this file
 * </pre>
 */
public final class ProgrammingServerHarness {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final Map<String, String> opt;
    private final long start = System.currentTimeMillis();
    private PrintWriter logFile;

    private final Set<Integer> served = ConcurrentHashMap.newKeySet();
    private final Set<Integer> confirmed = ConcurrentHashMap.newKeySet();
    private boolean countServed;      // --count served: done when served, as Designer did before D6
    private Long sessionToken;        // reports must carry it; null (no transmitter) accepts any
    private Set<Integer> expected;
    private final CountDownLatch done = new CountDownLatch(1);
    private ResendSchedule resend;
    private boolean resendBeforeD3;
    private int broadcasts;
    private SerialPort transmitter;
    private byte[] progMessage;

    private ProgrammingServerHarness(Map<String, String> opt) {
        this.opt = opt;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                throw new IllegalArgumentException("unexpected argument " + a);
            }
            boolean flag = a.equals("--resend-before-d3");
            opt.put(a.substring(2), flag ? "true" : args[++i]);
        }
        System.exit(new ProgrammingServerHarness(opt).run());
    }

    private synchronized void log(String msg) {
        String line = LocalTime.now().format(TIME) + String.format(" +%7.2fs ", (System.currentTimeMillis() - start) / 1000.0) + msg;
        System.out.println(line);
        if (logFile != null) {
            logFile.println(line);
            logFile.flush();
        }
    }

    private int run() throws Exception {
        if (opt.containsKey("log")) {
            logFile = new PrintWriter(new FileWriter(opt.get("log"), StandardCharsets.UTF_8, true));
        }
        Path pkt = Path.of(require("pkt"));
        int port = Integer.parseInt(opt.getOrDefault("port", "9000"));
        String bind = opt.getOrDefault("bind", "0.0.0.0");
        long maxMs = Long.parseLong(opt.getOrDefault("max-seconds", "600")) * 1000;

        // Unpack the way runServer() does
        Path dir = Files.createTempDirectory("emrick-harness");
        Unzip.unzip(pkt.toString(), dir.toString() + "/");
        Set<Integer> inPkt;
        try (Stream<Path> s = Files.list(dir)) {
            inPkt = s.map(p -> p.getFileName().toString()).filter(n -> n.matches("\\d+"))
                    .map(Integer::parseInt).collect(Collectors.toCollection(TreeSet::new));
        }
        String exp = opt.getOrDefault("expect", "all");
        expected = exp.equals("all") ? inPkt
                : Arrays.stream(exp.split(",")).map(String::trim).map(Integer::parseInt).collect(Collectors.toCollection(TreeSet::new));
        log("serving " + inPkt.size() + " units from " + pkt.getFileName() + "; waiting for " + expected.size());

        countServed = opt.getOrDefault("count", "confirmed").equals("served");
        HttpHandler real = new GetHandler(dir.toString() + "/", new RequestCompleteListener() {
            @Override
            public void onRequestComplete(int id) {
                ProgrammingServerHarness.this.onRequestComplete(id);
            }

            @Override
            public void onUnitReport(int id, long token, int packets, boolean complete) {
                ProgrammingServerHarness.this.onUnitReport(id, token, packets, complete);
            }
        });
        int cutFirst = Integer.parseInt(opt.getOrDefault("cut-first", "0"));
        AtomicInteger cuts = new AtomicInteger();
        long replyDelayMs = Long.parseLong(opt.getOrDefault("reply-delay-ms", "0"));
        long headerGapMs = Long.parseLong(opt.getOrDefault("header-gap-ms", "0"));
        HttpHandler handler = exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            boolean showRequest = query != null && "/".equals(exchange.getRequestURI().getPath());  // not a /done report
            if (replyDelayMs > 0 && showRequest) {
                // A busy Designer: the reply starts late
                try {
                    Thread.sleep(replyDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (showRequest && query.startsWith("id=") && cuts.getAndIncrement() < cutFirst) {
                // Simulated crash mid-download: promise the whole reply, send half, drop the connection
                String id = query.substring(3);
                byte[] body = Files.readAllBytes(dir.resolve(id));
                exchange.sendResponseHeaders(200, body.length);
                OutputStream os = exchange.getResponseBody();
                os.write(body, 0, body.length / 2);
                os.flush();
                log("CUT id=" + id + " after " + body.length / 2 + " of " + body.length + " bytes");
                throw new IOException("simulated server crash mid-download");
            }
            if (headerGapMs > 0 && showRequest) {
                // A busy Designer or network: the HTTP headers go out, the body follows headerGapMs later
                OutputStream original = exchange.getResponseBody();
                exchange.setStreams(null, new FilterOutputStream(original) {
                    private boolean first = true;

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        if (first) {
                            first = false;
                            try {
                                Thread.sleep(headerGapMs);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        out.write(b, off, len);
                    }
                });
            }
            real.handle(exchange);
        };

        resendBeforeD3 = opt.containsKey("resend-before-d3");
        long resendMs = Long.parseLong(opt.getOrDefault("resend-ms",
                resendBeforeD3 ? "20000" : String.valueOf(ResendSchedule.RESEND_INTERVAL_MS)));
        resend = new ResendSchedule(resendMs);
        if (resendBeforeD3) {
            resend.broadcastSent(0);  // before D3 the clock started when Designer opened, long before
        }
        long serverDelayMs = Long.parseLong(opt.getOrDefault("server-delay-ms", "0"));
        if (opt.containsKey("transmitter")) {
            setUpBroadcast(port, inPkt.size());
            if (serverDelayMs > 0) {
                // Simulates a stopped server: nothing listens on the port until the delay is over
                broadcast("first");
                log("server stays off for " + serverDelayMs + " ms");
                Thread.sleep(serverDelayMs);
            }
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(bind, port), 250);
        server.createContext("/", handler);
        server.setExecutor(new ServerExecutor());
        server.start();
        log("server listening on " + bind + ":" + port);
        if (opt.containsKey("transmitter") && serverDelayMs == 0) {
            broadcast("first");
        }

        // Designer's noRequestTimer: re-check every 10 s even when no unit asks
        Thread timer = new Thread(() -> {
            while (done.getCount() > 0) {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    return;
                }
                onRequestComplete(-1);
            }
        }, "noRequestTimer");
        timer.setDaemon(true);
        timer.start();

        boolean finished = done.await(maxMs, TimeUnit.MILLISECONDS);
        if (finished && !countServed) {
            Thread.sleep(2000);   // as Designer since D6: the last units get their report replies first
        }
        server.stop(0);
        timer.interrupt();
        Set<Integer> missing = new TreeSet<>(expected);
        missing.removeAll(countServed ? served : confirmed);
        log((finished ? "DONE" : "TIMEOUT") + ": " + (expected.size() - missing.size()) + "/" + expected.size()
                + (countServed ? " units downloaded, " : " units confirmed, ") + broadcasts + " broadcasts" + (missing.isEmpty() ? "" : ", missing " + abbreviate(missing)));
        deleteTree(dir.toFile());
        if (logFile != null) {
            logFile.close();
        }
        return finished ? 0 : 2;
    }

    /** Same flow as MediaEditorGUI.onRequestComplete(), minus the window updates. */
    private synchronized void onRequestComplete(int id) {
        if (id != -1) {
            boolean first = served.add(id);
            log("SERVED id=" + id + (first ? "" : " (again)") + "  [" + served.stream().filter(expected::contains).count() + "/" + expected.size() + "]");
        }
        if ((countServed ? served : confirmed).containsAll(expected)) {
            done.countDown();
            return;
        }
        if (transmitter != null && resend.resendDue(System.currentTimeMillis())) {
            broadcast("resend");
        }
    }

    // D6: a unit's report after its download (firmware F11)
    private synchronized void onUnitReport(int id, long token, int packets, boolean complete) {
        if (sessionToken != null && token != sessionToken) {
            log("REPORT ignored: id=" + id + " token " + token + " is not this session's");
            return;
        }
        if (complete) {
            boolean first = confirmed.add(id);
            log("CONFIRMED id=" + id + " packets=" + packets + (first ? "" : " (again)") + "  ["
                    + confirmed.stream().filter(expected::contains).count() + "/" + expected.size() + "]");
        } else {
            log("INCOMPLETE id=" + id + " packets=" + packets);
        }
        onRequestComplete(-1);
    }

    private void setUpBroadcast(int port, int unitCount) {
        String address = require("address");
        String ssid = require("ssid");
        String pwVar = opt.getOrDefault("password-env", "EMRICK_WIFI_PASSWORD");
        String password = System.getenv(pwVar) == null ? "" : System.getenv(pwVar);
        long token = opt.containsKey("token") ? Long.parseLong(opt.get("token")) : new Random().nextInt(0, Integer.MAX_VALUE);
        sessionToken = token;
        int[] rgb = Arrays.stream(opt.getOrDefault("color", "0,255,0").split(",")).mapToInt(Integer::parseInt).toArray();

        // Same bytes as SerialTransmitter.enterProgMode(); id is the unit count, as runServer() passes it
        String str = "p" + address + "\n" + ssid + "\n" + password + "\n" + port + "\n" + unitCount + "\n"
                + token + "\n" + rgb[0] + "\n" + rgb[1] + "\n" + rgb[2] + "\n";
        progMessage = str.getBytes();
        transmitter = SerialPort.getCommPort(require("transmitter"));
        log("broadcast setup: transmitter=" + transmitter.getSystemPortName() + " address=" + address + " ssid=\"" + ssid
                + "\" password=" + (password.isEmpty() ? "(none)" : "(" + password.length() + " chars from " + pwVar + ")")
                + " port=" + port + " token=" + token + " color=" + rgb[0] + "," + rgb[1] + "," + rgb[2]);
    }

    /** Same port handling as SerialTransmitter.enterProgMode(). */
    private void broadcast(String why) {
        transmitter.clearRTS();
        transmitter.clearDTR();
        try {
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!transmitter.openPort()) {
            log("BROADCAST FAILED: port busy");
            return;
        }
        int written = 0;
        while (written < progMessage.length) {
            int n = transmitter.writeBytes(progMessage, progMessage.length - written, written);
            if (n < 0) {
                break;
            }
            written += n;
        }
        long deadline = System.currentTimeMillis() + 2000 + progMessage.length;
        while (transmitter.bytesAwaitingWrite() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        transmitter.closePort();
        broadcasts++;
        // Before D3, runServer() did not restart the clock for the first broadcast; resends did
        if (!why.equals("first") || !resendBeforeD3) {
            resend.broadcastSent(System.currentTimeMillis());
        }
        log("BROADCAST #" + broadcasts + " (" + why + ") " + written + "/" + progMessage.length + " bytes");
    }

    private String require(String key) {
        String v = opt.get(key);
        if (v == null || v.isEmpty()) {
            throw new IllegalArgumentException("--" + key + " is required");
        }
        return v;
    }

    private static String abbreviate(Set<Integer> ids) {
        String s = ids.toString();
        return s.length() > 200 ? s.substring(0, 200) + "...]" : s;
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                deleteTree(k);
            }
        }
        if (!f.delete()) {
            f.deleteOnExit();
        }
    }
}
