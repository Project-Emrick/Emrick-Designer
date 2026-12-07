package org.emrick.project;

import org.emrick.project.actions.LEDConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Board IDs over Wi-Fi: the server as a unit sees it (AssignId.cpp). The unit sends its label and gets the ID
 * and position the show gives that label; labels not in the show, missing labels and a second unit with the
 * same label get 404/409 and are left as they are.
 */
class BoardIdSessionTest {

    private BoardIdSession session;
    private int port;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<LEDStrip> show = new ArrayList<>();

    private static LEDStrip strip(int id, String symbol, int number, String side) {
        LEDConfig c = new LEDConfig();
        c.setLabel(side);
        return new LEDStrip(id, new Performer(symbol, number, id), c);
    }

    @BeforeEach
    void start() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        show.add(strip(40, "T", 10, "L"));
        show.add(strip(41, "T", 10, "R"));
        show.add(strip(7, "^", 4, "L"));    // one physical unit, labelled L
        show.add(strip(0, "C", 1, "L"));
        session = new BoardIdSession(new ShowHost(show), null, "Net", "pw", "127.0.0.1", port);
        session.startHttp();
    }

    @AfterEach
    void stop() {
        session.stopHttp();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void labelGetsItsIdAndPosition() throws Exception {
        HttpResponse<String> r = get("/assign?label=T10L&mac=AA%3A01&id=150&pos=L&ver=x");
        assertEquals(200, r.statusCode());
        assertEquals("40,L\n", r.body());
        assertEquals("41,R\n", get("/assign?label=T10R&mac=AA%3A02&id=0&pos=L").body());
        assertEquals("0,L\n", get("/assign?label=C1L&mac=AA%3A03&id=0&pos=L").body());
    }

    @Test
    void labelMatchIgnoresCaseAndUrlEncoding() throws Exception {
        HttpResponse<String> r = get("/assign?label=%5E4L&mac=AA%3A04&id=3&pos=L");   // ^4L as the unit sends it
        assertEquals(200, r.statusCode());
        assertEquals("7,L\n", r.body());
        assertEquals("40,L\n", get("/assign?label=t10l&mac=AA%3A01&id=3&pos=L").body());
    }

    @Test
    void notInShowAndNoLabelAreLeftAlone() throws Exception {
        HttpResponse<String> r = get("/assign?label=T99L&mac=AA%3A05&id=12&pos=L");
        assertEquals(404, r.statusCode());
        assertEquals("not-in-show\n", r.body());
        r = get("/assign?label=&mac=AA%3A06&id=0&pos=L");
        assertEquals(404, r.statusCode());
        assertEquals("no-label\n", r.body());
        assertEquals(2, session.leftAsTheyAre());
        get("/assign?label=T99L&mac=AA%3A05&id=12&pos=L");   // the same unit again: still one tile
        assertEquals(2, session.leftAsTheyAre());
    }

    @Test
    void aSecondUnitWithTheSameLabelIsRefused() throws Exception {
        assertEquals(200, get("/assign?label=T10L&mac=AA%3A01&id=1&pos=L").statusCode());
        assertEquals(200, get("/assign?label=T10L&mac=AA%3A01&id=1&pos=L").statusCode(), "the same unit may ask again");
        HttpResponse<String> r = get("/assign?label=T10L&mac=BB%3A02&id=2&pos=L");
        assertEquals(409, r.statusCode());
        assertEquals("duplicate\n", r.body());
    }

    @Test
    void duplicateLabelsInTheShowAreFound() {
        List<LEDStrip> strips = new ArrayList<>(show);
        strips.add(strip(99, "T", 10, "L"));
        assertEquals(Set.of("T10L"), BoardIdSession.duplicateLabels(strips));
        assertTrue(BoardIdSession.duplicateLabels(show).isEmpty());
    }

    @Test
    void positionComesFromTheShowOrDefaultsToL() {
        assertEquals("R", BoardIdSession.positionFor(strip(1, "T", 1, "R")));
        assertEquals("L", BoardIdSession.positionFor(strip(1, "T", 1, "")));
        assertEquals("L", BoardIdSession.positionFor(strip(1, "T", 1, "L R")));
    }

    @Test
    void finishesWhenEveryBoardReportsDone() throws Exception {
        assertFalse(session.allDone());
        String[][] units = {{"T10L", "40", "150"}, {"T10R", "41", "41"}, {"%5E4L", "7", "3"}, {"C1L", "0", "0"}};
        for (String[] u : units) {
            assertEquals(200, get("/assign?label=" + u[0] + "&mac=M" + u[1] + "&id=" + u[2] + "&pos=L").statusCode());
            assertFalse(session.allDone(), "asking is not done");
        }
        for (String[] u : units) {
            String how = u[1].equals(u[2]) ? "unchanged" : "changed";
            assertEquals(200, get("/assign-done?label=" + u[0] + "&mac=M" + u[1] + "&id=" + u[1] + "&old=" + u[2] + "&how=" + how).statusCode());
        }
        assertTrue(session.allDone());
    }

    @Test
    void aDoneReportWithTheWrongIdDoesNotCount() throws Exception {
        get("/assign?label=C1L&mac=M0&id=5&pos=L");
        get("/assign-done?label=C1L&mac=M0&id=5&old=5&how=unchanged");
        for (String[] u : new String[][] {{"T10L", "40"}, {"T10R", "41"}, {"%5E4L", "7"}}) {
            get("/assign-done?label=" + u[0] + "&mac=M&id=" + u[1] + "&old=1&how=changed");
        }
        assertFalse(session.allDone());
    }

    @Test
    void otherPathsAre404() throws Exception {
        assertEquals(404, get("/?id=3").statusCode());
        assertEquals(404, get("/firmware?id=3").statusCode());
    }

    private record ShowHost(List<LEDStrip> strips) implements FirmwareUpdateSession.Host {
        public JFrame frame() { return null; }
        public SerialTransmitter transmitter() { return null; }
        public boolean firewallAllows(int port, WifiProgrammingDialogs.Wizard wizard) { return true; }
        public boolean programmingRunning() { return false; }
        public void sysMsg(String text) { }
        public void massReset() { }
    }
}
