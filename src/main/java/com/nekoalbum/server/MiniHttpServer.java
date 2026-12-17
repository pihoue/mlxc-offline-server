package com.nekoalbum.server;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/**
 * Minimal HTTP/1.1 server (one request per connection) used by both the desktop JVM
 * server and the Android embedded server, avoiding com.sun.net.httpserver and
 * java.util.concurrent virtual threads which are unavailable on Android.
 */
public final class MiniHttpServer {
    public interface Handler {
        void handle(Exchange ex) throws IOException;
    }

    public static final class Uri {
        private final String raw;
        Uri(String raw) { this.raw = raw; }
        public String getRawQuery() {
            int q = raw.indexOf('?');
            return q < 0 ? null : raw.substring(q + 1);
        }
        public String getPath() {
            int q = raw.indexOf('?');
            return q < 0 ? raw : raw.substring(0, q);
        }
        @Override public String toString() { return raw; }
    }

    public static final class Headers {
        private final Map<String, String> map = new LinkedHashMap<>();
        public String getFirst(String name) {
            for (Map.Entry<String, String> e : map.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
            }
            return null;
        }
        public void set(String name, String value) {
            String found = null;
            for (String k : map.keySet()) {
                if (k.equalsIgnoreCase(name)) { found = k; break; }
            }
            if (found != null) map.remove(found);
            map.put(name, value);
        }
        void add(String name, String value) { map.put(name, value); }
        Iterable<Map.Entry<String, String>> entries() { return map.entrySet(); }
    }

    public final class Exchange {
        private final String method;
        private final Uri uri;
        private final Headers reqHeaders;
        private final byte[] reqBody;
        private final Headers respHeaders = new Headers();
        private final ByteArrayOutputStream respBuf = new ByteArrayOutputStream();
        private int respCode = 200;
        private long respLen = -1;
        private boolean sent;

        Exchange(String method, Uri uri, Headers reqHeaders, byte[] reqBody) {
            this.method = method;
            this.uri = uri;
            this.reqHeaders = reqHeaders;
            this.reqBody = reqBody;
        }
        public String getRequestMethod() { return method; }
        public Uri getRequestURI() { return uri; }
        public Headers getRequestHeaders() { return reqHeaders; }
        public InputStream getRequestBody() { return new ByteArrayInputStream(reqBody); }
        public Headers getResponseHeaders() { return respHeaders; }
        public void sendResponseHeaders(int code, long len) {
            this.respCode = code;
            this.respLen = len;
            this.sent = true;
        }
        public OutputStream getResponseBody() { return respBuf; }
    }

    private final String bindHost;
    private final int port;
    private Handler handler;
    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private Thread acceptThread;
    private ExecutorService executor;

    public MiniHttpServer(String bindHost, int port) {
        this.bindHost = bindHost;
        this.port = port;
    }

    public void setHandler(Handler handler) {
        this.handler = handler;
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        InetSocketAddress addr = (bindHost == null || bindHost.isEmpty())
                ? new InetSocketAddress(port)
                : new InetSocketAddress(InetAddress.getByName(bindHost), port);
        serverSocket.bind(addr, 64);
        running = true;
        executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mini-http-worker");
            t.setDaemon(true);
            return t;
        });
        acceptThread = new Thread(this::acceptLoop, "mini-http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = serverSocket.accept();
                sock.setSoTimeout(15000);
                executor.execute(() -> handleConnection(sock));
            } catch (IOException e) {
                if (running) {
                    try { Thread.sleep(20L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            }
        }
    }

    private void handleConnection(Socket sock) {
        try (Socket s = sock;
             InputStream in = new BufferedInputStream(s.getInputStream());
             OutputStream out = new BufferedOutputStream(s.getOutputStream())) {
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String rawUri = parts.length > 1 ? parts[1] : "/";

            Headers hdr = new Headers();
            int contentLength = 0;
            boolean chunked = false;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                hdr.add(k, v);
                if (k.equalsIgnoreCase("Content-Length")) {
                    try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                } else if (k.equalsIgnoreCase("Transfer-Encoding") && v.toLowerCase(Locale.ROOT).contains("chunked")) {
                    chunked = true;
                }
            }

            byte[] body = chunked ? readChunked(in) : readFixed(in, Math.max(0, Math.min(contentLength, 4 * 1024 * 1024)));
            Exchange ex = new Exchange(method, new Uri(rawUri), hdr, body);
            try {
                if (handler != null) handler.handle(ex);
            } catch (Throwable t) {
                System.err.println("[HTTP] Handler error: " + t);
            }
            if (!ex.sent) {
                ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                ex.sendResponseHeaders(404, 0);
            }

            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(ex.respCode).append(' ').append(reason(ex.respCode)).append("\r\n");
            for (Map.Entry<String, String> e : ex.respHeaders.entries()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            long len = ex.respLen >= 0 ? ex.respLen : ex.respBuf.size();
            sb.append("Content-Length: ").append(len).append("\r\n");
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(ex.respBuf.toByteArray());
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 500: return "Internal Server Error";
            default: return "OK";
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        if (!any && bos.size() == 0) return null;
        return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readFixed(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return off == len ? buf : Arrays.copyOf(buf, off);
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        while (true) {
            String szLine = readLine(in);
            if (szLine == null) break;
            int semi = szLine.indexOf(';');
            String hex = (semi >= 0 ? szLine.substring(0, semi) : szLine).trim();
            int sz;
            try { sz = Integer.parseInt(hex, 16); } catch (NumberFormatException e) { break; }
            if (sz == 0) { readLine(in); break; }
            bos.write(readFixed(in, sz));
            readLine(in);
        }
        return bos.toByteArray();
    }

    public void stop(int delaySeconds) {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        if (acceptThread != null) acceptThread.interrupt();
        if (executor != null) executor.shutdownNow();
    }
}
