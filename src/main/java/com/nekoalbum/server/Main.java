package com.nekoalbum.server;

import com.sun.net.httpserver.HttpServer;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Local-only offline preservation server for Re: Neko Album (《猫灵相册》).
 * Strictly non-commercial, local research only.
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        String bindHost = "0.0.0.0";
        String advertiseHost = "10.0.2.2";
        int loginPort = 17810;
        int noticePort = 17610;
        int lobbyPort = 18080;
        Path projectRoot = Path.of("..").toAbsolutePath().normalize();
        boolean selfTest = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--bind" -> bindHost = args[++i];
                case "--advertise-host" -> advertiseHost = args[++i];
                case "--login-port" -> loginPort = Integer.parseInt(args[++i]);
                case "--notice-port" -> noticePort = Integer.parseInt(args[++i]);
                case "--lobby-port" -> lobbyPort = Integer.parseInt(args[++i]);
                case "--project-root" -> projectRoot = Path.of(args[++i]).toAbsolutePath().normalize();
                case "--self-test" -> selfTest = true;
                default -> {}
            }
        }

        // Auto-detect project root if launched from repo root (contains unpacked/)
        if (!projectRoot.resolve("unpacked").toFile().isDirectory()
                && Path.of(".").toAbsolutePath().normalize().resolve("unpacked").toFile().isDirectory()) {
            projectRoot = Path.of(".").toAbsolutePath().normalize();
        }

        long t0 = System.currentTimeMillis();
        GameTables tables = new GameTables(projectRoot);
        Path savePath = projectRoot.resolve("server-java").resolve("local_save.json");
        Path legacySave = projectRoot.resolve("server").resolve("local_save.json");
        LocalSave save = new LocalSave(savePath, legacySave, tables);
        PayloadBuilders builders = new PayloadBuilders(tables, save);

        byte[] testLogin = builders.buildLobbyLoginRsp(100001L);
        byte[] testSync = builders.buildPlayerDataSyncNekomms();
        long loadMs = System.currentTimeMillis() - t0;
        System.out.printf("[INIT] Loaded tables in %d ms | nekos=%d cgs=%d fashions=%d music=%d funcs=%d pve=%d props=%d loginBytes=%d syncBytes=%d%n",
                loadMs,
                tables.allNekoTypeIds.size(),
                tables.allCgIds.size(),
                tables.allFashionIds.size(),
                tables.allMusicIds.size(),
                tables.allFunctionIds.size(),
                tables.allPveLevelIds.size(),
                tables.starterPropIds.size(),
                testLogin.length,
                testSync.length);

        if (testLogin.length < 1 || testLogin.length > 65000) {
            throw new IllegalStateException("LOBBY_LOGIN_RSP exceeds TCP frame limit (1..65000): " + testLogin.length);
        }
        if (testSync.length < 1 || testSync.length > 65000) {
            throw new IllegalStateException("NK_PLAYER_DATA_SYNC exceeds TCP frame limit (1..65000): " + testSync.length);
        }
        if (selfTest) {
            System.out.println("[SELF-TEST] PASS");
            return;
        }

        HttpServer loginSrv = HttpServers.startLoginServer(bindHost, loginPort, advertiseHost, noticePort, lobbyPort);
        HttpServer noticeSrv = HttpServers.startNoticeServer(bindHost, noticePort);
        LobbyTcpServer lobbySrv = new LobbyTcpServer(bindHost, lobbyPort, tables, save, builders);
        lobbySrv.start();

        System.out.printf("[READY] Login/Config HTTP : http://%s:%d  (LobbyAddr -> %s:%d)%n", bindHost, loginPort, advertiseHost, lobbyPort);
        System.out.printf("[READY] Notice       HTTP : http://%s:%d/read_notice.py%n", bindHost, noticePort);
        System.out.printf("[READY] Lobby        TCP  : %s:%d%n", bindHost, lobbyPort);
        System.out.println("Press Ctrl+C to stop.");

        CountDownLatch latch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("[SHUTDOWN] Stopping servers...");
            lobbySrv.stop();
            loginSrv.stop(0);
            noticeSrv.stop(0);
            latch.countDown();
        }));
        latch.await();
    }
}
