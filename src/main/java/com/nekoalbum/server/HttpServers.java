package com.nekoalbum.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Embedded HTTP servers for Login/RemoteConfig/SDKConfig (:17810) and Notice (:17610).
 */
public final class HttpServers {
    private HttpServers() {}

    public static HttpServer startLoginServer(String bindHost, int loginPort, String advertiseHost, int noticePort, int lobbyPort) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindHost, loginPort), 64);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ex -> handleLogin(ex, advertiseHost, loginPort, noticePort, lobbyPort));
        server.start();
        return server;
    }

    public static HttpServer startNoticeServer(String bindHost, int noticePort) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindHost, noticePort), 64);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", HttpServers::handleNotice);
        server.start();
        return server;
    }

    private static void handleLogin(HttpExchange ex, String advertiseHost, int loginPort, int noticePort, int lobbyPort) throws IOException {
        byte[] reqBody = ex.getRequestBody().readAllBytes();
        String path = ex.getRequestURI().toString();
        String pathL = path.toLowerCase();
        String preview = new String(reqBody, 0, Math.min(reqBody.length, 300), StandardCharsets.UTF_8);
        System.out.printf("[HTTP-LOGIN] %s %s body=%s%n", ex.getRequestMethod(), path, preview);

        if (pathL.contains("version") && (pathL.contains(".bin") || pathL.contains(".xml"))) {
            String xml = String.format(
                    "<version current=\"1.13.6.0\" loginURL=\"http://%s:%d\" noticeServerUrl=\"http://%s:%d/read_notice.py\" bugReportUrl=\"http://%s:%d/bugreport\" bugMaxLength=\"50000\" />",
                    advertiseHost, loginPort, advertiseHost, noticePort, advertiseHost, loginPort
            );
            send(ex, "application/xml; charset=utf-8", xml.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (pathL.contains("sdkconfig")) {
            String xml = String.format("<SDKConfig SDKLoginURL=\"http://%s:%d/\" gameId=\"10001\" />", advertiseHost, loginPort);
            send(ex, "application/xml; charset=utf-8", xml.getBytes(StandardCharsets.UTF_8));
            return;
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("RetCode", 0);
        resp.put("AccountID", "100001");
        resp.put("Token", "local_dev_token");
        resp.put("LobbyAddr", advertiseHost);
        resp.put("LobbyPort", lobbyPort);
        resp.put("Newbie", 0);
        send(ex, "application/json; charset=utf-8", JsonMini.stringify(resp, false).getBytes(StandardCharsets.UTF_8));
    }

    private static void handleNotice(HttpExchange ex) throws IOException {
        byte[] reqBody = ex.getRequestBody().readAllBytes();
        String preview = new String(reqBody, 0, Math.min(reqBody.length, 200), StandardCharsets.UTF_8);
        System.out.printf("[HTTP-NOTICE] %s %s body=%s%n", ex.getRequestMethod(), ex.getRequestURI(), preview);
        byte[] payload = "{\"result\":0,\"content\":[]}".getBytes(StandardCharsets.UTF_8);
        send(ex, "application/json; charset=utf-8", payload);
    }

    private static void send(HttpExchange ex, String contentType, byte[] payload) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(200, payload.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(payload);
        }
    }
}
