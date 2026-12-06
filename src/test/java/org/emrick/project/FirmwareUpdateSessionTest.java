package org.emrick.project;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * OD1: the firmware update server, as a unit sees it (OtaUpdate.cpp): the firmware with its version and
 * MD5, 503 + Retry-After when every download slot is taken, and the done / failed reports.
 */
class FirmwareUpdateSessionTest {
    @TempDir
    Path dir;

    private FirmwareUpdateSession session;
    private int port;
    private byte[] image;
    private File known;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        image = new byte[300_000];
        for (int i = 0; i < image.length; i++) {
            image[i] = (byte) (i * 31 + 7);
        }
        known = dir.resolve("firmwareBoards.txt").toFile();
        FirmwareUpdateSession.Firmware fw = new FirmwareUpdateSession.Firmware("abc1234", "abc1234 (12-05-2026)", image,
                md5(image), "test", false);
        session = new FirmwareUpdateSession(new NoHost(), fw, null, "Net", "pw", "127.0.0.1", port, known);
        session.startHttp();
    }

    @AfterEach
    void stop() {
        session.stopHttp();
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String md5(byte[] data) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte b : MessageDigest.getInstance("MD5").digest(data)) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    @Test
    void servesTheFirmwareWithVersionAndMd5() throws Exception {
        HttpResponse<byte[]> r = get("/firmware?id=12&ver=abc1234");
        assertEquals(200, r.statusCode());
        assertArrayEquals(image, r.body());
        assertEquals(String.valueOf(image.length), r.headers().firstValue("Content-Length").orElse(""));
        assertEquals("abc1234", r.headers().firstValue("X-Firmware-Commit").orElse(""));
        assertEquals(md5(image), r.headers().firstValue("X-Firmware-MD5").orElse(""));
        assertEquals(32, r.headers().firstValue("X-Firmware-MD5").orElse("").length());
        assertEquals(FirmwareUpdateSession.MAX_DOWNLOADS, session.downloadSlots.availablePermits(), "slot given back");
    }

    @Test
    void busyWhenEverySlotIsTaken() throws Exception {
        session.downloadSlots.acquire(FirmwareUpdateSession.MAX_DOWNLOADS);
        try {
            HttpResponse<byte[]> r = get("/firmware?id=12&ver=abc1234");
            assertEquals(503, r.statusCode());
            int wait = Integer.parseInt(r.headers().firstValue("Retry-After").orElse("-1"));
            assertTrue(wait >= 10 && wait < 20, "Retry-After " + wait);
        } finally {
            session.downloadSlots.release(FirmwareUpdateSession.MAX_DOWNLOADS);
        }
        assertEquals(200, get("/firmware?id=12&ver=abc1234").statusCode());
    }

    @Test
    void doneReportsAreRememberedOnePerUnit() throws Exception {
        Files.writeString(known.toPath(), "0000000 5\n0000000 6\n");
        assertEquals(200, get("/fw-done?id=5&ver=abc1234&how=updated").statusCode());
        assertEquals(200, get("/fw-done?id=7&ver=ABC1234&how=current").statusCode());
        assertEquals(200, get("/fw-done?id=8&ver=fffffff&how=updated").statusCode());   // another version: not recorded
        assertEquals(java.util.Set.of(5, 7), session.knownCurrentForTest());
        List<String> lines = Files.readAllLines(known.toPath());
        assertEquals(List.of("0000000 6", "abc1234 5", "abc1234 7"), lines);
    }

    @Test
    void failedReportsAndOtherPaths() throws Exception {
        assertEquals(200, get("/fw-failed?id=9&ver=abc1234&why=cut-off").statusCode());
        assertEquals(404, get("/?id=9").statusCode());            // a unit on older firmware asking for a show
        assertEquals(400, get("/firmware?ver=abc1234").statusCode());
        assertTrue(session.knownCurrentForTest().isEmpty());
    }

    @Test
    void onlyFirmwareWithOtaCodeIsSent() {
        assertFalse(FirmwareUpdateSession.supportsOta(image), "an image without the OTA code");
        assertFalse(FirmwareUpdateSession.supportsOta(new byte[0]));
        byte[] marker = "/fw-done?id=".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] withOta = image.clone();
        System.arraycopy(marker, 0, withOta, withOta.length - marker.length, marker.length);   // at the very end
        assertTrue(FirmwareUpdateSession.supportsOta(withOta));
        byte[] partial = image.clone();
        System.arraycopy(marker, 0, partial, partial.length - marker.length + 1, marker.length - 1);   // cut short
        assertFalse(FirmwareUpdateSession.supportsOta(partial));
    }

    private static final class NoHost implements FirmwareUpdateSession.Host {
        public JFrame frame() { return null; }
        public List<LEDStrip> strips() { return new ArrayList<>(); }
        public SerialTransmitter transmitter() { return null; }
        public boolean firewallAllows(int port, WifiProgrammingDialogs.Wizard wizard) { return true; }
        public boolean programmingRunning() { return false; }
        public void sysMsg(String text) { }
        public void massReset() { }
    }
}
