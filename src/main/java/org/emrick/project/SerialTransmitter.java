package org.emrick.project;

import com.fazecast.jSerialComm.SerialPort;
import org.emrick.project.dev.UnitPort;

import java.awt.*;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;

public class SerialTransmitter {
    private SerialPort sp;
    private String type;
    public SerialTransmitter() {
        SerialPort[] sps = SerialPort.getCommPorts();
        for (SerialPort s : sps) {
            if (s.getDescriptivePortName().toLowerCase().contains("cp210")) {
                sp = s;
                type = getBoardType(sp.getDescriptivePortName());
                break;
            }
            type = "";
        }
        if (sp == null) {

            sp = SerialPort.getCommPorts()[0];
        }
    }

    /**
     * A unit the hardware scan already identified. No probing: every probe can reset the unit, and the old
     * constructor probed the first Emrick port again for every port scanned.
     */
    SerialTransmitter(SerialPort port, String type) {
        this.sp = port;
        this.type = type;
    }

    /** How long a write may take no bytes before it counts as failed (the transmitter stopped reading USB). */
    static final long WRITE_STALL_MS = 3000;

    /** Where writeFully writes: SerialPort.writeBytes(buffer, count, offset), or a fake in the test. */
    interface ByteSink {
        int write(byte[] data, int count, int offset);
    }

    /**
     * Writes every byte, looping in case the driver accepts only part of the buffer in one call.
     * @return number of bytes written, or -1 on failure
     */
    private static int writeFully(SerialPort port, byte[] data) {
        return writeFully(port::writeBytes, data, WRITE_STALL_MS, System::currentTimeMillis);
    }

