package org.emrick.project;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** wifiConfig.txt as written and read by the Wi-Fi credentials dialog. Passwords here are made up. */
class WifiCredentialsFileTest {
    @TempDir
    Path dir;

    private WifiCredentialsFile.Credentials roundTrip(String ssid, String password, String port) throws Exception {
        File f = dir.resolve("wifiConfig.txt").toFile();
        WifiCredentialsFile.write(f, ssid, password.toCharArray(), port);
        return WifiCredentialsFile.read(f);
    }

    @Test
    void writesTheFormatOlderDesignerBuildsRead() throws Exception {
        File f = dir.resolve("wifiConfig.txt").toFile();
        WifiCredentialsFile.write(f, "Emrick Wireless", "abc".toCharArray(), "9000");

        assertEquals("Emrick Wireless\n[a, b, c]\n9000\n", Files.readString(f.toPath(), StandardCharsets.US_ASCII));
    }

    @Test
    void readsAFileWrittenByAnOlderBuild() throws Exception {
        Path f = dir.resolve("wifiConfig.txt");
        Files.writeString(f, "Emrick Wireless\n[E, x, a, m, p, l, e, 1]\n8080\n", StandardCharsets.US_ASCII);

        WifiCredentialsFile.Credentials c = WifiCredentialsFile.read(f.toFile());

        assertEquals("Emrick Wireless", c.ssid());
        assertEquals("Example1", c.password());
        assertEquals("8080", c.port());
    }

    @Test
    void readsTheServerAddressLine() throws Exception {
        Path f = dir.resolve("wifiConfig.txt");
        Files.writeString(f, "Net\n[p, w]\n9000\n192.168.1.2\n", StandardCharsets.US_ASCII);

        WifiCredentialsFile.Credentials c = WifiCredentialsFile.read(f.toFile());

        assertEquals("Net", c.ssid());
        assertEquals("pw", c.password());
        assertEquals("9000", c.port());
        assertEquals("192.168.1.2", c.serverAddress());
    }

    @Test
    void aFileFromAnOlderBuildHasNoServerAddress() throws Exception {
        Path f = dir.resolve("wifiConfig.txt");
        Files.writeString(f, "Net\n[p, w]\n9000\n", StandardCharsets.US_ASCII);

        assertNull(WifiCredentialsFile.read(f.toFile()).serverAddress());
    }

    @Test
    void writesTheServerAddressAsAFourthLine() throws Exception {
        // Older builds read the first three lines and ignore this one
        File f = dir.resolve("wifiConfig.txt").toFile();
        WifiCredentialsFile.write(f, "Net", "abc".toCharArray(), "9000", "192.168.1.2");

        assertEquals("Net\n[a, b, c]\n9000\n192.168.1.2\n", Files.readString(f.toPath(), StandardCharsets.US_ASCII));
        assertEquals("192.168.1.2", WifiCredentialsFile.read(f).serverAddress());
    }

    @Test
    void noServerAddressWritesTheOldThreeLines() throws Exception {
        File f = dir.resolve("wifiConfig.txt").toFile();
        WifiCredentialsFile.write(f, "Net", "abc".toCharArray(), "9000", null);

        assertEquals("Net\n[a, b, c]\n9000\n", Files.readString(f.toPath(), StandardCharsets.US_ASCII));
    }

    @Test
    void anEmptyPasswordMeansAnOpenNetwork() throws Exception {
        assertEquals("", roundTrip("Emrick Wireless", "", "8080").password());
    }

    @Test
    void passwordsWithCommasSpacesAndBracketsSurviveARoundTrip() throws Exception {
        String[] passwords = {"a, b", "a,  b", "x,y", "a,", ", ", "[]", "[a, b]", " lead", "trail ", "p@ss w0rd!", ",,,"};
        for (String p : passwords) {
            assertEquals(p, roundTrip("Net", p, "9000").password(), "password: \"" + p + "\"");
        }
    }

    @Test
    void randomPrintablePasswordsSurviveARoundTrip() throws Exception {
        Random r = new Random(12345);
        String alphabet = " ,[]abcXYZ019!@#";
        for (int i = 0; i < 500; i++) {
            StringBuilder sb = new StringBuilder();
            int len = 1 + r.nextInt(12);
            for (int k = 0; k < len; k++) {
                sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
            }
            String p = sb.toString();
            assertEquals(p, roundTrip("Net", p, "9000").password(), "password: \"" + p + "\"");
        }
    }

    @Test
    void aFileWithoutAPasswordLineThrows() throws Exception {
        // Unchanged from the original dialog code: a truncated file is not handled.
        Path f = dir.resolve("wifiConfig.txt");
        Files.writeString(f, "Net\n", StandardCharsets.US_ASCII);

        assertThrows(NullPointerException.class, () -> WifiCredentialsFile.read(f.toFile()));
    }
}
