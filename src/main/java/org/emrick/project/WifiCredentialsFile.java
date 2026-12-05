package org.emrick.project;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Arrays;

/**
 * Reads and writes wifiConfig.txt, the saved Wi-Fi credentials for Wi-Fi programming.
 * <p>
 * Format, one value per line: SSID, password, server port. The password is stored as
 * {@code Arrays.toString(char[])}, for example {@code [a, b, c]}. Encryption is not yet implemented.
 */
final class WifiCredentialsFile {

    /** The saved values, as text for the dialog fields. Any of them may be null if the file is short. */
    record Credentials(String ssid, String password, String port) {}

    private WifiCredentialsFile() {}

    /**
     * Reads the saved credentials.
     *
     * @throws NullPointerException if the file has no password line (unchanged from the original dialog code)
     */
    static Credentials read(File file) throws IOException {
        try (BufferedReader bfr = new BufferedReader(new FileReader(file))) {
            String ssid = bfr.readLine();
            StringBuilder pass = new StringBuilder(bfr.readLine());
            String[] tmp = pass.toString().split(", ");
            pass = new StringBuilder();
            for (String s : tmp) {
                pass.append(s);
            }
            String password = pass.substring(1, pass.length() - 1);
            String port = bfr.readLine();
            return new Credentials(ssid, password, port);
        }
    }

    static void write(File file, String ssid, char[] password, String port) throws IOException {
        try (BufferedWriter bfw = new BufferedWriter(new FileWriter(file))) {
            String out = ssid + "\n" + Arrays.toString(password) + "\n" + port + "\n";
            bfw.write(out);
            bfw.flush();
        }
    }
}