    /**
     * As above. Gives up (-1) when no byte has gone out for stallMs: before, a port that kept taking 0 bytes
     * made this loop forever, and every later broadcast waited behind it (resends that never went out).
     */
    static int writeFully(ByteSink sink, byte[] data, long stallMs, java.util.function.LongSupplier clock) {
        int written = 0;
        long lastProgress = clock.getAsLong();
        while (written < data.length) {
            int n = sink.write(data, data.length - written, written);
            if (n < 0) {
                return -1;
            }
            if (n > 0) {
                written += n;
                lastProgress = clock.getAsLong();
            } else if (clock.getAsLong() - lastProgress >= stallMs) {
                return -1;
            } else {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
        }
        return written;
    }

    /**
     * Sends one broadcast command to the transmitter: open the port, write, wait for it to leave the PC,
     * close. False (and the reason on the console) if the port didn't open, the write failed or stalled, or
     * the whole send took longer than its limit: then the port is closed, so the next broadcast opens it
     * fresh instead of waiting forever behind this one.
     */
    private boolean sendCommand(String what, String command) {
        byte[] out = command.getBytes();
        sp.clearRTS();
        sp.clearDTR();
        try {
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!sp.openPort()) {
            System.out.println(what + ": could not open " + sp.getSystemPortName() + " (busy or unplugged)");
            return false;
        }
        // A write blocked inside the serial driver can't be interrupted; closing the port ends it
        java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        long limitMs = 2 * WRITE_STALL_MS + 2000 + out.length;
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(limitMs);
                timedOut.set(true);
                sp.closePort();
            } catch (InterruptedException ignored) {
            }
        }, "Transmitter send limit");
        watchdog.setDaemon(true);
        watchdog.start();
        int n;
        try {
            n = writeFully(sp, out);
            if (n == out.length) {
                drainOutput(sp, out.length);
            }
        } finally {
            watchdog.interrupt();
            sp.closePort();
        }
        boolean ok = n == out.length && !timedOut.get();
        if (!ok) {
            System.out.println(what + ": could not write to the transmitter on " + sp.getSystemPortName()
                    + (timedOut.get() ? " (took longer than " + limitMs + " ms)" : " (it stopped taking bytes)"));
        }
        return ok;
    }

    /**
     * Blocks until everything written has actually left the PC, so the port can be safely closed.
     * Do not call flushIOBuffers() after a write: on Windows it purges bytes still queued for
     * transmission, which silently cut off the tail of long writes such as a full show upload.
     */
    private static void drainOutput(SerialPort port, int byteCount) {
        // ~1 ms per byte covers even 9600 baud, plus headroom
        long deadline = System.currentTimeMillis() + 2000 + byteCount;
        try {
            while (port.bytesAwaitingWrite() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            // Give the USB-UART bridge time to shift out its last buffered bytes before close
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static SerialPort[] getPortNames() {
        return SerialPort.getCommPorts();
    }

    public boolean setSerialPort(String port) {
        SerialPort[] allPorts = SerialPort.getCommPorts();
        SerialPort s = null;
        for (SerialPort p : allPorts) {
            if (p.getDescriptivePortName().equals(port)) {
                s = p;
            }
        }
        if (s != null) {
            if (s.getDescriptivePortName().toLowerCase().contains("cp210")) {
                sp = s;
                type = getBoardType(sp.getDescriptivePortName());
                System.out.println(type);
                return true;
            }
        }
        return false;
    }

    public SerialPort getSerialPort() {
        return sp;
    }

    /** D10: the port's name (e.g. COM5), for the programming log. */
    public String getPortName() {
        return sp == null ? "no port" : sp.getSystemPortName();
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public void writeBoardID(String boardID, String position) {
        String query = "b" + boardID + "," + position + "\n";
        sp.setDTR();
        sp.setRTS();
        if (!sp.openPort()) {
            System.out.println("Port is busy");
            return;
        }
        sp.closePort();
        sp.clearDTR();
        sp.clearRTS();
        sp.openPort();
        sp.flushIOBuffers();
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
        byte[] out = query.getBytes();
        writeFully(sp, out);
        drainOutput(sp, out.length);
        sp.closePort();
    }

    /**
     * Stores the board label (e.g. T10L) on a receiver so it can identify itself without a project open.
     * Sent as a runtime command after boot, so receivers on firmware without label support simply ignore it.
     * @return true if the receiver confirmed the label
     */
    public boolean writeLabel(String label) {
        if (label == null || label.isBlank()) {
            return false;
        }
        String reply = org.emrick.project.dev.UnitPort.sendCommand(sp, "label " + label.trim(), "@OK label", 8000);
        return reply != null;
    }

    public void writeLEDCount(String ledCount) {
        String query = "l" + ledCount + "\n";
        sp.setDTR();
        sp.setRTS();
        if (!sp.openPort()) {
            System.out.println("Port is busy");
            return;
        }
        sp.closePort();
        sp.clearDTR();
        sp.clearRTS();
        sp.openPort();
        sp.flushIOBuffers();
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
        byte[] out = query.getBytes();
        writeFully(sp, out);
        drainOutput(sp, out.length);
        sp.closePort();
    }

    private boolean inPreviewMode = false;

    /** Resets the Receiver into hardware Preview Mode. Idempotent; leaves the port open for subsequent packets. */
    public void enterPreviewMode() {
        if (inPreviewMode) return;
        String query = "e\n";
        sp.setDTR();
        sp.setRTS();
        if (!sp.openPort()) {
            System.out.println("Port is busy");
            return;
        }
        sp.closePort();
        sp.clearDTR();
        sp.clearRTS();
        sp.openPort();
        sp.flushIOBuffers();
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
        byte[] out = query.getBytes();
        writeFully(sp, out);
        drainOutput(sp, out.length);
        inPreviewMode = true;
    }

    /** Sends one packet line (Packet::fromString format) to be rendered immediately by the Receiver. */
    public void writePreviewPacket(String packetLine) {
        if (!inPreviewMode) {
            enterPreviewMode();
        }
        String query = packetLine + "\n";
        byte[] out = query.getBytes();
        writeFully(sp, out);
        drainOutput(sp, out.length);
    }

    /** Tells the Receiver to leave Preview Mode and resume normal operation. */
    public void exitPreviewMode() {
        if (!inPreviewMode) return;
        String query = "stop\n";
        byte[] out = query.getBytes();
        writeFully(sp, out);
        drainOutput(sp, out.length);
        sp.closePort();
        inPreviewMode = false;
    }

    public void writeShow(String token, String show) {
        String query = "p" + token + "," + show + "\n";
        System.out.println("data written to serial: \n" + query);
        sp.setDTR();
        sp.setRTS();
        if (!sp.openPort()) {
            System.out.println("Port is busy");
            return;
        }
        sp.closePort();
        sp.clearDTR();
        sp.clearRTS();
        sp.openPort();
        sp.flushIOBuffers();
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
        byte[] out = query.getBytes();
        writeFully(sp, out);
        drainOutput(sp, out.length);
        sp.closePort();
    }


    public String getBoardType(String port) {
        SerialPort[] allPorts = SerialPort.getCommPorts();
        SerialPort s = null;
        for (SerialPort p : allPorts) {
            if (p.getDescriptivePortName().equals(port)) {
                s = p;
            }
        }

        return s == null ? "" : probeBoardType(s);
    }

    /**
     * Same probe Developer Mode uses: it retries through the boot window and ignores boot messages, where a
     * single timed read could miss the reply and report no board.
     *
     * @return "Transmitter", "Receiver", or "" (not an Emrick unit, busy, or not answering)
     */
    static String probeBoardType(SerialPort s) {
        if (!s.getDescriptivePortName().toLowerCase().contains("cp210x")) {
            return "";
        }
        String owner = UnitPort.ownerOf(s.getSystemPortName());
        if (owner != null) {
            // Developer Mode is using it and already knows what it is
            String known = UnitPort.knownType(s.getSystemPortName());
            System.out.println(s.getSystemPortName() + " is in use by Developer Mode (" + owner + ")"
                    + (known != null && !UnitPort.UNKNOWN.equals(known) ? "; it found a " + known : ""));
            return known != null && !UnitPort.UNKNOWN.equals(known) ? known : "";
        }
        // Reserve the port so Developer Mode doesn't read the unit while this probe resets it (and the reverse)
        if (!UnitPort.claim(s.getSystemPortName(), "Hardware scan")) {
            String known = UnitPort.knownType(s.getSystemPortName());
            return known != null && !UnitPort.UNKNOWN.equals(known) ? known : "";
        }
        String type;
        try {
            type = UnitPort.probeType(s);
        } finally {
            UnitPort.release(s.getSystemPortName(), "Hardware scan");
        }
        if (UnitPort.UNKNOWN.equals(type)) {
            String problem = UnitPort.openProblem(s.getSystemPortName());
            System.out.println("No board type reply on " + s.getSystemPortName() + (problem != null ? ": " + problem : ""));
            return "";
        }
        return type;
    }

    public void writeSet(int set) {
        sp.clearRTS();
        sp.clearDTR();
        if (!sp.openPort()) {
            System.out.println("Port is busy");
        }
        String str = "s" + set + "\n";
        byte[] out = str.getBytes();
        writeFully(sp, out);
        drainOutput(sp, out.length);
        sp.closePort();
    }

    /** Sends the programming packet with what Windows reports as this PC's address (before D2). */
    public synchronized boolean enterProgMode(String ssid, String password, int port, int id, long token, Color verificationColor) {
        try {
            return enterProgMode(InetAddress.getLocalHost().getHostAddress(), ssid, password, port, id, token, verificationColor);
        } catch (UnknownHostException uhe) {
            throw new RuntimeException(uhe);
        }
    }

    /** D2: sends the programming packet telling units to download from serverAddress. False if it didn't reach the transmitter. */
    public synchronized boolean enterProgMode(String serverAddress, String ssid, String password, int port, int id, long token, Color verificationColor) {
        System.out.println("Programming broadcast: units download from " + serverAddress + ":" + port);
        String str = "p";
        str += serverAddress + "\n" + ssid + "\n" + password + "\n" + port + "\n" + id + "\n"
                + token + "\n" + verificationColor.getRed() + "\n" + verificationColor.getGreen() + "\n" + verificationColor.getBlue() + "\n";
        return sendCommand("Programming broadcast", str);
    }

    /**
     * OD2: tells units to update to firmware {@code commit}, downloading it from serverAddress:port. The
     * transmitter (command 'u', OT1) broadcasts FIRMWARE_UPDATE. The password is not printed.
     */
    public synchronized boolean sendFirmwareUpdate(String serverAddress, String ssid, String password, int port, long token, String commit) {
        System.out.println("Firmware update broadcast: " + commit + ", units download from " + serverAddress + ":" + port);
        String str = "u" + serverAddress + "\n" + ssid + "\n" + password + "\n" + port + "\n" + token + "\n" + commit + "\n";
        return sendCommand("Firmware update broadcast", str);
    }

    /** Board IDs over Wi-Fi: every unit asks the server at serverAddress:port for the ID its label has. */
    public synchronized boolean sendAssignIds(String serverAddress, String ssid, String password, int port, long token) {
        System.out.println("Board ID broadcast: units ask " + serverAddress + ":" + port);
        String str = "a" + serverAddress + "\n" + ssid + "\n" + password + "\n" + port + "\n" + token + "\n";
        return sendCommand("Board ID broadcast", str);
    }

    public void writeToSerialPort(String str) {
        sp.clearRTS();
        sp.clearDTR();
        if (!sp.openPort()) {
            System.out.println("Port is busy");
        }
        byte[] out = str.getBytes();
        int num = writeFully(sp, out);
        drainOutput(sp, out.length);
        sp.closePort();
        System.out.println("INFO: " + sp.getDescriptivePortName() + " " + num + " " + str);
        if (num == -1) {
            // show error popup
            System.err.println("ERROR: failed to write to serial port: " + sp.getDescriptivePortName());
            // show a Swing dialog on the EDT to notify the user
            javax.swing.SwingUtilities.invokeLater(new Runnable() {
                public void run() {
                    javax.swing.JOptionPane.showMessageDialog(
                            null,
                            "Failed to write to serial port: " + sp.getDescriptivePortName(),
                            "Serial Port Error",
                            javax.swing.JOptionPane.ERROR_MESSAGE
                    );
                }
            });
        }
    }
    public class BlockingThread implements Runnable {
        byte[] out;
        int len;
        public BlockingThread(byte[] out, int len) {
            this.out = out;
            this.len = len;

        }

        public void run() {

            //Thread.sleep(2000);
            writeFully(sp, out);
            drainOutput(sp, out.length);
        }
    }
}
