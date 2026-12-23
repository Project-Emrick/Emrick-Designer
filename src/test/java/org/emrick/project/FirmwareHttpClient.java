package org.emrick.project;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Test helper that talks to Designer's programming server exactly like the receiver firmware does
 * (StorageManager.cpp: {@code "GET /?id=N HTTP/1.1\r\nHost:x\r\n\r\n"}) and returns the raw reply.
 */
final class FirmwareHttpClient {

    /** A reply: status line, headers (lower-case names) and the body bytes. status is -1 if the server sent nothing. */
    record Reply(int status, Map<String, String> headers, byte[] body) {
        String bodyText() {
            return new String(body, StandardCharsets.ISO_8859_1);
        }
    }

    private FirmwareHttpClient() {}

    static Reply get(int port, String pathAndQuery) throws IOException {
        return get("127.0.0.1", port, pathAndQuery, 10_000);
    }

    static Reply get(String host, int port, String pathAndQuery, int timeoutMs) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            OutputStream out = s.getOutputStream();
            out.write(("GET " + pathAndQuery + " HTTP/1.1\r\nHost:x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return readReply(s.getInputStream());
        }
    }

    static Reply readReply(InputStream in) throws IOException {
        String statusLine;
        try {
            statusLine = readLine(in);
        } catch (SocketTimeoutException e) {
            return new Reply(-1, Map.of(), new byte[0]);
        }
        if (statusLine == null) {
            return new Reply(-1, Map.of(), new byte[0]);
        }
        int status = Integer.parseInt(statusLine.split(" ")[1]);
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
        }
        byte[] body;
        if (headers.containsKey("content-length")) {
            int n = Integer.parseInt(headers.get("content-length"));
            body = in.readNBytes(n);
        } else if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            while (true) {
                int n = Integer.parseInt(readLine(in).trim(), 16);
                if (n == 0) {
                    readLine(in);
                    break;
                }
                b.write(in.readNBytes(n));
                readLine(in);
            }
            body = b.toByteArray();
        } else {
            body = in.readAllBytes();
        }
        return new Reply(status, headers, body);
    }

    /** Reads one CRLF- or LF-terminated line as ISO-8859-1; null at end of stream. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            b.write(c);
        }
        if (c == -1 && b.size() == 0) {
            return null;
        }
        String s = b.toString(StandardCharsets.ISO_8859_1);
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }
}
