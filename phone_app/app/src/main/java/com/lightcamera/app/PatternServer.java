package com.lightcamera.app;

import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A tiny web server for the calibration screen. A browser on the screen being
 * filmed opens it and keeps asking which colour to show, so the app can show
 * black, white, red, green and blue there while the camera measures them.
 * It only ever reveals that colour.
 */
final class PatternServer {
    private static final int FIRST_PORT = 8766;

    private final byte[] page;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile String colour = "#ffffff";
    private volatile long seenAt = 0;
    private volatile ServerSocket server;
    private volatile int port = FIRST_PORT;

    PatternServer(AssetManager assets) {
        byte[] loaded;
        try (InputStream in = assets.open("screen.html")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
            loaded = out.toByteArray();
        } catch (IOException e) {
            loaded = "Light Camera".getBytes(StandardCharsets.UTF_8);
        }
        page = loaded;
    }

    void start() {
        pool.execute(() -> {
            // Another app may hold the port: try the next few.
            for (int p = FIRST_PORT; p < FIRST_PORT + 10 && server == null; p++) {
                try {
                    server = new ServerSocket(p);
                    port = p;
                } catch (IOException ignored) {
                    // Taken: next one.
                }
            }
            ServerSocket listening = server;
            while (listening != null && !listening.isClosed()) {
                try {
                    final Socket client = listening.accept();
                    pool.execute(() -> serve(client));
                } catch (IOException e) {
                    break;
                }
            }
        });
    }

    void stop() {
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
            // Closing anyway.
        }
        pool.shutdownNow();
    }

    int port() {
        return port;
    }

    void setColour(String value) {
        if (value != null && value.matches("#[0-9a-fA-F]{6}")) colour = value;
    }

    long seenAgo() {
        return seenAt == 0 ? -1 : System.currentTimeMillis() - seenAt;
    }

    private void serve(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(5000);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String first = in.readLine();
            if (first == null) return;
            // The rest of the request does not matter.
            for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) { }
            String[] parts = first.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            OutputStream out = socket.getOutputStream();
            if (path.startsWith("/colour")) {
                seenAt = System.currentTimeMillis();
                reply(out, "200 OK", "application/json",
                        ("{\"colour\":\"" + colour + "\"}").getBytes(StandardCharsets.US_ASCII));
            } else if (path.equals("/") || path.startsWith("/?")) {
                reply(out, "200 OK", "text/html; charset=utf-8", page);
            } else {
                reply(out, "404 Not Found", "text/plain", "Not found".getBytes(StandardCharsets.US_ASCII));
            }
        } catch (IOException ignored) {
            // The browser went away; it will ask again.
        }
    }

    private static void reply(OutputStream out, String status, String type, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
