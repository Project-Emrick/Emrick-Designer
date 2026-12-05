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
        Map<String, Object> parameters = new HashMap<String, Object>();
        URI requestedUri = exchange.getRequestURI();
        String query = requestedUri.getRawQuery();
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
        exchange.sendResponseHeaders(200, body.length);
        OutputStream os = exchange.getResponseBody();
        os.write(body);
        os.flush();
        os.close();
        requestCompleteListener.onRequestComplete(Integer.parseInt(id));
    }

    // D1: a unit whose show is missing gets a 404 (it then reports an invalid response) instead of
    // a dropped connection. It is not counted as programmed.
    private void sendNotFound(HttpExchange exchange, String why) throws IOException {
        System.out.println("Programming server: 404, " + why);
        byte[] body = "No show for this unit".getBytes(StandardCharsets.US_ASCII);
        exchange.sendResponseHeaders(404, body.length);
        OutputStream os = exchange.getResponseBody();
        os.write(body);
        os.close();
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
