package com.nekoalbum.server;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Starts the complete offline server stack (HTTP login/config, HTTP notice, TCP lobby)
 * in-process. Used by the Android bootstrap provider inside the patched APK as well as
 * available to desktop integrations/tests.
 */
public final class EmbeddedServer implements AutoCloseable {
    public final GameTables tables;
    public final AccountManager accounts;
    public final PayloadBuilders builders;
    private final MiniHttpServer loginServer;
    private final MiniHttpServer noticeServer;
    private final LobbyTcpServer lobbyServer;
    private final String bindHost;
    private final int loginPort;
    private final int noticePort;
    private final int lobbyPort;

    public EmbeddedServer(Path projectRoot, String bindHost, String advertiseHost,
                          int loginPort, int noticePort, int lobbyPort) throws IOException {
        this.bindHost = bindHost;
        this.loginPort = loginPort;
        this.noticePort = noticePort;
        this.lobbyPort = lobbyPort;
        this.tables = new GameTables(projectRoot);
        this.accounts = new AccountManager(projectRoot, tables);
        this.builders = new PayloadBuilders(tables, accounts);
        this.loginServer = HttpServers.startLoginServer(bindHost, loginPort, advertiseHost, noticePort, lobbyPort, accounts);
        MiniHttpServer notice = null;
        LobbyTcpServer lobby = null;
        try {
            notice = HttpServers.startNoticeServer(bindHost, noticePort);
            lobby = new LobbyTcpServer(bindHost, lobbyPort, tables, accounts, builders);
            lobby.start();
        } catch (IOException | RuntimeException e) {
            if (lobby != null) try { lobby.stop(); } catch (Exception ignored) {}
            if (notice != null) notice.stop(0);
            loginServer.stop(0);
            throw e;
        }
        this.noticeServer = notice;
        this.lobbyServer = lobby;
    }

    public String describe() {
        return "EmbeddedServer[" + bindHost + " login=" + loginPort + " notice=" + noticePort + " lobby=" + lobbyPort
                + " nekos=" + tables.allNekoTypeIds.size() + " fashions=" + tables.allFashionIds.size() + "]";
    }

    @Override
    public void close() {
        try { lobbyServer.stop(); } catch (Exception ignored) {}
        try { loginServer.stop(0); } catch (Exception ignored) {}
        try { noticeServer.stop(0); } catch (Exception ignored) {}
    }
}
