package org.emrick.project;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The programming server's reply to a unit, set up the way MediaEditorGUI.runServer() does it
 * (GetHandler on "/", one thread per request), but bound to loopback only.
 */
class GetHandlerTest {
    @TempDir
    Path pktDir;

    private HttpServer server;
    private final List<Integer> completed = new CopyOnWriteArrayList<>();
    private final List<String> reports = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 250);
        server.createContext("/", new GetHandler(pktDir.toString() + "/", new RequestCompleteListener() {
            @Override
            public void onRequestComplete(int id) {
                completed.add(id);
            }

            @Override
            public void onUnitReport(int id, long token, int packets, boolean complete) {
                reports.add(id + "," + token + "," + packets + "," + complete);
            }
        }));
        server.setExecutor(new ServerExecutor());
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private int port() {
        return server.getAddress().getPort();
    }

    // The handler reports a unit after closing the reply, so the client can finish first: wait a moment
    private List<Integer> awaitCompleted(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (completed.size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        return List.copyOf(completed);
    }

    @Test
    void servesTheUnitsFileAndReportsTheId() throws Exception {
        String show = "Pkt_count: 2\nSize: 0, Strip_id: 5, Set_id: 0, Flags: 3\nSize: 0, Strip_id: 5, Set_id: 1, Flags: 3\n";
        Files.writeString(pktDir.resolve("5"), show, StandardCharsets.US_ASCII);

        FirmwareHttpClient.Reply r = FirmwareHttpClient.get(port(), "/?id=5");

        assertEquals(200, r.status());
        assertEquals(show, r.bodyText());
        assertEquals(String.valueOf(show.length()), r.headers().get("content-length"));
        assertEquals(List.of(5), awaitCompleted(1));
    }

    @Test
    void endsEveryLineWithLfIncludingTheLast() throws Exception {
        Files.writeString(pktDir.resolve("7"), "Pkt_count: 1\r\nSize: 0, Strip_id: 7", StandardCharsets.US_ASCII);

        FirmwareHttpClient.Reply r = FirmwareHttpClient.get(port(), "/?id=7");

        assertEquals(200, r.status());
        assertEquals("Pkt_count: 1\nSize: 0, Strip_id: 7\n", r.bodyText());
    }

    @Test
    void anEmptyFileGivesAnEmptyBody() throws Exception {
        Files.write(pktDir.resolve("9"), new byte[0]);

        FirmwareHttpClient.Reply r = FirmwareHttpClient.get(port(), "/?id=9");

        assertEquals(200, r.status());
        assertArrayEquals(new byte[0], r.body());
        assertEquals(List.of(9), awaitCompleted(1));
    }

    @Test
    void withoutAQuerySaysTheServerIsRunning() throws Exception {
        FirmwareHttpClient.Reply r = FirmwareHttpClient.get(port(), "/");

        assertEquals(200, r.status());
        assertEquals("Server is running", r.bodyText());
        assertTrue(completed.isEmpty());
    }

    @Test
    void aMissingFileGetsA404AndIsNotCounted() throws Exception {
        // Before D1 the handler threw FileNotFoundException and the unit got no reply at all
        FirmwareHttpClient.Reply r = FirmwareHttpClient.get("127.0.0.1", port(), "/?id=404", 5000);

        assertEquals(404, r.status());
        assertTrue(completed.isEmpty());
    }

    @Test
    void aQueryThatIsNotANumericIdGetsA404() throws Exception {
        Files.writeString(pktDir.resolve("5"), "Pkt_count: 0\n", StandardCharsets.US_ASCII);

        for (String path : new String[] {"/?id=", "/?id=abc", "/?id=../5", "/?x=5", "/?id"}) {
            FirmwareHttpClient.Reply r = FirmwareHttpClient.get("127.0.0.1", port(), path, 5000);
            assertEquals(404, r.status(), path);
        }
        assertTrue(completed.isEmpty());
    }

    @Test
    void aUnitReportsItsSavedShow() throws Exception {
        FirmwareHttpClient.Reply r = FirmwareHttpClient.get("127.0.0.1", port(), "/done?id=222&token=2147483647&packets=463", 5000);

        assertEquals(200, r.status());
        assertEquals("OK", r.bodyText());
        assertEquals(List.of("222,2147483647,463,true"), awaitReports(1));
        assertTrue(completed.isEmpty(), "a report is not a download");
    }

    @Test
    void aUnitReportsAnIncompleteDownload() throws Exception {
        FirmwareHttpClient.Reply r = FirmwareHttpClient.get("127.0.0.1", port(), "/incomplete?id=7&token=55&packets=231", 5000);

        assertEquals(200, r.status());
        assertEquals(List.of("7,55,231,false"), awaitReports(1));
    }

    @Test
    void aReportCountsEvenIfTheUnitHangsUpAtOnce() throws Exception {
        // Found in the 150-unit load test: 12 of 150 reports were lost when they were recorded after the reply
        for (int i = 0; i < 50; i++) {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", port())) {
                s.getOutputStream().write(("GET /done?id=" + i + "&token=9&packets=1 HTTP/1.1\r\nHost:x\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                // Like the firmware: read the status line, then hang up hard
                java.io.InputStream in = s.getInputStream();
                int c;
                while ((c = in.read()) != -1 && c != '\n') {
                    // skip
                }
                s.setSoLinger(true, 0);
            }
        }
        assertEquals(50, awaitReports(50).size());
    }

    @Test
    void aMalformedReportGetsA404() throws Exception {
        for (String path : new String[] {"/done?id=7", "/done?id=7&token=x&packets=1", "/done?id=../7&token=1&packets=1", "/done"}) {
            assertEquals(404, FirmwareHttpClient.get("127.0.0.1", port(), path, 5000).status(), path);
        }
        assertTrue(reports.isEmpty());
    }

    private List<String> awaitReports(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (reports.size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        return List.copyOf(reports);
    }

    @Test
    void aBigShowIsServedWhole() throws Exception {
        // About the size of a large unit's show; String += made this slow
        StringBuilder show = new StringBuilder("Pkt_count: 20000\n");
        for (int i = 0; i < 20000; i++) {
            show.append("Size: 0, Strip_id: 3, Set_id: ").append(i).append(", Flags: 29, Delay: 6063\n");
        }
        Files.writeString(pktDir.resolve("3"), show, StandardCharsets.US_ASCII);

        FirmwareHttpClient.Reply r = FirmwareHttpClient.get("127.0.0.1", port(), "/?id=3", 10000);

        assertEquals(200, r.status());
        assertEquals(show.toString(), r.bodyText());
        assertEquals(List.of(3), awaitCompleted(1));
    }
}
