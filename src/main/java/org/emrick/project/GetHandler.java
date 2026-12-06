package org.emrick.project;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

public class GetHandler implements HttpHandler {
    private String pkt;
    private RequestCompleteListener requestCompleteListener;
    public GetHandler(String pkt, RequestCompleteListener requestCompleteListener) {
        this.pkt = pkt;
        this.requestCompleteListener = requestCompleteListener;
    }
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        long startNanos = System.nanoTime();   // D10: for the programming log
        Map<String, Object> parameters = new HashMap<String, Object>();
        URI requestedUri = exchange.getRequestURI();
        String query = requestedUri.getRawQuery();

        // D6: a unit reports how its download went, after saving it (firmware F11)
        String path = requestedUri.getPath();
        if ("/done".equals(path) || "/incomplete".equals(path)) {
            try {
                if (query != null) {
                    parseQuery(query, parameters);
                }
            } catch (RuntimeException e) {
                parameters.clear();
            }
            handleReport(exchange, "/done".equals(path), parameters);
            return;
        }

        if (query == null) {
            String running = "Server is running";
            exchange.sendResponseHeaders(200, running.length());
            OutputStream os = exchange.getResponseBody();
            os.write(running.getBytes());
            os.flush();
            os.close();
            return;
        }
        System.out.println(query);
        String id;
        try {
            parseQuery(query, parameters);
            id = (String) parameters.get("id");
        } catch (RuntimeException e) {
            id = null;
        }
        // Units only ever ask for a numeric ID; anything else (or no id) can't name a show file
        if (id == null || !id.matches("\\d+")) {
            sendNotFound(exchange, "no show for query " + query);
            return;
        }

        // D1: StringBuilder instead of String += (which copied the whole reply on every line).
        // Same lines, each ending in "\n", read and encoded with the same default charset as
        // before, so the bytes sent are unchanged.
        StringBuilder response = new StringBuilder();
        File f = new File(pkt + id);
        try (BufferedReader bfr = new BufferedReader(new FileReader(f))) {
            String line = bfr.readLine();
            while (line != null) {
                response.append(line).append('\n');
                line = bfr.readLine();
            }
        } catch (IOException e) {
            sendNotFound(exchange, "no show file for unit " + id + " (" + e.getMessage() + ")");
            return;
        }

        // Content-length is the byte count (it was the character count: equal only for ASCII)
        byte[] body = response.toString().getBytes();
        try {
            exchange.sendResponseHeaders(200, body.length);
            OutputStream os = exchange.getResponseBody();
            os.write(body);
            os.flush();
            os.close();
        } catch (IOException e) {
            // D10: log a reply that could not be sent (the unit hung up or Wi-Fi dropped), then fail as before
            ProgrammingLog.log("Show for unit " + id + " from " + remote(exchange) + " NOT sent completely: " + e);
            throw e;
        }
        long ms = (System.nanoTime() - startNanos) / 1_000_000;
        requestCompleteListener.onRequestComplete(Integer.parseInt(id));
        ProgrammingLog.log("Served unit " + id + " to " + remote(exchange) + ": " + body.length + " bytes in " + ms + " ms");
    }

    // D6: "/done?id=N&token=T&packets=P" (show saved) or "/incomplete?..." (download cut short)
    private void handleReport(HttpExchange exchange, boolean complete, Map<String, Object> parameters) throws IOException {
        String id = (String) parameters.get("id");
        String token = (String) parameters.get("token");
        String packets = (String) parameters.get("packets");
        if (id == null || token == null || packets == null
                || !id.matches("\\d{1,9}") || !token.matches("\\d{1,10}") || !packets.matches("\\d{1,9}")) {
            sendNotFound(exchange, "bad report " + exchange.getRequestURI());
            return;
        }
        ProgrammingLog.log("Report " + exchange.getRequestURI() + " from " + remote(exchange));
        // Record the report before replying: the unit hangs up as soon as it has read the status line,
        // so writing the rest of the reply can fail, and the report must count anyway
        requestCompleteListener.onUnitReport(Integer.parseInt(id), Long.parseLong(token), Integer.parseInt(packets), complete);
        byte[] body = "OK".getBytes(StandardCharsets.US_ASCII);
        try {
            exchange.sendResponseHeaders(200, body.length);
            OutputStream os = exchange.getResponseBody();
            os.write(body);
            os.close();
        } catch (IOException e) {
            // the unit already hung up; the report was recorded
        }
    }

    // D1: a unit whose show is missing gets a 404 (it then reports an invalid response) instead of
    // a dropped connection. It is not counted as programmed.
    private void sendNotFound(HttpExchange exchange, String why) throws IOException {
        ProgrammingLog.log("404 to " + remote(exchange) + ": " + why);
        byte[] body = "No show for this unit".getBytes(StandardCharsets.US_ASCII);
        exchange.sendResponseHeaders(404, body.length);
        OutputStream os = exchange.getResponseBody();
        os.write(body);
        os.close();
    }

    private static String remote(HttpExchange exchange) {
        return exchange.getRemoteAddress() == null ? "?" : exchange.getRemoteAddress().getAddress().getHostAddress();
    }

    public void parseQuery(String query, Map<String, Object> parameters) {
        String[] paramsAndValues = query.split("&");
        for (String p : paramsAndValues) {
            String key = p.split("=")[0];
            String value = p.split("=")[1];
            parameters.put(key,value);
        }
    }
}
