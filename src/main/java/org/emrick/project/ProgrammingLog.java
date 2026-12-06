package org.emrick.project;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;

/**
 * D10: a log of each Wi-Fi programming session, for working out afterwards why a unit didn't program.
 *
 * One file per session in the "logs" folder next to Designer's other settings
 * (wifi-programming-YYYYMMDD-HHMMSS.log), each line timestamped to the millisecond. Every line is also
 * printed with a "[wifi]" prefix, so it shows in Developer Mode's Emrick Designer log. The Wi-Fi password
 * is never written: only whether there is one and its length. Thread-safe; the server threads log too.
 */
final class ProgrammingLog {
    private static final int KEEP_FILES = 50;
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS");

    private static BufferedWriter writer;
    private static File file;

    private ProgrammingLog() {
    }

    /** Starts a new session's file (ending any open one). Logging still prints if the file can't be made. */
    static synchronized void start(String what) {
        end();
        try {
            File dir = new File(PathConverter.pathConverter("logs/", false));
            dir.mkdirs();
            pruneOldFiles(dir);
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
            file = new File(dir, "wifi-programming-" + stamp + ".log");
            writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            System.out.println("[wifi] could not create the programming log file: " + e);
            writer = null;
            file = null;
        }
        log("=== " + what + " ===");
        log("Emrick Designer, Java " + System.getProperty("java.version") + ", " + System.getProperty("os.name")
                + " " + System.getProperty("os.version"));
    }

    static synchronized void log(String message) {
        System.out.println("[wifi] " + message);
        if (writer == null) {
            return;
        }
        try {
            writer.write(TIME.format(new Date()) + "  " + message);
            writer.newLine();
            writer.flush();   // a crash or a closed laptop keeps everything up to here
        } catch (IOException e) {
            System.out.println("[wifi] could not write the programming log: " + e);
            writer = null;
        }
    }

    /** The current (or last) session's file, or null. */
    static synchronized File file() {
        return file;
    }

    static synchronized void end() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
            }
            writer = null;
        }
    }

    /** "none" or "12 characters": enough to spot an empty or mistyped password without writing it down. */
    static String describePassword(String password) {
        return password == null || password.isEmpty() ? "none (open network)" : password.length() + " characters";
    }

    private static void pruneOldFiles(File dir) {
        File[] old = dir.listFiles((d, name) -> name.startsWith("wifi-programming-") && name.endsWith(".log"));
        if (old == null || old.length < KEEP_FILES) {
            return;
        }
        Arrays.sort(old, Comparator.comparing(File::getName));
        for (int i = 0; i <= old.length - KEEP_FILES; i++) {
            old[i].delete();
        }
    }
}
