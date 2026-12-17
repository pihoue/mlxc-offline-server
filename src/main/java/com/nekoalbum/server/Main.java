package com.nekoalbum.server;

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
        Path projectRoot = java.nio.file.Paths.get("..").toAbsolutePath().normalize();
        boolean selfTest = false;
        Long cliAccountId = null;
        String cliTemplate = "fresh_new";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--bind" -> bindHost = args[++i];
                case "--advertise-host" -> advertiseHost = args[++i];
                case "--login-port" -> loginPort = Integer.parseInt(args[++i]);
                case "--notice-port" -> noticePort = Integer.parseInt(args[++i]);
                case "--lobby-port" -> lobbyPort = Integer.parseInt(args[++i]);
                case "--project-root" -> projectRoot = java.nio.file.Paths.get(args[++i]).toAbsolutePath().normalize();
                case "--account" -> cliAccountId = Long.parseLong(args[++i]);
                case "--template" -> cliTemplate = args[++i];
                case "--self-test" -> selfTest = true;
                default -> {}
            }
        }

        // Auto-detect project root if launched from repo root (contains unpacked/)
        if (!projectRoot.resolve("unpacked").toFile().isDirectory()
                && java.nio.file.Paths.get(".").toAbsolutePath().normalize().resolve("unpacked").toFile().isDirectory()) {
            projectRoot = java.nio.file.Paths.get(".").toAbsolutePath().normalize();
        }

        long t0 = System.currentTimeMillis();
        GameTables tables = new GameTables(projectRoot);
        AccountManager accounts = new AccountManager(projectRoot, tables);
        if (cliAccountId != null) {
            accounts.switchAccount(cliAccountId, cliTemplate);
        }
        LocalSave activeSave = accounts.getActiveSave();
        PayloadBuilders builders = new PayloadBuilders(tables, accounts);

        byte[] testLogin = builders.buildLobbyLoginRsp(activeSave.getAccountId(), activeSave);
        byte[] testSync = builders.buildPlayerDataSyncNekomms(activeSave);
        long loadMs = System.currentTimeMillis() - t0;
        System.out.printf("[INIT] Loaded tables in %d ms | activeAccount=%d (%s) | nekos=%d cgs=%d fashions=%d music=%d funcs=%d pve=%d props=%d loginBytes=%d syncBytes=%d%n",
                loadMs,
                activeSave.getAccountId(),
                activeSave.getTemplate(),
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

        MiniHttpServer loginSrv = HttpServers.startLoginServer(bindHost, loginPort, advertiseHost, noticePort, lobbyPort, accounts);
        MiniHttpServer noticeSrv = HttpServers.startNoticeServer(bindHost, noticePort);
        LobbyTcpServer lobbySrv = new LobbyTcpServer(bindHost, lobbyPort, tables, accounts, builders);
        lobbySrv.start();

        System.out.printf("[READY] Login/Config HTTP : http://%s:%d  (LobbyAddr -> %s:%d)%n", bindHost, loginPort, advertiseHost, lobbyPort);
        System.out.printf("[READY] Account Admin     : http://127.0.0.1:%d/admin%n", loginPort);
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
