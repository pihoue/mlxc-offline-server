package com.nekoalbum.server;

import com.nekoalbum.server.lobby.LobbyModule;
import com.nekoalbum.server.lobby.LobbySupport;
import com.nekoalbum.server.lobby.module.*;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.*;

/**
 * High-concurrency Virtual-Thread TCP Lobby Server (:18080).
 * Frame header (12 bytes Big-Endian): uint16 bodyLen | uint16 cmdId | uint32 seqId | uint32 timestamp.
 *
 * <p>网络收发与协议分发入口；具体协议按领域拆分在 {@code com.nekoalbum.server.lobby.module} 下。</p>
 */
public final class LobbyTcpServer extends LobbySupport {
    private final String bindHost;
    private final int port;
    private final List<LobbyModule> modules;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "tcp-lobby-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;

    public LobbyTcpServer(String bindHost, int port, GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
        this.bindHost = bindHost;
        this.port = port;
        this.modules = Compat.listOf(
                new LoginModule(tables, accounts, builders),
                new CatModule(tables, accounts, builders),
                new NekoModule(tables, accounts, builders),
                new TravelModule(tables, accounts, builders),
                new FashionModule(tables, accounts, builders),
                new ItemModule(tables, accounts, builders),
                new ShopModule(tables, accounts, builders),
                new GachaModule(tables, accounts, builders),
                new QuestModule(tables, accounts, builders),
                new TreasureModule(tables, accounts, builders),
                new FetterModule(tables, accounts, builders),
                new DanceModule(tables, accounts, builders),
                new PlotModule(tables, accounts, builders),
                new WorkshopModule(tables, accounts, builders),
                new MailModule(tables, accounts, builders),
                new SocialModule(tables, accounts, builders),
                new WorkModule(tables, accounts, builders),
                new ActivityModule(tables, accounts, builders),
                new MiscModule(tables, accounts, builders)
        );
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(bindHost, port), 128);
        running = true;
        Thread acceptor = new Thread(() -> {
            while (running) {
                try {
                    Socket sock = serverSocket.accept();
                    sock.setTcpNoDelay(true);
                    executor.submit(() -> handleClient(sock));
                } catch (IOException e) {
                    if (running) System.err.println("[TCP-LOBBY] Accept error: " + e.getMessage());
                }
            }
        }, "tcp-lobby-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        executor.shutdownNow();
    }

    private void handleClient(Socket sock) {
        SocketAddress peer = sock.getRemoteSocketAddress();
        System.out.println("[TCP-LOBBY] Connected: " + peer);
        long[] sessionAcc = new long[]{accounts.getActiveAccountId()};
        try (sock;
             DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream()));
             OutputStream out = new BufferedOutputStream(sock.getOutputStream())) {

            byte[] hdr = new byte[12];
            while (true) {
                try {
                    in.readFully(hdr);
                } catch (EOFException eof) {
                    break;
                }
                ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
                int bodyLen = bb.getShort() & 0xFFFF;
                int cmdId = bb.getShort() & 0xFFFF;
                int seqId = bb.getInt();
                int ts = bb.getInt();

                byte[] body = new byte[bodyLen];
                if (bodyLen > 0) {
                    in.readFully(body);
                }
                String cmdName = tables.idToName.getOrDefault(cmdId, "UNKNOWN_" + cmdId);
                System.out.printf("[TCP-LOBBY] RECV cmd=%d (%s) len=%d seq=%d ts=%d%n", cmdId, cmdName, bodyLen, seqId, ts);

                dispatch(out, cmdId, cmdName, body, seqId, sessionAcc);
            }
        } catch (Exception e) {
            System.out.println("[TCP-LOBBY] Error (" + peer + "): " + e.getMessage());
        } finally {
            System.out.println("[TCP-LOBBY] Disconnected: " + peer);
        }
    }

    private void dispatch(OutputStream out, int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        ProtoWire.DecodedFields f = ProtoWire.decode(body);
        long now = System.currentTimeMillis() / 1000L;
        LocalSave save = accounts.getSave(sessionAcc[0]);
        for (LobbyModule module : modules) {
            if (module.handle(out, save, f, now, cmdId, cmdName, body, seqId, sessionAcc)) {
                return;
            }
        }
        int rspId = cmdId + 1;
        String rspName = tables.idToName.getOrDefault(rspId, "");
        if (rspName.endsWith("_RSP")) {
            sendPacket(out, rspId, ProtoWire.resultOkInt(), seqId);
            System.out.printf("[TCP-LOBBY] SEND STUB cmd=%d (%s)%n", rspId, rspName);
        } else {
            System.out.printf("[TCP-LOBBY] UNHANDLED cmd=%d (%s) len=%d%n", cmdId, cmdName, body.length);
        }
    }
}
