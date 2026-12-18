package com.nekoalbum.server;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * High-concurrency Virtual-Thread TCP Lobby Server (:18080).
 * Frame header (12 bytes Big-Endian): uint16 bodyLen | uint16 cmdId | uint32 seqId | uint32 timestamp.
 */
public final class LobbyTcpServer {
    private final String bindHost;
    private final int port;
    private final GameTables tables;
    private final AccountManager accounts;
    private final PayloadBuilders builders;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "tcp-lobby-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;

    public LobbyTcpServer(String bindHost, int port, GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        this.bindHost = bindHost;
        this.port = port;
        this.tables = tables;
        this.accounts = accounts;
        this.builders = builders;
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

    private static void sendPacket(OutputStream out, int cmdId, byte[] body, int seqId) throws IOException {
        byte[] payload = (body == null || body.length == 0) ? new byte[]{0x08, 0x00} : body;
        ByteBuffer hdr = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
        hdr.putShort((short) payload.length);
        hdr.putShort((short) cmdId);
        hdr.putInt(seqId);
        hdr.putInt((int) (System.currentTimeMillis() / 1000L));
        out.write(hdr.array());
        out.write(payload);
        out.flush();
    }

    private void dispatch(OutputStream out, int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        ProtoWire.DecodedFields f = ProtoWire.decode(body);
        long now = System.currentTimeMillis() / 1000L;
        LocalSave save = accounts.getSave(sessionAcc[0]);

        switch (cmdId) {
            case 1051 -> { // PING_REQ
                long pingId = f.getLong(1, 0);
                byte[] rsp = builders.buildPingRsp(pingId);
                sendPacket(out, 1052, rsp, seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=1052 (PING_RSP) ping_id=%d len=%d%n", pingId, rsp.length);
            }
            case 20001 -> { // LOBBY_LOGIN_REQ
                String accStr = f.getString(1, "");
                long accNum = accounts.resolveAccountId(accStr);
                sessionAcc[0] = accNum;
                save = accounts.getSave(accNum);
                ensureDailyReset(save);
                if (ensureTutorialTravelBaseline(save, now) && hasUnfinishedEntrustType(save, 49)) {
                    // Baseline repaired before login payload serialization
                }
                syncCurrentEntrustProgress(save);
                builders.evaluateAndSyncFrames(save, now);
                boolean firstLogin = !save.getBoolean("role_created", true);
                byte[] backpackSync = builders.buildBackpackDataSync(accNum, save);
                sendPacket(out, 2001, backpackSync, 0);
                byte[] rsp = builders.buildLobbyLoginRsp(accNum, save);
                sendPacket(out, 20002, rsp, seqId);
                if (firstLogin) {
                    save.put("role_created", true);
                }
                System.out.printf("[TCP-LOBBY] PUSH cmd=2001 (NK_PLAYER_BACKPACK_DATA_SYNC) len=%d | SEND cmd=20002 (LOBBY_LOGIN_RSP) account=%d template=%s firstLogin=%s plotRoute=%d len=%d%n",
                        backpackSync.length, accNum, save.getTemplate(), firstLogin, save.getInt("plot_route", 999), rsp.length);

                byte[] unlockRsp = builders.buildUnlockFunctionListRsp(save);
                sendPacket(out, 50008, unlockRsp, 0);
                sendPacket(out, 50106, unlockRsp, 0);
                byte[] syncRsp = builders.buildPlayerDataSyncNekomms(save);
                sendPacket(out, 1999, syncRsp, 0);
                System.out.printf("[TCP-LOBBY] PUSH cmd=50008 & 50106 (UNLOCK_FUNCTION_LIST_RSP) count=%d len=%d | cmd=1999 (NK_PLAYER_DATA_SYNC) len=%d%n",
                        save.getUnlockedFunctionIds().size(), unlockRsp.length, syncRsp.length);
            }
            case 30107 -> { // CHOOSE_PLOT_ROUTE_REQ (NOVICE_GUIDE_WOMAN/MAN_START_PLOTID from commonConfig)
                int routeNekoId = f.getInt(1, 2); // PLOT_MAN=0, PLOT_WOMAN=1, PLOT_NONE=2
                save.put("plot_route", (long) routeNekoId);
                int womanPlot = tables.commonInt("NOVICE_GUIDE_WOMAN_START_PLOTID", 20004);
                int manPlot = tables.commonInt("NOVICE_GUIDE_MAN_START_PLOTID", 10001);
                int nextPlotId = (routeNekoId == 1) ? womanPlot : manPlot;
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, routeNekoId)
                        .writeInt(4, nextPlotId)
                        .toByteArray();
                sendPacket(out, 30108, rsp, seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=30108 (CHOOSE_PLOT_ROUTE_RSP) account=%d nekoid=%d nextPlotId=%d%n",
                        sessionAcc[0], routeNekoId, nextPlotId);
            }
            case 50007, 50105 -> { // (NEW_)NK_GET_UNLOCK_FUNCTION_LIST_REQ
                byte[] unlockRsp = builders.buildUnlockFunctionListRsp(save);
                int rspId = (cmdId == 50007) ? 50008 : 50106;
                sendPacket(out, rspId, unlockRsp, seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=%d (UNLOCK_FUNCTION_LIST_RSP) count=%d len=%d%n",
                        rspId, save.getUnlockedFunctionIds().size(), unlockRsp.length);
            }
            case 50005, 50103 -> { // (NEW_)NK_UNLOCK_FUNCTION_REQ
                int fid = (int) f.getSint(1, 0);
                if (fid <= 0) fid = f.getInt(1, 0);
                if (fid > 0) save.addUniqueInt("unlocked_functions", fid);
                sendPacket(out, cmdId + 1, ProtoWire.resultOkSint(), seqId);
                if (fid > 0) {
                    int pushCmd = (cmdId == 50005) ? 50010 : 50108;
                    sendPacket(out, pushCmd, ProtoWire.writer().writeSint(1, fid).toByteArray(), 0);
                }
            }
            case 20003 -> { // LOBBY_CREATE_PLAYER_REQ (trim & clamp name <= 20 chars)
                String name = f.getString(1, "LocalPlayer").trim();
                if (name.length() > 20) name = name.substring(0, 20);
                int iconId = f.getInt(2, 1);
                if (!Compat.isBlank(name)) save.put("player_name", name);
                save.put("icon_id", (long) iconId);
                sendPacket(out, 20004, ProtoWire.resultOkInt(), seqId);
            }
            case 20005 -> { // LOBBY_CREATE_CHARACTER_REQ
                int initCharId = f.getInt(1, 0);
                int starterTypeId = initCharId > 0 ? initCharId : 1014;
                save.addUniqueInt("unlocked_nekos", starterTypeId);
                save.put("master_nekomm", (long) starterTypeId * 1000L + 1L);
                save.put("role_created", true);
                save.put("new_create", true);
                if (Compat.isBlank(save.getString("player_name", ""))) {
                    save.put("player_name", "新晋铲屎官");
                }
                byte[] rsp = builders.buildCreateCharacterRsp(sessionAcc[0], save);
                sendPacket(out, 20006, rsp, seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=20006 (LOBBY_CREATE_CHARACTER_RSP) account=%d starter=%d len=%d%n",
                        sessionAcc[0], starterTypeId, rsp.length);
                byte[] unlockRsp = builders.buildUnlockFunctionListRsp(save);
                sendPacket(out, 50008, unlockRsp, 0);
                sendPacket(out, 50106, unlockRsp, 0);
                byte[] syncRsp = builders.buildPlayerDataSyncNekomms(save);
                sendPacket(out, 1999, syncRsp, 0);
            }
            case 50003 -> { // NK_RED_DOT_REQ: send valid red_dot_info{type=1, result=0} so Account.lua never indexes nil
                byte[] dot = ProtoWire.writer().writeSint(1, 1).writeSint(2, 0).toByteArray();
                sendPacket(out, 50004, ProtoWire.writer().writeBytes(1, dot).toByteArray(), seqId);
            }
            case 50101 -> sendPacket(out, 50102, ProtoWire.resultOkSint(), seqId); // NK_CODE_REPAIR_REQ

            // ---------- Catgirl Room, Touch, Travel, Hatch & Cattery ----------
            case 3001 -> { // NK_CAT_HATCH_REQ
                int catteryId = (int) f.getSint(1, 0);
                if (catteryId < 0 || catteryId >= 4) {
                    sendPacket(out, 3002, ProtoWire.writer().writeInt(4, 0).toByteArray(), seqId);
                    break;
                }
                byte[] response;
                boolean hatched;
                boolean eChg = false;
                SyncSnapshot snap = null;
                synchronized (save) {
                    snap = snapshotSyncState(save);
                    response = hatchCattery(save, catteryId, f.getSint(2, 0) == 1, now);
                    hatched = response != null;
                    if (hatched) {
                        eChg = updateEntrustProgress(save, 47, 0, 1); // EQT_CATTERY_REWARD
                    } else {
                        response = ProtoWire.writer().writeBytes(2, builders.buildSavedCattery(save, catteryId, now))
                                .writeInt(4, 0).toByteArray();
                    }
                }
                if (hatched) {
                    pushSyncIfChanged(out, save, snap, Compat.listOf(),
                            false, false, eChg, true, false, false);
                }
                sendPacket(out, 3002, response, seqId);
            }
            case 3003 -> { // NK_CAT_FEED_REQ (catBasicConfig.bytes + FeedPropsConfig + jackpotConfig)
                int catteryId = (int) f.getSint(1, 0);
                if (catteryId < 0 || catteryId >= 4) {
                    System.err.printf("[CATTERY] Invalid feed slot %d%n", catteryId);
                    sendPacket(out, 3004, ProtoWire.writer().writeBytes(1, builders.buildCattery(Math.max(0, catteryId), 0, 0, 0, 0)).toByteArray(), seqId);
                    break;
                }
                byte[] cattery;
                byte[] feedSync = null;
                synchronized (save) {
                    Map<Integer, Integer> remaining = startCatteryFeeding(save, catteryId, f.getBytesList(3), now);
                    cattery = builders.buildSavedCattery(save, catteryId, now);
                    if (!remaining.isEmpty()) {
                        updateEntrustProgress(save, 1, 0, 1); // EQT_FEED_CAT
                        boolean dqChg = advanceDailyQuestByType(save, 16, 1); // DQT_FEED_CAT
                        feedSync = builders.buildPlayerDataSync(save, remaining, Compat.listOf(), Compat.listOf(),
                                false, false, true, false, dqChg, false);
                    }
                }
                if (feedSync != null) sendPacket(out, 1999, feedSync, 0);
                sendPacket(out, 3004, ProtoWire.writer().writeBytes(1, cattery).toByteArray(), seqId);
            }
            case 3005 -> { // NK_NEKOMM_TRAVEL_REQ (enforce ownership + TRAVEL_NEKO_COUNT_MAX + no duplicate dispatch)
                long uid = f.getLong(1, 1001001L);
                int travelTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                String uk = String.valueOf(uid);
                Map<String, Long> activeTravels = save.getCounterMapSnapshot("neko_travel_end");
                int activeCount = 0;
                for (long endTs : activeTravels.values()) {
                    if (endTs > now) activeCount++;
                }
                int maxTravels = Math.max(1, tables.commonInt("TRAVEL_NEKO_COUNT_MAX", 5));
                if (!isNekoOwned(save, travelTypeId) || activeTravels.getOrDefault(uk, 0L) > now || activeCount >= maxTravels) {
                    sendPacket(out, 3006, ProtoWire.writer().writeInt(1, uid).writeSint(2, 0).toByteArray(), seqId);
                    break;
                }
                int defaultCnt = defaultPropCount(save);
                List<int[]> luggageProps = new ArrayList<>();
                boolean hasLuggage = true;
                for (byte[] rawProp : f.getBytesList(2)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(rawProp);
                    int pid = pf.getInt(2, pf.getInt(1, 0));
                    int cnt = Math.max(1, pf.getInt(3, 1));
                    if (pid > 0) {
                        if (save.getPropCount(pid, defaultCnt) < cnt) {
                            hasLuggage = false;
                            break;
                        }
                        luggageProps.add(new int[]{pid, cnt});
                    }
                }
                if (!hasLuggage) {
                    sendPacket(out, 3006, ProtoWire.writer().writeInt(1, uid).writeSint(2, 0).toByteArray(), seqId);
                    break;
                }
                for (int[] lp : luggageProps) {
                    save.consumeProp(lp[0], lp[1], defaultCnt);
                }
                int routeGid = resolveTravelGroupId(save, uid, luggageProps);
                save.setCounterMap("travel_group", uk, routeGid);
                long travelDur = resolveTravelDurationSec(save, uid);
                long endT = now + travelDur;
                save.setLongCounterMap("neko_travel_end", String.valueOf(uid), endT);
                save.setCounterMap("neko_state", String.valueOf(uid), 1);
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, uid).writeSint(2, 1).writeInt(3, endT).writeInt(4, endT).writeInt(5, endT)
                        .toByteArray();
                if (advanceDailyQuestByType(save, 13, 1)) { // DQT_TRAVAL_PACK
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, false, false, true, false), 0);
                }
                sendPacket(out, 3006, rsp, seqId);
            }
            case 3015 -> { // NK_NEKOMM_TRAVEL_CANCEL_REQ (require catgirl ownership)
                long uid = f.getLong(1, 1001001L);
                int cancelTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (isNekoOwned(save, cancelTypeId)) {
                    save.removeCounterMapKey("neko_travel_end", String.valueOf(uid));
                    save.setCounterMap("neko_state", String.valueOf(uid), 0);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(),
                            Compat.listOf(cancelTypeId), Compat.listOf(), false, false, false), 0);
                }
                byte[] rsp = ProtoWire.writer().writeInt(1, uid).writeSint(2, 0).toByteArray();
                sendPacket(out, 3016, rsp, seqId);
            }
            case 3007 -> { // NK_NEKOMM_SWITCH_REQ (require catgirl ownership)
                long defUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defUid);
                if (uid <= 0) uid = defUid;
                int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, typeId)) {
                    sendPacket(out, 3008, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                long normUid = (long) typeId * 1000L + 1L;
                save.put("master_nekomm", normUid);
                byte[] rsp = ProtoWire.writer().writeInt(1, 0).writeBytes(2, builders.buildPlayerNekomm(save, typeId)).toByteArray();
                sendPacket(out, 3008, rsp, seqId);
            }
            case 3035 -> { // NK_NEKOMM_TOUCH_REQ (FAVORABILITY_REWARD_NUM=10 daily limit, PROP_REWARD_NUM=5 drop limit, nekoActionAppear favornum & packageid)
                long defaultUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int touchTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, touchTypeId)) {
                    sendPacket(out, 3036, ProtoWire.writer().writeInt(1, 1).writeInt(2, uid).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                int maxTouches = Math.max(1, tables.commonInt("FAVORABILITY_REWARD_NUM", 10));
                int maxProps = Math.max(1, tables.commonInt("PROP_REWARD_NUM", 5));
                String uk = String.valueOf(uid);
                int used = save.getCounterMap("neko_touch_used", uk, 0);
                int propUsed = save.getCounterMap("neko_prop_drop_used", "count", 0);
                int added = 0;
                int favor = save.getCounterMap("neko_favor", uk, 0);
                GameTables.NekoActionAppearCfg chosenAppear = pickActionAppear(touchTypeId, favor);
                boolean grantedProp = false;
                if (used < maxTouches) {
                    used = save.incrementCounterMap("neko_touch_used", uk, 1, 0);
                    int baseTouchFavor = (chosenAppear != null && chosenAppear.favorNum() > 0) ? chosenAppear.favorNum() : 1;
                    int touchBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 16, touchTypeId, -1)); // TET_NEKO_FEELING_TOUCH = 16
                    added = baseTouchFavor + touchBonus;
                    favor = save.incrementCounterMap("neko_favor", uk, added, 0);
                }
                int touchRemain = Math.max(0, maxTouches - used);
                int appearId = chosenAppear != null ? chosenAppear.id() : tables.allActionAppearIds.get(0);
                ProtoWire.Writer rspW = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, uid).writeInt(3, appearId).writeInt(4, added)
                        .writeInt(5, touchRemain);
                if (added > 0 && propUsed < maxProps && chosenAppear != null && chosenAppear.dropPkgId() > 0) {
                    List<GameTables.CostItem> drops = tables.rollDropPackage(chosenAppear.dropPkgId());
                    for (GameTables.CostItem d : drops) {
                        if (d.count() > 0) {
                            grantReward(save, rspW, 6, d.type(), d.param(), d.count());
                            grantedProp = true;
                        }
                    }
                    if (grantedProp) {
                        propUsed = save.incrementCounterMap("neko_prop_drop_used", "count", 1, 0);
                    }
                }
                int propRemain = Math.max(0, maxProps - propUsed);
                rspW.writeInt(7, propRemain).writeInt(8, favor);
                boolean e19 = updateEntrustProgress(save, 19, touchTypeId, 1); // EQT_ADD_MOOD_VALUE
                boolean e9 = updateEntrustProgress(save, 9, touchTypeId, 1);   // EQT_NEKO_FAVOR
                boolean dqChg = advanceDailyQuestByType(save, 12, 1);          // DQT_INTERACT
                pushSyncIfChanged(out, save, snap, added > 0 ? Compat.listOf(touchTypeId) : Compat.listOf(),
                        false, false, e19 || e9, false, dqChg, false);
                sendPacket(out, 3036, rspW.toByteArray(), seqId);
            }
            case 3037 -> { // NK_NEKOMM_STEP_REQ (STEPS_CONVERT_LIMIT=8000)
                int rawStep = Math.max(0, f.getInt(1, 0));
                int dailyLimit = Math.max(1, tables.commonInt("STEPS_CONVERT_LIMIT", 8000));
                int todayStep = save.getInt("pedometer_today_step", 0);
                int remain = Math.max(0, dailyLimit - todayStep);
                int stepAdd = Math.min(rawStep, remain);
                if (stepAdd > 0) {
                    SyncSnapshot snap = snapshotSyncState(save);
                    todayStep += stepAdd;
                    int canUse = save.getInt("pedometer_can_use_step", 0) + stepAdd;
                    save.put("pedometer_today_step", (long) todayStep);
                    save.put("pedometer_can_use_step", (long) canUse);
                    pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false,
                            false, false, false, false, true, false, false);
                }
                sendPacket(out, 3038, ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, todayStep)
                        .writeInt(3, stepAdd)
                        .toByteArray(), seqId);
            }
            case 3039 -> { // NK_NEKOMM_ATTEND_TRAVAL_REQ (STEPS_TO_FAVOR=1000)
                long defaultUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int nekoTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, nekoTypeId)) {
                    sendPacket(out, 3040, ProtoWire.writer().writeInt(1, 1).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                long nekoUid = (long) nekoTypeId * 1000L + 1L;
                int stepPerFavor = Math.max(1, tables.commonInt("STEPS_TO_FAVOR", 1000));
                int canUse = save.getInt("pedometer_can_use_step", 0);
                int favorAdd = canUse / stepPerFavor;
                SyncSnapshot snap = snapshotSyncState(save);
                if (canUse > 0) {
                    int totalStep = save.getInt("pedometer_total_step", 0) + canUse;
                    save.put("pedometer_total_step", (long) totalStep);
                    save.put("pedometer_can_use_step", 0L);
                }
                int finalFavor = favorAdd > 0
                        ? save.incrementCounterMap("neko_favor", String.valueOf(nekoUid), favorAdd, 0)
                        : save.getCounterMap("neko_favor", String.valueOf(nekoUid), 0);
                boolean e9 = favorAdd > 0 && updateEntrustProgress(save, 9, nekoTypeId, 1);
                pushSyncIfChanged(out, save, snap, Compat.listOf(nekoTypeId), false, false, e9, false, false, false,
                        false, false, false, false, true, false, false);
                sendPacket(out, 3040, ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeBytes(2, builders.buildPlayerNekomm(save, nekoTypeId))
                        .writeInt(3, favorAdd)
                        .writeInt(4, finalFavor)
                        .toByteArray(), seqId);
            }
            case 3233 -> { // NK_ASK_REFRESH_NEKO_HP_REQ (NEKO_HP_RECORER_UINT_CIRCLE_TIME=300s + TET_NEKO_MAX_HP/HP_RATE)
                long defaultUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int nekoType = (int) (uid > 10000 ? uid / 1000 : uid);
                String uk = String.valueOf(uid);
                int star = save.getCounterMap("neko_star", uk, save.isFullTest() ? 5 : 1);
                int maxHp = builders.computeNekoMaxHp(save, nekoType, star);
                int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
                int hpAdd = builders.computeNekoHpRecoverPerTick(save, nekoType);
                int curHp = save.getCounterMap("neko_hp", uk, maxHp);
                long hpTs = save.getLongCounterMap("neko_hp_ts", uk, 0L);
                int nextRemain = 0;
                if (curHp < maxHp) {
                    if (hpTs <= 0L) {
                        hpTs = now;
                        save.setLongCounterMap("neko_hp_ts", uk, hpTs);
                    }
                    long elapsed = Math.max(0L, now - hpTs);
                    long ticks = elapsed / hpCircle;
                    if (ticks > 0L) {
                        curHp = (int) Math.min(maxHp, curHp + ticks * hpAdd);
                        save.setCounterMap("neko_hp", uk, curHp);
                        hpTs += ticks * hpCircle;
                        save.setLongCounterMap("neko_hp_ts", uk, hpTs);
                    }
                    nextRemain = curHp >= maxHp ? 0 : (int) Math.max(1L, hpCircle - (now - hpTs));
                }
                byte[] rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, uid).writeInt(3, nextRemain).writeInt(4, 0).toByteArray();
                sendPacket(out, 3234, rsp, seqId);
            }
            case 3281 -> { // NK_CLEAR_CATTERY_REQ (validate 0..3 slot + clear cattery_type)
                int catteryId = (int) f.getSint(1, -1);
                if (catteryId < 0 || catteryId >= 4) {
                    sendPacket(out, 3282, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                String ck = String.valueOf(catteryId);
                save.setCounterMap("cattery_state", ck, 0);
                save.removeCounterMapKey("cattery_type", ck);
                save.removeCounterMapKey("cattery_breed", ck);
                save.removeCounterMapKey("cattery_end_time", ck);
                save.removeCounterMapKey("cattery_duration", ck);
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeBytes(2, builders.buildCattery(catteryId, 0, 0, 0, 0))
                        .toByteArray();
                sendPacket(out, 3282, rsp, seqId);
            }
            case 3283 -> { // NK_CATTERY_INFO_REQ
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int cid = 0; cid < 4; cid++) {
                    rsp.writeBytes(2, builders.buildSavedCattery(save, cid, now));
                }
                sendPacket(out, 3284, rsp.toByteArray(), seqId);
            }
            case 4001 -> { // USE_CAT_REQ (put cat from depot into idle cattery slot)
                int cid = (int) f.getSint(1, 0);
                String ck = String.valueOf(cid);
                int depotCnt = save.getCounterMap("cat_repo", ck, 0);
                int idleSlot = -1;
                for (int i = 0; i < 4; i++) {
                    if (save.getCounterMap("cattery_state", String.valueOf(i), 0) == 0
                            && (i == 0 || save.isFullTest() || builders.isCatterySlotUnlockedByTreasure(save, i))) {
                        idleSlot = i;
                        break;
                    }
                }
                if (cid <= 0 || depotCnt <= 0 || idleSlot < 0) {
                    sendPacket(out, 4002, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                save.incrementCounterMap("cat_repo", ck, -1, 0);
                save.setCounterMap("cattery_state", String.valueOf(idleSlot), 1);
                save.setCounterMap("cattery_breed", String.valueOf(idleSlot), cid);
                save.setLongCounterMap("cattery_end_time", String.valueOf(idleSlot), 0L);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                        false, false, false, true), 0);
                sendPacket(out, 4002, ProtoWire.resultOkSint(), seqId);
            }
            case 4227 -> { // VISIT_NEKO_ROOM_REQ (allow visiting unowned room on island for Entrust e.g. 1010)
                int nid = f.getInt(1, 0);
                if (nid <= 0 || !tables.nekoBasics.containsKey(nid)) {
                    sendPacket(out, 4228, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                if (isNekoOwned(save, nid)) {
                    save.put("master_nekomm", (long) nid * 1000L + 1L);
                }
                sendPacket(out, 4228, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 54, nid, 1); // EQT_VISIT_NEKO_ROOM
            }

            // ---------- Entrust Quest Rewards (3503/3504) ----------
            case 3503 -> { // NK_QUEST_ENTRUST_RECEIVE_REWARD_REQ (prevent duplicate claim + verify table & subtasks for fresh_new)
                int qid = f.getInt(1, save.getEntrustQuestId());
                if (qid <= 0) qid = save.getEntrustQuestId();
                if (save.getIntList("entrust_finished_quests", Compat.listOf()).contains(qid)) {
                    sendPacket(out, 3504, ProtoWire.writer().writeSint(1, 1).writeInt(2, qid).toByteArray(), seqId);
                    break;
                }
                GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
                if (cfg == null && !save.isFullTest()) {
                    sendPacket(out, 3504, ProtoWire.writer().writeSint(1, 1).writeInt(2, qid).toByteArray(), seqId);
                    break;
                }
                if (!save.isFullTest() && cfg != null && !cfg.subTaskIds().isEmpty()) {
                    boolean allDone = true;
                    for (int subId : cfg.subTaskIds()) {
                        GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
                        int target = PayloadBuilders.subQuestTarget(sc);
                        if (save.getEntrustSubProgress(subId) < target) {
                            allDone = false;
                            break;
                        }
                    }
                    if (!allDone) {
                        sendPacket(out, 3504, ProtoWire.writer().writeSint(1, 1).writeInt(2, qid).toByteArray(), seqId);
                        break;
                    }
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                Set<Integer> nekosBefore = new LinkedHashSet<>(save.getUnlockedNekoTypeIds());
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, qid);
                if (cfg != null) {
                    grantEntrustReward(save, rsp, cfg.rt1(), cfg.rp1(), cfg.rc1());
                    grantEntrustReward(save, rsp, cfg.rt2(), cfg.rp2(), cfg.rc2());
                    grantEntrustReward(save, rsp, cfg.rt3(), cfg.rp3(), cfg.rc3());
                }
                sendPacket(out, 3504, rsp.toByteArray(), seqId);
                List<Integer> newlyUnlocked = save.advanceEntrustQuest(qid);
                checkAndQueueTravelTutorialRewards(save, 0, qid, now);
                ensureTutorialTravelBaseline(save, now);
                syncCurrentEntrustProgress(save);
                System.out.printf("[TCP-LOBBY] SEND cmd=3504 (NK_QUEST_ENTRUST_RECEIVE_REWARD_RSP) qid=%d -> next=%d newlyUnlocked=%s%n",
                        qid, save.getEntrustQuestId(), newlyUnlocked);
                if (!newlyUnlocked.isEmpty()) {
                    ProtoWire.Writer uw = ProtoWire.writer();
                    for (int fid : newlyUnlocked) uw.writeSint(1, fid);
                    byte[] ubytes = uw.toByteArray();
                    sendPacket(out, 50010, ubytes, 0);
                    sendPacket(out, 50108, ubytes, 0);
                }
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                List<Integer> changedNekos = mergeChangedNekos(save, nekosBefore, fashBefore);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                        true, true, true, false, false, false), 0);
            }

            // ---------- Travel Rewards, Route & Postcards ----------
            case 3057 -> { // NK_GET_TRAVEL_REWARD_LIST_REQ
                settleFinishedTravels(save, now);
                if (hasUnfinishedEntrustType(save, 44) && save.getCounterMapSnapshot("pending_travel_rewards").isEmpty()) {
                    queueTutorialTravelMail(save, now);
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                Map<String, Long> pending = save.getCounterMapSnapshot("pending_travel_rewards");
                for (Map.Entry<String, Long> e : pending.entrySet()) {
                    try {
                        long rid = Long.parseLong(e.getKey());
                        long nekoUid = e.getValue();
                        PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                        rsp.writeMsg(2, buildTravelRewardDataMsg(save, rec));
                    } catch (NumberFormatException ignored) {}
                }
                sendPacket(out, 3058, rsp.toByteArray(), seqId);
            }
            case 3059 -> { // NK_RECEIVE_TRAVEL_REWARD_REQ
                long rid = f.getLong(1, 0);
                Map<String, Long> pending = save.getCounterMapSnapshot("pending_travel_rewards");
                String rk = String.valueOf(rid);
                boolean exists = pending.containsKey(rk) || hasUnfinishedEntrustType(save, 44);
                long nekoUid = pending.getOrDefault(rk, resolveFallbackTravelNekoUid(save));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, rid).writeInt(2, nekoUid);
                if (exists) {
                    PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                    save.removeCounterMapKey("pending_travel_rewards", rk);
                    save.setStringMapVal("pending_travel_records", rk, null);
                    ClaimTravelOutcome claim = applyTravelRewardClaim(save, rec, now);
                    for (byte[] rwBytes : claim.awardBytes()) {
                        rsp.writeBytes(3, rwBytes);
                    }
                    for (byte[] rrw : claim.retAwardBytes()) {
                        rsp.writeBytes(6, rrw);
                    }
                    rsp.writeSint(4, 0)
                            .writeInt(9, rec.groupId())
                            .writeInt(10, claim.beforeExploration())
                            .writeInt(12, rec.stage())
                            .writeInt(13, rec.suitId())
                            .writeInt(16, rec.nekoTypeId())
                            .writeInt(18, rec.cgId());
                    for (int fid : rec.fashions()) {
                        if (fid > 0) rsp.writeInt(15, fid);
                    }
                    for (int idx = 0; idx < rec.photoIds().size(); idx++) {
                        int pid = rec.photoIds().get(idx);
                        boolean isNew = claim.newlyUnlockedPhotos().contains(pid);
                        rsp.writeMsg(11, ProtoWire.writer()
                                .writeInt(1, rid * 100L + idx + 1L)
                                .writeInt(2, pid)
                                .writeInt(3, 10101)
                                .writeInt(4, rec.ts())
                                .writeInt(5, isNew ? 1 : 0)
                                .writeInt(6, 1));
                    }
                    pushTravelSettlementSync(out, save, claim, rec.groupId());
                    sendPacket(out, 3060, rsp.toByteArray(), seqId);
                } else {
                    rsp.writeSint(4, 1);
                    sendPacket(out, 3060, rsp.toByteArray(), seqId);
                }
            }
            case 3071 -> { // NK_GET_TRAVEL_REWARD_INFO_REQ
                long rid = f.getLong(1, 0);
                long nekoUid = save.getLongCounterMap("pending_travel_rewards", String.valueOf(rid), resolveFallbackTravelNekoUid(save));
                PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, rid).writeInt(2, rec.nekoUid()).writeSint(4, 0)
                        .writeInt(9, rec.groupId())
                        .writeInt(10, builders.computeRouteExploration(save, rec.groupId(), builders.collectOwnedPhotosInGroup(save, rec.groupId())))
                        .writeInt(11, rec.suitId())
                        .writeInt(12, rec.distance())
                        .writeInt(13, rec.stage())
                        .writeInt(17, rec.nekoTypeId())
                        .writeInt(19, rec.cgId());
                for (byte[] rw : buildPendingAwardPreview(save, rec)) rsp.writeBytes(3, rw);
                for (RetReward rr : rec.retRewards()) {
                    rsp.writeBytes(5, builders.buildRewardData(rr.type(), rr.param(), rr.count(), rr.effCfgId()));
                }
                for (int fid : rec.fashions()) {
                    if (fid > 0) rsp.writeInt(14, fid);
                }
                for (int idx = 0; idx < rec.photoIds().size(); idx++) {
                    int pid = rec.photoIds().get(idx);
                    boolean isNew = save.getCounterMap("travel_photos", String.valueOf(pid), 0) == 0;
                    rsp.writeMsg(16, ProtoWire.writer()
                            .writeInt(1, rid * 100L + idx + 1L)
                            .writeInt(2, pid)
                            .writeInt(3, 10101)
                            .writeInt(4, rec.ts())
                            .writeInt(5, isNew ? 1 : 0)
                            .writeInt(6, 1));
                }
                sendPacket(out, 3072, rsp.toByteArray(), seqId);
            }
            case 3125 -> { // NK_RECEIVE_TRAVEL_REWARD_ALL_REQ
                Map<String, Long> pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
                ClaimTravelOutcome merged = claimAllPendingTravels(save, pendingAll, now);
                if (merged.claimedCount() > 0) {
                    pushTravelSettlementSync(out, save, merged, tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
                }
                sendPacket(out, 3126, ProtoWire.resultOkInt(), seqId);
            }
            case 3127 -> { // NK_RECEIVE_TRAVEL_AND_STUDY_REWARD_ALL_REQ (result=5)
                Map<String, Long> pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
                ClaimTravelOutcome merged = claimAllPendingTravels(save, pendingAll, now);
                if (merged.claimedCount() > 0) {
                    pushTravelSettlementSync(out, save, merged, tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
                }
                sendPacket(out, 3128, ProtoWire.writer().writeInt(5, 0).toByteArray(), seqId);
            }
            case 3931 -> { // NK_TRAVEL_ROUTE_DATA_REQ
                ensureTutorialTravelBaseline(save, now);
                sendPacket(out, 3932, builders.buildTravelRouteDataRsp(save, now), seqId);
            }
            case 4261 -> handleGetCustomPostcard(out, save, f, seqId); // GET_CUSTOM_POSTCARD_REQ
            case 4263 -> { // CUSTOM_POSTCARD_REQ (EDIT_POSTCARD_COST=5000 coins, TEXTWORDS_POSTCARD_LIMIT=50, require catgirl ownership)
                int nid = f.getInt(1, save.getLeadNekoTypeId());
                if (nid >= 1000 && !isNekoOwned(save, nid)) {
                    sendPacket(out, 4264, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                String msg = f.getString(2, "");
                int maxLen = Math.max(1, tables.commonInt("TEXTWORDS_POSTCARD_LIMIT", 50));
                if (msg.length() > maxLen) msg = msg.substring(0, maxLen);
                int editCost = tables.commonInt("EDIT_POSTCARD_COST", 5000);
                if (!save.isFullTest() && editCost > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(1, 1, editCost)))) {
                    sendPacket(out, 4264, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.addCustomPostcard(nid, msg);
                sendPacket(out, 4264, ProtoWire.resultOkInt(), seqId);
            }
            case 4285 -> { // NK_GET_VISIT_POSTCARD_REQ
                int nid = f.getInt(1, save.getLeadNekoTypeId());
                sendPacket(out, 4286, ProtoWire.writer().writeInt(1, 0).writeInt(2, nid).toByteArray(), seqId);
            }

            // ---------- Fashion & Dress-Up ----------
            case 3181 -> { // NK_QUERY_FASHION_REQ
                int scene = f.getInt(1, 1), nk = f.getInt(2, save.getLeadNekoTypeId());
                sendPacket(out, 3182, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }
            case 3183 -> { // NK_FASHION_WEAR_REQ (require ownership for fresh_new)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), fid = f.getInt(2, 0), scene = f.getInt(3, 1);
                if (fid > 0 && !isFashionOwned(save, nk, fid)) {
                    sendPacket(out, 3184, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> cur = new ArrayList<>(save.getWearingFashions(nk, scene));
                if (fid > 0 && !cur.contains(fid)) cur.add(fid);
                save.setWearingFashions(nk, scene, cur);
                syncWornFashionEntrusts(out, save, nk);
                sendPacket(out, 3184, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }
            case 3185 -> { // NK_FASHION_TAKE_OFF_REQ
                int nk = f.getInt(1, save.getLeadNekoTypeId()), fid = f.getInt(2, 0), scene = f.getInt(3, 1);
                List<Integer> cur = new ArrayList<>(save.getWearingFashions(nk, scene));
                cur.removeIf(x -> x == fid);
                save.setWearingFashions(nk, scene, cur);
                sendPacket(out, 3186, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }
            case 3187 -> { // NK_QUERY_WEARING_FASHION_REQ
                int scene = f.getInt(1, 1), nk = f.getInt(2, save.getLeadNekoTypeId());
                sendPacket(out, 3188, builders.buildFashionListRsp(save, nk, scene, true), seqId);
            }
            case 3189 -> { // NK_FASHION_TAKE_OFF_ALL_REQ
                int nk = f.getInt(1, save.getLeadNekoTypeId()), scene = f.getInt(2, 1);
                save.setWearingFashions(nk, scene, Compat.listOf());
                sendPacket(out, 3190, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }
            case 3239 -> { // NK_FASHION_SUGGEST_WEAR_REQ (filter to owned fashions)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), scene = f.getInt(3, 1);
                List<Integer> filtered = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nk, fid)) filtered.add(fid);
                }
                save.setWearingFashions(nk, scene, filtered);
                syncWornFashionEntrusts(out, save, nk);
                sendPacket(out, 3240, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }

            // ---------- Items, Gashapon & Shops ----------
            case 3193 -> { // NK_ITEM_USE_REQ (nk_item_use_req: repeated player_prop_item specs = 1; uint64 neko_uid = 2)
                List<byte[]> specBytes = f.getBytesList(1);
                long rawTargetNekoUid = f.getLong(2, 0L);
                long targetNekoUid = rawTargetNekoUid > 0L ? rawTargetNekoUid : save.getMasterNekoUid();
                int targetNekoType = (int) (targetNekoUid > 10000 ? targetNekoUid / 1000 : targetNekoUid);
                if (rawTargetNekoUid > 0L && !isNekoOwned(save, targetNekoType)) {
                    sendPacket(out, 3194, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                int defaultCnt = defaultPropCount(save);
                List<int[]> toUse = new ArrayList<>();
                boolean enough = true;
                for (byte[] sb : specBytes) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(sb);
                    int pid = pf.getInt(2, 0);
                    int cnt = Math.max(1, pf.getInt(3, 1));
                    if (pid > 0) {
                        if (save.getPropCount(pid, defaultCnt) < cnt) {
                            enough = false;
                            break;
                        }
                        toUse.add(new int[]{pid, cnt});
                    }
                }
                if (!enough || toUse.isEmpty()) {
                    sendPacket(out, 3194, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                boolean motChanged = false;
                boolean nekoStateChanged = false;
                boolean prayChanged = false;
                boolean abilitySpecUsed = false;
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                for (int[] item : toUse) {
                    int pid = item[0], cnt = item[1];
                    save.consumeProp(pid, cnt, defaultCnt);
                    GameTables.PropCfg pc = tables.propConfigs.get(pid);
                    GameTables.PropEffectCfg eff = tables.propEffects.get(pid);
                    if (pc != null && pc.propType() == 8) { // IT_AUTOUSE (300005/300006 pray power)
                        if (pid == 300005) {
                            save.addPrayPowerChips(cnt);
                        } else {
                            save.addPrayPower(cnt);
                        }
                        prayChanged = true;
                    } else if (eff != null) {
                        if (eff.effectType() == 6) { // EFF_ADD_HP (target==0 恢复玩家打工体力 TET_PLAYER_HP_PROP=2; target>0 恢复猫灵体力 TET_NEKO_HP_PROP=19)
                            if (rawTargetNekoUid <= 0L) {
                                int bonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 2, pid, -1));
                                restorePlayerHp(save, (eff.effectParam() + bonus) * cnt, now);
                            } else {
                                int bonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 19, targetNekoType, pid));
                                restoreNekoHp(save, targetNekoUid, (eff.effectParam() + bonus) * cnt, now);
                                nekoStateChanged = true;
                            }
                        } else if (eff.effectType() == 7) { // EFF_ADD_MOTIVATION (+ TET_NEKO_MOTIVATION_PROP=9)
                            int bonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 9, targetNekoType, pid));
                            restoreNekoMotivation(save, targetNekoUid, (eff.effectParam() + bonus) * cnt);
                            motChanged = true;
                            nekoStateChanged = true;
                        } else if (eff.effectType() == 8) { // EFF_CURE_HEAL
                            save.setCounterMap("neko_injury", String.valueOf(targetNekoUid), 0);
                            nekoStateChanged = true;
                        } else if (eff.effectType() == 9) { // EFF_ADD_ABILITY_EXP (param1=abilityId, param2=exp)
                            int ablId = eff.effectParam() > 0 ? eff.effectParam() : 1;
                            int addExp = eff.effectParam2() > 0 ? eff.effectParam2() : 10;
                            save.incrementCounterMap("work_ability_exp", String.valueOf(ablId), addExp * cnt, 0);
                            abilitySpecUsed = true;
                        } else if (eff.effectType() == 2 || eff.effectType() == 11) { // EFF_DROP / PACK
                            for (int t = 0; t < cnt; t++) {
                                for (GameTables.CostItem d : tables.rollDropPackage(eff.effectParam())) {
                                    grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                                }
                            }
                            prayChanged = true;
                        }
                    }
                }
                boolean entrustChanged = false;
                if (motChanged) {
                    entrustChanged |= updateEntrustProgress(save, 19, targetNekoType, 1); // EQT_ADD_MOOD_VALUE
                }
                if (abilitySpecUsed) {
                    save.incrementCounterMap("stats", "ability_spec_used_count", 1, 0);
                    entrustChanged |= updateEntrustProgress(save, 43, 0, 1); // EQT_WORK_USE_SPEC
                }
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                List<Integer> nekoSyncs = nekoStateChanged ? Compat.listOf(targetNekoType) : Compat.listOf();
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, nekoSyncs, Compat.listOf(),
                        prayChanged, false, entrustChanged), 0);
                sendPacket(out, 3194, rsp.toByteArray(), seqId);
            }
            case 3211 -> { // NK_GET_SHOP_REQ (ShopConfig.bytes -> CommodityConfig.bytes)
                int shopType = f.getInt(1, 1);
                List<Integer> items = tables.resolveShopItemIds(shopType);
                ProtoWire.Writer shop = ProtoWire.writer();
                for (int iid : items) {
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    int remain = limit > 0 ? Math.max(0, limit - bought) : 99;
                    shop.writeMsg(1, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain));
                }
                shop.writeInt(2, shopType).writeInt(3, secondsUntilDailyReset());
                sendPacket(out, 3212, ProtoWire.writer().writeInt(1, 0).writeMsg(2, shop).toByteArray(), seqId);
            }
            case 3213 -> { // NK_SHOP_REQ
                ProtoWire.Writer rsp = ProtoWire.writer();
                int totalBought = 0;
                boolean ok = true;
                List<ProtoWire.DecodedFields> reqItems = new ArrayList<>();
                Map<Integer, Long> totalCosts = new HashMap<>();
                for (byte[] raw : f.getBytesList(1)) {
                    ProtoWire.DecodedFields itf = ProtoWire.decode(raw);
                    reqItems.add(itf);
                    int iid = itf.getInt(1, 6001), inum = Math.max(1, itf.getInt(2, 1));
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    if (c == null && !save.isFullTest()) {
                        ok = false;
                        break;
                    }
                    if (!save.isFullTest() && c != null && c.nekoId() >= 1000 && c.needFavor() > 0) {
                        int favor = save.getCounterMap("neko_favor", (c.nekoId() * 1000L + 1L) + "", 0);
                        if (!isNekoOwned(save, c.nekoId()) || favor < c.needFavor()) {
                            ok = false;
                            break;
                        }
                    }
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    if (limit > 0 && bought + inum > limit) {
                        ok = false;
                        break;
                    }
                    int unitPrice = builders.computeEffectiveCommodityPrice(save, c);
                    if (c != null && unitPrice > 0) {
                        totalCosts.merge(c.assetType(), (long) unitPrice * inum, Long::sum);
                    }
                }
                if (reqItems.isEmpty()) ok = false;
                if (ok) {
                    for (Map.Entry<Integer, Long> ce : totalCosts.entrySet()) {
                        if (save.getAsset(ce.getKey()) < ce.getValue()) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (!ok) {
                    sendPacket(out, 3214, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                boolean creditsChanged = false;
                List<int[]> boughtFashions = new ArrayList<>();
                List<int[]> boughtItems = new ArrayList<>();
                rsp.writeInt(1, 0);
                for (ProtoWire.DecodedFields itf : reqItems) {
                    int iid = itf.getInt(1, 6001), inum = Math.max(1, itf.getInt(2, 1));
                    totalBought += inum;
                    int boughtNow = save.incrementCounterMap("shop_bought", String.valueOf(iid), inum, 0);
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int remain = limit > 0 ? Math.max(0, limit - boughtNow) : 99;
                    if (c != null) {
                        int unitPrice = builders.computeEffectiveCommodityPrice(save, c);
                        if (unitPrice > 0) save.addAssetDelta(c.assetType(), -(long) unitPrice * inum);
                        if (c.vipCredits() > 0) {
                            long vc = (long) c.vipCredits() * inum;
                            save.addAssetDelta(6, vc);  // AT_CASH (VIP/皮克手册积分)
                            save.incrementCounterMap("credits_acc", "6", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                            save.addAssetDelta(11, vc);
                            save.incrementCounterMap("credits_acc", "11", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                            creditsChanged = true;
                        }
                        if (c.actCredits() > 0) {
                            long ac = (long) c.actCredits() * inum;
                            save.addAssetDelta(12, ac);
                            save.incrementCounterMap("credits_acc", "12", (int) Math.min(Integer.MAX_VALUE, ac), 0);
                            creditsChanged = true;
                        }
                        int addCnt = c.sellNum() * inum;
                        int rwType = tables.resolveCommodityRewardType(c.propId());
                        grantReward(save, rsp, 3, rwType, c.propId(), addCnt);
                        boughtItems.add(new int[]{c.propId(), inum});
                        GameTables.PropCfg pc = tables.propConfigs.get(c.propId());
                        if (rwType == 18 || (pc != null && pc.propType() == 9)) {
                            int fNeko = c.nekoId() > 0 ? c.nekoId()
                                    : (tables.fashionConfigs.containsKey(c.propId()) ? tables.fashionConfigs.get(c.propId()).nekoId() : 0);
                            boughtFashions.add(new int[]{c.propId(), fNeko});
                        }
                    } else {
                        save.addAssetDelta(1, -10L * inum);
                        grantReward(save, rsp, 3, 3, iid, inum);
                        boughtItems.add(new int[]{iid, inum});
                    }
                    rsp.writeMsg(2, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain));
                }
                if (totalBought > 0) {
                    for (int[] bi : boughtItems) {
                        updateEntrustProgress(save, 4, bi[0], bi[1]);  // EQT_STORE_BUY
                        updateEntrustProgress(save, 13, bi[0], bi[1]); // EQT_SACRIFICE_SHOP
                        updateEntrustProgress(save, 53, bi[0], bi[1]); // EQT_DAILY_SHOP_TRAVEL
                        updateEntrustProgress(save, 55, bi[0], bi[1]); // EQT_DAILY_SHOP_COIN
                    }
                    for (int[] bf : boughtFashions) {
                        updateEntrustProgress(save, 10, bf[0], bf[1], 1); // EQT_BUY_FASHION (p1=fid, p2=nekoId)
                    }
                    syncCurrentEntrustProgress(save);
                    boolean dqChg = advanceDailyQuestByType(save, 15, totalBought); // DQT_STORE_BUY
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = collectFashionRewardNekoIds(save, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, creditsChanged, true, false, dqChg, false), 0);
                }
                sendPacket(out, 3214, rsp.toByteArray(), seqId);
            }
            case 3811 -> { // NK_GASHAPON_MACHINES_REQ (GashaponMachinesConfig + GashaponLevelUpConfig + DropPackageConfig)
                int gid = f.getInt(1, 100000);
                int reqRewardId = f.getInt(2, 0);
                int times = f.getInt(3, 1);
                if (times != 1 && times != 10) times = times > 1 ? 10 : 1;
                GameTables.GashaponMachineCfg mcfg = tables.gashaponMachines.get(gid);
                if (mcfg == null && !save.isFullTest()) {
                    sendPacket(out, 3812, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int ticketPropId = mcfg != null
                        ? (times == 10 ? mcfg.tenCostPropId() : mcfg.singleCostPropId())
                        : 300007;
                int ticketNeed = mcfg != null
                        ? (times == 10 ? mcfg.tenCostPropCount() : mcfg.singleCostPropCount())
                        : times;
                int neCostType = mcfg != null ? (times == 10 ? mcfg.tenNeCostType() : mcfg.singleNeCostType()) : 2;
                int neCostCount = mcfg != null ? (times == 10 ? mcfg.tenNeCostPropCount() : mcfg.singleNeCostPropCount()) : 0;
                int defaultCnt = defaultPropCount(save);
                int ownedTickets = save.getPropCount(ticketPropId, defaultCnt);
                if (ticketPropId > 0 && ownedTickets >= ticketNeed) {
                    save.consumeProp(ticketPropId, ticketNeed, defaultCnt);
                } else if (neCostCount > 0 && save.getAsset(neCostType) >= neCostCount) {
                    save.addAssetDelta(neCostType, -neCostCount);
                } else {
                    sendPacket(out, 3812, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int total = save.incrementCounterMap("gashapon_pulls", String.valueOf(gid), times, 0);
                int dropGroupId = reqRewardId > 0 ? reqRewardId : resolveGashaponDropGroup(mcfg, times);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                Map<String, Long> gBagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> gFashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                int gashRecType = gid > 100000 ? 3 : 2;
                for (int i = 1; i <= times; i++) {
                    boolean smallPity = (total - times + i) % 10 == 0;
                    int rollDrop = (smallPity && mcfg != null && mcfg.floorsGroup() > 0) ? mcfg.floorsGroup() : dropGroupId;
                    List<GameTables.CostItem> items = tables.rollDropPackage(rollDrop);
                    if (items.isEmpty() && mcfg != null) {
                        int fallback = times == 10 ? mcfg.awardGroup10() : mcfg.awardGroup1();
                        if (fallback > 0) items = tables.rollDropPackage(fallback);
                    }
                    ProtoWire.Writer gr = ProtoWire.writer().writeInt(1, i).writeInt(2, smallPity ? 1 : 0);
                    if (!items.isEmpty()) {
                        for (GameTables.CostItem d : items) {
                            grantReward(save, gr, 3, d.type(), d.param(), d.count());
                            recordLotteryEntry(save, gashRecType, smallPity ? 1 : 0, d.type(), d.param(), d.count(), now);
                        }
                    } else {
                        List<Integer> fpool = (mcfg != null && mcfg.nekoId() >= 1000)
                                ? tables.nekoFashions.getOrDefault(mcfg.nekoId(), tables.allFashionIds)
                                : tables.allFashionIds;
                        if (!fpool.isEmpty()) {
                            int fid = fpool.get(ThreadLocalRandom.current().nextInt(fpool.size()));
                            grantReward(save, gr, 3, 18, fid, 1);
                            recordLotteryEntry(save, gashRecType, smallPity ? 1 : 0, 18, fid, 1, now);
                        }
                    }
                    rsp.writeMsg(2, gr);
                }
                long gCredits = 10L * times;
                save.addAssetDelta(11, gCredits);
                save.incrementCounterMap("credits_acc", "11", (int) Math.min(Integer.MAX_VALUE, gCredits), 0);
                rsp.writeInt(3, gid).writeInt(4, total).writeInt(5, 0);
                boolean eChg = updateEntrustProgress(save, 5, 0, times); // EQT_GASHAPON
                boolean dqChg = advanceDailyQuestByType(save, 29, times);  // DQT_GASHAPON
                Map<Integer, Integer> gChangedProps = diffBackpackChanges(save, gBagBefore);
                List<Integer> gChangedNekos = collectFashionRewardNekoIds(save, gFashBefore);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, gChangedProps, gChangedNekos, Compat.listOf(),
                        false, true, eChg, false, dqChg, false), 0);
                sendPacket(out, 3812, rsp.toByteArray(), seqId);
            }
            case 3813 -> { // NK_HATCH_LOTTERY_REQ (HatchLotteryConfig + DropPackageConfig + catBasicConfig + jackpotConfig)
                int poolId = f.getInt(1, 100000);
                int rewardId = f.getInt(2, 0);
                GameTables.HatchLotteryCfg hcfg = tables.hatchLotteries.get(poolId);
                if (hcfg == null && !save.isFullTest()) {
                    sendPacket(out, 3814, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int times = (hcfg != null && rewardId > 0 && rewardId == hcfg.singleAwardGroup()) ? 1
                        : (hcfg != null && (rewardId == hcfg.tenAwardGroup() || rewardId == hcfg.awardGroup())) ? 10
                        : (rewardId > 0 && tables.dropPackages.containsKey(rewardId) ? 10 : 1);
                if (hcfg != null && rewardId == 0) times = 1;
                int ticketPropId = hcfg != null ? hcfg.tenCostPropId() : 300008;
                int ticketNeed = hcfg != null
                        ? (times == 10 ? hcfg.tenCostPropCount() : hcfg.singleCostPropCount())
                        : times;
                int assetType = hcfg != null && hcfg.assetType10() > 0 ? hcfg.assetType10() : 2;
                long assetCost = (long) (hcfg != null && hcfg.costDiamond() > 0 ? hcfg.costDiamond() : 160) * times;
                int defaultCnt = defaultPropCount(save);
                int ownedTickets = save.getPropCount(ticketPropId, defaultCnt);
                if (ticketPropId > 0 && ownedTickets >= ticketNeed) {
                    save.consumeProp(ticketPropId, ticketNeed, defaultCnt);
                } else if (assetCost > 0 && save.getAsset(assetType) >= assetCost) {
                    save.addAssetDelta(assetType, -assetCost);
                } else {
                    sendPacket(out, 3814, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                boolean isUpPool = hcfg != null && poolId > 100000;
                int hardPity = tables.commonInt(isUpPool ? "HATCH_LOTTERY_UP_POOL_MINIMUM_NUM" : "HATCH_LOTTERY_GENERAL_POOL_MINIMUM_NUM", 90);
                int softPity = tables.commonInt(isUpPool ? "HATCH_LOTTERY_UP_POOL_CHANCE_UP_NUM" : "HATCH_LOTTERY_GENERAL_POOL_CHANCE_UP_NUM", 60);
                String pk = String.valueOf(poolId);
                int pity = save.getCounterMap("hatch_lottery_pity", pk, 0);
                int firstBigFloor = save.getCounterMap("hatch_first_big_floor", pk, 0);
                int dropGroup = rewardId > 0 ? rewardId
                        : (hcfg != null ? (times == 10 ? hcfg.tenAwardGroup() : hcfg.singleAwardGroup()) : 101);
                Map<String, Long> hBagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> hFashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                Set<Integer> hNekosBefore = new LinkedHashSet<>(save.getUnlockedNekoTypeIds());
                int hatchRecType = isUpPool ? 1 : 0;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int i = 0; i < times; i++) {
                    pity++;
                    boolean triggerBigFloor = pity >= hardPity || (pity >= softPity && ThreadLocalRandom.current().nextInt(100) < 15);
                    int curDrop = dropGroup;
                    if (triggerBigFloor && hcfg != null) {
                        if (firstBigFloor == 0) {
                            curDrop = times == 10 ? hcfg.firstTenBigFloorGroup() : hcfg.firstSingleBigFloorGroup();
                            firstBigFloor = 1;
                            save.setCounterMap("hatch_first_big_floor", pk, 1);
                        } else {
                            curDrop = times == 10 ? hcfg.tenBigFloorGroup() : hcfg.singleBigFloorGroup();
                        }
                        if (curDrop <= 0) curDrop = dropGroup;
                    }
                    int[] rw = rollHatchLotterySingle(curDrop, triggerBigFloor);
                    if (rw[0] == 14) pity = 0;
                    grantReward(save, rsp, 2, rw[0], rw[1], rw[2]);
                    recordLotteryEntry(save, hatchRecType, triggerBigFloor ? 1 : 0, rw[0], rw[1], rw[2], now);
                }
                long bellCredits = 10L * times;
                save.addAssetDelta(12, bellCredits);
                save.incrementCounterMap("credits_acc", "12", (int) Math.min(Integer.MAX_VALUE, bellCredits), 0);
                save.setCounterMap("hatch_lottery_pity", pk, pity);
                int normRoutine = Math.max(1, tables.commonInt("HATCH_LOTTERY_GENERAL_POOL_ROUTINE_NUM", 10));
                int upRoutine = Math.max(1, tables.commonInt("HATCH_LOTTERY_UP_POOL_ROUTINE_NUM", 10));
                int normCnt = Math.floorMod(save.getInt("hatch_lottery_normal_count", 0), normRoutine);
                int upCnt = Math.floorMod(save.getInt("hatch_lottery_up_count", 0), upRoutine);
                if (isUpPool) {
                    upCnt = (upCnt + times) % upRoutine;
                    save.put("hatch_lottery_up_count", (long) upCnt);
                } else {
                    normCnt = (normCnt + times) % normRoutine;
                    save.put("hatch_lottery_normal_count", (long) normCnt);
                }
                rsp.writeMsg(3, ProtoWire.writer()
                        .writeInt(1, normCnt)
                        .writeInt(2, upCnt))
                        .writeInt(4, firstBigFloor);
                boolean hEntChg = syncCurrentEntrustProgress(save);
                Map<Integer, Integer> hChangedProps = diffBackpackChanges(save, hBagBefore);
                List<Integer> hChangedNekos = mergeChangedNekos(save, hNekosBefore, hFashBefore);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, hChangedProps, hChangedNekos, Compat.listOf(),
                        false, true, hEntChg, false, false, false), 0);
                sendPacket(out, 3814, rsp.toByteArray(), seqId);
            }
            case 3815 -> { // NK_GET_SPECIAL_SHOP_REQ (PreferentShopConfig -> CommodityConfig.bytes)
                int shopType = f.getInt(1, 0);
                List<Integer> items = selectSpecialShopItems(shopType);
                ProtoWire.Writer shop = ProtoWire.writer().writeInt(1, shopType);
                for (int iid : items) {
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    if (c == null) continue;
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    int remain = limit > 0 ? Math.max(0, limit - bought) : 99;
                    int refreshRemain = shopCountdownSec(c.shopId());
                    shop.writeMsg(2, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain).writeInt(3, refreshRemain));
                }
                sendPacket(out, 3816, ProtoWire.writer().writeInt(1, 0).writeMsg(2, shop).toByteArray(), seqId);
            }
            case 3817 -> { // NK_SPECIAL_SHOP_REQ (effectivePrice + TET_SHOP_DISCOUNT(30) + TET_SHOP_ITEM_LIMIT(31))
                int iid = f.getInt(1, 0), inum = Math.max(1, f.getInt(2, 1));
                GameTables.CommodityCfg c = tables.commodities.get(iid);
                int limit = builders.computeEffectiveCommodityLimit(save, c);
                int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                int unitPrice = builders.computeEffectiveCommodityPrice(save, c);
                if (c == null
                        || (limit > 0 && bought + inum > limit)
                        || (unitPrice > 0 && save.getAsset(c.assetType()) < (long) unitPrice * inum)) {
                    sendPacket(out, 3818, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int boughtNow = save.incrementCounterMap("shop_bought", String.valueOf(iid), inum, 0);
                int remain = limit > 0 ? Math.max(0, limit - boughtNow) : 99;
                int refreshRemain = shopCountdownSec(c.shopId());
                ProtoWire.Writer good = ProtoWire.writer().writeInt(1, iid).writeInt(2, remain).writeInt(3, refreshRemain);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeMsg(2, good);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (unitPrice > 0) save.addAssetDelta(c.assetType(), -(long) unitPrice * inum);
                boolean creditsChanged = false;
                if (c.vipCredits() > 0) {
                    long vc = (long) c.vipCredits() * inum;
                    save.addAssetDelta(6, vc);
                    save.incrementCounterMap("credits_acc", "6", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                    save.addAssetDelta(11, vc);
                    save.incrementCounterMap("credits_acc", "11", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                    creditsChanged = true;
                }
                if (c.actCredits() > 0) {
                    long ac = (long) c.actCredits() * inum;
                    save.addAssetDelta(12, ac);
                    save.incrementCounterMap("credits_acc", "12", (int) Math.min(Integer.MAX_VALUE, ac), 0);
                    creditsChanged = true;
                }
                int rwType = tables.resolveCommodityRewardType(c.propId());
                grantReward(save, rsp, 3, rwType, c.propId(), c.sellNum() * inum);
                List<Integer> changedNekos = new ArrayList<>();
                if (rwType == 18) {
                    GameTables.FashionCfg fc = tables.fashionConfigs.get(c.propId());
                    if (fc != null && fc.nekoId() > 0) changedNekos.add(fc.nekoId());
                }
                int nkParam = changedNekos.isEmpty() ? save.getLeadNekoTypeId() : changedNekos.get(0);
                updateEntrustProgress(save, 4, c.propId(), inum);
                updateEntrustProgress(save, 13, c.propId(), inum);
                updateEntrustProgress(save, 53, c.propId(), inum);
                updateEntrustProgress(save, 55, c.propId(), inum);
                if (rwType == 18) {
                    updateEntrustProgress(save, 10, c.propId(), nkParam, inum);
                }
                syncCurrentEntrustProgress(save);
                boolean dqChg = advanceDailyQuestByType(save, 15, inum); // DQT_STORE_BUY
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                        false, creditsChanged, true, false, dqChg, false), 0);
                sendPacket(out, 3818, rsp.toByteArray(), seqId);
            }

            // ---------- Dance Music, Action Groups, PVE & Arena ----------
            case 3701 -> { // NK_GET_UNLOCK_MUSIC_ID_REQ (isbornmusic == 1 + unlocked_musics; full_test = allMusicIds)
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                int lv = save.isFullTest() ? 5 : 0;
                int score = save.isFullTest() ? 999 : 0;
                int pct = save.isFullTest() ? 100 : 0;
                for (int mid : save.getUnlockedMusicIds()) {
                    int mLv = save.getCounterMap("music_max_level", String.valueOf(mid), lv);
                    int mCombo = save.getCounterMap("music_max_combo", String.valueOf(mid), score);
                    int mPerf = save.getCounterMap("music_perfect", String.valueOf(mid), pct);
                    int mCool = save.getCounterMap("music_cool", String.valueOf(mid), 0);
                    rsp.writeMsg(2, ProtoWire.writer().writeInt(1, mid).writeInt(2, mLv).writeInt(3, mCombo).writeInt(4, mPerf).writeInt(5, mCool));
                }
                sendPacket(out, 3702, rsp.toByteArray(), seqId);
            }
            case 3703 -> handleRentArena(out, save, f, seqId); // NK_ASK_RNDD_ARENA_REQ
            case 3705 -> { // NK_ADD_PV_REQ
                int pvId = f.getInt(1, 0);
                if (pvId > 0) save.addUniqueInt("unlocked_pvs", pvId);
                sendPacket(out, 3706, ProtoWire.resultOkInt(), seqId);
            }
            case 3801 -> { // NK_ASK_VR_REQ
                int mid = f.getInt(1, 0);
                if (mid > 0) save.put("vr_last_music_id", (long) mid);
                if (advanceDailyQuestByType(save, 21, 1)) { // DQT_VISIT_GET_VR_REWARD
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, false, false, true, false), 0);
                }
                sendPacket(out, 3802, ProtoWire.resultOkInt(), seqId);
            }
            case 3169 -> { // NK_ASK_SAVE_ACTION_GROUP_REQ
                save.putActionGroup(f.getInt(1, 1), f.getIntList(2));
                sendPacket(out, 3170, ProtoWire.resultOkInt(), seqId);
            }
            case 3351 -> { // NK_ASK_PVE_INFO_REQ
                List<Integer> passed = save.getIntList("pve_passed_ids", Compat.listOf());
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int pid : passed) rsp.writeInt(2, pid);
                rsp.writeInt(3, passingId).writeInt(4, 0);
                sendPacket(out, 3352, rsp.toByteArray(), seqId);
            }
            case 3353 -> { // NK_ASK_PVE_BEGIN_DANCE_PERFORMANCE_REQ (stage gate + HP cost + real table score/conditions)
                List<Integer> nekos = f.getIntList(2);
                if (nekos.isEmpty()) nekos = Compat.listOf(save.getLeadNekoTypeId());
                int targetId = f.getInt(3, tables.allPveLevelIds.get(0));
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                List<Integer> passedBefore = save.getIntList("pve_passed_ids", Compat.listOf());
                GameTables.PveLevelCfg pcfg = tables.pveLevels.get(targetId);
                if (!save.isFullTest() && (pcfg == null || !isNekoOwned(save, nekos.get(0)) || (targetId > passingId && !passedBefore.contains(targetId)))) {
                    sendPacket(out, 3354, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                long leadUid = (long) nekos.get(0) * 1000L + 1L;
                int hpCost = (pcfg != null && pcfg.hpLimit() > 0) ? Math.min(tables.danceBaseInt("dance_hp", 100), pcfg.hpLimit()) : tables.danceBaseInt("dance_hp", 100);
                if (!consumeNekoHp(save, leadUid, hpCost, now)) {
                    sendPacket(out, 3354, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                Map<Integer, List<Integer>> reqFashions = new LinkedHashMap<>();
                for (byte[] fr : f.getBytesList(4)) {
                    ProtoWire.DecodedFields ff = ProtoWire.decode(fr);
                    int fnid = ff.getInt(1, 0);
                    if (fnid > 0) reqFashions.put(fnid, ff.getIntList(2));
                }
                long lastFailTs = save.getLong("pve_last_fail_time_" + targetId, 0L);
                long failFixScore = computePvePatchScore(pcfg, lastFailTs, now);

                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                long pveBaseScore = 0L, sumAct = 0L, sumNeko = 0L, sumFashion = 0L, sumEval = 0L;
                long[] nSum = new long[7];
                for (int nid : nekos) {
                    byte[] actBytes = builders.buildPveSingleNekoActions(save, nid, pcfg, reqFashions.get(nid), nSum);
                    rsp.writeBytes(2, actBytes);
                    pveBaseScore += nSum[0];
                    sumAct += nSum[1];
                    sumNeko += nSum[2];
                    sumFashion += nSum[3];
                    sumEval += nSum[4];
                }
                long totalScore = pveBaseScore + failFixScore;
                List<Integer> passedConds = evaluatePveConditions(save, pcfg, nekos, reqFashions, totalScore, sumAct, sumNeko, sumFashion, sumEval);
                boolean passed = isPvePassed(pcfg, passedConds, totalScore);
                long nextFailTs = passed ? 0L : (lastFailTs > 0L ? lastFailTs : now);

                rsp.writeInt(3, passed ? 1 : 0);
                for (int condIdx : passedConds) rsp.writeInt(4, condIdx);

                SyncSnapshot snap = snapshotSyncState(save);
                boolean firstClear = passed && targetId > 0 && !passedBefore.contains(targetId);
                if (passed && pcfg != null) {
                    grantPveRewards(save, rsp, 5, pcfg, firstClear);
                }
                for (byte[] fr : f.getBytesList(4)) rsp.writeBytes(6, fr);
                save.put("pve_cur_level", (long) targetId);
                save.put("pve_cur_score", totalScore);
                save.put("pve_cur_neko_count", (long) nekos.size());
                save.put("pve_cur_act_score", sumAct);
                save.put("pve_cur_neko_score", sumNeko);
                save.put("pve_cur_fashion_score", sumFashion);
                save.put("pve_cur_eval_score", sumEval);
                save.put("pve_last_fail_time_" + targetId, nextFailTs);

                rsp.writeInt(7, 0)              // special_pve_id
                        .writeInt(8, totalScore) // total_score
                        .writeInt(9, nextFailTs); // last_fail_time
                for (int aid : f.getIntList(6)) rsp.writeInt(10, aid);
                rsp.writeInt(11, failFixScore);  // fail_fix_score

                if (passed && targetId > 0) {
                    save.addUniqueInt("pve_passed_ids", targetId);
                    if (targetId == passingId) {
                        int idx = tables.allPveLevelIds.indexOf(targetId);
                        if (idx >= 0 && idx + 1 < tables.allPveLevelIds.size()) {
                            save.put("pve_passing_id", (long) tables.allPveLevelIds.get(idx + 1));
                        }
                    }
                }
                boolean eChg = passed && updateEntrustProgress(save, 3, targetId, 1); // EQT_PVE_LEVEL
                boolean dqChg = advanceDailyQuestByType(save, 11, 1); // DQT_EXPERIENCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, dqChg, false);
                sendPacket(out, 3354, rsp.toByteArray(), seqId);
            }
            case 3355 -> { // NK_ASK_PVE_END_DANCE_PERFORMANCE_REQ (clear rewards already granted by 3353)
                sendPacket(out, 3356, ProtoWire.resultOkInt(), seqId);
            }
            case 3357 -> { // NK_GET_PVE_HOOK_REWARD_REQ (PVE_HOOK_REWARD_PERIOD=5min + TET_HOOK_REWARD=10, cap 24h)
                long lastClaim = save.getLong("pve_hook_last_claim", 0L);
                long minPeriodSec = Math.max(60L, tables.commonInt("PVE_HOOK_REWARD_PERIOD", 5) * 60L);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                long elapsedSec = (lastClaim <= 0L) ? 3600L : Math.max(0L, now - lastClaim);
                if (elapsedSec >= minPeriodSec) {
                    save.put("pve_hook_last_claim", now);
                    long ticks = Math.min(288L, elapsedSec / minPeriodSec);
                    int hookGoldBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 10)); // TET_HOOK_REWARD = 10
                    int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                    GameTables.PveLevelCfg pcfg = tables.pveLevels.get(passingId);
                    if (pcfg != null && !pcfg.hangonRewards().isEmpty()) {
                        boolean grantedGold = false;
                        for (GameTables.CostItem hr : pcfg.hangonRewards()) {
                            long perTick = Math.max(1, hr.count());
                            if (hr.type() == 1 && hr.param() == 1) {
                                perTick += hookGoldBonus;
                                grantedGold = true;
                            }
                            int gain = (int) Math.min(200000L, ticks * perTick);
                            grantReward(save, rsp, 2, hr.type(), hr.param(), gain);
                        }
                        if (!grantedGold && hookGoldBonus > 0) {
                            grantReward(save, rsp, 2, 1, 1, (int) Math.min(200000L, ticks * (long) hookGoldBonus));
                        }
                    } else {
                        grantReward(save, rsp, 2, 1, 1, (int) Math.min(200000L, ticks * (50L + hookGoldBonus)));
                    }
                }
                sendPacket(out, 3358, rsp.toByteArray(), seqId);
            }
            case 3359 -> { // NK_SWEEP_PVE_LEVEL_REQ (res_dance_pve_level_config.bytes sweephp - TET_VR_NEKO_HP_EXPEND(6))
                int level = f.getInt(1, tables.allPveLevelIds.get(0));
                int times = Math.max(1, Math.min(20, f.getInt(2, 1)));
                List<Integer> nekos = f.getIntList(3);
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                GameTables.PveLevelCfg sweepCfg = tables.pveLevels.get(level);
                if (!save.isFullTest() && (sweepCfg == null || level >= passingId || (!nekos.isEmpty() && !isNekoOwned(save, nekos.get(0))))) {
                    sendPacket(out, 3360, ProtoWire.writer().writeInt(1, 1).writeInt(2, level).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                long sweepUid = !nekos.isEmpty() ? (long) nekos.get(0) * 1000L + 1L : save.getLong("master_nekomm", save.isFullTest() ? 1001001L : 1014001L);
                int sweepType = (int) (sweepUid > 10000 ? sweepUid / 1000 : sweepUid);
                int baseSingleHp = (sweepCfg != null && sweepCfg.sweepHp() > 0) ? sweepCfg.sweepHp() : 40;
                int hpReduce = Math.max(0, builders.sumOwnedTreasureEffect(save, 6, sweepType, -1)); // TET_VR_NEKO_HP_EXPEND = 6
                int singleHp = Math.max(0, baseSingleHp - hpReduce);
                int hpCost = singleHp * times;
                if (!consumeNekoHp(save, sweepUid, hpCost, now)) {
                    sendPacket(out, 3360, ProtoWire.writer().writeInt(1, 1).writeInt(2, level).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, level).writeInt(3, times);
                for (int nid : nekos) rsp.writeInt(4, nid);
                int dropPkg = sweepCfg != null ? sweepCfg.sweepDropId() : 0;
                for (int i = 0; i < times; i++) {
                    ProtoWire.Writer item = ProtoWire.writer();
                    if (dropPkg > 0) {
                        for (GameTables.CostItem d : tables.rollDropPackage(dropPkg)) {
                            grantReward(save, item, 1, d.type(), d.param(), d.count());
                        }
                    }
                    if (sweepCfg != null) {
                        for (GameTables.CostItem hr : sweepCfg.hangonRewards()) {
                            grantReward(save, item, 1, hr.type(), hr.param(), hr.count());
                        }
                    }
                    rsp.writeMsg(5, item);
                }
                boolean eChg = updateEntrustProgress(save, 23, level, times); // EQT_SWEEP_PVE
                boolean dqChg = advanceDailyQuestByType(save, 24, times) // DQT_SWEEP_PVE
                        | advanceDailyQuestByType(save, 11, times);       // DQT_EXPERIENCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(sweepType), false, false, eChg, false, dqChg, false);
                sendPacket(out, 3360, rsp.toByteArray(), seqId);
            }
            case 3451 -> { // NK_ASK_ARENA_DANCE_INFO_REQ (DailyArenaAndMusicConfig)
                List<Integer> arenaNekos = save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId()));
                GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
                int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
                int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
                ProtoWire.Writer prep = ProtoWire.writer().writeInt(1, arenaId).writeInt(2, musicId);
                for (int nid : arenaNekos) prep.writeMsg(3, ProtoWire.writer().writeInt(1, nid));
                sendPacket(out, 3452, ProtoWire.writer().writeInt(1, 0).writeInt(2, 2).writeMsg(4, prep).toByteArray(), seqId);
            }
            case 3453 -> { // NK_ASK_CHANGE_DANCE_NEKO_REQ (require catgirl ownership)
                int nid = f.getInt(1, save.getLeadNekoTypeId()), idx = f.getInt(2, -1);
                if (!isNekoOwned(save, nid)) {
                    sendPacket(out, 3454, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> arenaNekos = new ArrayList<>(save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId())));
                if (idx >= 0 && idx < arenaNekos.size()) arenaNekos.set(idx, nid);
                else if (!arenaNekos.contains(nid) && arenaNekos.size() < 5) arenaNekos.add(nid);
                List<Long> saveList = new ArrayList<>();
                for (int x : arenaNekos) saveList.add((long) x);
                save.put("arena_neko_ids", saveList);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int x : arenaNekos) rsp.writeMsg(2, ProtoWire.writer().writeInt(1, x));
                sendPacket(out, 3454, rsp.toByteArray(), seqId);
            }
            case 3455, 3459 -> handleAskDancePlayback(out, save, cmdId, seqId); // ASK_NEKO_DANCE_ACTIONS / PLAYBACK
            case 3457 -> { // ASK_BEGIN_DANCE_PERFORMANCE_REQ
                GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
                int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
                int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
                List<Integer> arenaNekos = save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId()));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int nid : arenaNekos) rsp.writeBytes(2, builders.buildSingleNekoActions(save, nid));
                rsp.writeInt(3, musicId).writeInt(4, arenaId);
                sendPacket(out, 3458, rsp.toByteArray(), seqId);
            }
            case 3461 -> { // NK_ASK_BEGIN_ARENA_DANCE_REQ (DanceBaseConfig.pvpdance_num_limit/pvpdance_hp + Action score + DanceGradeConfig)
                List<Integer> nekos = f.getIntList(2);
                if (nekos.isEmpty()) nekos = Compat.listOf(save.getLeadNekoTypeId());
                GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
                int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
                int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
                int usedArena = save.getCounterMap("daily_arena_dance_used", "count", 0);
                int maxArena = Math.max(1, tables.danceBaseInt("pvpdance_num_limit", 5));
                int pvpHp = Math.max(1, tables.danceBaseInt("pvpdance_hp", 50));
                long leadUid = (long) nekos.get(0) * 1000L + 1L;
                if (!isNekoOwned(save, nekos.get(0)) || usedArena >= maxArena || !consumeNekoHp(save, leadUid, pvpHp, now)) {
                    sendPacket(out, 3462, ProtoWire.writer().writeInt(1, 1).writeInt(7, usedArena).toByteArray(), seqId);
                    break;
                }
                int nextUsed = usedArena + 1;
                save.setCounterMap("daily_arena_dance_used", "count", nextUsed);
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                long totalScore = 0L;
                for (int nid : nekos) {
                    byte[] actBytes = builders.buildSingleNekoActions(save, nid);
                    rsp.writeBytes(2, actBytes);
                    totalScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                }
                for (byte[] fr : f.getBytesList(3)) rsp.writeBytes(3, fr);
                rsp.writeInt(4, musicId).writeInt(5, arenaId);
                int segCoin = tables.danceSegmentCoins.getOrDefault(1, 0);
                if (segCoin > 0) grantReward(save, rsp, 6, 1, 1, segCoin);
                int dropPkg = tables.dropPkgForDanceScore(totalScore);
                for (GameTables.CostItem d : tables.rollDropPackage(dropPkg)) {
                    grantReward(save, rsp, 6, d.type(), d.param(), d.count());
                }
                long bestScore = Math.max(totalScore, save.getLong("dance_best_score", 0L));
                save.put("dance_best_score", bestScore);
                save.put("arena_last_score", totalScore);
                int evalLv = tables.evaluateLevelForScore(totalScore);
                rsp.writeInt(7, nextUsed).writeInt(8, totalScore).writeInt(9, evalLv);
                boolean dqChg = advanceDailyQuestByType(save, 17, 1); // DQT_DANCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, dqChg, false);
                sendPacket(out, 3462, rsp.toByteArray(), seqId);
            }
            case 3475 -> handleDanceStudyResultsList(out, save, seqId);
            case 3477 -> handleDanceStudyResultDetail(out, save, f, seqId);

            // ---------- Plots (Classic, 4.0, Random, Week) & Events & Buildings ----------
            case 3101 -> {
                int pid = f.getInt(1, 0);
                if (!handlePlotStartPrayCost(out, save, pid)) {
                    sendPacket(out, 3102, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                    break;
                }
                sendPacket(out, 3102, ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).toByteArray(), seqId);
            }
            case 3103 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] inp = f.getBytes(1);
                int plotId = f.getInt(2, 0);
                if (inp != null && inp.length > 0) {
                    rsp.writeBytes(2, inp);
                    if (plotId > 0) {
                        ProtoWire.DecodedFields inf = ProtoWire.decode(inp);
                        int nodeId = inf.getInt(1, 0);
                        int opt = inf.getInt(2, 0);
                        if (nodeId > 0) {
                            save.setCounterMap("plot_history_" + plotId, String.valueOf(nodeId), opt);
                        }
                    }
                }
                rsp.writeInt(3, plotId);
                sendPacket(out, 3104, rsp.toByteArray(), seqId);
            }
            case 3105 -> {
                int pid = f.getInt(1, 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, pid);
                finishPlotWithSnapshotSync(out, save, pid, rsp, 3);
                sendPacket(out, 3106, rsp.toByteArray(), seqId);
            }
            case 3117 -> sendPacket(out, 3118, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1001)).writeSint(3, 1).toByteArray(), seqId);
            case 3119 -> sendPacket(out, 3120, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1001)).writeSint(3, 1).toByteArray(), seqId);
            case 3121 -> sendPacket(out, 3122, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1)).writeSint(3, f.getSint(2, 1001)).toByteArray(), seqId);
            case 30101 -> {
                int pid = f.getInt(1, 0);
                if (!handlePlotStartPrayCost(out, save, pid)) {
                    sendPacket(out, 30102, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                    break;
                }
                sendPacket(out, 30102, ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).toByteArray(), seqId);
            }
            case 30103 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] oper = f.getBytes(1);
                int plotId = f.getInt(2, 0);
                if (oper != null && oper.length > 0) {
                    ProtoWire.DecodedFields inf = ProtoWire.decode(oper);
                    int nodeId = inf.getInt(1, 0);
                    int opt = inf.getInt(2, 0);
                    if (plotId > 0 && nodeId > 0) {
                        save.addUniqueInt("plot_oper_plots", plotId);
                        save.setCounterMap("plot_history_" + plotId, String.valueOf(nodeId), opt);
                        if (opt > 0) save.addUniqueInt("plot_done_opts_" + plotId + "_" + nodeId, opt);
                        ProtoWire.Writer ow = ProtoWire.writer().writeInt(1, nodeId).writeInt(2, opt);
                        for (int dopt : save.getIntList("plot_done_opts_" + plotId + "_" + nodeId, Compat.listOf())) {
                            ow.writeInt(3, dopt);
                        }
                        rsp.writeMsg(2, ow);
                    } else {
                        rsp.writeBytes(2, oper);
                    }
                }
                rsp.writeInt(3, plotId);
                sendPacket(out, 30104, rsp.toByteArray(), seqId);
            }
            case 30105 -> {
                int pid = f.getInt(1, 0);
                int nextPid = tables.plotNextIds.getOrDefault(pid, 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).writeInt(3, nextPid);
                finishPlotWithSnapshotSync(out, save, pid, rsp, 4);
                GameTables.PlotSectionMeta meta = tables.plotSectionMetas.get(pid);
                byte[] reqCsRaw = f.getBytes(2);
                ProtoWire.DecodedFields reqCs = reqCsRaw != null ? ProtoWire.decode(reqCsRaw) : null;
                int nekoId = meta != null ? meta.nekoId() : (reqCs != null ? reqCs.getInt(1, 0) : 0);
                int chapter = meta != null ? meta.chapter() : (reqCs != null ? reqCs.getInt(2, 1) : 1);
                int curDefault = tables.plotDefaultReadyByNeko.getOrDefault(nekoId,
                        nekoId == 1 ? tables.commonInt("NOVICE_GUIDE_WOMAN_START_PLOTID", 20004)
                                    : tables.commonInt("NOVICE_GUIDE_MAN_START_PLOTID", 10001));
                int curReady = save.getInt("plot_ready_" + nekoId, curDefault);
                if (pid > 0 && (curReady == pid || curReady == curDefault || curReady <= 0)) {
                    save.put("plot_ready_" + nekoId, (long) nextPid);
                }
                if (pid > 0) {
                    save.addUniqueInt("plot_samsara_done_" + nekoId + "_" + chapter, pid);
                }
                rsp.writeMsg(5, builders.buildPlotChapterSamsaraMsg(save, nekoId, chapter, pid));
                sendPacket(out, 30106, rsp.toByteArray(), seqId);
            }
            case 30203 -> {
                int pid = f.getInt(1, 0);
                if (!handlePlotStartPrayCost(out, save, pid)) {
                    sendPacket(out, 30204, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                    break;
                }
                GameTables.RandomPlotMeta rm = tables.randomPlotMetas.get(pid);
                if (rm != null) {
                    if (rm.plotType() == 1) {
                        int maxSms = Math.max(1, tables.commonInt("MESSAGE_PLOT_TIME_MAX", 1));
                        int used = save.getCounterMap("daily_sms_plot_used", String.valueOf(rm.nekoId()), 0);
                        if (used >= maxSms && !save.isFullTest()) {
                            sendPacket(out, 30204, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                            break;
                        }
                        save.setCounterMap("daily_sms_plot_used", String.valueOf(rm.nekoId()), used + 1);
                        save.setCounterMap("sms_plot_start", String.valueOf(rm.nekoId()), pid);
                        save.setLongCounterMap("sms_plot_start_ts", String.valueOf(rm.nekoId()), now);
                    } else {
                        int maxScene = Math.max(1, tables.commonInt("RANDOM_PLOT_TIME_MAX", 1));
                        int used = save.getCounterMap("daily_scene_plot_used", String.valueOf(rm.nekoId()), 0);
                        if (used >= maxScene && !save.isFullTest()) {
                            sendPacket(out, 30204, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                            break;
                        }
                        save.setCounterMap("daily_scene_plot_used", String.valueOf(rm.nekoId()), used + 1);
                        save.setCounterMap("scene_plot_start", String.valueOf(rm.nekoId()), pid);
                    }
                }
                sendPacket(out, 30204, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeInt(2, pid)
                        .writeMsg(3, builders.buildRandomPlotData(save, now))
                        .toByteArray(), seqId);
            }
            case 30205 -> {
                int pid = f.getInt(1, 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, pid);
                finishPlotWithSnapshotSync(out, save, pid, rsp, 3);
                GameTables.RandomPlotMeta rm = tables.randomPlotMetas.get(pid);
                if (rm != null) {
                    if (rm.plotType() == 1) {
                        if (save.getCounterMap("sms_plot_start", String.valueOf(rm.nekoId()), 0) == pid) {
                            save.setCounterMap("sms_plot_start", String.valueOf(rm.nekoId()), 0);
                        }
                        save.addUniqueInt("sms_plot_comp_" + rm.nekoId(), pid);
                        save.setLongCounterMap("plot_comp_ts", String.valueOf(pid), now);
                    } else {
                        if (save.getCounterMap("scene_plot_start", String.valueOf(rm.nekoId()), 0) == pid) {
                            save.setCounterMap("scene_plot_start", String.valueOf(rm.nekoId()), 0);
                        }
                        save.addUniqueInt("scene_plot_comp_" + rm.nekoId(), pid);
                    }
                }
                rsp.writeMsg(4, builders.buildRandomPlotData(save, now));
                sendPacket(out, 30206, rsp.toByteArray(), seqId);
            }
            case 3511 -> { // NK_RANDOM_EVENT_START_REQ (EventAllocationConfig + EventContentConfig branch weights)
                int ev = f.getInt(1, 1);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, ev);
                GameTables.EventRewardCfg ecfg = tables.eventRewards.get(ev);
                GameTables.EventContentCfg ccfg = ecfg != null ? tables.eventContents.get(ecfg.lineId()) : null;
                if (ccfg != null) {
                    int[] attrs = {ccfg.attr1(), ccfg.attr2(), ccfg.attr3()};
                    int[] counts = {ccfg.count1(), ccfg.count2(), ccfg.count3()};
                    int[] weights = {ccfg.weight1(), ccfg.weight2(), ccfg.weight3()};
                    int wrote = 0;
                    for (int i = 0; i < 3; i++) {
                        if (attrs[i] > 0) {
                            int base = weights[i] > 0 ? weights[i] : 50;
                            long abExp = save.getLongCounterMap("work_ability_exp", String.valueOf(attrs[i]), 0L);
                            int ratio = (counts[i] > 0 && abExp >= counts[i])
                                    ? Math.min(100, Math.max(base, base + 25))
                                    : Math.max(1, Math.min(100, base));
                            rsp.writeInt(3, ratio);
                            wrote++;
                        }
                    }
                    if (wrote == 0) rsp.writeInt(3, 50);
                } else {
                    rsp.writeInt(3, 50);
                }
                sendPacket(out, 3512, rsp.toByteArray(), seqId);
            }
            case 3513 -> { // NK_RANDOM_EVENT_STOP_REQ (validate EventAllocationConfig before incrementing daily cap)
                int ev = f.getInt(1, 0), br = f.getInt(2, 1);
                GameTables.EventRewardCfg ecfg = tables.eventRewards.get(ev);
                if (ecfg == null && !save.isFullTest()) {
                    sendPacket(out, 3514, ProtoWire.writer().writeInt(1, 1).writeInt(2, ev).writeInt(3, br).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, ev).writeInt(3, br);
                int maxDailyEv = tables.commonInt("RANDOM_EVENT_MAX_COUNT", 10);
                int usedEv = save.getCounterMap("daily_random_event_used", "count", 0);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (usedEv < maxDailyEv && ecfg != null) {
                    save.setCounterMap("daily_random_event_used", "count", usedEv + 1);
                    GameTables.CostItem rw = (br == 2) ? ecfg.reward2() : (br == 3 ? ecfg.reward3() : ecfg.reward1());
                    if (rw == null) rw = (br == 2) ? ecfg.br2() : (br == 3 ? ecfg.br3() : ecfg.br1());
                    if (rw == null) rw = ecfg.reward1() != null ? ecfg.reward1() : ecfg.br1();
                    if (rw != null) {
                        grantReward(save, rsp, 4, rw.type(), rw.param(), rw.count());
                    }
                }
                boolean dqChg = advanceDailyQuestByType(save, 25, 1); // DQT_VISIT_RANDOM_EVENT_BUILD
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (dqChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            false, false, false, false, dqChg, false), 0);
                }
                rsp.writeInt(5, 0);
                sendPacket(out, 3514, rsp.toByteArray(), seqId);
            }
            case 3515 -> { // NK_UPDATE_BUILD_SCIENCE_REQ (require known science cost entry for fresh_new)
                int sci = f.getInt(1, 1);
                List<GameTables.CostItem> costs = tables.buildScienceCosts.get(sci);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                    sendPacket(out, 3516, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int lv = save.incrementCounterMap("build_sciences", String.valueOf(sci), 1, 0);
                ProtoWire.Writer sciMsg = ProtoWire.writer().writeInt(1, sci).writeInt(2, lv);
                sendPacket(out, 3516, ProtoWire.writer().writeInt(1, 0).writeInt(2, 1).writeMsg(3, sciMsg).toByteArray(), seqId);
            }
            case 3517 -> { // NK_REQUEST_UNLOCK_BUILD_REQ (validate BuildConfig ID)
                int bid = f.getInt(1, 0);
                if (bid <= 0 || (!tables.allBuildIds.isEmpty() && !tables.allBuildIds.contains(bid) && !save.isFullTest())) {
                    sendPacket(out, 3518, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                if (!save.getIntList("unlocked_builds", Compat.listOf()).contains(bid)) {
                    List<GameTables.CostItem> costs = tables.buildUnlockCosts.get(bid);
                    if (costs != null && !consumeCosts(save, costs)) {
                        sendPacket(out, 3518, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                    save.addUniqueInt("unlocked_builds", bid);
                }
                ProtoWire.Writer bmsg = ProtoWire.writer().writeInt(1, bid).writeInt(3, 1);
                sendPacket(out, 3518, ProtoWire.writer().writeInt(1, 0).writeMsg(2, bmsg).toByteArray(), seqId);
            }

            // ---------- Workshops: Alchemy (4201..4214), Garden (63001..63004), Food (64001..64006) ----------
            case 4201 -> { // NK_REFINE_PRODUCE_REQ (SmeltPropAdditionConfig + 1999.31 refine_data)
                if (save.getLong("alchemy_ready_at", 0L) > now) {
                    sendPacket(out, 4202, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                int times = Math.max(0, (int) f.getSint(2, 0));
                int defaultCnt = defaultPropCount(save);
                PayloadBuilders.SmeltBonus smeltBonus = builders.computeSmeltBonus(save);
                List<int[]> inputs = new ArrayList<>();
                boolean enough = true;
                for (byte[] rawItem : f.getBytesList(3)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(rawItem);
                    int pid = (int) pf.getSint(1, 0);
                    int reqCnt = Math.max(1, (int) pf.getSint(2, 1));
                    int effCnt = Math.max(1, (int) Math.round(reqCnt * smeltBonus.costFactor()));
                    if (pid > 0) {
                        if (save.getPropCount(pid, defaultCnt) < effCnt) {
                            enough = false;
                            break;
                        }
                        inputs.add(new int[]{pid, reqCnt, effCnt});
                    }
                }
                int refineHp = tables.commonInt("REFINE_NEKO_HP_RATE", 50);
                long masterUid = save.getMasterNekoUid();
                if (!enough || inputs.isEmpty() || !consumeNekoHp(save, masterUid, refineHp, now)) {
                    sendPacket(out, 4202, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                int totalVal = 0;
                for (int[] inp : inputs) {
                    int val = tables.refinePropValues.getOrDefault(inp[0], 0);
                    if (val <= 0) {
                        restoreNekoHp(save, masterUid, refineHp, now);
                        sendPacket(out, 4202, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        totalVal = -1;
                        break;
                    }
                    totalVal += val * inp[1];
                }
                if (totalVal <= 0) break;
                SyncSnapshot snap = snapshotSyncState(save);
                for (int[] inp : inputs) {
                    save.consumeProp(inp[0], inp[2], defaultCnt);
                }
                int dropPkgId = tables.findRefineDropPkg(totalVal);
                int baseSec = tables.commonInt("REFINE_DEFAULT_TIME", 3600);
                int stepSec = tables.commonInt("REFINE_TIME_ADDITION_STEP", 1800);
                int maxSec = tables.commonInt("REFINE_TIME_ADDITION_LIMIT", 43200);
                int workSec = Math.max(60, (int) Math.round(Math.min(maxSec, baseSec + times * stepSec) / smeltBonus.timeFactor()));
                save.put("alchemy_ready_at", now + workSec);
                save.put("alchemy_start_at", now);
                save.put("alchemy_drop_pkg", (long) dropPkgId);
                boolean eChg = updateEntrustProgress(save, 40, tables.findRefineTier(totalVal), 1); // EQT_ALCHEMY
                int masterType = (int) (masterUid > 10000 ? masterUid / 1000 : masterUid);
                pushSyncIfChanged(out, save, snap, Compat.listOf(masterType), false, false, eChg, false, false, false);
                sendPacket(out, 4202, ProtoWire.resultOkSint(), seqId);
            }
            case 4203 -> { // NK_REFINE_COLLECT_REQ
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                boolean collected = collectFinishedRefine(save, now, rsp);
                boolean eChg = collected && updateEntrustProgress(save, 37, 0, 1); // EQT_ALCHEMY_REPO
                boolean dqChg = collected && advanceDailyQuestByType(save, 28, 1); // DQT_SMELT
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, dqChg, false);
                sendPacket(out, 4204, rsp.toByteArray(), seqId);
            }
            case 4205 -> handleRefineAddMaterial(out, save, f, seqId); // NK_REFINE_ADD_MATERIAL_REQ
            case 4207 -> { // NK_REFINE_GET_REPO_REQ (collect pending repo / finished refine)
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                boolean collected = collectFinishedRefine(save, now, rsp);
                boolean eChg = collected && updateEntrustProgress(save, 37, 0, 1); // EQT_ALCHEMY_REPO
                boolean dqChg = collected && advanceDailyQuestByType(save, 28, 1); // DQT_SMELT
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, dqChg, false);
                sendPacket(out, 4208, rsp.toByteArray(), seqId);
            }
            case 4211 -> { // NK_UNLOCK_CG_REQ (CGUnlockConfig validation + AT_NEKOLIGHT(13) cost + unlocked_cgs/KV key 1 sync)
                int cgId = f.getInt(1, 0);
                GameTables.CgUnlockCfg ucfg = cgId > 0 ? tables.cgUnlockConfigs.get(cgId) : null;
                boolean alreadyUnlocked = cgId > 0 && save.getUnlockedCgIds().contains(cgId);
                if (cgId <= 0 || (!save.isFullTest() && !alreadyUnlocked && ucfg != null
                        && ((ucfg.resource() > 0 && save.getAsset(13) < ucfg.resource())
                        || !builders.checkCgUnlockConditions(save, ucfg)))) {
                    sendPacket(out, 4212, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                if (!save.isFullTest() && !alreadyUnlocked && ucfg != null && ucfg.resource() > 0) {
                    save.addAssetDelta(13, -ucfg.resource());
                }
                boolean eChg = false;
                if (cgId > 0) {
                    save.addUniqueInt("unlocked_cgs", cgId);
                    save.addKv(1, Compat.listOf(cgId));
                    int cgType = tables.cgTypeIds.getOrDefault(cgId, 1);
                    eChg |= updateEntrustProgress(save, 28, cgType, 1); // EQT_UNLOCK_CG
                    eChg |= updateEntrustProgress(save, 56, cgId, 1);   // EQT_TRAVEL_CG
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 4212, ProtoWire.resultOkSint(), seqId);
            }
            case 4213 -> { // REFINE_GET_RECIPES_REQ
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0)
                        .writeSint(2, save.getInt("alchemy_daily_times", 0));
                for (int rid : save.getIntList("alchemy_unlocked_recipes", Compat.listOf())) {
                    rsp.writeSint(3, rid);
                }
                sendPacket(out, 4214, rsp.toByteArray(), seqId);
            }
            case 63001 -> { // GARDEN_COLLECT_REQ (require valid GardenBlockConfig + GardenPropAdditionConfig + cooldown + HP/motivation)
                int blockId = Math.max(1, f.getInt(1, 1));
                String bk = String.valueOf(blockId);
                GameTables.GardenBlockCfg bcfg = tables.gardenBlocks.get(blockId);
                if (bcfg == null && !save.isFullTest()) {
                    sendPacket(out, 63002, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                PayloadBuilders.GardenBonus bonus = builders.computeGardenBonus(save);
                long startTs = save.getLongCounterMap("garden_block_start_ts", bk, 0L);
                long baseCdSec = bcfg != null ? bcfg.cooldownSec() : tables.commonInt("GARDEN_NEKO_WORK_TIME", 3600);
                long cdSec = Math.max(60L, Math.round(baseCdSec / bonus.timeFactor()));
                int masterType = 0;
                if (startTs == 0L || now >= startTs + cdSec) {
                    long masterUid = save.getMasterNekoUid();
                    masterType = (int) (masterUid > 10000 ? masterUid / 1000 : masterUid);
                    int gardenHp = tables.commonInt("GARDEN_NEKO_HP_RATE", 50);
                    int gardenMot = tables.commonInt("GARDEN_NEKO_MOTIVATION_RATE", 15);
                    if (!consumeNekoHp(save, masterUid, gardenHp, now)) {
                        sendPacket(out, 63002, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    consumeNekoMotivation(save, masterUid, gardenMot);
                    save.setLongCounterMap("garden_block_start_ts", bk, now);
                    if (bcfg != null) {
                        for (GameTables.CostItem d : tables.rollGardenDrop(bcfg, bonus.minAdd(), bonus.maxAdd())) {
                            grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                        }
                    }
                }
                boolean eChg = updateEntrustProgress(save, 32, blockId, 1); // EQT_GARDEN_COLLECT
                pushSyncIfChanged(out, save, snap, masterType > 0 ? Compat.listOf(masterType) : Compat.listOf(),
                        false, false, eChg, false, false, false);
                sendPacket(out, 63002, rsp.toByteArray(), seqId);
            }
            case 63003 -> { // GARDEN_APPLY_AUTO_COLLECT_REQ
                SyncSnapshot snap = snapshotSyncState(save);
                handleGardenAutoCollect(out, save, now);
                boolean eChg = updateEntrustProgress(save, 39, 0, 1); // EQT_GARDEN_REPO
                boolean dqChg = advanceDailyQuestByType(save, 26, 1); // DQT_GARDEN_COLLECT
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, dqChg, false);
                sendPacket(out, 63004, ProtoWire.resultOkSint(), seqId);
            }
            case 64001 -> handleFoodWorkshopBackpack(out, save, now, seqId); // GET_FOOD_WORKSHOP_BACKPACK_REQ
            case 64003 -> { // PRODUCE_FOOD_WORKSHOP_FOOD_REQ (FoodWorkShopSlot + unlockLevel + CookHousePropAdditionConfig + 1999.28)
                int wbId = f.getInt(1, tables.allFoodWorkshopIds.isEmpty() ? 101 : tables.allFoodWorkshopIds.get(0));
                int rawSlotId = f.getInt(2, 1);
                int slotId = tables.resolveFoodWorkshopSlotId(wbId, rawSlotId);
                int foodId = f.getInt(3, 1);
                String sk = wbId + "_" + slotId;
                String legacySk = wbId + "_" + rawSlotId;
                if (slotId <= 0
                        || save.getLongCounterMap("food_slot_ready_at", sk, 0L) > now
                        || (!legacySk.equals(sk) && save.getLongCounterMap("food_slot_ready_at", legacySk, 0L) > now)) {
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                long masterUid = save.getMasterNekoUid();
                int cookHp = tables.commonInt("COOKHOUSE_NEKO_HP_RATE", 50);
                int cookMot = tables.commonInt("COOKHOUSE_NEKO_MOTIVATION_RATE", 5);
                GameTables.FoodProduceCfg fcfg = tables.foodProduces.get(foodId);
                long wbExp = Math.max(0L, save.getLongCounterMap("food_wb_exp", String.valueOf(wbId), 0L));
                int wbLv = tables.resolveFoodWorkshopLevel(wbId, wbExp);
                if (fcfg == null || (!save.isFullTest() && wbLv < fcfg.unlockLevel())) {
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                if (!consumeNekoHp(save, masterUid, cookHp, now)) {
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                if (!fcfg.costs().isEmpty() && !consumeCosts(save, fcfg.costs())) {
                    restoreNekoHp(save, masterUid, cookHp, now);
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                consumeNekoMotivation(save, masterUid, cookMot);
                PayloadBuilders.CookHouseBonus cookBonus = builders.computeCookHouseBonus(save);
                int durSec = Math.max(10, (int) Math.round(fcfg.durationSec() / cookBonus.timeFactor()));
                int dropPkgId = fcfg.outputPropId();
                save.setLongCounterMap("food_slot_ready_at", sk, now + durSec);
                save.setLongCounterMap("food_slot_start_at", sk, now);
                save.setCounterMap("food_slot_food_id", sk, foodId);
                save.setCounterMap("food_slot_drop_pkg", sk, dropPkgId);
                boolean eChg = updateEntrustProgress(save, 42, wbId, 1); // EQT_FOOD_PRODUCE
                int masterType = (int) (masterUid > 10000 ? masterUid / 1000 : masterUid);
                pushSyncIfChanged(out, save, snap, Compat.listOf(masterType), false, false, eChg, false, false, false);
                sendPacket(out, 64004, ProtoWire.resultOkSint(), seqId);
            }
            case 64005 -> { // GATHER_FOOD_WORKSHOP_FOOD_REQ
                int wbId = f.getInt(1, tables.allFoodWorkshopIds.isEmpty() ? 101 : tables.allFoodWorkshopIds.get(0));
                int rawSlotId = f.getInt(2, 1);
                int slotId = tables.resolveFoodWorkshopSlotId(wbId, rawSlotId);
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                boolean gathered = slotId > 0 && collectFoodWorkshopSlot(save, wbId, slotId, rawSlotId, now, rsp);
                if (gathered) {
                    advanceDailyQuestByType(save, 27, 1); // DQT_COOKING
                    boolean eChg = updateEntrustProgress(save, 38, 0, 1); // EQT_FOOD_REPO
                    pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, true, false);
                }
                sendPacket(out, 64006, rsp.toByteArray(), seqId);
            }

            // ---------- Mails, Sign-In, Friends, Moments, Album, KV & Activity ----------
            case 3301 -> { // NK_FETCH_MAILS_REQ
                long mailType = f.getSint(1, 1);
                List<Map<String, Object>> mails = save.getOrInitMails();
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeSint(1, mailType).writeInt(2, 0).writeInt(3, 0);
                int count = 0;
                for (Map<String, Object> m : mails) {
                    long mt = (m.get("mail_type") instanceof Number t) ? t.longValue() : 1L;
                    if (mailType > 0 && mailType != 3 && mt != mailType) continue;
                    long mid = (m.get("mail_id") instanceof Number id) ? id.longValue() : 1001L;
                    long rd = (m.get("read") instanceof Number r) ? r.longValue() : 0L;
                    long claimed = (m.get("is_award_get") instanceof Number c) ? c.longValue() : 0L;
                    long ts = (m.get("timestamp") instanceof Number t) ? t.longValue() : now;
                    String subj = String.valueOf(m.getOrDefault("subject", ""));
                    String bodyTxt = String.valueOf(m.getOrDefault("content", ""));
                    int rt = (m.get("reward_type") instanceof Number n) ? n.intValue() : 0;
                    int rp = (m.get("reward_param") instanceof Number n) ? n.intValue() : 0;
                    int rc = (m.get("reward_count") instanceof Number n) ? n.intValue() : 0;
                    ProtoWire.Writer mi = ProtoWire.writer()
                            .writeInt(1, mid).writeSint(2, mt).writeSint(3, rd)
                            .writeString(4, subj).writeString(5, bodyTxt);
                    if (rt > 0 && rc > 0) mi.writeBytes(6, builders.buildRewardData(rt, rp, rc));
                    mi.writeInt(7, ts).writeInt(8, claimed);
                    rsp.writeMsg(4, mi);
                    count++;
                }
                rsp.writeSint(5, 0).writeInt(6, count);
                sendPacket(out, 3302, rsp.toByteArray(), seqId);
            }
            case 3303 -> { // NK_MARK_MAIL_READ_REQ
                long mid = f.getLong(1, 0);
                save.markMailRead(mid);
                sendPacket(out, 3304, ProtoWire.writer().writeInt(1, mid).writeSint(2, f.getSint(2, 1)).toByteArray(), seqId);
            }
            case 3305 -> { // NK_DELETE_MAIL_REQ
                save.deleteMail(f.getLong(1, 0));
                sendPacket(out, 3306, ProtoWire.resultOkSint(), seqId);
            }
            case 3307 -> { // NK_RECEIVE_MAIL_ATTACHMENT_REQ
                long mid = f.getLong(1, 0);
                long mt = f.getSint(2, 1);
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, mid).writeSint(2, mt);
                Map<String, Object> claimed = save.claimMailAttachment(mid);
                if (claimed != null) {
                    int rt = (claimed.get("reward_type") instanceof Number n) ? n.intValue() : 0;
                    int rp = (claimed.get("reward_param") instanceof Number n) ? n.intValue() : 0;
                    int rc = (claimed.get("reward_count") instanceof Number n) ? n.intValue() : 0;
                    grantReward(save, rsp, 3, rt, rp, rc);
                }
                rsp.writeSint(4, 0);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 3308, rsp.toByteArray(), seqId);
            }
            case 3309 -> { // NK_DELETE_MAILS_REQ
                long mt = f.getSint(1, 1);
                save.deleteReadMails(mt);
                sendPacket(out, 3310, ProtoWire.writer().writeSint(1, mt).writeSint(2, 0).toByteArray(), seqId);
            }
            case 3311 -> { // NK_GET_SINGLE_TRAVEL_REWARD_REQ
                settleFinishedTravels(save, now);
                long rid = f.getLong(1, 0);
                long nekoUid = save.getLongCounterMap("pending_travel_rewards", String.valueOf(rid), resolveFallbackTravelNekoUid(save));
                PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                byte[] rsp = ProtoWire.writer().writeSint(1, 0).writeMsg(2, buildTravelRewardDataMsg(save, rec)).toByteArray();
                sendPacket(out, 3312, rsp, seqId);
            }
            case 3313 -> sendPacket(out, 3314, ProtoWire.resultOkInt(), seqId);
            case 3315 -> sendPacket(out, 3316, ProtoWire.resultOkInt(), seqId);
            case 3317 -> sendPacket(out, 3318, ProtoWire.resultOkInt(), seqId);
            case 3319 -> sendPacket(out, 3320, ProtoWire.resultOkInt(), seqId);
            case 3135 -> { // PLAYER_SIGN_IN_REQ (gate by real login days & 1..7 range)
                int day = Math.max(1, f.getInt(1, 1));
                int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
                if (day > 7 || (!save.isFullTest() && day > curDays)) {
                    sendPacket(out, 3136, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (!save.getIntList("sign_in_days", Compat.listOf()).contains(day)) {
                    save.addUniqueInt("sign_in_days", day);
                    GameTables.SevenDayRewardCfg cfg = tables.sevenDayRewards.get(day);
                    if (cfg != null) {
                        for (GameTables.CostItem rw : cfg.rewards()) {
                            grantReward(save, rsp, 2, rw.type(), rw.param(), rw.count());
                        }
                    }
                    incrementFormDailySignIfOwned(save);
                }
                boolean eChg = updateEntrustProgress(save, 20, day, 1); // EQT_SIGN_IN
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3136, rsp.toByteArray(), seqId);
            }
            case 3139 -> { // NK_CUMULATIVE_SIGN_IN_REQ (gate by real login days & 1..7 range)
                int day = Math.max(1, f.getInt(1, 1));
                int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
                if (day > 7 || (!save.isFullTest() && day > curDays)) {
                    sendPacket(out, 3140, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (!save.getIntList("cumulative_sign_in_days", Compat.listOf()).contains(day)) {
                    save.addUniqueInt("cumulative_sign_in_days", day);
                    GameTables.SevenDayRewardCfg cfg = tables.sevenDayRewards.get(day);
                    if (cfg != null) {
                        for (GameTables.CostItem rw : cfg.rewards()) {
                            grantReward(save, rsp, 2, rw.type(), rw.param(), rw.count());
                        }
                    }
                }
                boolean eChg = updateEntrustProgress(save, 20, day, 1); // EQT_SIGN_IN
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3140, rsp.toByteArray(), seqId);
            }
            case 4243 -> { // RECEIVE_SIGN_FORM_REWARD_REQ (FormEffectConfig + FormEffect + DropPackageConfig)
                GameTables.FormSignCfg fsc = tables.formSignConfig;
                if (fsc == null) {
                    sendPacket(out, 4244, ProtoWire.resultOkInt(), seqId);
                    break;
                }
                boolean owned = isFormSignOwned(save, fsc);
                int curSign = save.getInt("form_daily_sign_count", 0);
                if (!owned || curSign < fsc.requiredDays()) {
                    sendPacket(out, 4244, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                save.put("form_daily_sign_count", 0L);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (GameTables.CostItem d : tables.rollDropPackage(fsc.dropPackageId())) {
                    grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 4244, rsp.toByteArray(), seqId);
            }
            case 4257 -> { // RECEIVE_OPERATION_BUTTON_REWARD_REQ
                int btnIdx = f.getInt(2, 0);
                SyncSnapshot snap = snapshotSyncState(save);
                if (btnIdx > 0) save.addUniqueInt("operation_btn_list", btnIdx);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 4258, ProtoWire.writer().writeInt(1, 0).toByteArray(), seqId);
            }
            case 4273 -> sendPacket(out, 4274, ProtoWire.resultOkInt(), seqId);
            case 4333 -> sendPacket(out, 4334, ProtoWire.resultOkInt(), seqId);
            case 3079 -> sendPacket(out, 3080, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).toByteArray(), seqId);
            case 3091 -> sendPacket(out, 3092, ProtoWire.resultOkInt(), seqId);
            case 3087 -> sendPacket(out, 3088, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).writeInt(3, 0).writeInt(5, 0).writeInt(6, 0).toByteArray(), seqId);
            case 3027 -> { // NK_PERSONAL_MOMENT_INFO_REQ
                sendPacket(out, 3028, ProtoWire.writer()
                        .writeMsg(1, builders.buildPersonalInfo(save, sessionAcc[0]))
                        .writeInt(2, 0).writeInt(3, 0).writeInt(4, 0).toByteArray(), seqId);
            }
            case 3491 -> handleAskPhotoAlbum(out, save, seqId); // NK_PHOTO_ALBUM_REQ
            case 3493 -> handleAskNekoPhoto(out, save, f, seqId); // NK_NEKO_PHOTOS_REQ
            case 41001 -> { // NK_KV_FETCH_REQ
                int kvKey = f.getInt(1, 0);
                LinkedHashSet<Integer> ids = new LinkedHashSet<>();
                if (kvKey == 1 && save.isFullTest()) ids.addAll(tables.allCgIds);
                ids.addAll(save.getKv(kvKey));
                ProtoWire.Writer val = ProtoWire.writer();
                for (int x : ids) val.writeMsg(1, ProtoWire.writer().writeInt(1, x));
                sendPacket(out, 41002, ProtoWire.writer().writeInt(1, 0).writeInt(2, kvKey).writeMsg(3, val).toByteArray(), seqId);
            }
            case 41003 -> { // NK_KV_ADD_REQ
                int kvKey = f.getInt(1, 0);
                List<Integer> added = new ArrayList<>();
                byte[] valRaw = f.getBytes(2);
                if (valRaw != null) {
                    for (byte[] elem : ProtoWire.decode(valRaw).getBytesList(1)) {
                        int eid = ProtoWire.decode(elem).getInt(1, 0);
                        if (eid > 0) added.add(eid);
                    }
                }
                List<Integer> cur = save.addKv(kvKey, added);
                if (kvKey == 1 && !added.isEmpty()) {
                    SyncSnapshot cgSnap = snapshotSyncState(save);
                    for (int cgId : added) {
                        if (cgId > 0) save.addUniqueInt("unlocked_cgs", cgId);
                    }
                    pushSyncIfChanged(out, save, cgSnap, Compat.listOf(), false, false, false, false, false, false);
                }
                ProtoWire.Writer val = ProtoWire.writer();
                for (int x : cur) val.writeMsg(1, ProtoWire.writer().writeInt(1, x));
                sendPacket(out, 41004, ProtoWire.writer().writeInt(1, 0).writeInt(2, kvKey).writeMsg(3, val).toByteArray(), seqId);
            }
            case 60005 -> { // NK_ACTIVITY_PULL_VERSION_REQ (ver="0" matches bundled ActivityVersion.txt)
                String key = f.getString(1, "");
                sendPacket(out, 60006, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).writeString(3, key).writeString(4, "").toByteArray(), seqId);
            }
            case 60007 -> sendPacket(out, 60008, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).toByteArray(), seqId);
            case 62107 -> handleGetFetters(out, save, f, seqId); // NK_GET_FETTER_REQ

            // ---------- Liuli Grocery Shop Events, Suit-Up, Quests, Treasures & Work/Employ ----------
            case 4215 -> { // NK_SUIT_UP_REQ (require catgirl & fashion ownership for fresh_new)
                int nkId = f.getInt(3, save.getLeadNekoTypeId());
                if (!isNekoOwned(save, nkId)) {
                    sendPacket(out, 4216, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> filtered = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nkId, fid)) filtered.add(fid);
                }
                if (!filtered.isEmpty()) save.setWearingFashions(nkId, 1, filtered);
                syncWornFashionEntrusts(out, save, nkId);
                sendPacket(out, 4216, ProtoWire.resultOkInt(), seqId);
            }
            case 4217 -> { // QUEST_GROUP_REWARD (verify group completion for fresh_new; EntrustQuestGroupConfig -> DropPackageConfig)
                int gid = f.getInt(1, 1);
                String gk = String.valueOf(gid);
                if (!save.isFullTest()) {
                    List<Integer> finished = save.getIntList("entrust_finished_quests", Compat.listOf());
                    int curQid = save.getEntrustQuestId();
                    int curGrp = save.getEntrustGroupId();
                    boolean groupDone = save.getInt("entrust_group_pending_claim", 0) == gid
                            || (curGrp > gid && gid > 0)
                            || curQid == 0;
                    boolean hasAny = tables.entrustGroupDropPkg.containsKey(gid);
                    if (!groupDone) {
                        groupDone = true;
                        hasAny = false;
                        for (GameTables.EntrustQuestCfg eq : tables.entrustQuests.values()) {
                            if (eq.groupId() == gid) {
                                hasAny = true;
                                if (!finished.contains(eq.id())) {
                                    groupDone = false;
                                    break;
                                }
                            }
                        }
                    }
                    if (!hasAny || !groupDone) {
                        sendPacket(out, 4218, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                Set<Integer> nekosBefore = new LinkedHashSet<>(save.getUnlockedNekoTypeIds());
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                Integer pkgId = tables.entrustGroupDropPkg.get(gid);
                boolean newlyClaimed = false;
                if (pkgId != null && save.getCounterMap("quest_group_claimed", gk, 0) == 0) {
                    save.setCounterMap("quest_group_claimed", gk, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                    newlyClaimed = true;
                }
                sendPacket(out, 4218, rsp.toByteArray(), seqId);
                List<Integer> newlyUnlocked = save.advanceAfterGroupClaim(gid);
                if (!newlyUnlocked.isEmpty()) {
                    ProtoWire.Writer uw = ProtoWire.writer();
                    for (int fid : newlyUnlocked) uw.writeSint(1, fid);
                    byte[] ubytes = uw.toByteArray();
                    sendPacket(out, 50010, ubytes, 0);
                    sendPacket(out, 50108, ubytes, 0);
                }
                if (newlyClaimed || !newlyUnlocked.isEmpty()) {
                    checkAndQueueTravelTutorialRewards(save, 1, gid, now);
                    ensureTutorialTravelBaseline(save, now);
                    syncCurrentEntrustProgress(save);
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = mergeChangedNekos(save, nekosBefore, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, true, true), 0);
                }
            }
            case 4219 -> { // SHOP_EVENT_OPTION_REQ (ShopEventOption.bytes + SpecialEventConfig[1])
                GameTables.SpecialEventCfg seCfg = tables.specialEvents.get(1);
                int maxOpt = seCfg != null && seCfg.count() > 0 ? seCfg.count() : 2;
                List<GameTables.ShopEventOptionCfg> pool = new ArrayList<>();
                for (GameTables.ShopEventOptionCfg opt : tables.shopEventOptions.values()) {
                    if (opt.weight() > 0) pool.add(opt);
                }
                List<Integer> picked = pickWeightedDistinct(pool, maxOpt);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(2, 0);
                for (int oid : picked) rsp.writeInt(1, oid);
                sendPacket(out, 4220, rsp.toByteArray(), seqId);
            }
            case 4221 -> { // SHOP_EVENT_REWARD_REQ (ShopEventOption.bytes + daily cap RANDOM_EVENT_MAX_COUNT=10, result=2)
                int optId = f.getInt(1, 0);
                int maxEv = tables.commonInt("RANDOM_EVENT_MAX_COUNT", 10);
                int usedEv = save.getCounterMap("daily_shop_event_used", "count", 0);
                ProtoWire.Writer rsp = ProtoWire.writer();
                GameTables.ShopEventOptionCfg opt = tables.shopEventOptions.get(optId);
                int isFirst = 0;
                SyncSnapshot snap = snapshotSyncState(save);
                if (opt != null && usedEv < maxEv) {
                    save.setCounterMap("daily_shop_event_used", "count", usedEv + 1);
                    isFirst = save.getCounterMap("shop_event_first", String.valueOf(optId), 0) == 0 ? 1 : 0;
                    if (isFirst == 1) save.setCounterMap("shop_event_first", String.valueOf(optId), 1);
                    save.addUniqueInt("shop_event_triggered", optId);
                    int dropId = isFirst == 1 ? opt.firstDropId() : opt.normalDropId();
                    if (dropId <= 0) dropId = opt.firstDropId() > 0 ? opt.firstDropId() : opt.normalDropId();
                    for (GameTables.CostItem d : tables.rollDropPackage(dropId)) {
                        grantReward(save, rsp, 1, d.type(), d.param(), d.count());
                    }
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                rsp.writeInt(2, opt != null ? 0 : 1).writeInt(3, isFirst).writeInt(4, optId);
                sendPacket(out, 4222, rsp.toByteArray(), seqId);
            }
            case 4223 -> { // VISIT_TRAVEL_PANEL
                sendPacket(out, 4224, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 45, 0, 1); // EQT_TRAVEL_PANEL
            }
            case 4225 -> { // VISIT_TRAVEL_REPO
                sendPacket(out, 4226, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 46, 0, 1); // EQT_TRAVEL_REPO
            }
            case 4229 -> { // RECYCLE_CAT_REQ (site_id = field 1 -> clear cattery slot)
                int siteId = f.getInt(1, 0);
                if (siteId < 0 || siteId >= 4) {
                    sendPacket(out, 4230, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                String ck = String.valueOf(siteId);
                save.setCounterMap("cattery_state", ck, 0);
                save.removeCounterMapKey("cattery_type", ck);
                save.removeCounterMapKey("cattery_breed", ck);
                save.removeCounterMapKey("cattery_end_time", ck);
                save.removeCounterMapKey("cattery_duration", ck);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                        false, false, false, true), 0);
                sendPacket(out, 4230, ProtoWire.resultOkInt(), seqId);
            }
            case 3021 -> sendPacket(out, 3022, ProtoWire.writer().writeInt(1, f.getLong(1, 0)).writeSint(2, f.getSint(2, 1)).writeInt(3, 0).toByteArray(), seqId); // NK_SUBSCRIBE_RSP
            case 4401 -> sendPacket(out, 4402, ProtoWire.resultOkInt(), seqId); // NK_QUICK_UNSUBSCRIBE
            case 3075 -> handleChangeNekoState(out, save, f, now, seqId); // NK_NEKOMM_CHANGE_STATE_REQ
            case 3097 -> handleHearsayInfo(out, save, seqId); // NK_ASK_HEARSAY_INFO_REQ (HearSayConfig.bytes)
            case 3159 -> handleAskDanceAction(out, save, f, seqId); // NK_ASK_ARENA_MUSIC_DANCE_ACTION_REQ
            case 3161 -> handleAskDanceActionScore(out, save, f, seqId); // NK_ASK_ARENA_MUSIC_DANCE_ACTION_RESULT_REQ
            case 3163 -> sendPacket(out, 3164, ProtoWire.resultOkInt(), seqId); // NK_ASK_ARENA_STOP_MUSIC_DANCE_ACTION_REQ
            case 3165 -> handleAskHotDance(out, f, seqId); // NK_ASK_ARENA_STOP_MUSIC_DANCE_ACTION_HOT_REQ
            case 3167 -> handleAskUnlockDanceActions(out, save, seqId); // NK_ASK_ARENA_UNLOCK_DANCE_ACTION_REQ
            case 3173 -> handleVideoUpload(out, save, now, seqId); // NK_VIDEO_UPLOAD_REQ
            case 3175 -> handleVideoUploadAddCount(out, save, now, seqId); // NK_VIDEO_UPLOAD_COUNT_ADD_REQ
            case 3177 -> handleGetVideoUploadAward(out, save, seqId); // NK_GET_VIDEO_UPLOAD_AWARD_REQ
            case 3251 -> { // NK_ASK_EMPLOY_INFO_REQ (EmployWorkRefreshTimeConfig.bytes, result=4)
                int refreshLeft = builders.computeWorkRefreshLeft(save);
                int[] rt = builders.computeWorkRuntime(save, now);
                int remainRefresh = tables.secondsUntilNextPeriod(tables.employRefreshTimes);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, remainRefresh).writeInt(2, refreshLeft);
                builders.writeEmployList(save, rsp, 3);
                rsp.writeInt(4, 0).writeInt(5, rt[0] > 0 ? 1 : 0);
                sendPacket(out, 3252, rsp.toByteArray(), seqId);
            }
            case 3253 -> { // NK_ASK_EMPLOY_REFRESH_INFO_RSP (EmployWorkRefreshTimeConfig.bytes + TET_WORK_REFRESH_TIME=61, result=3)
                int maxRefresh = builders.computeWorkRefreshLimit(save);
                int refreshLeft = builders.computeWorkRefreshLeft(save);
                int remainRefresh = tables.secondsUntilNextPeriod(tables.employRefreshTimes);
                if (refreshLeft <= 0) {
                    sendPacket(out, 3254, ProtoWire.writer().writeInt(1, remainRefresh).writeInt(2, 0).writeInt(3, 1).toByteArray(), seqId);
                    break;
                }
                int usedNow = (maxRefresh - refreshLeft) + 1;
                refreshLeft = Math.max(0, maxRefresh - usedNow);
                save.put("work_refresh_used", (long) usedNow);
                save.put("work_refresh_left", (long) refreshLeft);
                save.put("work_refresh_seed", (long) (save.getInt("work_refresh_seed", 0) + 1));
                sendPacket(out, 3254, ProtoWire.writer().writeInt(1, remainRefresh).writeInt(2, refreshLeft).writeInt(3, 0).toByteArray(), seqId);
            }
            case 3255 -> { // NK_ASK_CUR_WORK_INFO_REQ (result=6)
                int[] rt = builders.computeWorkRuntime(save, now);
                int st = rt[0], remain = rt[1], accrued = rt[2];
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, st).writeInt(2, remain).writeInt(3, accrued);
                if (st > 0) {
                    int wid = save.getInt("work_id", tables.allWorkIds.get(0));
                    int eid = save.getInt("work_employ_id", tables.allEmployIds.get(0));
                    int tickEarn = builders.computeEmployTickEarn(save, tables.workConfigs.get(wid));
                    rsp.writeMsg(5, ProtoWire.writer().writeInt(1, wid).writeInt(2, tickEarn).writeInt(3, eid).writeInt(4, 1));
                }
                rsp.writeInt(6, 0);
                sendPacket(out, 3256, rsp.toByteArray(), seqId);
            }
            case 3257 -> { // NK_GET_WORK_EARN_REQ (WorkMidStopConfig mid-stop ratio + WorkEarnFloat + dropItems + TET_PLAYER_WORK_INCOME)
                int[] rt = builders.computeWorkRuntime(save, now);
                int workState = rt[0];
                int accrued = rt[2];
                int fullEarn = rt[3];
                int wid = save.getInt("work_id", tables.allWorkIds.get(0));
                long startT = save.getLong("work_start_time", now);
                save.put("work_state", 0L);
                save.put("work_start_time", 0L);
                save.put("work_end_time", 0L);
                GameTables.WorkCfg wcfg = tables.workConfigs.get(wid);
                if (workState == 1 && accrued > 0) {
                    int dur = wcfg != null ? Math.max(1, wcfg.durationSec()) : 1;
                    long elapsed = Math.max(0L, Math.min(dur, now - startT));
                    int permille = (int) Math.min(1000L, (elapsed * 1000L) / dur);
                    int goldRatio = tables.resolveWorkMidStopGoldRatio(permille);
                    accrued = (int) Math.max(1L, Math.round(accrued * (goldRatio / 1000.0)));
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (accrued > 0) save.addAssetDelta(1, accrued);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, accrued)
                        .writeInt(3, fullEarn);
                if (accrued > 0) rsp.writeBytes(4, builders.buildRewardData(1, 1, accrued));
                if (workState == 2 && wcfg != null && !wcfg.dropItems().isEmpty()) {
                    for (GameTables.WorkDropItemCfg di : wcfg.dropItems()) {
                        if (ThreadLocalRandom.current().nextInt(1000) < di.probPermille()) {
                            grantReward(save, rsp, 4, 3, di.propId(), Math.max(1, di.maxCount()));
                        }
                    }
                }
                if (wcfg != null && accrued > 0) {
                    int period = wcfg.abilityPeriodSec() > 0 ? wcfg.abilityPeriodSec() : 1800;
                    double ticks = Math.max(1.0, (double) Math.max(period, wcfg.durationSec()) / period);
                    double ratio = fullEarn > 0 ? Math.min(1.0, (double) accrued / fullEarn) : 1.0;
                    if (!wcfg.abilityEarns().isEmpty()) {
                        for (GameTables.WorkAbilityEarnCfg ae : wcfg.abilityEarns()) {
                            GameTables.WorkAbilityCfg ac = tables.workAbilityConfigs.get(ae.abilityId());
                            long minExp = ac != null ? ac.minExp() : 0L;
                            long maxExp = (ac != null && ac.maxExp() > 0) ? ac.maxExp() : 99999L;
                            String abKey = String.valueOf(ae.abilityId());
                            long prevExp = Math.max(minExp, save.getLongCounterMap("work_ability_exp", abKey, minExp));
                            long rawGain = Math.max(1L, Math.round(ticks * ae.expPerPeriod() * ratio));
                            long nextExp = Math.min(maxExp, prevExp + rawGain);
                            long gainExp = Math.max(0L, nextExp - prevExp);
                            save.setLongCounterMap("work_ability_exp", abKey, nextExp);
                            rsp.writeMsg(5, ProtoWire.writer().writeInt(1, ae.abilityId()).writeInt(2, prevExp).writeInt(3, gainExp));
                        }
                    } else if (wcfg.workTypeId() > 0) {
                        int abType = ((wcfg.workTypeId() - 1) % 12) + 1;
                        long prevExp = save.getLongCounterMap("work_ability_exp", String.valueOf(abType), 0L);
                        long gainExp = Math.max(10L, accrued / 10L);
                        save.setLongCounterMap("work_ability_exp", String.valueOf(abType), prevExp + gainExp);
                        rsp.writeMsg(5, ProtoWire.writer().writeInt(1, abType).writeInt(2, prevExp).writeInt(3, gainExp));
                    }
                }
                rsp.writeInt(6, 0);
                save.incrementCounterMap("stats", "work_earn_count", 1, 0);
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (accrued > 0 || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            false, false, false), 0);
                }
                sendPacket(out, 3258, rsp.toByteArray(), seqId);
            }
            case 3261 -> { // NK_EMPLOY_WORK_REQ (enforce real work_state, WorkConfig.bytes & TET_WORK_SLOT/EXPEND)
                int[] curRt = builders.computeWorkRuntime(save, now);
                if (curRt[0] == 1 && curRt[1] > 0) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int eid = f.getInt(2, tables.allEmployIds.get(0));
                int wid = f.getInt(3, tables.allWorkIds.get(0));
                boolean slotUnlocked = save.isFullTest()
                        || (!tables.allEmployIds.isEmpty() && eid == tables.allEmployIds.get(0))
                        || save.getCounterMap("employ_unlocked", String.valueOf(eid), 0) > 0
                        || builders.isEmploySlotUnlockedByTreasure(save, eid);
                if (!slotUnlocked) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                GameTables.WorkCfg wcfg = tables.workConfigs.get(wid);
                if (wcfg == null) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int duration = wcfg.durationSec();
                int hpPeriod = Math.max(1, wcfg.energyPeriodSec());
                int tickEarn = builders.computeEmployTickEarn(save, wcfg);
                int hpTicks = Math.max(1, duration / hpPeriod);
                int perTickHpCost = Math.max(0, wcfg.energyPerTick() - builders.sumOwnedTreasureEffect(save, 1)); // TET_WORK_HP_EXPEND = 1
                int hpCost = perTickHpCost * hpTicks;
                if (!consumePlayerHp(save, hpCost, now)) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.put("work_state", 1L); // real working state until work_end_time
                save.put("work_employ_id", (long) eid);
                save.put("work_id", (long) wid);
                save.put("work_start_time", now);
                save.put("work_end_time", now + duration);
                save.incrementCounterMap("stats", "work_count", 1, 0);
                boolean eChg = updateEntrustProgress(save, 2, 0, 1); // EQT_WORK
                boolean dqChg = advanceDailyQuestByType(save, 10, 1); // DQT_WORK
                if (eChg || dqChg) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                ProtoWire.Writer winfo = ProtoWire.writer().writeInt(1, wid).writeInt(2, tickEarn).writeInt(3, eid).writeInt(4, 1);
                sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 0).writeMsg(2, winfo).toByteArray(), seqId);
            }
            case 3263 -> { // NK_UNLOCK_EMPLOY_REQ (require valid EmployConfig ID + unlock cost)
                int eid = f.getInt(2, 1);
                if (!save.isFullTest() && !tables.allEmployIds.contains(eid)) {
                    sendPacket(out, 3264, ProtoWire.writer().writeInt(1, 1).writeInt(2, eid).toByteArray(), seqId);
                    break;
                }
                if (save.getCounterMap("employ_unlocked", String.valueOf(eid), 0) == 0) {
                    GameTables.CostItem cost = tables.employUnlockCosts.get(eid);
                    if (cost != null && !consumeCosts(save, Compat.listOf(cost))) {
                        sendPacket(out, 3264, ProtoWire.writer().writeInt(1, 1).writeInt(2, eid).toByteArray(), seqId);
                        break;
                    }
                    save.setCounterMap("employ_unlocked", String.valueOf(eid), 1);
                }
                sendPacket(out, 3264, ProtoWire.writer().writeInt(1, 0).writeInt(2, eid).toByteArray(), seqId);
            }
            case 3501 -> { // NK_QUEST_RECEIVE_REWARD_REQ (require valid DailyQuestConfig, result=2)
                int qid = f.getInt(1, 0);
                String qk = String.valueOf(qid);
                GameTables.DailyQuestCfg dq = tables.dailyQuests.get(qid);
                if (dq == null) {
                    sendPacket(out, 3502, ProtoWire.writer().writeInt(1, qid).writeSint(2, 1).toByteArray(), seqId);
                    break;
                }
                int target = dq.targetValue();
                int prog = save.getCounterMap("daily_quest_progress", qk, 0);
                int already = save.getCounterMap("daily_quest_rewarded", qk, 0);
                boolean newlyClaimed = already == 0 && prog >= target;
                Map<String, Long> bagBefore = newlyClaimed ? save.getCounterMapSnapshot("backpack") : Compat.mapOf();
                Set<Integer> fashBefore = newlyClaimed ? new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf())) : Compat.setOf();
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, qid).writeSint(2, 0);
                if (newlyClaimed) {
                    save.setCounterMap("daily_quest_rewarded", qk, 1);
                    if (dq.rc1() > 0 || dq.rc2() > 0) {
                        grantReward(save, rsp, 3, dq.rt1(), dq.rp1(), dq.rc1());
                        grantReward(save, rsp, 3, dq.rt2(), dq.rp2(), dq.rc2());
                    }
                }
                if (newlyClaimed) {
                    if (dq.type() != 9 && dq.type() != 30) {
                        advanceDailyQuestByType(save, 9, 1);  // DQT_FINISH_TASKS
                        advanceDailyQuestByType(save, 30, 1); // DQT_FINISH_MORE_TASKS
                    }
                    boolean eChg = updateEntrustProgress(save, 30, qid, 1); // EQT_DAILY_QUEST
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = collectFashionRewardNekoIds(save, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, true, eChg, false, true, false), 0);
                }
                sendPacket(out, 3502, rsp.toByteArray(), seqId);
            }
            case 3505 -> { // NK_QUEST_RECEIVE_ALL_REWARD_REQ
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                List<Integer> claimedDailyIds = new ArrayList<>();
                int claimedNonMeta = 0;
                for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
                    String qk = String.valueOf(dq.id());
                    int prog = save.getCounterMap("daily_quest_progress", qk, 0);
                    if (save.getCounterMap("daily_quest_rewarded", qk, 0) == 0 && prog >= dq.targetValue()) {
                        save.setCounterMap("daily_quest_rewarded", qk, 1);
                        claimedDailyIds.add(dq.id());
                        if (dq.type() != 9 && dq.type() != 30) claimedNonMeta++;
                        ProtoWire.Writer item = ProtoWire.writer().writeInt(1, dq.id());
                        if (dq.rc1() > 0 || dq.rc2() > 0) {
                            grantReward(save, item, 2, dq.rt1(), dq.rp1(), dq.rc1());
                            grantReward(save, item, 2, dq.rt2(), dq.rp2(), dq.rc2());
                        }
                        rsp.writeMsg(2, item);
                    }
                }
                if (!claimedDailyIds.isEmpty()) {
                    if (claimedNonMeta > 0) {
                        advanceDailyQuestByType(save, 9, claimedNonMeta);
                        advanceDailyQuestByType(save, 30, claimedNonMeta);
                    }
                    boolean chg = false;
                    for (int did : claimedDailyIds) chg |= updateEntrustProgress(save, 30, did, 1);
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = collectFashionRewardNekoIds(save, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, true, chg, false, true, false), 0);
                }
                sendPacket(out, 3506, rsp.toByteArray(), seqId);
            }
            case 62001 -> { // TREASURE_UPDATE_REQ (TreasureUpdateConfig.bytes: 4 resource groups, maxLv=5, result=2)
                int tid = (int) f.getSint(2, 0);
                SyncSnapshot snap = snapshotSyncState(save);
                if (tid > 0) {
                    if (!save.isFullTest() && save.getCounterMap("treasure_active", String.valueOf(tid), 0) == 0) {
                        sendPacket(out, 62002, ProtoWire.writer().writeSint(2, 1).toByteArray(), seqId);
                        break;
                    }
                    int curLv = save.getCounterMap("treasure_level", String.valueOf(tid), 1);
                    int maxLv = tables.maxTreasureLevel(tid);
                    if (curLv >= maxLv) {
                        sendPacket(out, 62002, ProtoWire.writer().writeSint(2, 1).toByteArray(), seqId);
                        break;
                    }
                    List<GameTables.CostItem> costs = tables.treasureUpdateCosts.get(tid + "_" + curLv);
                    if (costs != null && !costs.isEmpty() && !consumeCosts(save, costs)) {
                        sendPacket(out, 62002, ProtoWire.writer().writeSint(2, 1).toByteArray(), seqId);
                        break;
                    }
                    save.incrementCounterMap("treasure_level", String.valueOf(tid), 1, 1);
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, true);
                sendPacket(out, 62002, ProtoWire.writer().writeSint(2, 0).toByteArray(), seqId);
            }
            case 62003 -> { // TREASURE_ACTIVE_REQ (TreasureConfig.bytes: activeproptype/param/count only, result=2)
                int tid = (int) f.getSint(2, 0);
                if (!save.isFullTest() && (tid <= 0 || !tables.allTreasureIds.contains(tid))) {
                    sendPacket(out, 62004, ProtoWire.writer().writeSint(1, tid).writeSint(2, 1).toByteArray(), seqId);
                    break;
                }
                boolean activatedNow = tid > 0 && save.getCounterMap("treasure_active", String.valueOf(tid), 0) == 0;
                Map<String, Long> bagBefore = activatedNow ? save.getCounterMapSnapshot("backpack") : Compat.mapOf();
                if (activatedNow) {
                    List<GameTables.CostItem> costs = tables.treasureActiveCosts.get(tid);
                    if (costs != null && !costs.isEmpty() && !consumeCosts(save, costs)) {
                        sendPacket(out, 62004, ProtoWire.writer().writeSint(1, tid).writeSint(2, 1).toByteArray(), seqId);
                        break;
                    }
                    save.setCounterMap("treasure_active", String.valueOf(tid), 1);
                    save.addUniqueInt("unlocked_treasures", tid);
                    if (save.getCounterMap("treasure_level", String.valueOf(tid), 0) == 0) {
                        save.setCounterMap("treasure_level", String.valueOf(tid), 1);
                    }
                }
                if (tid > 0) {
                    boolean eChg = updateEntrustProgress(save, 31, tid, 1); // EQT_ACTIVE_TREASURE
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    if (activatedNow || eChg || !changedProps.isEmpty()) {
                        sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                                false, false, eChg, false, false, activatedNow), 0);
                    }
                }
                sendPacket(out, 62004, ProtoWire.writer().writeSint(1, tid).writeSint(2, 0).toByteArray(), seqId);
            }
            case 62005 -> { // GET_VIP_TREASURE_REQ (VIPLevel.bytes AT_CASH credits -> EQT 58)
                int tid = (int) f.getSint(1, 0);
                if (!save.isFullTest() && (tid <= 0 || !tables.allTreasureIds.contains(tid))) {
                    sendPacket(out, 62006, ProtoWire.writer().writeSint(1, 1).writeSint(2, tid).toByteArray(), seqId);
                    break;
                }
                GameTables.VipLevelCfg vcfg = tables.vipLevelsByTreasureId.get(tid);
                boolean newlyUnlocked = tid > 0 && save.getCounterMap("treasure_active", String.valueOf(tid), 0) == 0;
                Map<String, Long> bagBefore = newlyUnlocked ? save.getCounterMapSnapshot("backpack") : Compat.mapOf();
                if (newlyUnlocked) {
                    if (!save.isFullTest()) {
                        if (vcfg != null) {
                            long cashCredits = Math.max(save.getAsset(6), save.getCounterMap("credits_acc", "6", 0));
                            if (cashCredits < vcfg.credits()) {
                                sendPacket(out, 62006, ProtoWire.writer().writeSint(1, 1).writeSint(2, tid).toByteArray(), seqId);
                                break;
                            }
                        } else {
                            List<GameTables.CostItem> costs = tables.treasureActiveCosts.get(tid);
                            if (costs != null && !costs.isEmpty() && !consumeCosts(save, costs)) {
                                sendPacket(out, 62006, ProtoWire.writer().writeSint(1, 1).writeSint(2, tid).toByteArray(), seqId);
                                break;
                            }
                        }
                    }
                    save.setCounterMap("treasure_active", String.valueOf(tid), 1);
                    save.addUniqueInt("unlocked_treasures", tid);
                    if (save.getCounterMap("treasure_level", String.valueOf(tid), 0) == 0) {
                        save.setCounterMap("treasure_level", String.valueOf(tid), 1);
                    }
                }
                boolean eChg = false;
                if (vcfg != null) {
                    eChg |= updateEntrustProgress(save, 58, vcfg.vipLevel(), 1);
                }
                eChg |= updateEntrustProgress(save, 58, tid, 1);
                eChg |= syncCurrentEntrustProgress(save);
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (newlyUnlocked || eChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            false, vcfg != null, eChg, false, false, true), 0);
                }
                sendPacket(out, 62006, ProtoWire.writer().writeSint(1, 0).writeSint(2, tid).toByteArray(), seqId);
            }

            // ---------- Fetter / Relic System (4329..4332, 62101..62106) ----------
            case 4329 -> sendPacket(out, 4330, ProtoWire.resultOkInt(), seqId); // FETTER_RED_DOT
            case 4331 -> handleFetterTransfer(out, save, f, seqId); // FETTER_TRANSFER (FetterTransferConfig.bytes)
            case 62101, 62103, 62105 -> { // NK_FETTER_UPDATE_STAR / LEVEL / EQUIP (FetterConfig + FetterStar/LevelConfig)
                long fid = f.getSint(1, 1);
                if (!save.isFullTest() && !tables.allFetterIds.contains((int) fid)) {
                    sendPacket(out, cmdId + 1, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                String fk = String.valueOf(fid);
                int curStar = save.getCounterMap("fetter_star", fk, 1);
                int curLv = save.getCounterMap("fetter_level", fk, 1);
                long masterUid = save.getMasterNekoUid();
                int fallbackNeko = (int) (masterUid > 10000 ? masterUid / 1000 : masterUid);
                int nekoType = tables.fetterNekoMap.getOrDefault((int) fid, fallbackNeko);
                save.addUniqueInt("unlocked_fetters", (int) fid);
                if (cmdId == 62101) {
                    if (curStar >= 5) {
                        sendPacket(out, 62102, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    List<GameTables.CostItem> costs = tables.fetterStarCosts.get(fid + "_" + curStar);
                    if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                        sendPacket(out, 62102, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    curStar = save.incrementCounterMap("fetter_star", fk, 1, 1);
                } else if (cmdId == 62103) {
                    int maxFetterLv = tables.commonInt("FETTER_MAX_LEVEL", 100);
                    if (curLv >= maxFetterLv) {
                        sendPacket(out, 62104, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    Integer levelTypeObj = tables.fetterLevelTypes.get((int) fid);
                    if (levelTypeObj == null) {
                        sendPacket(out, 62104, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    List<GameTables.CostItem> costs = tables.fetterLevelCosts.get(levelTypeObj + "_" + curLv);
                    if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                        sendPacket(out, 62104, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    curLv = save.incrementCounterMap("fetter_level", fk, 1, 1);
                }
                int equip = (cmdId == 62105) ? 1 : (save.getCounterMap("neko_equip_fetter", String.valueOf(nekoType), 0) == (int) fid ? 1 : 0);
                if (cmdId == 62105) {
                    save.setCounterMap("neko_equip_fetter", String.valueOf(nekoType), (int) fid);
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false, false, false, true, false);
                ProtoWire.Writer info = ProtoWire.writer()
                        .writeSint(1, fid).writeSint(2, curStar).writeSint(3, curLv)
                        .writeSint(4, equip).writeSint(5, nekoType).writeInt(6, 0);
                sendPacket(out, cmdId + 1, ProtoWire.writer().writeSint(1, 0).writeMsg(2, info).toByteArray(), seqId);
            }

            // ---------- Catgirl Progression, Gifts, Profile & Room ----------
            case 3017 -> { // NK_UPGRADE_REQ (NekoLevelConfig.bytes propnum of neko_basic_config.pieceid + awardsuitid)
                long uid = f.getLong(1, save.getMasterNekoUid());
                int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
                int defaultStar = save.isFullTest() ? 5 : 1;
                int curStar = save.getCounterMap("neko_star", String.valueOf(uid), defaultStar);
                if (!isNekoOwned(save, typeId) || curStar >= 5) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                int nextStar = curStar + 1;
                GameTables.NekoLevelCfg lvCfg = tables.nekoLevels.get(typeId + "_" + nextStar);
                GameTables.NekoBasicCfg basicCfg = tables.nekoBasics.get(typeId);
                if (lvCfg == null && !save.isFullTest()) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                int needPieces = lvCfg != null ? lvCfg.propNum() : 20;
                int piecePropId = (basicCfg != null && basicCfg.pieceId() > 0) ? basicCfg.pieceId() : 100301;
                if (needPieces > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(3, piecePropId, needPieces)))) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                int star = save.incrementCounterMap("neko_star", String.valueOf(uid), 1, defaultStar);
                int newMaxHp = builders.computeNekoMaxHp(save, typeId, star);
                int curHp = save.getCounterMap("neko_hp", String.valueOf(uid), newMaxHp);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, uid).writeInt(2, star).writeInt(3, curHp).writeInt(4, newMaxHp);
                if (lvCfg != null && lvCfg.awardSuitId() > 0) {
                    GameTables.FashionSuitCfg suit = tables.fashionCollections.get(lvCfg.awardSuitId());
                    if (suit != null) {
                        for (int fid : suit.fashionIds()) {
                            grantReward(save, rsp, 5, 18, fid, 1);
                        }
                    }
                }
                boolean eChg = setEntrustProgress(save, 8, typeId, star) | syncCurrentEntrustProgress(save);
                pushSyncIfChanged(out, save, snap, Compat.listOf(typeId), false, false, eChg, false, false, false);
                sendPacket(out, 3018, rsp.toByteArray(), seqId);
            }
            case 3025 -> { // NK_PLAYER_EDIT_INFO_REQ (name, portrait, signature, sex, labels, frame -> persist & sync 1999.60)
                boolean renamed = false;
                SyncSnapshot snap = snapshotSyncState(save);
                byte[] infoRaw = f.getBytes(1);
                if (infoRaw != null && infoRaw.length > 0) {
                    ProtoWire.DecodedFields inf = ProtoWire.decode(infoRaw);
                    String newName = inf.getString(2, "").trim();
                    if (newName.length() > 20) newName = newName.substring(0, 20);
                    if (!Compat.isBlank(newName)) {
                        save.put("player_name", newName);
                        save.put("player_named", 1L);
                        renamed = true;
                    }
                    String newPortrait = inf.getString(3, null);
                    if (newPortrait != null) {
                        save.put("player_portrait", newPortrait.trim());
                    }
                    String newSig = inf.getString(4, null);
                    if (newSig != null) {
                        int maxSig = Math.max(1, tables.commonInt("PLAYER_SUGGEST_MAX_WORDS", 70));
                        String trimmedSig = newSig.trim();
                        if (trimmedSig.length() > maxSig) trimmedSig = trimmedSig.substring(0, maxSig);
                        save.put("player_signature", trimmedSig);
                    }
                    if (!inf.getIntList(5).isEmpty()) {
                        save.put("player_sex", inf.getSint(5, 0L));
                    }
                    List<Integer> rawLabels = inf.getIntList(6);
                    if (!rawLabels.isEmpty()) {
                        List<Integer> decodedLabels = new ArrayList<>(rawLabels.size());
                        for (int rawZZ : rawLabels) {
                            decodedLabels.add((rawZZ >>> 1) ^ -(rawZZ & 1));
                        }
                        save.put("player_labels", decodedLabels);
                    }
                    if (!inf.getIntList(10).isEmpty()) {
                        save.put("player_frame", (long) Math.max(0, inf.getInt(10, 0)));
                    }
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 3026, ProtoWire.writer().writeSint(1, 0).toByteArray(), seqId);
                if (renamed) {
                    advanceEntrustByType(out, save, 26, 0, 1); // EQT_PLAYER_NAMED
                }
            }
            case 3047, 3711 -> { // NK_NEKOMM_USE_FAVOR_PROP / NK_NEKOMM_GIFT_GIVING (require catgirl ownership)
                long uid = f.getLong(1, 1014001L);
                if (uid <= 0) uid = 1014001L;
                int giftTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, giftTypeId)) {
                    sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int maxDailyGifts = tables.commonInt("DAY_GIFT_GIVE_COUNTS", 10);
                int usedDailyGifts = save.getCounterMap("daily_gift_used", "count", 0);
                int defaultCnt = defaultPropCount(save);
                SyncSnapshot snap = snapshotSyncState(save);
                int totalDeltaFavor = 0;
                int giftCountTotal = 0;
                List<byte[]> updatedProps = new ArrayList<>();
                if (cmdId == 3047) {
                    long propUid = f.getLong(2, 0);
                    int count = Math.max(1, f.getInt(3, 1));
                    if (propUid > 0) {
                        Integer perGift = tables.giftFavorValues.get((int) propUid);
                        if ((perGift == null && !save.isFullTest()) || usedDailyGifts + count > maxDailyGifts || save.getPropCount((int) propUid, defaultCnt) < count) {
                            sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                            break;
                        }
                        int favorBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 8, giftTypeId, (int) propUid)); // TET_NEKO_FEELING_PROP = 8
                        totalDeltaFavor = ((perGift != null ? perGift : 25) + favorBonus) * count;
                        giftCountTotal = count;
                        int remain = save.consumeProp((int) propUid, count, defaultCnt);
                        updatedProps.add(ProtoWire.writer().writeInt(1, propUid).writeInt(2, propUid).writeInt(3, remain).toByteArray());
                    }
                } else {
                    List<long[]> giftReqs = new ArrayList<>();
                    boolean enough = true;
                    int reqSum = 0;
                    for (byte[] rawGift : f.getBytesList(2)) {
                        ProtoWire.DecodedFields gf = ProtoWire.decode(rawGift);
                        long propUid = gf.getLong(1, 0);
                        int count = Math.max(1, gf.getInt(2, 1));
                        reqSum += count;
                        if (propUid <= 0 || (!tables.giftFavorValues.containsKey((int) propUid) && !save.isFullTest()) || save.getPropCount((int) propUid, defaultCnt) < count) {
                            enough = false;
                            break;
                        }
                        giftReqs.add(new long[]{propUid, count});
                    }
                    if (!enough || giftReqs.isEmpty() || usedDailyGifts + reqSum > maxDailyGifts) {
                        sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                    giftCountTotal = reqSum;
                    for (long[] gr : giftReqs) {
                        long propUid = gr[0];
                        int count = (int) gr[1];
                        int perGift = tables.giftFavorValues.getOrDefault((int) propUid, 0);
                        int favorBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 8, giftTypeId, (int) propUid)); // TET_NEKO_FEELING_PROP = 8
                        totalDeltaFavor += (perGift + favorBonus) * count;
                        if (propUid > 0) {
                            int remain = save.consumeProp((int) propUid, count, defaultCnt);
                            updatedProps.add(ProtoWire.writer().writeInt(1, propUid).writeInt(2, propUid).writeInt(3, remain).toByteArray());
                        }
                    }
                }
                if (giftCountTotal > 0) {
                    save.setCounterMap("daily_gift_used", "count", usedDailyGifts + giftCountTotal);
                }
                int favor = save.incrementCounterMap("neko_favor", String.valueOf(uid), totalDeltaFavor, 0);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, uid).writeInt(3, totalDeltaFavor);
                for (byte[] up : updatedProps) {
                    rsp.writeBytes(4, up);
                }
                rsp.writeInt(5, favor);
                boolean e19 = updateEntrustProgress(save, 19, giftTypeId, 1); // EQT_ADD_MOOD_VALUE
                boolean e9 = setEntrustProgress(save, 9, giftTypeId, favor);  // EQT_NEKO_FAVOR
                boolean dqChg = advanceDailyQuestByType(save, 14, 1);         // DQT_GIVE_GIFTS
                pushSyncIfChanged(out, save, snap, Compat.listOf(giftTypeId), false, false, e19 || e9, false, dqChg, false);
                sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=%d (FAVOR_GIFT_RSP) uid=%d delta=%d finalFavor=%d propsUpdated=%d%n",
                        cmdId + 1, uid, totalDeltaFavor, favor, updatedProps.size());
            }
            case 3191 -> sendPacket(out, 3192, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getLong(1, 100001L)).writeInt(3, f.getLong(2, 0)).toByteArray(), seqId); // NK_CLICK_BUBBLE
            case 3195 -> { // NK_FASHION_UPGRADE (require fashion ownership, support use_comm_piece)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), fid = f.getInt(2, 0);
                boolean useCommPiece = f.getInt(4, 0) > 0;
                int defaultLv = save.isFullTest() ? 5 : 1;
                int curLv = save.getCounterMap("fashion_level", String.valueOf(fid), defaultLv);
                if (!isFashionOwned(save, nk, fid) || curLv >= 5) {
                    sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, fid).writeInt(4, curLv).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                List<GameTables.CostItem> costs = tables.fashionUpgradeCosts.get(fid + "_" + curLv);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeFashionUpgradeCosts(save, nk, costs, useCommPiece))) {
                    sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, fid).writeInt(4, curLv).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                int nextLv = save.incrementCounterMap("fashion_level", String.valueOf(fid), 1, defaultLv);
                boolean eChg = updateEntrustProgress(save, 11, fid, 1); // EQT_FASHION_UPGRADE
                eChg |= setEntrustProgress(save, 48, fid, nextLv);      // EQT_FASHION_STAR
                if (tables.nekoFormsByFashionId.containsKey(fid) || fid >= 129900000) {
                    eChg |= setEntrustProgress(save, 15, fid, nextLv);  // EQT_FORM_UPGRADE
                }
                eChg |= updateFashionWearEntrusts(save, nk, save.getWearingFashions(nk, 1)); // EQT 52 distance update
                boolean dqChg = advanceDailyQuestByType(save, 20, 1); // DQT_UPDATE_FASHION
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (eChg || dqChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 0).writeInt(2, nk).writeInt(3, fid).writeInt(4, nextLv).writeInt(5, 0).toByteArray(), seqId);
                sendPacket(out, 50110, ProtoWire.writer().writeInt(2, builders.countOwnedFashionStars(save)).toByteArray(), 0);
            }
            case 3197 -> { // NK_FASHION_STAR_REWARD (NekoFashionStarRewardConfig + FashionHandbookConfig)
                int nk = f.getInt(1, save.getLeadNekoTypeId());
                List<Integer> levels = f.getIntList(2);
                List<Integer> handbooks = f.getIntList(4);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, nk);
                List<Integer> claimedStarLvs = new ArrayList<>();
                List<Integer> claimedHbIds = new ArrayList<>();
                int nekoStars = save.isFullTest() ? Integer.MAX_VALUE : builders.countNekoOwnedFashionStars(save, nk);
                int worshipReduce = Math.max(0, builders.sumOwnedTreasureEffect(save, 45, nk, -1)); // TET_WORSHIP_COND = 45
                for (int lv : levels) {
                    String sk = nk + "_" + lv;
                    if (save.getCounterMap("fashion_star_reward_claimed", sk, 0) == 0) {
                        GameTables.NekoFashionStarRewardCfg scfg = tables.fashionStarRewards.get(sk);
                        int reqStars = scfg != null ? Math.max(0, scfg.needStar() - worshipReduce) : 0;
                        if (scfg != null && nekoStars < reqStars) continue;
                        save.setCounterMap("fashion_star_reward_claimed", sk, 1);
                        claimedStarLvs.add(lv);
                        rsp.writeInt(3, lv);
                        if (scfg != null) {
                            if (scfg.strength() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 1).writeInt(2, scfg.strength()));
                            if (scfg.rhythm() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 2).writeInt(2, scfg.rhythm()));
                            if (scfg.performance() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 3).writeInt(2, scfg.performance()));
                            if (scfg.harmony() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 4).writeInt(2, scfg.harmony()));
                        }
                    }
                }
                for (int hb : handbooks) {
                    String hk = String.valueOf(hb);
                    if (save.getCounterMap("fashion_handbook_claimed", hk, 0) == 0) {
                        GameTables.FashionHandbookCfg hcfg = tables.fashionHandbooks.get(hb);
                        save.setCounterMap("fashion_handbook_claimed", hk, 1);
                        claimedHbIds.add(hb);
                        rsp.writeInt(5, hb);
                        if (hcfg != null) {
                            if (hcfg.rewardType() == 2 && hcfg.rewardParam() > 0) {
                                for (GameTables.CostItem d : tables.rollDropPackage(hcfg.rewardParam())) {
                                    grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                                }
                            } else if (hcfg.rewardType() == 1 && hcfg.rewardParam() > 0) {
                                rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 1).writeInt(2, hcfg.rewardParam()));
                            }
                        }
                    }
                }
                boolean eChg = applyFashionStarHandbookEntrusts(save, nk, claimedStarLvs, claimedHbIds);
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (eChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            true, false, eChg), 0);
                }
                sendPacket(out, 3198, rsp.toByteArray(), seqId);
            }
            case 3199 -> { // NK_FORM_QUALITY_UPGRADE (nk_form_quality_upgrade_req: neko_id=1, form_fashion_id=2)
                int nkId = f.getInt(1, save.getLeadNekoTypeId());
                int formId = f.getInt(2, 0);
                if (formId <= 0 && nkId >= 1000000) {
                    formId = nkId;
                    nkId = save.getLeadNekoTypeId();
                }
                int curQ = save.getCounterMap("neko_form_quality", String.valueOf(formId), save.isFullTest() ? 3 : 1);
                if (formId <= 0 || curQ >= 3) {
                    sendPacket(out, 3200, ProtoWire.writer().writeSint(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                List<GameTables.CostItem> costs = tables.formQualityCosts.get(formId + "_" + curQ);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                    sendPacket(out, 3200, ProtoWire.writer().writeSint(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                int nextQ = save.incrementCounterMap("neko_form_quality", String.valueOf(formId), 1, curQ);
                boolean eChg = setEntrustProgress(save, 15, formId, nextQ); // EQT_FORM_QUALITY
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (eChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkId), Compat.listOf(),
                            false, false, eChg), 0);
                }
                sendPacket(out, 3200, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeInt(2, nkId)
                        .writeMsg(3, ProtoWire.writer().writeInt(1, formId).writeInt(2, nextQ))
                        .toByteArray(), seqId);
            }
            case 4233 -> sendPacket(out, 4234, ProtoWire.resultOkInt(), seqId); // VISIT_NEKO_NEW_FORM
            case 4235 -> { // VISIT_CG_REQ
                int cgId = f.getInt(1, 0);
                SyncSnapshot snap = snapshotSyncState(save);
                if (cgId > 0) {
                    save.addUniqueInt("unlocked_cgs", cgId);
                    save.setCounterMap("visited_cgs", String.valueOf(cgId), 1);
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 4236, ProtoWire.writer().writeInt(1, 0).writeInt(2, cgId).toByteArray(), seqId);
            }
            case 4249 -> { // NEKO_STAY_HOME_REQ (require ownership + enforce NEKO_ATHOME_LIMIT + TET_NEKO_ATHOME(82))
                int nkId = f.getInt(1, save.getLeadNekoTypeId());
                int op = f.getInt(2, 1);
                if (!isNekoOwned(save, nkId)) {
                    sendPacket(out, 4250, ProtoWire.writer().writeInt(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                if (op == 1) {
                    int limit = builders.computeNekoAtHomeMaxLimit(save);
                    int curStay = 0;
                    String nkStr = String.valueOf(nkId);
                    for (Map.Entry<String, Long> se : save.getCounterMapSnapshot("neko_stay_home").entrySet()) {
                        if (!se.getKey().equals(nkStr) && se.getValue() != null && se.getValue() > 0L) {
                            curStay++;
                        }
                    }
                    if (!save.isFullTest() && curStay >= limit) {
                        sendPacket(out, 4250, ProtoWire.writer().writeInt(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                        break;
                    }
                }
                save.setCounterMap("neko_stay_home", String.valueOf(nkId), op == 1 ? 1 : 0);
                sendPacket(out, 4250, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkId).toByteArray(), seqId);
            }
            case 4317 -> { // CHANGE_NEKO_ROOM_BACKGROUND_REQ (require catgirl ownership & NekoRoomBackgroundConfig)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), bg = f.getInt(2, 0);
                if (!isNekoOwned(save, nk)) {
                    sendPacket(out, 4318, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, bg).toByteArray(), seqId);
                    break;
                }
                if (bg <= 0) bg = tables.nekoDefaultBgIds.getOrDefault(nk, 1);
                save.setCounterMap("neko_bg", String.valueOf(nk), bg);
                save.put("room_bg_" + nk, (long) bg);
                sendPacket(out, 4318, ProtoWire.writer().writeInt(1, 0).writeInt(2, nk).writeInt(3, bg).toByteArray(), seqId);
            }

            // ---------- Dance Class (3471..3484), World Tour (3371..3374) & Snow Dance (4321..4326) ----------
            case 3471 -> { // NK_DANCE_CLASS_REQ (real study timer lifecycle + DanceStudyResult generation)
                int seats = save.getInt("dance_class_seats", 1);
                int refreshCnt = save.getInt("dance_class_refresh_count", 0);
                int chosenTeacherId = save.getInt("dance_class_teacher_id", 0);
                long startT = save.getLong("dance_class_start_time", 0L);
                long endT = save.getLong("dance_class_end_time", 0L);
                if (chosenTeacherId > 0 && endT > 0L && now >= endT) {
                    settleDanceStudyResult(save, chosenTeacherId, startT, endT);
                    chosenTeacherId = 0;
                    save.put("dance_class_teacher_id", 0L);
                    save.put("dance_class_start_time", 0L);
                    save.put("dance_class_end_time", 0L);
                }
                int status = chosenTeacherId > 0 ? 2 : 1; // 1=DANCE_ClASS_PREPARE, 2=DANCE_CLASS_STUDY
                long openTime = (status == 2 && startT > 0L) ? startT : (now + 3600L);
                long closeTime = (status == 2 && endT > 0L) ? endT : (now + secondsUntilDailyReset());
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, status).writeInt(3, openTime).writeInt(4, closeTime)
                        .writeInt(5, seats).writeInt(6, refreshCnt);
                writeDanceTeachers(save, rsp, 7, refreshCnt);
                if (chosenTeacherId > 0) {
                    GameTables.DanceTeacherCfg chosen = findDanceTeacher(chosenTeacherId);
                    if (chosen != null) rsp.writeMsg(8, buildDanceTeacherMsg(save, chosen));
                }
                boolean dqChg = advanceDailyQuestByType(save, 22, 1); // DQT_VISIT_DANCE_CLASS
                boolean eChg = updateEntrustProgress(save, 7, 0, 1);  // EQT_VISIT_DANCE_CLASS
                if (dqChg || eChg) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                sendPacket(out, 3472, rsp.toByteArray(), seqId);
            }
            case 3473 -> { // NK_GET_DANCE_TEACHER_APPOINT (prevent duplicate appoint + set DanceClassStudyTimeConfig)
                int curTeacher = save.getInt("dance_class_teacher_id", 0);
                long curEnd = save.getLong("dance_class_end_time", 0L);
                if (curTeacher > 0 && curEnd > now) {
                    sendPacket(out, 3474, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int tid = f.getInt(1, 0);
                GameTables.DanceTeacherCfg chosen = findDanceTeacher(tid);
                if (chosen == null) {
                    sendPacket(out, 3474, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                if (chosen.assetValue() > 0 && save.getAsset(chosen.assetType()) < chosen.assetValue()) {
                    sendPacket(out, 3474, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                if (chosen.assetValue() > 0) save.addAssetDelta(chosen.assetType(), -chosen.assetValue());
                long masterUid = save.getMasterNekoUid();
                int nekoType = (int) (masterUid > 10000 ? masterUid / 1000 : masterUid);
                GameTables.DanceStudyTimeCfg stCfg = tables.danceStudyTimes.get(nekoType);
                int baseStudySec = (stCfg != null && stCfg.baseTimeSec() > 0) ? stCfg.baseTimeSec() : chosen.periodSec();
                PayloadBuilders.DanceBonus danceBonus = builders.computeDanceBonus(save);
                int studySec = Math.max(60, (int) Math.round(baseStudySec / danceBonus.timeFactor()));
                save.put("dance_class_teacher_id", (long) chosen.id());
                save.put("dance_class_start_time", now);
                save.put("dance_class_end_time", now + Math.max(60, studySec));
                boolean eChg = updateEntrustProgress(save, 18, chosen.level(), 1); // EQT_APPOINT_DANCE_TEACHER
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3474, ProtoWire.resultOkInt(), seqId);
            }
            case 3481 -> { // NK_DANCE_CLASS_REFRESH (DanceClassRefreshConfig + DanceClassBaseConfig.dance_class_refresh free limit=1)
                int freeRefreshes = Math.max(1, tables.danceClassInt("dance_class_refresh", 1));
                int nextCnt = save.getInt("dance_class_refresh_count", 0) + 1;
                SyncSnapshot snap = snapshotSyncState(save);
                if (nextCnt > freeRefreshes) {
                    GameTables.CostItem rcost = tables.danceRefreshCosts.get(nextCnt);
                    if (rcost == null && !tables.danceRefreshCosts.isEmpty()) {
                        rcost = tables.danceRefreshCosts.values().stream()
                                .reduce((first, second) -> second).orElse(null);
                    }
                    if (rcost != null) {
                        int feeOff = Math.max(0, builders.sumOwnedTreasureEffect(save, 57)); // TET_TEACHER_FEE = 57
                        int effCount = Math.max(0, rcost.count() - feeOff);
                        if (effCount > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(rcost.type(), rcost.param(), effCount)))) {
                            sendPacket(out, 3482, ProtoWire.writer().writeInt(1, 1).writeInt(3, nextCnt - 1).toByteArray(), seqId);
                            break;
                        }
                    }
                }
                save.put("dance_class_refresh_count", (long) nextCnt);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                writeDanceTeachers(save, rsp, 2, nextCnt);
                rsp.writeInt(3, nextCnt);
                boolean eChg = updateEntrustProgress(save, 17, 0, 1); // EQT_REFRESH_DANCE_TEACHER
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3482, rsp.toByteArray(), seqId);
            }
            case 3483 -> { // NK_DANCE_CLASS_BUY_SEAT (enforce DanceClassSeatConfig max seat cap + TET_CLASS_SLOT=28)
                int curSeats = save.getInt("dance_class_seats", 1);
                int maxSeats = 1 + tables.danceSeats.size();
                if (curSeats >= maxSeats) {
                    sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                    break;
                }
                int reqSeat = f.getInt(1, curSeats + 1);
                int nextSeat = Math.min(maxSeats, Math.max(curSeats + 1, reqSeat));
                GameTables.DanceSeatCfg scfg = tables.danceSeats.get(nextSeat);
                if (scfg == null && !save.isFullTest()) {
                    sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                    break;
                }
                if (scfg != null && scfg.unlockType() == 2 && !save.isFullTest()
                        && !builders.isDanceSeatUnlockedByTreasure(save, nextSeat)) {
                    sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                    break;
                }
                if (scfg != null && scfg.cost() > 0) {
                    if (save.getAsset(scfg.assetType()) < scfg.cost()) {
                        sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                        break;
                    }
                    save.addAssetDelta(scfg.assetType(), -scfg.cost());
                }
                save.put("dance_class_seats", (long) nextSeat);
                sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 0).writeInt(2, nextSeat).toByteArray(), seqId);
            }
            case 3371 -> { // NK_WORLD_TOUR_INFO_REQ (nk_world_tour_info_rsp fields 1..6 + TourConfig stages)
                long totalScore = save.getLong("tour_total_score", 0L);
                int ranking = totalScore > 0L ? save.getInt("tour_ranking", 1) : 0;
                int groupLevel = save.getInt("tour_group_level", 1);
                int actGroup = save.getInt("tour_activity_id", tables.defaultTourActivityId());
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, totalScore)
                        .writeInt(3, ranking)
                        .writeInt(4, groupLevel)
                        .writeInt(5, actGroup);
                for (GameTables.TourCfg stage : tables.tourStagesByGroup.getOrDefault(actGroup, Compat.listOf())) {
                    long bestScore = save.getLong("tour_best_score_" + stage.id(), 0L);
                    long endPrepare = save.getLong("tour_end_prepare_time_" + stage.id(), 0L);
                    rsp.writeMsg(6, ProtoWire.writer()
                            .writeInt(1, stage.id())
                            .writeInt(2, bestScore)
                            .writeInt(3, endPrepare));
                }
                sendPacket(out, 3372, rsp.toByteArray(), seqId);
            }
            case 3373 -> { // NK_WORLD_TOUR_BEGIN_DANCE_PERFORMANCE_REQ (TourConfig + WorldTourLocalConfig + catgirl HP cost + Action score)
                int localId = f.getInt(1, 1);
                Integer wtPkg = tables.worldTourDropPkg.get(localId);
                if (wtPkg == null && !save.isFullTest()) {
                    sendPacket(out, 3374, ProtoWire.writer().writeInt(1, 1).writeInt(2, localId).toByteArray(), seqId);
                    break;
                }
                List<byte[]> fInfos = f.getBytesList(3);
                int leadNeko = fInfos.isEmpty() ? save.getLeadNekoTypeId() : ProtoWire.decode(fInfos.get(0)).getInt(1, save.getLeadNekoTypeId());
                long leadUid = (long) leadNeko * 1000L + 1L;
                int hpCost = tables.danceBaseInt("dance_hp", 100);
                SyncSnapshot snap = snapshotSyncState(save);
                if (!consumeNekoHp(save, leadUid, hpCost, now)) {
                    sendPacket(out, 3374, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, localId);
                long nekosScore = 0L;
                if (fInfos.isEmpty()) {
                    byte[] actBytes = builders.buildSingleNekoActions(save, leadNeko);
                    rsp.writeBytes(3, actBytes);
                    nekosScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                } else {
                    for (byte[] fi : fInfos) {
                        int nid = ProtoWire.decode(fi).getInt(1, leadNeko);
                        byte[] actBytes = builders.buildSingleNekoActions(save, nid);
                        rsp.writeBytes(3, actBytes);
                        rsp.writeBytes(4, fi);
                        nekosScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                    }
                }
                long itemsScore = 0L;
                for (byte[] itB : f.getBytesList(2)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(itB);
                    int pid = pf.getInt(1, 0), cnt = Math.max(1, pf.getInt(2, 1));
                    itemsScore += (long) tables.tourItemAdds.getOrDefault(pid, 0) * cnt;
                }
                int actGroup = save.getInt("tour_activity_id", tables.defaultTourActivityId());
                int groupLevel = save.getInt("tour_group_level", 1);
                GameTables.TourCfg tcfg = tables.tourConfigs.get(localId);
                long sceneScore = tcfg != null ? tcfg.score() : 0L;
                long totalTourScore = nekosScore + itemsScore + sceneScore;
                long prevBest = save.getLong("tour_best_score_" + localId, 0L);
                boolean isNewRecord = totalTourScore > prevBest;
                if (isNewRecord) save.put("tour_best_score_" + localId, totalTourScore);
                save.put("tour_total_score", save.getLong("tour_total_score", 0L) + totalTourScore);
                rsp.writeInt(5, sceneScore).writeInt(6, itemsScore).writeInt(7, totalTourScore).writeBool(8, isNewRecord);
                if (wtPkg != null) {
                    for (GameTables.CostItem d : tables.rollDropPackage(wtPkg)) {
                        grantReward(save, rsp, 9, d.type(), d.param(), d.count());
                    }
                }
                int stdScore = tables.worldTourStandardScore(actGroup, groupLevel, 200000);
                List<Integer> groupDrops = tables.worldTourGroupDrops(actGroup, groupLevel);
                if (!groupDrops.isEmpty() && stdScore > 0) {
                    int tierIdx = Math.max(0, Math.min(groupDrops.size() - 1, (int) (totalTourScore / stdScore)));
                    int dropId = groupDrops.get(tierIdx);
                    for (GameTables.CostItem d : tables.rollDropPackage(dropId)) {
                        grantReward(save, rsp, 9, d.type(), d.param(), d.count());
                    }
                }
                int curStage = save.getInt("world_tour_stage", 1);
                if (localId >= curStage) {
                    save.put("world_tour_stage", (long) (localId + 1));
                }
                boolean dqChg = advanceDailyQuestByType(save, 17, 1); // DQT_DANCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(leadNeko), false, false, false, false, dqChg, false);
                sendPacket(out, 3374, rsp.toByteArray(), seqId);
            }
            case 4321 -> { // SNOW_DANCE_CHALLENGE_TIME (SNOWDANCING_CHALLENGE_NUM=5)
                int maxSnow = tables.commonInt("SNOWDANCING_CHALLENGE_NUM", 5);
                int usedSnow = save.getCounterMap("daily_snow_dance_used", "count", 0);
                int remainSnow = Math.max(0, maxSnow - usedSnow);
                sendPacket(out, 4322, ProtoWire.writer().writeInt(1, 0).writeInt(2, remainSnow).writeInt(3, 0).toByteArray(), seqId);
            }
            case 4323 -> { // SNOW_DANCE_PERFORMANCE_REQ (SNOWDANCING_CHALLENGE_NUM=5, Action score)
                int maxSnow = tables.commonInt("SNOWDANCING_CHALLENGE_NUM", 5);
                int usedSnow = save.getCounterMap("daily_snow_dance_used", "count", 0);
                int levelId = f.getInt(1, 1);
                if (usedSnow >= maxSnow) {
                    sendPacket(out, 4324, ProtoWire.writer().writeInt(1, 1).writeInt(2, levelId).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("daily_snow_dance_used", "count", usedSnow + 1);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, levelId);
                List<byte[]> fInfos = f.getBytesList(3);
                long snowScore = 0L;
                int defNeko = save.getLeadNekoTypeId();
                if (fInfos.isEmpty()) {
                    byte[] actBytes = builders.buildSingleNekoActions(save, defNeko);
                    rsp.writeBytes(3, actBytes);
                    snowScore = ProtoWire.decode(actBytes).getLong(2, 0L);
                } else {
                    for (byte[] fi : fInfos) {
                        int nid = ProtoWire.decode(fi).getInt(1, defNeko);
                        byte[] actBytes = builders.buildSingleNekoActions(save, nid);
                        rsp.writeBytes(3, actBytes);
                        rsp.writeBytes(4, fi);
                        snowScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                    }
                }
                int credit = (int) Math.max(100L, snowScore / 10L);
                rsp.writeInt(7, snowScore).writeInt(11, 1).writeInt(12, 3).writeInt(14, credit);
                sendPacket(out, 4324, rsp.toByteArray(), seqId);
            }
            case 4325 -> { // SNOW_DANCE_FINAL_REWARD (no arbitrary 1000-coin mint without reward table)
                int step = f.getInt(1, 1);
                String sk = "snow_" + step;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (save.getCounterMap("one_shot_claimed", sk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", sk, 1);
                }
                rsp.writeInt(3, 1);
                sendPacket(out, 4326, rsp.toByteArray(), seqId);
            }

            // ---------- Travel Luggage, Scene Album, Pages & Route Rewards ----------
            case 3235, 3237 -> handleLuggageSingle(out, save, cmdId, f, seqId);
            case 3241 -> handleQuickPutLuggage(out, save, f, seqId);
            case 3243 -> sendPacket(out, 3244, ProtoWire.resultOkInt(), seqId);
            case 3245 -> handleClearTravelLuggage(out, save, f, seqId); // NK_CLEAR_TRAVEL_LUGGAGE_REQ
            case 3521 -> handleTravelSceneAlbum(out, save, f, seqId); // NK_TRAVEL_SCENE_ALBUM
            case 3523 -> handleTravelScenePhoto(out, save, f, seqId); // NK_TRAVEL_SCENE_PHOTO
            case 4271 -> handleCheckPhotoIsHave(out, save, f, seqId); // CHECK_PHOTO_REQ
            case 4315 -> handlePlayerTravelSceneAlbum(out, save, f, seqId); // PLAYER_TRAVEL_SCENE_ALBUM
            case 3911 -> { // NK_SELECT_DEFAULT_TRAVEL_GROUP_REQ
                int gid = f.getInt(1, 1);
                if (gid <= 0 || (!tables.travelRouteGroups.isEmpty() && !tables.travelRouteGroups.containsKey(gid))) {
                    sendPacket(out, 3912, ProtoWire.writer().writeInt(1, 1).writeInt(2, gid).toByteArray(), seqId);
                    break;
                }
                save.put("default_travel_group", (long) gid);
                sendPacket(out, 3912, ProtoWire.writer().writeInt(1, 0).writeInt(2, gid).toByteArray(), seqId);
            }
            case 3561 -> { // NK_TRAVEL_ALBUM_PAGE_REQ
                int pageId = Math.max(1, f.getInt(1, 1));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, pageId);
                GameTables.TravelAlbumPageCfg pageCfg = tables.travelAlbumPages.get(pageId);
                if (pageCfg != null) {
                    for (int pid : pageCfg.photoIds()) {
                        int cnt = save.getCounterMap("travel_photos", String.valueOf(pid), 0);
                        if (cnt > 0) {
                            int isRead = save.getCounterMap("travel_photos_read", String.valueOf(pid), 0) > 0 ? 1 : 0;
                            rsp.writeMsg(3, ProtoWire.writer().writeInt(1, pid).writeInt(2, cnt).writeInt(3, isRead));
                        }
                    }
                }
                int rewardState = save.getCounterMap("one_shot_claimed", "3565_" + pageId, 0) > 0 ? 1 : 0;
                rsp.writeInt(4, rewardState);
                sendPacket(out, 3562, rsp.toByteArray(), seqId);
            }
            case 3563 -> handleGetNekoTravelPhotos(out, save, f, seqId); // NK_TRAVEL_PHOTOS_REQ
            case 3573 -> handleGetCollectTravelPhotos(out, save, f, seqId); // NK_GET_COLLECT_TRAVEL_PHOTO_REQ
            case 3567 -> handleSubmitTravelPhoto(out, save, f, seqId); // NK_SUBMIT_TRAVEL_PHOTO_REQ
            case 3565 -> { // NK_TRAVEL_ALBUM_UNLOCK_REWARD_REQ (TravelAlbumConfig.bytes -> DropPackageConfig, no fake 500 coin fallback)
                int aid = f.getInt(1, 1);
                String ak = "3565_" + aid;
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, aid);
                Integer pkgId = tables.travelAlbumDropPkg.get(aid);
                if (pkgId != null && save.getCounterMap("one_shot_claimed", ak, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", ak, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 3, d.type(), d.param(), d.count());
                    }
                }
                boolean eChg = updateEntrustProgress(save, 57, aid, 1); // EQT_TRAVEL_ALBUM_PAGE
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3566, rsp.toByteArray(), seqId);
            }
            case 3569, 3571 -> handleClaimPhotoCollectionReward(out, save, cmdId, f, seqId); // NK_GET_TRAVEL_PHOTO_COLLECT(_RATE)_REWARD_REQ
            case 3575 -> { // NK_TRAVEL_ALBUM_UNLOCK_REQ
                int reqPage = f.getInt(1, 1);
                int curUnlocked = Math.max(1, save.getInt("travel_album_unlocked_page", 1));
                int nextUnlocked = Math.max(curUnlocked, reqPage);
                save.put("travel_album_unlocked_page", (long) nextUnlocked);
                sendPacket(out, 3576, ProtoWire.writer().writeInt(1, 0).writeInt(2, nextUnlocked).toByteArray(), seqId);
            }
            case 3921 -> { // NK_WORSHIP_FASHION_STARTS_REWARDS_REQ (CatGodRewardconfig.bytes + needStars check)
                List<Integer> rids = f.getIntList(1);
                int ownedStars = save.isFullTest() ? Integer.MAX_VALUE : builders.countOwnedFashionStars(save);
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int rid : rids) {
                    String rk = "3921_" + rid;
                    GameTables.CatGodRewardCfg cfg = tables.catGodRewards.get(rid);
                    if (cfg != null && ownedStars >= cfg.needStars() && save.getCounterMap("one_shot_claimed", rk, 0) == 0) {
                        save.setCounterMap("one_shot_claimed", rk, 1);
                        rsp.writeInt(2, rid);
                        for (GameTables.CostItem rw : cfg.rewards()) {
                            grantReward(save, rsp, 3, rw.type(), rw.param(), rw.count());
                        }
                    }
                }
                boolean eChg = updateEntrustProgress(save, 24, 0, 1); // EQT_WORSHIP_FASHION_STARS
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3922, rsp.toByteArray(), seqId);
            }
            case 3933 -> { // TravelRouteUnlockConfig.bytes -> DropPackageConfig
                int gid = f.getInt(1, 1), stage = f.getInt(2, 1);
                String tk = "3933_" + gid + "_" + stage;
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, gid).writeInt(3, stage);
                GameTables.TravelRouteUnlockCfg ucfg = tables.travelRouteUnlocks.get(gid + "_" + stage);
                if (ucfg != null && ucfg.dropId() > 0 && save.getCounterMap("one_shot_claimed", tk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", tk, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(ucfg.dropId())) {
                        grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                    }
                }
                boolean eChg = updateEntrustRouteStageReward(save, gid, stage);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3934, rsp.toByteArray(), seqId);
            }
            case 3935 -> { // NK_GET_TRAVEL_ROUTE_GIFT_REQ (TRAVEL_GIFT_INTERVAL_TIME=30min + TravelRouteGiftConfig)
                ensureTutorialTravelBaseline(save, now);
                PayloadBuilders.TravelRouteGiftSummary gift = builders.computeTravelRouteGiftSummary(save, now);
                if (!gift.hasScene() || (gift.accruedGold() <= 0L && gift.giftBag().isEmpty() && gift.ticks() <= 0)) {
                    sendPacket(out, 3936, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                Map<Integer, Integer> changedProps = new LinkedHashMap<>();
                if (gift.accruedGold() > 0L) {
                    save.addAssetDelta(1, gift.accruedGold());
                }
                int defCnt = defaultPropCount(save);
                for (Map.Entry<Integer, Integer> ge : gift.giftBag().entrySet()) {
                    int pid = ge.getKey(), cnt = ge.getValue();
                    if (pid > 0 && cnt > 0) {
                        int nv = save.getPropCount(pid, defCnt) + cnt;
                        save.setCounterMap("backpack", String.valueOf(pid), nv);
                        changedProps.put(pid, nv);
                    }
                }
                save.put("travel_route_gift_last_ts", now);
                save.put("travel_route_gift_speedup_sec", 0L);
                save.put("travel_route_gift_gold_pending", 0L);
                save.clearCounterMap("travel_gift_bag");
                boolean dqChg = advanceDailyQuestByType(save, 31, 1); // DQT_GET_TRAVEL_ROUTE_REWARD
                updateEntrustProgress(save, 59, 0, 1); // EQT_ROUTE_GIFT_REWARD
                syncCurrentEntrustProgress(save);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                        false, false, true, false, dqChg, false), 0);
                sendPacket(out, 3936, ProtoWire.resultOkSint(), seqId);
            }
            case 3937 -> { // NK_SPEEDUP_TRAVEL_ROUTE_GIFT_REQ (TravelGiftSpeedTimes.bytes + EQT_TRAVEL_ROUTE_GIFT=49)
                ensureTutorialTravelBaseline(save, now);
                PayloadBuilders.TravelRouteGiftSummary gift = builders.computeTravelRouteGiftSummary(save, now);
                GameTables.CostItem speedCost = tables.resolveTravelGiftSpeedCost(gift.usedSpeedTimes() + 1);
                SyncSnapshot snap = snapshotSyncState(save);
                if ((!gift.hasScene() && !save.isFullTest()) || gift.usedSpeedTimes() >= gift.speedLimit()
                        || (speedCost.count() > 0 && !consumeCosts(save, Compat.listOf(speedCost)))) {
                    sendPacket(out, 3938, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("daily_travel_gift_speedup_used", "count", gift.usedSpeedTimes() + 1);
                if (save.getLong("travel_route_gift_last_ts", 0L) <= 0L) {
                    save.put("travel_route_gift_last_ts", now);
                }
                long speedSec = Math.max(60L, tables.commonInt("TRAVEL_GIFT_SPEEDUP_TIME", 3) * 3600L);
                long curSpeedSec = Math.max(0L, save.getLong("travel_route_gift_speedup_sec", 0L));
                save.put("travel_route_gift_speedup_sec", curSpeedSec + speedSec);
                boolean questUpdated = updateEntrustProgress(save, 49, 0, 1); // EQT_TRAVEL_ROUTE_GIFT
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, questUpdated, false, false, false);
                sendPacket(out, 3938, ProtoWire.resultOkSint(), seqId);
            }

            // ---------- Alchemy Extended (4293..4300) & Random Plot (30201, 3111..3116) ----------
            case 4293 -> { // MATERIAL_PRODUCE_REQ (AlchemyConfig.bytes id/fomulaid -> DropPackageConfig)
                int recipeId = f.getInt(4, 1);
                int times = Math.max(1, Math.min(20, f.getInt(2, 1)));
                int defaultCnt = defaultPropCount(save);
                List<int[]> mats = new ArrayList<>();
                boolean enough = true;
                for (byte[] rawItem : f.getBytesList(3)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(rawItem);
                    int pid = (int) pf.getSint(1, 0);
                    int cnt = Math.max(1, (int) pf.getSint(2, 1));
                    if (pid > 0) {
                        if (save.getPropCount(pid, defaultCnt) < cnt) {
                            enough = false;
                            break;
                        }
                        mats.add(new int[]{pid, cnt});
                    }
                }
                if (!enough || mats.isEmpty()) {
                    sendPacket(out, 4294, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                GameTables.AlchemyRecipeCfg rcfg = findAlchemyRecipe(recipeId);
                int supNeko = f.getInt(1, 0);
                if ((rcfg == null && !save.isFullTest()) || (supNeko >= 1000 && !isNekoOwned(save, supNeko))) {
                    sendPacket(out, 4294, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                long nekoUid = supNeko >= 1000 ? (long) supNeko * 1000L + 1L : save.getMasterNekoUid();
                int nekoType = (int) (nekoUid > 10000 ? nekoUid / 1000 : nekoUid);
                int alcType = rcfg != null ? rcfg.type() : 1;
                int baseHp = (rcfg != null && rcfg.hpReduce() > 0) ? rcfg.hpReduce() : 60;
                int hpCost = builders.computeAlchemyHpCost(save, alcType, nekoType, baseHp, times);
                SyncSnapshot snap = snapshotSyncState(save);
                if (!consumeNekoHp(save, nekoUid, hpCost, now)) {
                    sendPacket(out, 4294, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                for (int[] m : mats) save.consumeProp(m[0], m[1], defaultCnt);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                int pkgId = rcfg != null ? rcfg.dropPkgId() : 0;
                if (pkgId > 0) {
                    for (int t = 0; t < times; t++) {
                        for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                            grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                        }
                    }
                }
                boolean eChg = updateEntrustProgress(save, 40, alcType, times); // EQT_ALCHEMY
                pushSyncIfChanged(out, save, snap, Compat.listOf(nekoType), false, false, eChg, false, false, false,
                        false, false, false, false, false, false, true);
                sendPacket(out, 4294, rsp.toByteArray(), seqId);
            }
            case 4295 -> { // RECIPE_ALCHEMY_REQ (AlchemyConfig.bytes id/fomulaid -> materials + hpReduce + drops)
                int recipeId = f.getInt(1, 1);
                int nekoId = f.getInt(2, 0);
                int times = Math.max(1, Math.min(20, f.getInt(3, 1)));
                GameTables.AlchemyRecipeCfg rcfg = findAlchemyRecipe(recipeId);
                long nekoUid = nekoId >= 1000 ? (long) nekoId * 1000L + 1L : save.getMasterNekoUid();
                int nekoType = (int) (nekoUid > 10000 ? nekoUid / 1000 : nekoUid);
                int baseHp = (rcfg != null && rcfg.hpReduce() > 0) ? rcfg.hpReduce() : 200;
                int hpCost = builders.computeAlchemyHpCost(save, rcfg != null ? rcfg.type() : 1, nekoType, baseHp, times);
                SyncSnapshot snap = snapshotSyncState(save);
                if (rcfg == null || (nekoId >= 1000 && !isNekoOwned(save, nekoId)) || !consumeNekoHp(save, nekoUid, hpCost, now)) {
                    sendPacket(out, 4296, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                if (!rcfg.materials().isEmpty()) {
                    List<GameTables.CostItem> scaled = new ArrayList<>();
                    for (GameTables.CostItem m : rcfg.materials()) {
                        scaled.add(new GameTables.CostItem(m.type(), m.param(), m.count() * times));
                    }
                    if (!consumeCosts(save, scaled)) {
                        restoreNekoHp(save, nekoUid, hpCost, now);
                        sendPacket(out, 4296, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                }
                if (rcfg.exp() > 0 && nekoId >= 1000) {
                    int expGain = builders.computeAlchemyExpGain(save, rcfg.type(), nekoType, rcfg.exp(), times);
                    save.incrementCounterMap("alchemy_neko_exp", String.valueOf(nekoId), expGain, 0);
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (rcfg.dropPkgId() > 0) {
                    for (int t = 0; t < times; t++) {
                        for (GameTables.CostItem d : tables.rollDropPackage(rcfg.dropPkgId())) {
                            grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                        }
                    }
                }
                boolean eChg = updateEntrustProgress(save, 40, rcfg.type(), times); // EQT_ALCHEMY
                pushSyncIfChanged(out, save, snap, Compat.listOf(nekoType), false, false, eChg, false, false, false,
                        false, false, false, false, false, false, true);
                sendPacket(out, 4296, rsp.toByteArray(), seqId);
            }
            case 4297 -> { // RECIPE_RESEARCH_REQ (match fomulatype==3 in AlchemyConfig.bytes; recipe_id=id, tip_idx=missing mat)
                int defaultCnt = defaultPropCount(save);
                Map<Integer, Integer> matCounts = new LinkedHashMap<>();
                boolean enough = true;
                for (byte[] rawItem : f.getBytesList(1)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(rawItem);
                    int pid = (int) pf.getSint(1, 0);
                    int cnt = Math.max(1, (int) pf.getSint(2, 1));
                    if (pid > 0) {
                        if (save.getPropCount(pid, defaultCnt) < cnt) {
                            enough = false;
                            break;
                        }
                        matCounts.merge(pid, cnt, Integer::sum);
                    }
                }
                if (!enough || matCounts.isEmpty()) {
                    sendPacket(out, 4298, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                for (Map.Entry<Integer, Integer> m : matCounts.entrySet()) {
                    save.consumeProp(m.getKey(), m.getValue(), defaultCnt);
                }
                GameTables.AlchemyRecipeCfg matched = null;
                GameTables.AlchemyRecipeCfg bestPartial = null;
                int bestOverlap = -1;
                int tipMissing = 0;
                for (GameTables.AlchemyRecipeCfg cand : tables.alchemyRecipes.values()) {
                    if (cand.type() != 3 || cand.materials().isEmpty()) continue;
                    boolean ok = true;
                    int overlap = 0;
                    int missingMat = 0;
                    for (GameTables.CostItem req : cand.materials()) {
                        int has = matCounts.getOrDefault(req.param(), 0);
                        if (has > 0) overlap++;
                        if (has < req.count()) {
                            ok = false;
                            if (missingMat == 0) missingMat = req.param();
                        }
                    }
                    if (ok && matCounts.size() == cand.materials().size()) {
                        matched = cand;
                        break;
                    }
                    if (overlap > bestOverlap) {
                        bestOverlap = overlap;
                        bestPartial = cand;
                        tipMissing = missingMat;
                    }
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (matched != null) {
                    save.addUniqueInt("alchemy_unlocked_recipes", matched.id());
                    rsp.writeInt(2, matched.id()).writeInt(3, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(matched.dropPkgId())) {
                        grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                    }
                    rsp.writeInt(5, 0);
                } else {
                    int candId = bestPartial != null ? bestPartial.id() : 0;
                    rsp.writeInt(2, candId).writeInt(3, 0);
                    int failDropPkg = tables.commonInt("ALCHEMY_RESEARCH_FAILURE_REWARD", 500043);
                    for (GameTables.CostItem d : tables.rollDropPackage(failDropPkg)) {
                        grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                    }
                    rsp.writeInt(5, tipMissing);
                }
                boolean eChg = updateEntrustProgress(save, 41, 0, 1); // EQT_GOD_NOTES
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false,
                        false, false, false, false, false, false, true);
                sendPacket(out, 4298, rsp.toByteArray(), seqId);
            }
            case 4299 -> sendPacket(out, 4300, ProtoWire.resultOkInt(), seqId); // ALCHEMY_RESEARCH_RECORD
            case 30201 -> sendPacket(out, 30202, ProtoWire.resultOkSint(), seqId); // NK_FETCH_RANDOM_PLOT
            case 3111 -> sendPacket(out, 3112, ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0)).writeInt(3, f.getInt(2, 0)).toByteArray(), seqId);
            case 3113 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] inp = f.getBytes(1);
                if (inp != null && inp.length > 0) rsp.writeBytes(2, inp);
                sendPacket(out, 3114, rsp.toByteArray(), seqId);
            }
            case 3115 -> { // NK_RANDOM_PLOT_STOP_REQ (DAILY_PLOT_MAX=10, no arbitrary 300-coin mint)
                int maxDailyPlot = tables.commonInt("DAILY_PLOT_MAX", 10);
                int usedPlot = save.getCounterMap("daily_random_plot_used", "count", 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0));
                if (usedPlot < maxDailyPlot) {
                    save.setCounterMap("daily_random_plot_used", "count", usedPlot + 1);
                }
                sendPacket(out, 3116, rsp.toByteArray(), seqId);
            }

            // ---------- Coupons, Redeem, Activity & Mall (4239..4242, 55001, 60001..61014) ----------
            case 4239 -> { // EXCHANGE_COUPON_CODE (offline mode has no official CDKEY batch table -> ERRCODE_CDKEY_CODE_NOT_EXIST=54003)
                String code = f.getString(1, "").trim();
                sendPacket(out, 4240, ProtoWire.writer().writeInt(1, 54003).writeString(2, code).toByteArray(), seqId);
            }
            case 4241 -> sendPacket(out, 4242, ProtoWire.writer().writeInt(1, 0).writeInt(2, 0).writeInt(4, 0).writeInt(5, f.getInt(1, 0)).toByteArray(), seqId);
            case 55001 -> { // LOBBY_EXCHANGE_REDEEM_CODE (offline mode has no official CDKEY table -> ERRCODE_CDKEY_CODE_NOT_EXIST=54003)
                sendPacket(out, 55002, ProtoWire.writer().writeSint(1, 54003).toByteArray(), seqId);
            }
            case 60001 -> sendPacket(out, 60002, ProtoWire.resultOkSint(), seqId); // NK_ACTIVITY_INFO
            case 60003 -> { // NK_ACTIVITY_RECEIVE_REWARD
                int actId = f.getInt(1, 0);
                int idx = f.getInt(2, 0);
                String ak = actId + "_" + idx;
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                if (save.getCounterMap("activity_claimed", ak, 0) == 0) {
                    SyncSnapshot snap = snapshotSyncState(save);
                    save.setCounterMap("activity_claimed", ak, 1);
                    incrementFormDailySignIfOwned(save);
                    pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                }
                sendPacket(out, 60004, rsp.toByteArray(), seqId);
            }
            case 61001 -> handleMonthCardPull(out, save, now, seqId); // LOBBY_MONTH_CARD_PULL_DATA_REQ
            case 61005 -> handleMallPullData(out, save, now, seqId); // LOBBY_MALL_PULL_DATA_REQ
            case 61007 -> handleMallPurchase(out, save, f, now, seqId); // LOBBY_MALL_PURCHASE_REQ
            case 61009 -> sendPacket(out, 61010, ProtoWire.resultOkSint(), seqId);
            case 61013 -> sendPacket(out, 61014, ProtoWire.resultOkSint(), seqId);
            case 61003 -> { // MONTH_CARD daily claim (MonthCard.bytes -> DropPackageConfig, no fake fallback for unknown cardId)
                int cardId = Math.max(1, f.getInt(1, 1));
                String dayKey = "mc_" + cardId + "_" + LocalDate.now();
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                GameTables.MonthCardCfg mcfg = tables.monthCards.get(cardId);
                Integer pkgId = mcfg != null ? mcfg.dailyDrop() : tables.monthCardDailyDropPkg.get(cardId);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (pkgId != null && pkgId > 0 && save.getCounterMap("one_shot_claimed", dayKey, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", dayKey, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
                boolean dqChg = advanceDailyQuestByType(save, 23, 1); // DQT_MONTHCARD_REWARD
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (dqChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            true, false, false, false, dqChg, false), 0);
                }
                sendPacket(out, 61004, rsp.toByteArray(), seqId);
            }

            // ---------- Extended Plots, Tutorials, Arena & Rankings ----------
            case 3107 -> handlePlotFetchHistory(out, save, f, seqId); // NK_PLOT_FETCH
            case 3109 -> handlePlotLoadSession(out, save, f, seqId); // NK_PLOT_LOAD_SESSION
            case 3123 -> { // NK_TARGET_PLOT_FETCH_DATA
                long nekoId = f.getSint(1, save.getLeadNekoTypeId());
                int plotId = f.getInt(2, 0);
                sendPacket(out, 3124, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeSint(2, nekoId)
                        .writeInt(3, plotId)
                        .writeMsg(4, builders.buildNkPlotDataMsg(save, plotId))
                        .toByteArray(), seqId);
            }
            case 3133 -> { // PLAYER_TUTORIAL_COMPLETED_REQ
                int tid = f.getInt(1, 0);
                if (tid > 0) save.addUniqueInt("tutorial_ids", tid);
                sendPacket(out, 3134, ProtoWire.resultOkSint(), seqId);
            }
            case 3137 -> { // PLAYER_TUTORIAL_SKIP_REQ
                save.put("tutorial_skip", 1L);
                save.put("new_create", false);
                sendPacket(out, 3138, ProtoWire.resultOkInt(), seqId);
            }
            case 3151 -> handleRefreshArena(out, save, seqId); // NK_REFRESH_ARENA_REQ
            case 3153 -> handleAskArenaInfo(out, save, seqId); // NK_ASK_ARENA_INFO_REQ
            case 3155 -> handleShowLikeDegreeItems(out, save, seqId); // NK_ASK_SHOW_DEGREE_ITEM_REQ
            case 3095 -> handleCompanyGiveGift(out, save, f, seqId); // NK_GIVE_RECOMMEND_REQ
            case 3099 -> handleAskCompanyRelationValue(out, save, seqId); // NK_ASK_COMPANY_RELATION_VALUE_REQ
            case 3157 -> sendPacket(out, 3158, ProtoWire.resultOkInt(), seqId);
            case 3401, 3405 -> handleFetchRank(out, save, cmdId, f, seqId); // RANK / WORLD_TOUR_RANK
            case 3403 -> handleFetchDanceRank(out, save, f, seqId); // DANCE_RANK
            case 3407 -> { // NK_FETCH_SEASON_SEGMENT_REQ (DancePVPSeasonLevelConfig.bytes)
                int zoneId = Math.max(1, save.getInt("arena_zone_id", 1));
                long bestScore = Math.max(save.getLong("arena_best_score", 0L), save.getLong("dance_best_score", 0L));
                long lastScore = save.getLong("arena_last_score", bestScore);
                GameTables.DanceSeasonLevelCfg curSeg = tables.resolveSeasonSegment(zoneId, bestScore);
                GameTables.DanceSeasonLevelCfg lastSeg = tables.resolveSeasonSegment(zoneId, lastScore);
                sendPacket(out, 3408, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeSint(2, lastSeg.segmentId())
                        .writeSint(3, curSeg.segmentId())
                        .writeSint(4, curSeg.zoneId())
                        .writeSint(5, lastSeg.zoneId()).toByteArray(), seqId);
            }

            // ---------- Fleet Activity (4301..4314) & Misc Economy / Photos / Color Eggs ----------
            case 4301 -> { // FLEET_ENERGY_CHARGE (commonConfig TICKET/DIAMOND/COIN_EXCHANGE_ENERGY_RATE, no free coin mint)
                int nid = f.getInt(1, save.getLeadNekoTypeId());
                int cnt = Math.max(1, Math.min(100, f.getInt(2, 1)));
                int ticketCost = tables.commonInt("TICKET_EXCHANGE_ENERGY_RATE", 50) * cnt;
                int diamondCost = tables.commonInt("DIAMOND_EXCHANGE_ENERGY_RATE", 100) * cnt;
                int coinCost = tables.commonInt("COIN_EXCHANGE_ENERGY_RATE", 100000) * cnt;
                if (save.getAsset(19) >= ticketCost) {
                    save.addAssetDelta(19, -ticketCost);
                } else if (save.getAsset(2) >= diamondCost) {
                    save.addAssetDelta(2, -diamondCost);
                } else if (save.getAsset(1) >= coinCost) {
                    save.addAssetDelta(1, -coinCost);
                } else {
                    sendPacket(out, 4302, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int totalEnergy = save.incrementCounterMap("fleet_energy", "total", cnt, 0);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, totalEnergy).writeInt(3, nid).writeInt(4, cnt);
                sendPacket(out, 4302, rsp.toByteArray(), seqId);
            }
            case 4303, 4307 -> { // FLEET_QUEST / FINAL_ORDER (no arbitrary 500-coin mint without table)
                int qid = f.getInt(1, 1);
                String fk = cmdId + "_" + qid;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (save.getCounterMap("one_shot_claimed", fk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", fk, 1);
                }
                sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
            }
            case 4305 -> { // FLEET_ORDER_REWARD (no arbitrary 500-coin mint without table)
                int oid = f.getInt(1, 1);
                String fk = "4305_" + oid;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (save.getCounterMap("one_shot_claimed", fk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", fk, 1);
                }
                rsp.writeInt(3, oid);
                sendPacket(out, 4306, rsp.toByteArray(), seqId);
            }
            case 4309 -> sendPacket(out, 4310, ProtoWire.resultOkInt(), seqId); // FLEET_POP_RANK
            case 4311 -> sendPacket(out, 4312, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getInt(1, 1)).writeInt(3, f.getInt(2, 1)).toByteArray(), seqId); // FLEET_QUESTION
            case 4313 -> { // FLEET_QUESTION_REWARD (no arbitrary 300-coin mint without table)
                int qid = f.getInt(1, 1);
                String fk = "4313_" + qid;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (save.getCounterMap("one_shot_claimed", fk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", fk, 1);
                }
                rsp.writeInt(3, qid);
                sendPacket(out, 4314, rsp.toByteArray(), seqId);
            }
            case 3215 -> { // NK_ZERO_REFRESH_REQ
                SyncSnapshot snap = snapshotSyncState(save);
                boolean resetHappened = ensureDailyReset(save);
                if (ensureTutorialTravelBaseline(save, now) && hasUnfinishedEntrustType(save, 49)) {
                    // Baseline repaired before login payload serialization
                }
                syncCurrentEntrustProgress(save);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false,
                        resetHappened, false, resetHappened, false, false, false,
                        resetHappened, false, false,
                        resetHappened, resetHappened, resetHappened, false);
                sendPacket(out, 3216, ProtoWire.resultOkInt(), seqId);
            }
            case 3217 -> { // ADD_PHOTO
                long nkUid = f.getLong(1, save.getMasterNekoUid());
                int photoId = f.getInt(2, 0);
                int nekoId = (int) (nkUid > 10000 ? nkUid / 1000 : nkUid);
                if (photoId > 0) recordTravelPhoto(save, nekoId, photoId, 1);
                sendPacket(out, 3218, ProtoWire.resultOkInt(), seqId);
            }
            case 3219 -> handleUnlockNeko(out, save, f, seqId); // NK_UNLOCK_REQ
            case 3223 -> { // NK_EXCHANE_ASSET_REQ (AssetsConvert.bytes: 1 Diamond -> 100 Coins)
                int reqAssetType = f.getInt(1, 2);
                int reqCount = Math.max(1, f.getInt(2, 1));
                GameTables.AssetsConvertCfg cvt = tables.assetsConvert.get(reqAssetType);
                int srcAsset = 2, dstAsset = 1;
                long srcCost = 0L, dstGain = 0L;
                if (cvt != null) {
                    srcAsset = cvt.sourceAsset();
                    dstAsset = cvt.targetAsset();
                    srcCost = (long) reqCount * cvt.sourceUnit();
                    dstGain = (long) reqCount * cvt.targetUnit();
                } else {
                    for (GameTables.AssetsConvertCfg c : tables.assetsConvert.values()) {
                        if (c.targetAsset() == reqAssetType) {
                            srcAsset = c.sourceAsset();
                            dstAsset = c.targetAsset();
                            long units = ((long) reqCount + c.targetUnit() - 1L) / c.targetUnit();
                            srcCost = units * c.sourceUnit();
                            dstGain = units * c.targetUnit();
                            break;
                        }
                    }
                }
                if (srcCost <= 0L || save.getAsset(srcAsset) < srcCost) {
                    sendPacket(out, 3224, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.addAssetDelta(srcAsset, -srcCost);
                save.addAssetDelta(dstAsset, dstGain);
                sendPacket(out, 3224, ProtoWire.resultOkInt(), seqId);
            }
            case 3221 -> { // NK_WORSHIP_PRODUCT_SELL_REQ
                int defaultCnt = defaultPropCount(save);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                List<int[]> sellList = new ArrayList<>();
                boolean enough = true;
                for (byte[] rawProp : f.getBytesList(1)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(rawProp);
                    int pid = pf.getInt(2, pf.getInt(1, 0));
                    int cnt = Math.max(1, pf.getInt(3, 1));
                    if (pid > 0) {
                        if (save.getPropCount(pid, defaultCnt) < cnt) {
                            enough = false;
                            break;
                        }
                        sellList.add(new int[]{pid, cnt});
                    }
                }
                if (!enough) {
                    sendPacket(out, 3222, ProtoWire.writer().writeInt(1, 1).writeInt(2, 0).toByteArray(), seqId);
                    break;
                }
                long profit = 0L;
                for (int[] s : sellList) {
                    save.consumeProp(s[0], s[1], defaultCnt);
                    GameTables.PropCfg pc = tables.propConfigs.get(s[0]);
                    int unitPrice = (pc != null && pc.worshipCoin() > 0)
                            ? pc.worshipCoin()
                            : tables.refinePropValues.getOrDefault(s[0], 0);
                    int bonusPerSpec = (pc != null && pc.worshipCoin() > 0)
                            ? Math.max(0, builders.sumOwnedTreasureEffect(save, 20, s[0], -1)) // TET_WORSHIP_SPECIAL_PROP = 20
                            : 0;
                    profit += (long) (unitPrice + bonusPerSpec) * s[1];
                }
                if (profit > 0L) {
                    save.addAssetDelta(5, profit); // AT_WORSHIP = 5 (供奉豆)
                }
                Map<Integer, Integer> soldProps = diffBackpackChanges(save, bagBefore);
                boolean dqChg = advanceDailyQuestByType(save, 32, 1); // DQT_CHIPWORSHIP
                if (profit > 0L || !soldProps.isEmpty() || dqChg) {
                    if (profit > 0L) updateEntrustProgress(save, 12, 5, (int) Math.min(Integer.MAX_VALUE, profit));
                    syncCurrentEntrustProgress(save);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, soldProps, Compat.listOf(), Compat.listOf(),
                            false, false, true, false, dqChg, false), 0);
                }
                ProtoWire.Writer sellRsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, profit);
                sendPacket(out, 3222, sellRsp.toByteArray(), seqId);
            }
            case 4021, 4023 -> { // COLOR_EGG_REWARD / FUNCTION_COLOR_EGG_REWARD
                int eggId = (int) f.getSint(1, 1);
                boolean isFunc = (cmdId == 4023);
                GameTables.ColorEggCfg ecfg = isFunc ? tables.functionColorEggs.get(eggId) : tables.colorEggs.get(eggId);
                if (ecfg == null) {
                    sendPacket(out, cmdId + 1, ProtoWire.writer().writeSint(1, 1).writeSint(2, eggId).toByteArray(), seqId);
                    break;
                }
                String dailyMap = isFunc ? "function_color_egg_daily" : "color_egg_daily";
                String ek = String.valueOf(eggId);
                int maxDaily = ecfg.maxDailyCount() > 0 ? ecfg.maxDailyCount() : 1;
                int usedToday = save.getCounterMap(dailyMap, ek, 0);
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeSint(2, eggId);
                if (usedToday < maxDaily) {
                    save.setCounterMap(dailyMap, ek, usedToday + 1);
                    String firstKey = cmdId + "_" + eggId;
                    boolean firstTime = save.getCounterMap("color_egg_first", firstKey, 0) == 0;
                    if (firstTime) save.setCounterMap("color_egg_first", firstKey, 1);
                    int dropId = firstTime ? ecfg.firstDropId() : ecfg.repeatDropId();
                    if (dropId <= 0) dropId = ecfg.firstDropId() > 0 ? ecfg.firstDropId() : ecfg.repeatDropId();
                    for (GameTables.CostItem d : tables.rollDropPackage(dropId)) {
                        grantReward(save, rsp, 3, d.type(), d.param(), d.count());
                    }
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
            }
            case 4101 -> sendPacket(out, 4102, ProtoWire.writer().writeSint(1, 0).writeMsg(2, ProtoWire.writer()).toByteArray(), seqId); // NK_YARD_LOGS
            case 4209 -> { // NK_CREDITS_EXCHANGE_REQ (nk_credits_reward_req: sint32 assets_type=1, sint32 reward_id=2)
                int assetType = (int) f.getSint(1, 11);
                int cid = (int) f.getSint(2, 0);
                if (cid <= 0) cid = assetType;
                GameTables.CreditRewardCfg crcfg = tables.creditRewards.get(cid);
                long accVal = crcfg != null
                        ? Math.max(save.getAsset(crcfg.assetType()), save.getCounterMap("credits_acc", String.valueOf(crcfg.assetType()), 0))
                        : 0L;
                if (crcfg == null
                        || (f.getSint(2, 0) > 0 && crcfg.assetType() != assetType)
                        || save.getCounterMap("credit_exchanged", "4209_" + cid, 0) > 0
                        || accVal < crcfg.cost()) {
                    sendPacket(out, 4210, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("credit_exchanged", "4209_" + cid, 1);
                int prevStage = save.getCounterMap("credits_exchange_stage", String.valueOf(crcfg.assetType()), 0);
                if (cid > prevStage) {
                    save.setCounterMap("credits_exchange_stage", String.valueOf(crcfg.assetType()), cid);
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int r = 0; r < crcfg.count(); r++) {
                    for (GameTables.CostItem d : tables.rollDropPackage(crcfg.dropPkgId())) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
                int ord = creditRewardOrdinal(crcfg.assetType(), cid);
                boolean eChg = updateEntrustCreditExchange(save, cid, ord);
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                List<Integer> changedNekos = collectFashionRewardNekoIds(save, fashBefore);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                        true, true, eChg), 0);
                sendPacket(out, 4210, rsp.toByteArray(), seqId);
            }
            case 4279 -> sendPacket(out, 4280, ProtoWire.resultOkInt(), seqId); // PLAYER_PHOTO_INFO
            case 4283 -> handlePhotoAlchemy(out, save, f, now, seqId); // PHOTO_REFINE_REQ
            case 4287 -> handleFetchPhotoAlchemyInfo(out, save, f, seqId); // NEKO_PRODUCE_PHOTO_REQ
            case 4289 -> { // GET_GIFT_BAG_REWARD (no arbitrary free coin mint for unconfigured offline IAP mall_id)
                sendPacket(out, 4290, ProtoWire.writer().writeInt(1, 0).toByteArray(), seqId);
            }
            case 4291 -> handleReturnVisitGift(out, save, f, seqId); // NK_RETURN_VISIT_GIFT
            case 3707 -> { // NK_ASK_SYN_CATTERY_DATA_REQ
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int cid = 0; cid < 4; cid++) {
                    rsp.writeBytes(2, builders.buildSavedCattery(save, cid, now));
                }
                sendPacket(out, 3708, rsp.toByteArray(), seqId);
            }
            case 3081 -> handleUseSpec(out, save, f, seqId); // NK_USE_SPEC_REQ (特产/碎片供奉)
            case 4259 -> handleTransformCommPiece(out, save, f, seqId); // TRANSFORM_COMM_PIECE_REQ (通用碎片转换)
            case 3819 -> handleSpecialEvent(out, save, f, now, seqId); // NK_SPECIAL_EVENT_REQ (特殊事件)
            case 3361 -> handlePveThrowProps(out, save, f, seqId); // NK_ASK_PVE_THROW_PROPS_REQ (PVE应援道具投掷)
            case 3045 -> handleArPhoto(out, save, f, seqId); // NK_NEKOMM_AR_PHOTO_REQ (AR合影拍照)
            case 3231 -> sendPacket(out, 3232, ProtoWire.resultOkSint(), seqId); // NK_ASK_REFRESH_DAY_TASK_POST_PROCESS_REQ
            case 3497 -> sendPacket(out, 3498, ProtoWire.resultOkInt(), seqId); // NK_RECEIVE_TRAVEL_PHOTO_LIST_REQ
            case 3551 -> { // NK_VISIT_LAUNDEY_REQ
                sendPacket(out, 3552, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 6, 0, 1); // EQT_VISIT_LAUNDRY
            }
            case 3011 -> { // NK_SHARE_MOMENT_REQ
                long momentId = save.getLong("moment_id_seq", 0L) + 1L;
                save.put("moment_id_seq", momentId);
                boolean eChg = updateEntrustProgress(save, 27, 0, 1); // EQT_SHARE_MOMENT
                boolean dqChg = advanceDailyQuestByType(save, 3, 1);  // DQT_SHARE
                if (eChg || dqChg) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                sendPacket(out, 3012, ProtoWire.writer().writeInt(1, momentId).writeSint(2, 0).toByteArray(), seqId);
            }
            case 4247 -> handleCompleteFeedProp(out, save, f, seqId); // COMPLETE_FEED_PROP_REQ
            case 3171 -> handleAskAllActionGroup(out, save, seqId); // NK_ASK_GET_ALL_ACTION_GROUP_REQ (动作组列表)
            case 3013 -> { // NK_NEKOMM_CHANGE_RESUMES_REQ (恢复/结算外出状态)
                long uid = f.getLong(1, save.getMasterNekoUid());
                int nkType = (int) (uid > 10000 ? uid / 1000 : uid);
                if (isNekoOwned(save, nkType)) {
                    save.removeCounterMapKey("neko_travel_end", String.valueOf(uid));
                    save.setCounterMap("neko_state", String.valueOf(uid), 0);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(),
                            Compat.listOf(nkType), Compat.listOf(), false, false, false), 0);
                }
                sendPacket(out, 3014, ProtoWire.writer().writeSint(1, 0).toByteArray(), seqId);
            }
            case 4231 -> { // CAT_FREE_REQ (放生猫灵)
                int catPropId = f.getInt(1, 0);
                if (catPropId > 0 && save.getPropCount(catPropId, defaultPropCount(save)) > 0) {
                    Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                    save.consumeProp(catPropId, 1, defaultPropCount(save));
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    if (!changedProps.isEmpty()) {
                        sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(),
                                Compat.listOf(), false, false, false), 0);
                    }
                }
                sendPacket(out, 4232, ProtoWire.resultOkInt(), seqId);
            }
            case 4251 -> handleLotteryRecord(out, save, f, seqId); // LOTTERY_RECORD_REQ
            case 4253 -> { // VISION_FASHION_CHANGE_REQ
                int nkId = f.getInt(1, save.getLeadNekoTypeId());
                if (!isNekoOwned(save, nkId)) {
                    sendPacket(out, 4254, ProtoWire.writer().writeInt(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                List<Long> vis = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nkId, fid)) vis.add((long) fid);
                }
                save.put("visual_fashions_" + nkId, vis);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(nkId),
                        Compat.listOf(), false, false, false), 0);
                sendPacket(out, 4254, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkId).toByteArray(), seqId);
            }
            case 4255 -> { // SET_USE_VISION_SCENE_REQ (UVS_PVE=1, UVS_WORLD=2, UVS_ARENA=3, UVS_ROOM=4)
                int nkId = f.getInt(1, 0);
                int scene = f.getInt(2, 0);
                int opType = f.getInt(3, 0);
                if (scene == 4) {
                    if (nkId <= 0) nkId = save.getLeadNekoTypeId();
                    if (isNekoOwned(save, nkId)) {
                        save.setCounterMap("visual_use_scene", String.valueOf(nkId), opType > 0 ? 1 : 0);
                        sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(nkId),
                                Compat.listOf(), false, false, false), 0);
                    }
                } else if (scene > 0) {
                    if (opType > 0) save.addUniqueInt("use_vision_scene", scene);
                    else save.removeInt("use_vision_scene", scene);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(),
                            Compat.listOf(), false, false, false, false, false, false, false,
                            false, false, false, false, false, false, false,
                            false, false, false, true), 0);
                }
                sendPacket(out, 4256, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkId).toByteArray(), seqId);
            }
            case 4265 -> { // RECHARGE_ENERGY_REQ (VisitEnergyRecharge.bytes)
                int visitMax = Math.max(1, tables.commonInt("VISIT_ENERGY_LIMIT", 3));
                int curEnergy = save.getInt("visit_energy", visitMax);
                int usedTimes = save.getCounterMap("visit_recharge_daily", "count", 0);
                GameTables.CostItem cost = tables.visitEnergyRecharges.get(usedTimes + 1);
                if (curEnergy >= visitMax || cost == null) {
                    sendPacket(out, 4266, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                if (!consumeCosts(save, Compat.listOf(cost))) {
                    sendPacket(out, 4266, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.incrementCounterMap("visit_recharge_daily", "count", 1, 0);
                save.put("visit_energy", (long) visitMax);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false, true, false, false, false);
                sendPacket(out, 4266, ProtoWire.resultOkInt(), seqId);
            }
            case 4267 -> { // GUIDE_SUGGEST_REQ
                int st = f.getInt(1, 1);
                save.put("guide_suggest_state", (long) st);
                sendPacket(out, 4268, ProtoWire.writer().writeInt(1, 0).writeInt(2, st).toByteArray(), seqId);
            }
            case 4269 -> { // PLAYER_SUGGEST_REQ
                int star = Math.max(0, Math.min(5, f.getInt(1, 0)));
                int maxLen = Math.max(1, tables.commonInt("PLAYER_SUGGEST_MAX_WORDS", 70));
                String text = f.getString(2, "").trim();
                if (text.length() > maxLen) text = text.substring(0, maxLen);
                save.put("player_suggest_stars", (long) star);
                save.put("player_suggest_text", text);
                sendPacket(out, 4270, ProtoWire.resultOkInt(), seqId);
            }
            case 4319 -> { // CLEAR_FRAME_RED_REQ
                List<Integer> clearIds = f.getIntList(1);
                if (!clearIds.isEmpty()) {
                    List<Integer> curDots = save.getIntList("frame_red_dots", Compat.listOf());
                    List<Integer> nextDots = new ArrayList<>();
                    for (int fid : curDots) {
                        if (!clearIds.contains(fid)) nextDots.add((int) fid);
                    }
                    List<Long> saveList = new ArrayList<>(nextDots.size());
                    for (int fid : nextDots) saveList.add((long) fid);
                    save.put("frame_red_dots", saveList);
                }
                sendPacket(out, 4320, ProtoWire.resultOkInt(), seqId);
            }

            default -> {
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
    }

    private void grantEntrustReward(LocalSave save, ProtoWire.Writer rsp, int rt, int rp, int rc) {
        grantReward(save, rsp, 3, rt, rp, rc);
    }

    private int defaultPropCount(LocalSave save) {
        return save.isFullTest() ? 99 : 0;
    }

    private boolean isNekoOwned(LocalSave save, int typeId) {
        if (typeId <= 0) return false;
        if (save.isFullTest()) return true;
        return save.getUnlockedNekoTypeIds().contains(typeId);
    }

    private boolean isFashionOwned(LocalSave save, int nk, int fid) {
        if (fid <= 0) return false;
        if (save.isFullTest()) return true;
        if (save.getIntList("unlocked_fashions", Compat.listOf()).contains(fid)) return true;
        return isNekoOwned(save, nk) && tables.isDefaultOwnedFashion(nk, fid);
    }

    private boolean consumeCosts(LocalSave save, List<GameTables.CostItem> costs) {
        if (costs == null || costs.isEmpty()) return true;
        int defaultCnt = defaultPropCount(save);
        for (GameTables.CostItem c : costs) {
            if (c.count() <= 0) continue;
            if (c.type() == 3) {
                if (save.getPropCount(c.param(), defaultCnt) < c.count()) return false;
            } else {
                if (save.getAsset(c.type()) < c.count()) return false;
            }
        }
        for (GameTables.CostItem c : costs) {
            if (c.count() <= 0) continue;
            if (c.type() == 3) {
                save.consumeProp(c.param(), c.count(), defaultCnt);
            } else {
                save.addAssetDelta(c.type(), -c.count());
            }
        }
        return true;
    }

    private void grantReward(LocalSave save, ProtoWire.Writer rsp, int fieldNum, int rt, int rp, int rc) {
        if (rt <= 0 || rc <= 0) return;
        rsp.writeBytes(fieldNum, builders.buildRewardData(rt, rp, rc));
        if (rt == 1) { // RT_COIN -> AT_COIN(1)
            save.addAssetDelta(1, rc);
        } else if (rt == 2) { // RT_DIAMOND -> AT_DIAMOND(2)
            save.addAssetDelta(2, rc);
        } else if (rt == 3 && rp > 0) { // RT_PROP
            GameTables.PropCfg pc = tables.propConfigs.get(rp);
            if (pc != null && pc.propType() == 8) { // IT_AUTOUSE (祈愿之星/碎片)
                if (rp == 300005) {
                    save.addPrayPowerChips(rc);
                } else {
                    save.addPrayPower(rc);
                }
                return;
            }
            int defaultPropCount = defaultPropCount(save);
            int cur = save.getPropCount(rp, defaultPropCount);
            save.setCounterMap("backpack", String.valueOf(rp), cur + rc);
            if (pc != null) {
                if (pc.propType() == 9) {
                    boolean isNew = !save.getIntList("unlocked_fashions", Compat.listOf()).contains(rp);
                    save.addUniqueInt("unlocked_fashions", rp);
                    if (tables.nekoFormsByFashionId.containsKey(rp)) {
                        GameTables.NekoFormCfg fm = tables.nekoFormsByFashionId.get(rp);
                        if (fm != null && fm.nekoId() > 0) save.addUniqueInt("unlocked_forms_" + fm.nekoId(), rp);
                    }
                    if (isNew) syncFashionCollectionProgress(save, rp);
                } else if (pc.propType() == 30) {
                    save.addUniqueInt("unlocked_treasures", rp);
                } else if (pc.propType() == 33) {
                    save.addUniqueInt("unlocked_fetters", rp);
                }
            }
            if (cur <= 0 && rc > 0) {
                for (GameTables.PlayerFrameCfg fc : tables.playerFrameConfigs.values()) {
                    if (fc.propId() == rp) {
                        save.addUniqueInt("frame_red_dots", fc.id());
                    }
                }
            }
        } else if (rt == 4 && rp > 0) { // RT_CAT
            GameTables.CatBasicCfg ccfg = tables.catBasics.get(rp);
            int propId = (ccfg != null && ccfg.propId() > 0) ? ccfg.propId() : rp;
            int def = defaultPropCount(save);
            save.setCounterMap("backpack", String.valueOf(propId), save.getPropCount(propId, def) + rc);
        } else if (rt == 5 && rp > 0) { // RT_PHOTO
            recordTravelPhoto(save, save.getLeadNekoTypeId(), rp, rc);
        } else if (rt == 6) { // RT_UPVOTE -> AT_UPVOTE(3)
            save.addAssetDelta(3, rc);
        } else if (rt == 7) { // RT_FAVOR
            int targetNeko = rp >= 1000 ? rp : save.getLeadNekoTypeId();
            save.incrementCounterMap("neko_favor", (targetNeko * 1000L + 1L) + "", rc, 0);
        } else if (rt >= 8 && rt <= 13) { // RT_PLAYER_SOCIALITY..MORALITY -> PLAYER_ATTR 0..5
            save.incrementCounterMap("player_attrs", String.valueOf(rt - 8), rc, 0);
        } else if (rt == 14 && rp > 0) { // RT_NEKOMM
            save.addUniqueInt("unlocked_nekos", rp);
            long nUid = (long) rp * 1000L + 1L;
            if (save.getCounterMap("neko_motivation", String.valueOf(nUid), -1) < 0) {
                save.setCounterMap("neko_motivation", String.valueOf(nUid), save.defaultNekoMotivation());
            }
        } else if (rt == 15) { // RT_STEP -> AT_STEP(4)
            save.addAssetDelta(4, rc);
        } else if (rt == 16 && rp > 0) { // RT_ARENA_ACTION
            save.addUniqueInt("unlocked_dance_actions", rp);
        } else if (rt == 17 && rp > 0) { // RT_MUSIC
            save.addUniqueInt("unlocked_musics", rp);
        } else if (rt == 18 && rp > 0) { // RT_FASHION (including form fashion -> convert duplicate to FashionConfig.propId x propNum)
            unlockSingleFashion(save, rp, rc);
        } else if (rt == 25 && rp > 0) { // RT_NEKO_TRANSFORM_PIECES
            int def = defaultPropCount(save);
            save.setCounterMap("backpack", String.valueOf(rp), save.getPropCount(rp, def) + rc);
        } else if (rt == 26) { // RT_PRAY_POWER
            save.addPrayPower(rc);
        } else if (rt == 27) { // RT_PRAY_POWER_CHIP
            save.addPrayPowerChips(rc);
        } else if (rt == 28) { // RT_WORSHIP -> AT_WORSHIP(5)
            save.addAssetDelta(5, rc);
        } else if (rt == 30) { // RT_CASH -> AT_CASH(6)
            save.addAssetDelta(6, rc);
        } else if (rt == 31) { // RT_WARM -> AT_WARM(7)
            save.addAssetDelta(7, rc);
        } else if (rt == 32) { // RT_CHEER -> AT_CHEER(10)
            save.addAssetDelta(10, rc);
        } else if (rt == 33 && rp > 0) { // RT_TREASURE
            save.addUniqueInt("unlocked_treasures", rp);
            save.setCounterMap("treasure_active", String.valueOf(rp), 1);
            if (save.getCounterMap("treasure_level", String.valueOf(rp), 0) == 0) {
                save.setCounterMap("treasure_level", String.valueOf(rp), 1);
            }
        } else if (rt == 34) { // RT_NEKOLIGHT -> AT_NEKOLIGHT(13)
            save.addAssetDelta(13, rc);
        } else if (rt == 35) { // RT_ACTIVITY -> AT_ACTIVITY(14)
            save.addAssetDelta(14, rc);
        } else if (rt >= 36 && rt <= 40) { // RT_PLAYER_VIRTUE..LABOUR -> PLAYER_ATTR 6..10
            save.incrementCounterMap("player_attrs", String.valueOf(rt - 30), rc, 0);
        } else if (rt == 41) { // RT_GIFT -> AT_GIFT(15)
            save.addAssetDelta(15, rc);
        } else if (rt == 42 && rp > 0) { // RT_SUIT
            GameTables.FashionSuitCfg scfg = tables.fashionCollections.get(rp);
            if (scfg != null) {
                for (int fid : scfg.fashionIds()) {
                    unlockSingleFashion(save, fid, 1);
                }
            }
        } else if (rt == 45) { // RT_TICKET -> AT_TICKET(19)
            save.addAssetDelta(19, rc);
        } else if (rt == 46) { // RT_FRIEND -> AT_FRIEND(20)
            save.addAssetDelta(20, rc);
        } else if (rt == 47) { // RT_ENERGY -> AT_ENERGY(21)
            save.addAssetDelta(21, rc);
        } else if (rt == 48) { // RT_SPIRIT -> AT_SPIRIT(22)
            save.addAssetDelta(22, rc);
        } else if (rt == 49) { // RT_SOUL -> AT_SOUL(23)
            save.addAssetDelta(23, rc);
        } else if (rt == 50 && rp > 0) { // RT_FETTER
            save.addUniqueInt("unlocked_fetters", rp);
        }
    }

    private void unlockSingleFashion(LocalSave save, int fid, int rc) {
        if (fid <= 0 || rc <= 0) return;
        GameTables.FashionCfg fcfg = tables.fashionConfigs.get(fid);
        int ownerNeko = fcfg != null ? fcfg.nekoId() : save.getLeadNekoTypeId();
        if (isFashionOwned(save, ownerNeko, fid) && fcfg != null && fcfg.propId() > 0 && fcfg.propNum() > 0) {
            int def = defaultPropCount(save);
            int pieceId = fcfg.propId();
            save.setCounterMap("backpack", String.valueOf(pieceId), save.getPropCount(pieceId, def) + fcfg.propNum() * rc);
            return;
        }
        save.addUniqueInt("unlocked_fashions", fid);
        if (tables.nekoFormsByFashionId.containsKey(fid) && ownerNeko > 0) {
            save.addUniqueInt("unlocked_forms_" + ownerNeko, fid);
        }
        syncFashionCollectionProgress(save, fid);
        if (rc > 1 && fcfg != null && fcfg.propId() > 0 && fcfg.propNum() > 0) {
            int def = defaultPropCount(save);
            save.setCounterMap("backpack", String.valueOf(fcfg.propId()),
                    save.getPropCount(fcfg.propId(), def) + fcfg.propNum() * (rc - 1));
        }
    }

    private boolean consumeNekoHp(LocalSave save, long uid, int cost, long now) {
        if (cost <= 0) return true;
        int nekoType = (int) (uid > 10000 ? uid / 1000 : uid);
        String uk = String.valueOf(uid);
        int star = save.getCounterMap("neko_star", uk, save.isFullTest() ? 5 : 1);
        int maxHp = builders.computeNekoMaxHp(save, nekoType, star);
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = builders.computeNekoHpRecoverPerTick(save, nekoType);
        int curHp = save.getCounterMap("neko_hp", uk, maxHp);
        long hpTs = save.getLongCounterMap("neko_hp_ts", uk, 0L);
        if (curHp < maxHp && hpTs > 0L && now > hpTs) {
            long ticks = (now - hpTs) / hpCircle;
            if (ticks > 0L) {
                curHp = (int) Math.min(maxHp, curHp + ticks * hpAdd);
                hpTs += ticks * hpCircle;
            }
        }
        if (curHp < cost) return false;
        int nextHp = curHp - cost;
        save.setCounterMap("neko_hp", uk, nextHp);
        if (curHp >= maxHp || hpTs <= 0L) {
            save.setLongCounterMap("neko_hp_ts", uk, now);
        } else {
            save.setLongCounterMap("neko_hp_ts", uk, hpTs);
        }
        return true;
    }

    private void restoreNekoHp(LocalSave save, long uid, int add, long now) {
        if (add <= 0) return;
        int nekoType = (int) (uid > 10000 ? uid / 1000 : uid);
        String uk = String.valueOf(uid);
        int star = save.getCounterMap("neko_star", uk, save.isFullTest() ? 5 : 1);
        int bornLimit = builders.computeNekoMaxHp(save, nekoType, star);
        int hardMax = Math.max(bornLimit, tables.commonInt("NEKO_HP_MAX_LIMIT", 5000));
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = builders.computeNekoHpRecoverPerTick(save, nekoType);
        int curHp = save.getCounterMap("neko_hp", uk, bornLimit);
        long hpTs = save.getLongCounterMap("neko_hp_ts", uk, 0L);
        if (curHp < bornLimit && hpTs > 0L && now > hpTs) {
            long ticks = (now - hpTs) / hpCircle;
            if (ticks > 0L) {
                curHp = (int) Math.min(bornLimit, curHp + ticks * hpAdd);
                hpTs += ticks * hpCircle;
            }
        }
        int nextHp = Math.min(hardMax, curHp + add);
        save.setCounterMap("neko_hp", uk, nextHp);
        save.setLongCounterMap("neko_hp_ts", uk, nextHp >= bornLimit ? now : (hpTs > 0L ? hpTs : now));
    }

    private void restoreNekoMotivation(LocalSave save, long uid, int add) {
        if (add <= 0) return;
        int maxMot = tables.commonInt("NEKO_MOTIVATION_MAX_VALUE", 200);
        String uk = String.valueOf(uid);
        int cur = save.getCounterMap("neko_motivation", uk, save.defaultNekoMotivation());
        save.setCounterMap("neko_motivation", uk, Math.min(maxMot, cur + add));
    }

    private void consumeNekoMotivation(LocalSave save, long uid, int cost) {
        if (cost <= 0) return;
        String uk = String.valueOf(uid);
        int cur = save.getCounterMap("neko_motivation", uk, save.defaultNekoMotivation());
        save.setCounterMap("neko_motivation", uk, Math.max(0, cur - cost));
    }

    private boolean consumePlayerHp(LocalSave save, int cost, long now) {
        if (cost <= 0) return true;
        int[] status = builders.computePlayerWorkHpStatus(save, now);
        int curHp = status[0], maxHp = status[1];
        long ts = save.getLong("player_hp_ts", now);
        if (curHp < cost) return false;
        int nextHp = curHp - cost;
        save.put("player_hp", (long) nextHp);
        save.put("player_hp_ts", (curHp >= maxHp || ts <= 0L) ? now : ts);
        return true;
    }

    private void restorePlayerHp(LocalSave save, int add, long now) {
        if (add <= 0) return;
        int[] status = builders.computePlayerWorkHpStatus(save, now);
        int curHp = status[0], maxHp = status[1];
        int nextHp = Math.min(maxHp, curHp + add);
        save.put("player_hp", (long) nextHp);
        if (nextHp >= maxHp) {
            save.put("player_hp_ts", now);
        }
    }

    private boolean ensureDailyReset(LocalSave save) {
        String today = java.time.LocalDate.now().toString();
        String last = save.getString("last_daily_reset_date", "");
        if (today.equals(last)) return false;
        save.put("last_daily_reset_date", today);
        if (!Compat.isBlank(last)) {
            int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
            save.put("days", (long) (curDays + 1));
            save.put("pedometer_today_step", 0L);
            save.put("alchemy_daily_times", 0L);
            save.put("neko_touch_used", new LinkedHashMap<>());
            save.put("neko_prop_drop_used", new LinkedHashMap<>());
            save.put("ar_photo_daily", new LinkedHashMap<>());
            save.put("ar_gold_daily", new LinkedHashMap<>());
            save.put("give_photo_daily", new LinkedHashMap<>());
            save.put("visit_recharge_daily", new LinkedHashMap<>());
            save.put("company_gift_daily", new LinkedHashMap<>());
            save.put("video_upload_used", new LinkedHashMap<>());
            save.put("video_item_add_daily", new LinkedHashMap<>());
            save.put("arena_refresh_daily", new LinkedHashMap<>());
            save.put("daily_arena", new LinkedHashMap<>());
            save.put("color_egg_daily", new LinkedHashMap<>());
            save.put("function_color_egg_daily", new LinkedHashMap<>());
            save.put("daily_quest_progress", new LinkedHashMap<>());
            save.put("daily_quest_rewarded", new LinkedHashMap<>());
            save.put("daily_random_event_used", new LinkedHashMap<>());
            save.put("daily_shop_event_used", new LinkedHashMap<>());
            save.put("daily_random_plot_used", new LinkedHashMap<>());
            save.put("daily_sms_plot_used", new LinkedHashMap<>());
            save.put("daily_scene_plot_used", new LinkedHashMap<>());
            save.put("daily_gift_used", new LinkedHashMap<>());
            save.put("daily_visit_gift_count", 0L);
            save.put("daily_visit_return_gift_count", 0L);
            save.put("daily_arena_dance_used", new LinkedHashMap<>());
            save.put("daily_snow_dance_used", new LinkedHashMap<>());
            save.put("daily_travel_gift_speedup_used", new LinkedHashMap<>());
            save.put("shop_bought", new LinkedHashMap<>());
            save.put("dance_class_refresh_count", 0L);
            save.put("work_refresh_left", (long) tables.commonInt("WORK_REFRESH_COUNT_MAX", 3));
            System.out.printf("[DAILY-RESET] Reset daily counters for date=%s (prev=%s)%n", today, last);
            return true;
        }
        return false;
    }

    private boolean isFormSignOwned(LocalSave save, GameTables.FormSignCfg fsc) {
        if (fsc == null) return false;
        if (save.isFullTest()) return true;
        return save.getIntList("unlocked_fashions", Compat.listOf()).contains(fsc.formId())
                || (fsc.nekoId() > 0 && save.getIntList("unlocked_forms_" + fsc.nekoId(), Compat.listOf()).contains(fsc.formId()));
    }

    private void incrementFormDailySignIfOwned(LocalSave save) {
        GameTables.FormSignCfg fsc = tables.formSignConfig;
        if (!isFormSignOwned(save, fsc)) return;
        int cur = save.getInt("form_daily_sign_count", 0);
        if (cur < fsc.requiredDays()) {
            save.put("form_daily_sign_count", (long) (cur + 1));
        }
    }

    private record RetReward(int type, int param, int count, int effCfgId) {}

    private record PendingTravelData(long rid, long nekoUid, int nekoTypeId, long ts, int tutorialId,
                                     int groupId, int stage, int distance, int coins, int favor,
                                     List<Integer> photoIds, List<GameTables.CostItem> props,
                                     List<Integer> specIds, int catId, int suitPropId, int cgId,
                                     int suitId, List<Integer> fashions, List<RetReward> retRewards) {
        PendingTravelData(long rid, long nekoUid, int nekoTypeId, long ts, int tutorialId,
                          int groupId, int stage, int distance, int coins, int favor,
                          List<Integer> photoIds, List<GameTables.CostItem> props) {
            this(rid, nekoUid, nekoTypeId, ts, tutorialId, groupId, stage, distance, coins, favor,
                    photoIds, props, Compat.listOf(), 0, 0, 0, 0, Compat.listOf(), Compat.listOf());
        }
        PendingTravelData(long rid, long nekoUid, int nekoTypeId, long ts, int tutorialId,
                          int groupId, int stage, int distance, int coins, int favor,
                          List<Integer> photoIds, List<GameTables.CostItem> props,
                          List<Integer> specIds, int catId, int suitPropId, int cgId) {
            this(rid, nekoUid, nekoTypeId, ts, tutorialId, groupId, stage, distance, coins, favor,
                    photoIds, props, specIds, catId, suitPropId, cgId, 0, Compat.listOf(), Compat.listOf());
        }
    }

    private record ClaimTravelOutcome(int claimedCount, int beforeExploration, List<byte[]> awardBytes,
                                      List<Integer> newlyUnlockedPhotos, List<Integer> updatedPhotoIds,
                                      Map<Integer, Integer> changedProps, List<byte[]> retAwardBytes) {
        ClaimTravelOutcome(int claimedCount, int beforeExploration, List<byte[]> awardBytes,
                           List<Integer> newlyUnlockedPhotos, List<Integer> updatedPhotoIds,
                           Map<Integer, Integer> changedProps) {
            this(claimedCount, beforeExploration, awardBytes, newlyUnlockedPhotos, updatedPhotoIds, changedProps, Compat.listOf());
        }
    }

    private long resolveFallbackTravelNekoUid(LocalSave save) {
        if (!save.isFullTest() && save.getEntrustQuestId() == tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3)) {
            int fakeNeko = tables.commonInt("FAKE_TRAVEL_NEKO_ID", 1010);
            return (long) fakeNeko * 1000L + 1L;
        }
        return save.getMasterNekoUid();
    }

    private long tutorialMailRid(int tutId) {
        return tutId == 1 ? (10001L + tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3)) : (10000L + tutId);
    }

    private void queueTutorialTravelMailByRow(LocalSave save, GameTables.TravelTutorialRewardCfg tut, long now) {
        if (tut == null) return;
        String claimKey = "tut_travel_" + tut.id();
        if (save.getCounterMap("one_shot_claimed", claimKey, 0) > 0) return;
        long rid = tutorialMailRid(tut.id());
        String rk = String.valueOf(rid);
        if (save.getLongCounterMap("pending_travel_rewards", rk, 0L) > 0L) return;
        long nekoUid = (long) Math.max(1000, tut.nekoId()) * 1000L + 1L;
        save.setLongCounterMap("pending_travel_rewards", rk, nekoUid);
        save.setStringMapVal("pending_travel_records", rk, tut.id() + "|" + now);
    }

    private void checkAndQueueTravelTutorialRewards(LocalSave save, int endType, int endId, long now) {
        if (save.isFullTest()) return;
        for (GameTables.TravelTutorialRewardCfg tut : tables.travelTutorialRewards.values()) {
            if (tut.endType() == endType && tut.endId() == endId) {
                queueTutorialTravelMailByRow(save, tut, now);
            }
        }
    }

    private void queueTutorialTravelMail(LocalSave save, long now) {
        GameTables.TravelTutorialRewardCfg tut = tables.travelTutorialRewards.get(1);
        if (tut != null) queueTutorialTravelMailByRow(save, tut, now);
    }

    private boolean ensureTutorialTravelBaseline(LocalSave save, long now) {
        if (save.isFullTest()) return false;
        int qid = save.getEntrustQuestId();
        int comebackQid = tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3);
        List<Integer> finished = save.getIntList("entrust_finished_quests", Compat.listOf());
        boolean changed = false;
        // Row 1 retroactive settlement if past Q3
        if (((qid == comebackQid && !hasUnfinishedEntrustType(save, 44)) || qid > comebackQid)
                && save.getCounterMap("one_shot_claimed", "tut_travel_1", 0) == 0) {
            PendingTravelData tutRec = resolvePendingTravelData(save, tutorialMailRid(1), resolveFallbackTravelNekoUid(save), now);
            save.removeCounterMapKey("pending_travel_rewards", String.valueOf(tutRec.rid()));
            save.setStringMapVal("pending_travel_records", String.valueOf(tutRec.rid()), null);
            applyTravelRewardClaim(save, tutRec, now);
            changed = true;
        }
        // Rows 1..6: queue any unlocked tutorial travel reward mail whose condition has already passed
        for (GameTables.TravelTutorialRewardCfg tut : tables.travelTutorialRewards.values()) {
            if (save.getCounterMap("one_shot_claimed", "tut_travel_" + tut.id(), 0) > 0) continue;
            boolean prereqDone = (tut.endType() == 0 && (finished.contains(tut.endId()) || (qid > 0 && qid > tut.endId()) || qid == 0))
                    || (tut.endType() == 1 && save.getCounterMap("quest_group_claimed", String.valueOf(tut.endId()), 0) > 0);
            if (prereqDone) {
                queueTutorialTravelMailByRow(save, tut, now);
            }
        }
        return changed;
    }

    private PendingTravelData resolvePendingTravelData(LocalSave save, long rid, long nekoUid, long now) {
        String rk = String.valueOf(rid);
        String encoded = save.getStringMapVal("pending_travel_records", rk, "");
        int barIdx = encoded.indexOf('|');
        if (barIdx > 0 && !encoded.contains(";")) {
            try {
                int tutId = Integer.parseInt(encoded.substring(0, barIdx));
                long ts = Long.parseLong(encoded.substring(barIdx + 1));
                if (tutId > 0) return buildTutorialPendingData(tutId, rid, ts);
            } catch (Exception ignored) {}
        }
        if (!encoded.isEmpty() && encoded.contains(";")) {
            String[] p = encoded.split(";", -1);
            try {
                int tutId = Integer.parseInt(p[0]);
                int gid = Integer.parseInt(p[1]);
                int stage = Integer.parseInt(p[2]);
                long ts = Long.parseLong(p[3]);
                int coins = Integer.parseInt(p[4]);
                int favor = Integer.parseInt(p[5]);
                List<Integer> pids = new ArrayList<>();
                if (!p[6].isEmpty()) {
                    for (String s : p[6].split(",")) pids.add(Integer.parseInt(s));
                }
                List<GameTables.CostItem> props = new ArrayList<>();
                if (p.length > 7 && !p[7].isEmpty()) {
                    for (String s : p[7].split(",")) {
                        String[] kv = s.split(":");
                        if (kv.length == 2) props.add(new GameTables.CostItem(3, Integer.parseInt(kv[0]), Integer.parseInt(kv[1])));
                    }
                }
                List<Integer> specIds = new ArrayList<>();
                int catId = 0, suitPropId = 0, cgId = 0;
                if (tutId < 0) {
                    GameTables.TravelTimesRewardCfg tr = tables.travelTimesRewards.stream()
                            .filter(x -> x.id() == -tutId).findFirst().orElse(null);
                    if (tr != null) {
                        specIds = tr.specIds();
                        catId = tr.catId();
                        cgId = tr.cgId();
                    }
                }
                int dist = (p.length > 8 && !p[8].isEmpty()) ? Math.max(50, Integer.parseInt(p[8]))
                        : (pids.isEmpty() ? 50 : Math.max(50, tables.photoGroupsByPhotoId.getOrDefault(pids.get(0),
                        new GameTables.PhotoGroupCfg(0, 0, 0, gid, stage, 15, 0, "", 1, 1, 0, 50)).distance()));
                if (p.length > 9 && !p[9].isEmpty()) {
                    int parsedCg = Integer.parseInt(p[9]);
                    if (parsedCg > 0) cgId = parsedCg;
                }
                int suitId = (p.length > 10 && !p[10].isEmpty()) ? Integer.parseInt(p[10]) : 0;
                List<Integer> fashions = new ArrayList<>();
                if (p.length > 11 && !p[11].isEmpty()) {
                    for (String s : p[11].split(",")) {
                        if (!s.isEmpty()) fashions.add(Integer.parseInt(s));
                    }
                }
                List<RetReward> retRewards = new ArrayList<>();
                if (p.length > 12 && !p[12].isEmpty()) {
                    for (String s : p[12].split(",")) {
                        String[] kv = s.split(":");
                        if (kv.length >= 4) {
                            retRewards.add(new RetReward(Integer.parseInt(kv[0]), Integer.parseInt(kv[1]),
                                    Integer.parseInt(kv[2]), Integer.parseInt(kv[3])));
                        }
                    }
                }
                int nekoTypeId = (int) (nekoUid > 10000L ? nekoUid / 1000L : nekoUid);
                return new PendingTravelData(rid, nekoUid, nekoTypeId, ts, tutId, gid, stage, dist, coins, favor,
                        pids, props, specIds, catId, suitPropId, cgId, suitId, Compat.copyList(fashions), Compat.copyList(retRewards));
            } catch (Exception ignored) {}
        }
        if (!save.isFullTest() && save.getEntrustQuestId() == tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3)
                && save.getCounterMap("one_shot_claimed", "tut_travel_1", 0) == 0) {
            return buildTutorialPendingData(1, rid, now - 60L);
        }
        int nekoTypeId = (int) (nekoUid > 10000L ? nekoUid / 1000L : nekoUid);
        int star = Math.max(1, Math.min(5, save.getCounterMap("neko_star", String.valueOf(nekoUid), 1)));
        int coins = tables.travelBaseRevenue.getOrDefault(star, 81);
        int gid = save.getInt("default_travel_group", tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
        long ts = rid > 10_000_000_000L ? (rid / 10000L) : (now - 60L);
        return new PendingTravelData(rid, nekoUid, nekoTypeId, Math.min(ts, now), 0, gid, 1, 50, coins, 1, Compat.listOf(), Compat.listOf());
    }

    private PendingTravelData buildTutorialPendingData(int tutId, long rid, long ts) {
        GameTables.TravelTutorialRewardCfg tut = tables.travelTutorialRewards.get(tutId);
        int nekoId = tut != null ? tut.nekoId() : tables.commonInt("FAKE_TRAVEL_NEKO_ID", 1010);
        int routeId = tut != null ? tut.routeId() : tables.commonInt("TRAVEL_BASIC_ROUTE", 5);
        int photoId = tut != null ? tut.photoId() : (tutId == 1 ? 8075 : 0);
        int favor = tut != null ? Math.max(1, tut.favor()) : 1;
        List<GameTables.CostItem> props = tut != null ? tut.props() : Compat.listOf();
        List<Integer> specIds = tut != null ? tut.specIds() : Compat.listOf();
        int catId = tut != null ? tut.catId() : 0;
        int suitPropId = tut != null ? tut.suitPropId() : 0;
        int cgId = tut != null ? tut.cgId() : 0;
        int coinReward = tables.travelBaseRevenue.getOrDefault(1, 81);
        List<Integer> photos = photoId > 0 ? Compat.listOf(photoId) : Compat.listOf();
        int dist = photoId > 0 && tables.photoGroupsByPhotoId.containsKey(photoId)
                ? tables.photoGroupsByPhotoId.get(photoId).distance() : 50;
        return new PendingTravelData(rid, (long) nekoId * 1000L + 1L, nekoId, ts, tutId, routeId, 1, dist,
                coinReward, favor, photos, props, specIds, catId, suitPropId, cgId);
    }

    private List<byte[]> buildPendingAwardPreview(LocalSave save, PendingTravelData rec) {
        List<byte[]> awards = new ArrayList<>();
        if (rec.coins() > 0) awards.add(builders.buildRewardData(1, 1, rec.coins()));
        for (GameTables.CostItem p : rec.props()) awards.add(builders.buildRewardData(3, p.param(), p.count()));
        for (int sid : rec.specIds()) awards.add(builders.buildRewardData(3, sid, 1));
        if (rec.catId() > 0) awards.add(builders.buildRewardData(4, rec.catId(), 1));
        if (rec.suitPropId() > 0) awards.add(builders.buildRewardData(3, rec.suitPropId(), 1));
        if (rec.favor() > 0 && isNekoOwned(save, rec.nekoTypeId())) awards.add(builders.buildRewardData(7, rec.nekoTypeId(), rec.favor()));
        for (int pid : rec.photoIds()) awards.add(builders.buildRewardData(5, pid, 1, pid));
        return awards;
    }

    private ProtoWire.Writer buildTravelRewardDataMsg(LocalSave save, PendingTravelData rec) {
        int beforeExp = builders.computeRouteExploration(save, rec.groupId(), builders.collectOwnedPhotosInGroup(save, rec.groupId()));
        ProtoWire.Writer mail = ProtoWire.writer()
                .writeInt(1, rec.nekoUid())
                .writeInt(2, rec.rid())
                .writeInt(3, rec.ts())
                .writeInt(6, 0)
                .writeInt(10, rec.groupId())
                .writeInt(11, beforeExp)
                .writeInt(13, rec.stage())
                .writeInt(18, rec.distance())
                .writeInt(19, rec.suitId())
                .writeInt(22, rec.nekoTypeId())
                .writeInt(23, rec.cgId());
        for (RetReward rr : rec.retRewards()) {
            mail.writeBytes(15, builders.buildRewardData(rr.type(), rr.param(), rr.count(), rr.effCfgId()));
        }
        for (int fid : rec.fashions()) {
            if (fid > 0) mail.writeInt(17, fid);
        }
        for (int idx = 0; idx < rec.photoIds().size(); idx++) {
            int pid = rec.photoIds().get(idx);
            boolean isNew = save.getCounterMap("travel_photos", String.valueOf(pid), 0) == 0;
            mail.writeMsg(12, ProtoWire.writer()
                    .writeInt(1, rec.rid() * 100L + idx + 1L)
                    .writeInt(2, pid)
                    .writeInt(3, 10101)
                    .writeInt(4, rec.ts())
                    .writeInt(5, isNew ? 1 : 0)
                    .writeInt(6, 1));
        }
        for (byte[] rw : buildPendingAwardPreview(save, rec)) mail.writeBytes(14, rw);
        return mail;
    }

    private ClaimTravelOutcome applyTravelRewardClaim(LocalSave save, PendingTravelData rec, long now) {
        int beforeExp = builders.computeRouteExploration(save, rec.groupId(), builders.collectOwnedPhotosInGroup(save, rec.groupId()));
        List<byte[]> awardBytes = new ArrayList<>();
        List<Integer> newPhotos = new ArrayList<>();
        List<Integer> updatedPhotos = new ArrayList<>();
        Map<Integer, Integer> changedProps = new LinkedHashMap<>();
        int defCnt = defaultPropCount(save);
        if (rec.coins() > 0) {
            save.addAssetDelta(1, rec.coins());
            awardBytes.add(builders.buildRewardData(1, 1, rec.coins()));
        }
        for (GameTables.CostItem p : rec.props()) {
            int cur = save.getPropCount(p.param(), defCnt) + p.count();
            save.setCounterMap("backpack", String.valueOf(p.param()), cur);
            changedProps.put(p.param(), cur);
            awardBytes.add(builders.buildRewardData(3, p.param(), p.count()));
        }
        for (int sid : rec.specIds()) {
            if (sid <= 0) continue;
            int cur = save.getPropCount(sid, defCnt) + 1;
            save.setCounterMap("backpack", String.valueOf(sid), cur);
            changedProps.put(sid, cur);
            awardBytes.add(builders.buildRewardData(3, sid, 1));
        }
        if (rec.catId() > 0) {
            int placedSlot = -1;
            for (int i = 0; i < 4; i++) {
                if ((i == 0 || save.isFullTest() || builders.isCatterySlotUnlockedByTreasure(save, i))
                        && save.getCounterMap("cattery_state", String.valueOf(i), 0) == 0) {
                    placedSlot = i;
                    break;
                }
            }
            if (placedSlot >= 0) {
                String sk = String.valueOf(placedSlot);
                save.setCounterMap("cattery_state", sk, 1); // CS_UNHATCHED
                save.setCounterMap("cattery_breed", sk, rec.catId());
                save.setLongCounterMap("cattery_end_time", sk, 0L);
                awardBytes.add(builders.buildRewardData(4, rec.catId(), 1, placedSlot));
            } else {
                save.incrementCounterMap("cat_repo", String.valueOf(rec.catId()), 1, 0);
                awardBytes.add(builders.buildRewardData(4, rec.catId(), 1));
            }
        }
        if (rec.suitPropId() > 0) {
            int cur = save.getPropCount(rec.suitPropId(), defCnt) + 1;
            save.setCounterMap("backpack", String.valueOf(rec.suitPropId()), cur);
            changedProps.put(rec.suitPropId(), cur);
            GameTables.PropCfg pc = tables.propConfigs.get(rec.suitPropId());
            if (pc != null && pc.propType() == 30) {
                save.addUniqueInt("unlocked_treasures", rec.suitPropId());
            } else if (pc != null && pc.propType() == 9) {
                save.addUniqueInt("unlocked_fashions", rec.suitPropId());
                syncFashionCollectionProgress(save, rec.suitPropId());
            }
            awardBytes.add(builders.buildRewardData(3, rec.suitPropId(), 1));
        }
        if (rec.cgId() > 0) {
            save.addUniqueInt("unlocked_cgs", rec.cgId());
            save.addKv(1, Compat.listOf(rec.cgId()));
        }
        List<byte[]> retAwardBytes = new ArrayList<>();
        for (RetReward rr : rec.retRewards()) {
            if (rr.count() <= 0) continue;
            if (rr.type() == 3 && rr.param() > 0) {
                int cur = save.getPropCount(rr.param(), defCnt) + rr.count();
                save.setCounterMap("backpack", String.valueOf(rr.param()), cur);
                changedProps.put(rr.param(), cur);
            } else if (rr.type() == 1) {
                save.addAssetDelta(1, rr.count());
            } else if (rr.type() == 2) {
                save.addAssetDelta(2, rr.count());
            }
            retAwardBytes.add(builders.buildRewardData(rr.type(), rr.param(), rr.count(), rr.effCfgId()));
        }
        if (rec.favor() > 0 && isNekoOwned(save, rec.nekoTypeId())) {
            save.incrementCounterMap("neko_favor", String.valueOf(rec.nekoUid()), rec.favor(), 0);
            awardBytes.add(builders.buildRewardData(7, rec.nekoTypeId(), rec.favor()));
        }
        for (int pid : rec.photoIds()) {
            if (pid <= 0) continue;
            int prevCnt = save.getCounterMap("travel_photos", String.valueOf(pid), 0);
            if (prevCnt == 0) newPhotos.add(pid);
            recordTravelPhoto(save, rec.nekoTypeId(), pid, 1);
            updatedPhotos.add(pid);
            save.addUniqueInt("route_scene_nekos_" + rec.groupId() + "_" + pid, rec.nekoTypeId());
            awardBytes.add(builders.buildRewardData(5, pid, 1, pid));
            GameTables.PhotoGroupCfg pcfg = tables.photoGroupsByPhotoId.get(pid);
            int pgGid = pcfg != null ? pcfg.groupId() : rec.groupId();
            int newExp = builders.computeRouteExploration(save, pgGid, builders.collectOwnedPhotosInGroup(save, pgGid));
            save.setCounterMap("route_exploration", String.valueOf(pgGid), newExp);
        }
        if (!rec.photoIds().isEmpty() && save.getLong("travel_route_gift_last_ts", 0L) <= 0L) {
            save.put("travel_route_gift_last_ts", now);
        }
        if (rec.tutorialId() > 0) {
            save.setCounterMap("one_shot_claimed", "tut_travel_" + rec.tutorialId(), 1);
        }
        return new ClaimTravelOutcome(1, beforeExp, awardBytes, newPhotos, updatedPhotos, changedProps, retAwardBytes);
    }

    private ClaimTravelOutcome claimAllPendingTravels(LocalSave save, Map<String, Long> pendingAll, long now) {
        if (pendingAll.isEmpty() && hasUnfinishedEntrustType(save, 44)) {
            ensureTutorialTravelBaseline(save, now);
            pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
        }
        int totalCount = 0;
        List<byte[]> awards = new ArrayList<>();
        List<Integer> newPhotos = new ArrayList<>();
        List<Integer> updatedPhotos = new ArrayList<>();
        Map<Integer, Integer> changedProps = new LinkedHashMap<>();
        save.clearCounterMap("pending_travel_rewards");
        for (Map.Entry<String, Long> e : pendingAll.entrySet()) {
            try {
                long rid = Long.parseLong(e.getKey());
                PendingTravelData rec = resolvePendingTravelData(save, rid, e.getValue(), now);
                save.setStringMapVal("pending_travel_records", e.getKey(), null);
                ClaimTravelOutcome one = applyTravelRewardClaim(save, rec, now);
                totalCount += one.claimedCount();
                awards.addAll(one.awardBytes());
                newPhotos.addAll(one.newlyUnlockedPhotos());
                updatedPhotos.addAll(one.updatedPhotoIds());
                changedProps.putAll(one.changedProps());
            } catch (NumberFormatException ignored) {}
        }
        return new ClaimTravelOutcome(totalCount, 0, awards, newPhotos, updatedPhotos, changedProps);
    }

    private void pushTravelSettlementSync(OutputStream out, LocalSave save, ClaimTravelOutcome claim, int gid) throws IOException {
        boolean dqChg = false;
        if (claim.claimedCount() > 0) {
            updateEntrustProgress(save, 44, 0, claim.claimedCount()); // EQT_TRAVEL_EMAIL
            dqChg = advanceDailyQuestByType(save, 1, claim.claimedCount()); // DQT_TRAVEL
        }
        syncCurrentEntrustProgress(save);
        if (claim.claimedCount() > 0 || !claim.changedProps().isEmpty() || !claim.updatedPhotoIds().isEmpty()) {
            boolean hasPhotos = !claim.updatedPhotoIds().isEmpty();
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, claim.changedProps(), save.getUnlockedNekoTypeIds(),
                    claim.updatedPhotoIds(), false, false, true, true, dqChg, true,
                    false, false, hasPhotos, false, true,
                    false, hasPhotos, false,
                    false, false, false, false, false, true), 0);
        }
    }

    private void settleFinishedTravels(LocalSave save, long now) {
        Map<String, Long> active = save.getCounterMapSnapshot("neko_travel_end");
        for (Map.Entry<String, Long> e : active.entrySet()) {
            long endT = e.getValue();
            if (endT > 0L && now >= endT) {
                try {
                    long uid = Long.parseLong(e.getKey());
                    int nkType = (int) (uid > 10000L ? uid / 1000L : uid);
                    save.removeCounterMapKey("neko_travel_end", e.getKey());
                    save.setCounterMap("neko_state", e.getKey(), 0);
                    consumeOneTravelBento(save, uid);
                    long rid = endT * 10000L + (Math.abs(uid / 1000L) % 10000L);
                    String rk = String.valueOf(rid);
                    save.setLongCounterMap("pending_travel_rewards", rk, uid);
                    int gid = save.getCounterMap("travel_group", e.getKey(),
                            save.getInt("default_travel_group", tables.commonInt("TRAVEL_BASIC_ROUTE", 5)));
                    if (!tables.travelRouteGroups.containsKey(gid)) gid = tables.commonInt("TRAVEL_BASIC_ROUTE", 5);
                    PayloadBuilders.TravelBonus travelBonus = builders.computeTravelBonus(save, uid, gid);
                    PayloadBuilders.SuitBonus suitBonus = builders.resolveWornSuitEffects(save, nkType);
                    int freq = save.incrementCounterMap("travel_group_count", String.valueOf(gid), 1, 0);
                    List<GameTables.PhotoGroupCfg> owned = builders.collectOwnedPhotosInGroup(save, gid);
                    int stage = Math.max(1, builders.computeRouteUnlockedStage(save, gid, owned));
                    int star = Math.max(1, Math.min(5, save.getCounterMap("neko_star", String.valueOf(uid), 1)));
                    double baseBagVal = Math.max(1.0, tables.commonInt("TRAVEL_LUGGAGE_BASIC_VALUE", 15));
                    int coins = (int) Math.max(1, Math.round(tables.travelBaseRevenue.getOrDefault(star, 81)
                            * travelBonus.stayFactor() * (travelBonus.basicValue() / baseBagVal)));
                    GameTables.TravelTimesRewardCfg trMatch = null;
                    for (GameTables.TravelTimesRewardCfg tr : tables.travelTimesRewards) {
                        if (tr.groupId() == gid && tr.frequency() == freq) {
                            trMatch = tr;
                            break;
                        }
                    }
                    int rolledPhoto = (trMatch != null && trMatch.photoId() > 0)
                            ? trMatch.photoId() : pickTravelPhoto(save, gid, stage, suitBonus.unknownPhotoPct());
                    List<Integer> rolledPhotos = new ArrayList<>();
                    if (rolledPhoto > 0) {
                        rolledPhotos.add(rolledPhoto);
                        if (suitBonus.extraPhotoPct() > 0 && ThreadLocalRandom.current().nextInt(100) < suitBonus.extraPhotoPct()) {
                            int extraPhoto = pickTravelPhoto(save, gid, stage, suitBonus.unknownPhotoPct());
                            if (extraPhoto > 0) rolledPhotos.add(extraPhoto);
                        }
                    }
                    StringBuilder pidSb = new StringBuilder();
                    for (int pId : rolledPhotos) {
                        if (pidSb.length() > 0) pidSb.append(",");
                        pidSb.append(pId);
                    }
                    String pidStr = pidSb.toString();
                    int basePhotoDist = rolledPhoto > 0
                            ? Math.max(50, tables.photoGroupsByPhotoId.getOrDefault(rolledPhoto,
                            new GameTables.PhotoGroupCfg(0, 0, 0, gid, stage, 15, 0, "", 1, 1, 0, 50)).distance())
                            : 50;
                    int dist = Math.max(50, basePhotoDist + travelBonus.extraDist());
                    StringBuilder propSb = new StringBuilder();
                    if (trMatch != null && !trMatch.props().isEmpty()) {
                        for (GameTables.CostItem p : trMatch.props()) {
                            if (propSb.length() > 0) propSb.append(",");
                            propSb.append(p.param()).append(":").append(p.count());
                        }
                    } else {
                        List<GameTables.TravelRouteNodeCfg> nodes = tables.travelRouteNodesByGroup.getOrDefault(gid, Compat.listOf());
                        int extraDrops = travelBonus.stayFactor() > 1.0 ? Math.max(1, (int) Math.floor(travelBonus.stayFactor() - 1.0)) : 0;
                        int maxPicks = 1 + extraDrops;
                        List<Integer> specPool = new ArrayList<>();
                        for (GameTables.TravelRouteNodeCfg n : nodes) {
                            if (n.stage() <= stage && n.lowSpec() > 0) specPool.add(n.lowSpec());
                        }
                        if (specPool.isEmpty()) {
                            for (GameTables.TravelRouteNodeCfg n : nodes) {
                                if (n.stage() <= stage && n.midSpec() > 0) specPool.add(n.midSpec());
                            }
                        }
                        if (specPool.isEmpty()) {
                            for (GameTables.TravelRouteNodeCfg n : nodes) {
                                if (n.stage() <= stage && n.highSpec() > 0) specPool.add(n.highSpec());
                            }
                        }
                        Collections.shuffle(specPool, ThreadLocalRandom.current());
                        int foodAllPct = suitBonus.foodRatePctByType().getOrDefault(-1, 0);
                        int pickedCnt = Math.min(maxPicks, specPool.size());
                        for (int i = 0; i < pickedCnt; i++) {
                            int qty = foodAllPct > 0 ? Math.max(1, (int) Math.round(1.0 + foodAllPct / 100.0)) : 1;
                            if (propSb.length() > 0) propSb.append(",");
                            propSb.append(specPool.get(i)).append(":").append(qty);
                        }
                    }
                    // TET_TRAVEL_DIS_DROP(86): desc "20个/(10000/rate)距离" => (dist * rate) / 500
                    for (int[] bonusDrop : builders.resolveTravelDisDropBonuses(save, nkType, gid)) {
                        int rolls = Math.min(20, (dist * bonusDrop[0]) / 500);
                        for (int r = 0; r < rolls; r++) {
                            for (GameTables.CostItem d : tables.rollDropPackage(bonusDrop[1])) {
                                if (d.type() == 3 && d.param() > 0 && d.count() > 0) {
                                    if (propSb.length() > 0) propSb.append(",");
                                    propSb.append(d.param()).append(":").append(d.count());
                                }
                            }
                        }
                    }
                    int tutTag = trMatch != null ? -trMatch.id() : 0;
                    int fav = trMatch != null ? Math.max(1, trMatch.favor()) : 1;
                    int wishId = builders.resolveNekoTravelWishId(save, nkType);
                    GameTables.TravelWishCfg wcfg = wishId > 0 ? tables.travelWishConfigs.get(wishId) : null;
                    if (wcfg != null && (gid == wcfg.travelGroupId()
                            || save.getCounterMap(luggageKey(uid, 1), String.valueOf(wcfg.travelItemId()), 0) > 0)) {
                        List<Integer> pkgs = tables.travelWishRewardPkgsByGroup.getOrDefault(wcfg.travelGroupId(), Compat.listOf());
                        if (!pkgs.isEmpty()) {
                            int pkgId = pkgs.get(ThreadLocalRandom.current().nextInt(pkgs.size()));
                            for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                                if (d.type() == 3 && d.param() > 0 && d.count() > 0) {
                                    if (propSb.length() > 0) propSb.append(",");
                                    propSb.append(d.param()).append(":").append(d.count());
                                } else if (d.type() == 1 && d.count() > 0) {
                                    coins += d.count();
                                } else if (d.type() == 7 && d.count() > 0) {
                                    fav += d.count();
                                }
                            }
                        }
                        save.setCounterMap("neko_travel_wish", String.valueOf(nkType), tables.nextTravelWishId(wishId));
                    }
                    int rolledCg = (trMatch != null && trMatch.cgId() > 0) ? trMatch.cgId() : 0;
                    if (rolledCg == 0) {
                        for (GameTables.CgUnlockCfg cgc : tables.travelCgUnlockConfigs) {
                            if (save.getUnlockedCgIds().contains(cgc.id())) continue;
                            if (cgc.c1() == 8 && cgc.c1p1() != nkType) continue;
                            if (cgc.c2() == 7 && cgc.c2p1() != gid) continue;
                            if (cgc.c3() == 9 && dist < cgc.c3p1()) continue;
                            int failCnt = save.getCounterMap("travel_cg_fail", String.valueOf(cgc.id()), 0);
                            double prob = cgc.prob() > 0f ? cgc.prob() : (cgc.floor() > 0 ? 1.0 / cgc.floor() : 0.05);
                            if ((cgc.floor() > 0 && failCnt + 1 >= cgc.floor()) || ThreadLocalRandom.current().nextDouble() < prob) {
                                rolledCg = cgc.id();
                                save.setCounterMap("travel_cg_fail", String.valueOf(cgc.id()), 0);
                                break;
                            } else {
                                save.setCounterMap("travel_cg_fail", String.valueOf(cgc.id()), failCnt + 1);
                            }
                        }
                    }
                    StringBuilder fashSb = new StringBuilder();
                    for (int fid : save.getWearingFashions(nkType, 1)) {
                        if (fid > 0) {
                            if (fashSb.length() > 0) fashSb.append(",");
                            fashSb.append(fid);
                        }
                    }
                    StringBuilder retSb = new StringBuilder();
                    for (GameTables.FashionCollectionEffCfg fce : suitBonus.dropEffs()) {
                        for (GameTables.CostItem d : tables.rollDropPackage(fce.param1())) {
                            if (d.count() > 0) {
                                if (retSb.length() > 0) retSb.append(",");
                                retSb.append(d.type()).append(":").append(d.param()).append(":").append(d.count()).append(":").append(fce.id());
                            }
                        }
                    }
                    save.setStringMapVal("pending_travel_records", rk,
                            tutTag + ";" + gid + ";" + stage + ";" + Math.min(endT, now) + ";" + coins + ";" + fav + ";"
                                    + pidStr + ";" + propSb + ";" + dist + ";" + rolledCg + ";" + suitBonus.suitId()
                                    + ";" + fashSb + ";" + retSb);
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    private int pickTravelPhoto(LocalSave save, int gid, int maxStage, int unknownPhotoPct) {
        List<GameTables.PhotoGroupCfg> pool = new ArrayList<>();
        int totalWeight = 0;
        for (GameTables.PhotoGroupCfg pg : tables.photoGroupsByGroup.getOrDefault(gid, Compat.listOf())) {
            if (pg.stage() > maxStage) continue;
            boolean unowned = save.getCounterMap("travel_photos", String.valueOf(pg.photoId()), 0) == 0;
            int baseW = unowned && pg.firstWeight() > 0 ? pg.firstWeight() * 3 : Math.max(1, pg.weight());
            int w = Math.max(1, (unowned && unknownPhotoPct > 0)
                    ? (int) Math.round(baseW * (100.0 + unknownPhotoPct) / 100.0) : baseW);
            pool.add(pg);
            totalWeight += w;
        }
        if (pool.isEmpty() || totalWeight <= 0) return 0;
        int roll = ThreadLocalRandom.current().nextInt(totalWeight);
        int acc = 0;
        for (GameTables.PhotoGroupCfg pg : pool) {
            boolean unowned = save.getCounterMap("travel_photos", String.valueOf(pg.photoId()), 0) == 0;
            int baseW = unowned && pg.firstWeight() > 0 ? pg.firstWeight() * 3 : Math.max(1, pg.weight());
            int w = Math.max(1, (unowned && unknownPhotoPct > 0)
                    ? (int) Math.round(baseW * (100.0 + unknownPhotoPct) / 100.0) : baseW);
            acc += w;
            if (roll < acc) return pg.photoId();
        }
        return pool.get(0).photoId();
    }

    private boolean advanceDailyQuestByType(LocalSave save, int dqType, int delta) {
        boolean changed = false;
        for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
            if (dq.type() != dqType) continue;
            String qk = String.valueOf(dq.id());
            int cur = save.getCounterMap("daily_quest_progress", qk, 0);
            if (cur < dq.targetValue()) {
                int next = Math.min(dq.targetValue(), cur + Math.max(1, delta));
                if (next != cur) {
                    save.setCounterMap("daily_quest_progress", qk, next);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private GameTables.DanceTeacherCfg findDanceTeacher(int teacherId) {
        for (GameTables.DanceTeacherCfg t : tables.danceTeachers) {
            if (t.id() == teacherId) return t;
        }
        return null;
    }

    private ProtoWire.Writer buildDanceTeacherMsg(LocalSave save, GameTables.DanceTeacherCfg t) {
        long masterUid = save.getMasterNekoUid();
        int nekoType = (int) (masterUid / 1000L);
        GameTables.DanceStudyTimeCfg stCfg = tables.danceStudyTimes.get(nekoType);
        int baseStudySec = (stCfg != null && stCfg.baseTimeSec() > 0) ? stCfg.baseTimeSec() : t.periodSec();
        int studySec = Math.max(60, (int) Math.round(baseStudySec / builders.computeDanceBonus(save).timeFactor()));
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, t.id())
                .writeInt(2, t.level())
                .writeInt(3, studySec)
                .writeInt(4, t.assetType())
                .writeInt(5, t.assetValue());
        List<GameTables.WeightedId> pool = !t.courses1().isEmpty() ? t.courses1()
                : (!t.courses2().isEmpty() ? t.courses2() : t.courses3());
        if (!pool.isEmpty()) {
            int limit = Math.min(3, pool.size());
            for (int i = 0; i < limit; i++) {
                w.writeMsg(6, ProtoWire.writer().writeInt(1, pool.get(i).id()));
            }
        } else if (!tables.allDanceCourseIds.isEmpty()) {
            int cCount = Math.min(3, tables.allDanceCourseIds.size());
            for (int i = 0; i < cCount; i++) {
                int cid = tables.allDanceCourseIds.get((t.id() + i) % tables.allDanceCourseIds.size());
                w.writeMsg(6, ProtoWire.writer().writeInt(1, cid));
            }
        }
        w.writeInt(7, t.teacherType());
        return w;
    }

    private void writeDanceTeachers(LocalSave save, ProtoWire.Writer rsp, int fieldNum, int refreshSeed) {
        if (tables.danceTeachers.isEmpty()) return;
        List<GameTables.DanceTeacherCfg> basePool = new ArrayList<>();
        List<GameTables.DanceTeacherCfg> actPool = new ArrayList<>();
        for (GameTables.DanceTeacherCfg t : tables.danceTeachers) {
            if (t.teacherType() == 2) {
                actPool.add(t);
            } else {
                basePool.add(t);
            }
        }
        writeDanceTeacherGroup(save, rsp, fieldNum, basePool, refreshSeed);
        writeDanceTeacherGroup(save, rsp, fieldNum, actPool, refreshSeed);
    }

    private void writeDanceTeacherGroup(LocalSave save, ProtoWire.Writer rsp, int fieldNum,
                                        List<GameTables.DanceTeacherCfg> pool, int refreshSeed) {
        if (pool.isEmpty()) return;
        LinkedHashSet<Integer> emittedIds = new LinkedHashSet<>();
        for (int lv = 1; lv <= 3; lv++) {
            List<GameTables.DanceTeacherCfg> byLv = new ArrayList<>();
            for (GameTables.DanceTeacherCfg t : pool) {
                if (t.level() == lv) byLv.add(t);
            }
            if (!byLv.isEmpty()) {
                GameTables.DanceTeacherCfg picked = byLv.get(Math.floorMod(refreshSeed + lv - 1, byLv.size()));
                if (emittedIds.add(picked.id())) {
                    rsp.writeMsg(fieldNum, buildDanceTeacherMsg(save, picked));
                }
            }
        }
        for (int i = 0; i < pool.size() && emittedIds.size() < 3; i++) {
            GameTables.DanceTeacherCfg t = pool.get(Math.floorMod(refreshSeed * 3 + i, pool.size()));
            if (emittedIds.add(t.id())) {
                rsp.writeMsg(fieldNum, buildDanceTeacherMsg(save, t));
            }
        }
    }

    // ==================== 原表驱动核心与新协议实现 ====================

    private GameTables.AlchemyRecipeCfg findAlchemyRecipe(int idOrFormulaId) {
        GameTables.AlchemyRecipeCfg cfg = tables.alchemyRecipes.get(idOrFormulaId);
        if (cfg != null) return cfg;
        return tables.alchemyByFormulaId.get(idOrFormulaId);
    }

    private long resolveFastHatchCost(long remainSec) {
        if (remainSec <= 0L) return 0L;
        for (GameTables.FastHatchCfg cfg : tables.fastHatchCosts) {
            if (remainSec >= cfg.minSec() && (cfg.maxSec() <= 0 || remainSec <= cfg.maxSec())) {
                return Math.max(0L, cfg.expend());
            }
        }
        return tables.fastHatchCosts.isEmpty() ? 0L : Math.max(0L, tables.fastHatchCosts.get(tables.fastHatchCosts.size() - 1).expend());
    }

    private byte[] hatchCattery(LocalSave save, int catteryId, boolean quick, long now) {
        String slot = String.valueOf(catteryId);
        int state = save.getCounterMap("cattery_state", slot, 0);
        if (state != 2 && state != 3) {
            System.err.printf("[CATTERY] Cannot hatch slot %d in state %d%n", catteryId, state);
            return null;
        }
        long endTime = save.getLongCounterMap("cattery_end_time", slot, 0L);
        if (endTime > now) {
            long cost = quick ? resolveFastHatchCost(endTime - now) : 0;
            if (!quick || save.getAsset(2) < cost) {
                System.err.printf("[CATTERY] Slot %d has not completed incubation%n", catteryId);
                return null;
            }
            save.addAssetDelta(2, -cost);
        }

        int catType = save.getCounterMap("cattery_type", slot, tables.starterCatBreedId);
        int breed = save.getCatteryBreed(slot);
        int rewardType = save.getCounterMap("cattery_rw_type", slot, 14);
        int rewardId = save.getCounterMap("cattery_rw_id", slot, catType);
        int rewardCount = save.getCounterMap("cattery_rw_cnt", slot, 1);
        save.setCounterMap("cattery_state", slot, 0); // CS_IDLE
        save.removeCounterMapKey("cattery_breed", slot);
        save.removeCounterMapKey("cattery_end_time", slot);
        save.removeCounterMapKey("cattery_duration", slot);
        save.removeCounterMapKey("cattery_rw_type", slot);
        save.removeCounterMapKey("cattery_rw_id", slot);
        save.removeCounterMapKey("cattery_rw_cnt", slot);

        ProtoWire.Writer response = ProtoWire.writer()
                .writeBytes(2, builders.buildCattery(catteryId, 0, 0, 0, 0)).writeInt(4, breed);
        if (rewardType == 14) {
            int nekoId = rewardId > 0 ? rewardId : catType;
            boolean alreadyOwned = save.getUnlockedNekoTypeIds().contains(nekoId);
            save.addUniqueInt("unlocked_nekos", nekoId);
            response.writeBytes(1, builders.buildPlayerNekomm(save, nekoId));
            if (alreadyOwned) {
                GameTables.NekoBasicCfg neko = tables.nekoBasics.get(nekoId);
                int pieceId = neko != null && neko.pieceId() > 0 ? neko.pieceId() : 100301;
                int pieces = neko != null && neko.pieceCount() > 0 ? neko.pieceCount() : 10;
                grantReward(save, response, 3, 25, pieceId, pieces);
            }
        } else {
            grantReward(save, response, 3, rewardType, rewardId, Math.max(1, rewardCount));
        }
        save.put("cattery_hatch_count", save.getInt("cattery_hatch_count", 0) + 1L);
        System.out.printf("[CATTERY] Hatched slot %d breed=%d reward=%d:%d%n", catteryId, breed, rewardType, rewardId);
        return response.toByteArray();
    }

    private Map<Integer, Integer> startCatteryFeeding(LocalSave save, int catteryId, List<byte[]> props, long now) {
        String slot = String.valueOf(catteryId);
        int state = save.getCounterMap("cattery_state", slot, 0);
        if (state != 0 && state != 1) return rejectCatteryFeed(catteryId, "slot state " + state);
        if (state == 0 && catteryId > 0 && !save.isFullTest() && !builders.isCatterySlotUnlockedByTreasure(save, catteryId)) {
            return rejectCatteryFeed(catteryId, "cattery slot " + catteryId + " locked");
        }

        Map<Integer, Long> suppliedFoodCounts = new LinkedHashMap<>();
        for (byte[] raw : props) {
            ProtoWire.DecodedFields prop = ProtoWire.decode(raw);
            int id = prop.getInt(2, prop.getInt(1, 0));
            int count = prop.getInt(3, 0);
            if (id <= 0 || count <= 0) {
                return rejectCatteryFeed(catteryId, "invalid food " + id);
            }
            suppliedFoodCounts.merge(id, (long) count, Long::sum);
        }
        if (suppliedFoodCounts.isEmpty()) return rejectCatteryFeed(catteryId, "no food supplied");

        GameTables.CatBasicCfg cat;
        if (state == 1) { // CS_UNHATCHED: the slot's cat determines the recipe and jackpot.
            int breed = save.getCatteryBreed(slot);
            cat = tables.catBasics.get(breed);
            if (cat == null || !tables.jackpotsById.containsKey(cat.jackpotId())) {
                return rejectCatteryFeed(catteryId, "missing recipe or jackpot for breed " + breed);
            }
            Map<Integer, Long> requiredFoodCounts = new LinkedHashMap<>();
            for (GameTables.CostItem food : cat.foods()) {
                requiredFoodCounts.merge(food.param(), (long) food.count(), Long::sum);
            }
            if (!suppliedFoodCounts.equals(requiredFoodCounts)) {
                return rejectCatteryFeed(catteryId, "food does not match recipe for breed " + breed);
            }
        } else {
            for (int id : suppliedFoodCounts.keySet()) {
                GameTables.PropCfg cfg = tables.propConfigs.get(id);
                if (!save.isFullTest() && !tables.feedPropHatchSeconds.containsKey(id)
                        && !tables.catByPropId.containsKey(id) && (cfg == null || cfg.propType() != 16)) {
                    return rejectCatteryFeed(catteryId, "invalid food " + id);
                }
            }
            cat = matchCatBasicByFoods(suppliedFoodCounts);
        }

        Map<Integer, Integer> foods = new LinkedHashMap<>();
        for (Map.Entry<Integer, Long> food : suppliedFoodCounts.entrySet()) {
            if (food.getValue() > Integer.MAX_VALUE) return rejectCatteryFeed(catteryId, "food count overflow for " + food.getKey());
            foods.put(food.getKey(), food.getValue().intValue());
        }
        int breed = cat != null ? cat.id() : 101;
        int baseDuration = cat != null ? cat.hatchTimeSec() : 14400;
        int reduceSec = Math.max(0, builders.sumOwnedTreasureEffect(save, 11)); // TET_CAT_HATCH_SPEED = 11
        int duration = Math.max(60, baseDuration - reduceSec);
        int[] reward = rollJackpotReward(cat != null ? cat.jackpotId() : 101);
        int pity = save.getCounterMap("cattery_feed_pity", "global", 0);
        if (state == 0 && ++pity >= tables.commonInt("HATCH_LOTTERY_GENERAL_POOL_ROUTINE_NUM", 10)) {
            List<Integer> owned = save.getUnlockedNekoTypeIds();
            for (int id : tables.playableNekoTypeIds) {
                if (!owned.contains(id)) {
                    reward = new int[]{14, id, 1};
                    pity = 0;
                    break;
                }
            }
        }
        Map<Integer, Integer> remaining = save.startCatteryHatch(slot, foods, defaultPropCount(save), breed, duration,
                now + duration, new GameTables.CostItem(reward[0], reward[1], reward[2]), pity);
        if (remaining.isEmpty()) {
            return rejectCatteryFeed(catteryId, "insufficient food");
        }
        System.out.printf("[CATTERY] Fed slot %d breed=%d duration=%ds%n", catteryId, breed, duration);
        return remaining;
    }

    private static Map<Integer, Integer> rejectCatteryFeed(int slot, String reason) {
        System.err.printf("[CATTERY] Cannot feed slot %d: %s%n", slot, reason);
        return Compat.mapOf();
    }

    private GameTables.CatBasicCfg matchCatBasicByFoods(Map<Integer, Long> fedCounts) {
        for (int id : fedCounts.keySet()) {
            GameTables.CatBasicCfg cat = tables.catByPropId.get(id);
            if (cat != null) return cat;
        }
        for (GameTables.CatBasicCfg cfg : tables.catBasics.values()) {
            if (cfg.foods().isEmpty()) continue;
            Map<Integer, Long> required = new LinkedHashMap<>();
            for (GameTables.CostItem f : cfg.foods()) required.merge(f.param(), (long) f.count(), Long::sum);
            if (fedCounts.equals(required)) return cfg;
        }
        GameTables.CatBasicCfg best = null;
        int bestScore = -1;
        for (GameTables.CatBasicCfg cfg : tables.catBasics.values()) {
            int matches = 0;
            for (GameTables.CostItem f : cfg.foods()) {
                if (fedCounts.containsKey(f.param())) matches++;
            }
            if (matches > bestScore) {
                bestScore = matches;
                best = cfg;
            }
        }
        return best;
    }

    private int[] rollJackpotReward(int jackpotId) {
        List<GameTables.JackpotEntry> pool = tables.jackpotsById.get(jackpotId);
        if (pool == null || pool.isEmpty()) {
            for (List<GameTables.JackpotEntry> v : tables.jackpotsById.values()) {
                if (!v.isEmpty()) { pool = v; break; }
            }
        }
        if (pool == null || pool.isEmpty()) return new int[]{14, LocalSave.STARTER_NEKO_TYPE_ID, 1};
        long sum = 0;
        for (GameTables.JackpotEntry e : pool) {
            if (e.basicWeight() > 0) sum += e.basicWeight();
        }
        GameTables.JackpotEntry chosen = null;
        if (sum > 0) {
            long pick = ThreadLocalRandom.current().nextLong(sum);
            long cur = 0;
            for (GameTables.JackpotEntry e : pool) {
                if (e.basicWeight() <= 0) continue;
                cur += e.basicWeight();
                if (pick < cur) { chosen = e; break; }
            }
        }
        if (chosen == null) chosen = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        int wNeko = Math.max(0, chosen.nkWeight());
        int wFash = Math.max(0, chosen.fashionsWeight());
        int wChip = Math.max(0, chosen.chipsWeight());
        int tot = wNeko + wFash + wChip;
        if (tot > 0) {
            int p = ThreadLocalRandom.current().nextInt(tot);
            if (p < wNeko && chosen.nekoId() > 0) {
                return new int[]{14, chosen.nekoId(), 1};
            }
            if (p < wNeko + wFash && !chosen.fashionsStr().isEmpty()) {
                int[] tr = parseTripletPick(chosen.fashionsStr());
                if (tr != null) return new int[]{18, tr[0], Math.max(1, tr[1])};
            }
            if (!chosen.chipsStr().isEmpty()) {
                int[] tr = parseTripletPick(chosen.chipsStr());
                if (tr != null) return new int[]{3, tr[0], Math.max(1, tr[1])};
            }
        }
        if (chosen.nekoId() > 0) return new int[]{14, chosen.nekoId(), 1};
        if (!chosen.fashionsStr().isEmpty()) {
            int[] tr = parseTripletPick(chosen.fashionsStr());
            if (tr != null) return new int[]{18, tr[0], Math.max(1, tr[1])};
        }
        if (!chosen.chipsStr().isEmpty()) {
            int[] tr = parseTripletPick(chosen.chipsStr());
            if (tr != null) return new int[]{3, tr[0], Math.max(1, tr[1])};
        }
        return new int[]{14, LocalSave.STARTER_NEKO_TYPE_ID, 1};
    }

    private int[] parseTripletPick(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        List<int[]> list = new ArrayList<>();
        long sum = 0;
        for (String seg : raw.split(";")) {
            String t = seg.trim();
            if (t.isEmpty()) continue;
            String[] p = t.split(",");
            if (p.length >= 2) {
                try {
                    int id = Integer.parseInt(p[0].trim());
                    int cnt = Integer.parseInt(p[1].trim());
                    int w = p.length >= 3 ? Integer.parseInt(p[2].trim()) : 100;
                    if (id > 0 && w > 0) {
                        list.add(new int[]{id, cnt, w});
                        sum += w;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        if (list.isEmpty() || sum <= 0) return list.isEmpty() ? null : list.get(0);
        long pick = ThreadLocalRandom.current().nextLong(sum);
        long cur = 0;
        for (int[] e : list) {
            cur += e[2];
            if (pick < cur) return e;
        }
        return list.get(0);
    }

    private int resolveGashaponDropGroup(GameTables.GashaponMachineCfg mcfg, int times) {
        if (mcfg == null) return 100001;
        List<GameTables.GashaponLevelCfg> lvs = tables.gashaponLevelByPool.get(mcfg.id());
        if (lvs != null && !lvs.isEmpty()) {
            GameTables.GashaponLevelCfg lv = lvs.get(0);
            int g = times == 10 ? lv.tenAwardGroup() : lv.singleAwardGroup();
            if (g > 0) return g;
        }
        int g = times == 10 ? mcfg.awardGroup10() : mcfg.awardGroup1();
        return g > 0 ? g : 100001;
    }

    private int[] rollHatchLotterySingle(int dropGroup, boolean floorGuaranteed) {
        List<GameTables.CostItem> drops = tables.rollDropPackage(dropGroup);
        for (GameTables.CostItem d : drops) {
            if (d.type() == 4) {
                GameTables.CatBasicCfg ccfg = tables.catBasics.get(d.param());
                if (ccfg != null && ccfg.jackpotId() > 0) {
                    return rollJackpotReward(ccfg.jackpotId());
                }
            }
            if (d.type() > 0 && d.count() > 0) {
                return new int[]{d.type(), d.param(), d.count()};
            }
        }
        if (floorGuaranteed && !tables.playableNekoTypeIds.isEmpty()) {
            int nid = tables.playableNekoTypeIds.get(ThreadLocalRandom.current().nextInt(tables.playableNekoTypeIds.size()));
            return new int[]{14, nid, 1};
        }
        return rollJackpotReward(floorGuaranteed ? 201 : 101);
    }

    private GameTables.NekoActionAppearCfg pickActionAppear(int nekoId, int favor) {
        List<GameTables.NekoActionAppearCfg> pool = new ArrayList<>();
        long sum = 0;
        for (GameTables.NekoActionAppearCfg a : tables.actionAppears.values()) {
            if (a.roleId() != 0 && a.roleId() != nekoId) continue;
            if (favor < a.minFavor() || (a.maxFavor() > 0 && favor > a.maxFavor())) continue;
            if (a.weight() <= 0) continue;
            pool.add(a);
            sum += a.weight();
        }
        if (pool.isEmpty() || sum <= 0) return null;
        long pick = ThreadLocalRandom.current().nextLong(sum);
        long cur = 0;
        for (GameTables.NekoActionAppearCfg a : pool) {
            cur += a.weight();
            if (pick < cur) return a;
        }
        return pool.get(0);
    }

    private List<Integer> pickWeightedDistinct(List<GameTables.ShopEventOptionCfg> pool, int count) {
        List<GameTables.ShopEventOptionCfg> rem = new ArrayList<>(pool);
        List<Integer> out = new ArrayList<>();
        for (int k = 0; k < count && !rem.isEmpty(); k++) {
            long sum = 0;
            for (GameTables.ShopEventOptionCfg o : rem) sum += Math.max(0, o.weight());
            int pickIdx = 0;
            if (sum > 0) {
                long r = ThreadLocalRandom.current().nextLong(sum), cur = 0;
                for (int i = 0; i < rem.size(); i++) {
                    cur += Math.max(0, rem.get(i).weight());
                    if (r < cur) { pickIdx = i; break; }
                }
            }
            out.add(rem.remove(pickIdx).id());
        }
        return out;
    }

    private void handleUseSpec(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int worshipType = f.getInt(2, 0); // 0=特产供奉, 1=碎片供奉
        int defaultCnt = defaultPropCount(save);
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        List<int[]> items = new ArrayList<>();
        Set<Integer> specIds = new HashSet<>();
        boolean enough = true;
        for (byte[] rawProp : f.getBytesList(1)) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(rawProp);
            int pid = pf.getInt(2, pf.getInt(1, 0));
            int cnt = Math.max(1, pf.getInt(3, 1));
            if (pid > 0) {
                if (save.getPropCount(pid, defaultCnt) < cnt) { enough = false; break; }
                items.add(new int[]{pid, cnt});
                specIds.add(pid);
            }
        }
        if (!enough || items.isEmpty()) {
            sendPacket(out, 3082, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
            return;
        }
        for (int[] it : items) save.consumeProp(it[0], it[1], defaultCnt);
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
        if (worshipType == 0) {
            GameTables.SpecGroupCfg matchedGroup = null;
            for (GameTables.SpecGroupCfg g : tables.specGroups) {
                if (!g.specIds().isEmpty() && specIds.containsAll(g.specIds())) {
                    if (matchedGroup == null || g.weightValue() > matchedGroup.weightValue()) matchedGroup = g;
                }
            }
            int jpId = matchedGroup != null ? matchedGroup.jackpotId() : 601;
            List<GameTables.SpecJackpotWeightCfg> pool = tables.specJackpots.get(jpId);
            if (pool == null || pool.isEmpty()) {
                pool = new ArrayList<>();
                for (List<GameTables.SpecJackpotWeightCfg> l : tables.specJackpots.values()) pool.addAll(l);
            }
            GameTables.SpecJackpotWeightCfg chosen = pickWeightedJackpot(pool);
            if (chosen != null) {
                for (GameTables.CostItem d : tables.rollDropPackage(chosen.packId())) {
                    grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                }
            }
        } else {
            int rolls = 0;
            for (int[] it : items) rolls += it[1];
            rolls = Math.min(50, Math.max(1, rolls));
            for (int r = 0; r < rolls; r++) {
                GameTables.SpecJackpotWeightCfg chosen = pickWeightedJackpot(tables.chipWorshipAwards);
                if (chosen != null) {
                    for (GameTables.CostItem d : tables.rollDropPackage(chosen.packId())) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
            }
        }
        Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
        boolean eChg = updateEntrustProgress(save, 12, 0, 1);
        syncCurrentEntrustProgress(save);
        boolean dqChg = advanceDailyQuestByType(save, 32, 1); // DQT_CHIPWORSHIP
        if (eChg || dqChg || !changedProps.isEmpty()) {
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                    false, false, true, false, dqChg, false), 0);
        }
        sendPacket(out, 3082, rsp.toByteArray(), seqId);
    }

    private GameTables.SpecJackpotWeightCfg pickWeightedJackpot(List<GameTables.SpecJackpotWeightCfg> pool) {
        if (pool == null || pool.isEmpty()) return null;
        long sum = 0;
        for (GameTables.SpecJackpotWeightCfg w : pool) sum += Math.max(0, w.basicWeight());
        if (sum <= 0) return pool.get(0);
        long pick = ThreadLocalRandom.current().nextLong(sum), cur = 0;
        for (GameTables.SpecJackpotWeightCfg w : pool) {
            cur += Math.max(0, w.basicWeight());
            if (pick < cur) return w;
        }
        return pool.get(0);
    }

    private void handleTransformCommPiece(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        List<int[]> conversions = new ArrayList<>();
        Map<Integer, Integer> needComm = new LinkedHashMap<>();
        int defaultCnt = defaultPropCount(save);
        boolean valid = true;
        for (byte[] raw : f.getBytesList(1)) {
            ProtoWire.DecodedFields rf = ProtoWire.decode(raw);
            int targetPropId = rf.getInt(3, 0);
            int times = Math.max(1, rf.getInt(4, 1));
            GameTables.CommFashionPieceCfg cfg = tables.commFashionPieces.get(targetPropId);
            if (cfg == null || cfg.commPropId() <= 0 || cfg.reduceCnt() <= 0 || cfg.incrCnt() <= 0) {
                valid = false;
                break;
            }
            needComm.merge(cfg.commPropId(), cfg.reduceCnt() * times, Integer::sum);
            conversions.add(new int[]{targetPropId, cfg.incrCnt() * times});
        }
        if (valid) {
            for (Map.Entry<Integer, Integer> e : needComm.entrySet()) {
                if (save.getPropCount(e.getKey(), defaultCnt) < e.getValue()) { valid = false; break; }
            }
        }
        if (!valid || conversions.isEmpty()) {
            sendPacket(out, 4260, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        for (Map.Entry<Integer, Integer> e : needComm.entrySet()) {
            save.consumeProp(e.getKey(), e.getValue(), defaultCnt);
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (int[] c : conversions) {
            grantReward(save, rsp, 2, 3, c[0], c[1]);
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
        sendPacket(out, 4260, rsp.toByteArray(), seqId);
    }

    private void handleFetterTransfer(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int propId = f.getInt(1, 0);
        int propCount = Math.max(0, f.getInt(2, 0));
        GameTables.FetterTransferCfg cfg = tables.fetterTransfers.get(propId);
        int defaultCnt = defaultPropCount(save);
        if (cfg == null || cfg.propCount() <= 0 || propCount < cfg.propCount()
                || save.getPropCount(propId, defaultCnt) < propCount) {
            sendPacket(out, 4332, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        int batches = propCount / cfg.propCount();
        int consume = batches * cfg.propCount();
        int gain = batches * cfg.transCount();
        save.consumeProp(propId, consume, defaultCnt);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        grantReward(save, rsp, 2, 3, cfg.transId(), gain);
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
        sendPacket(out, 4332, rsp.toByteArray(), seqId);
    }

    private void handleSpecialEvent(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now, int seqId) throws IOException {
        int eventId = f.getInt(1, 0);
        GameTables.SpecialEventCfg seCfg = tables.specialEvents.get(eventId);
        List<GameTables.SpecialEventRewardCfg> rws = tables.specialEventRewards.get(eventId);
        if (seCfg == null || rws == null || rws.isEmpty()) {
            sendPacket(out, 3820, ProtoWire.writer().writeInt(1, 1).writeInt(2, eventId).writeInt(3, 0).toByteArray(), seqId);
            return;
        }
        String sk = String.valueOf(eventId);
        int used = save.getCounterMap("special_event_counts", sk, 0);
        if (seCfg.count() > 0 && used >= seCfg.count()) {
            sendPacket(out, 3820, ProtoWire.writer().writeInt(1, 1).writeInt(2, eventId).writeInt(3, 0).toByteArray(), seqId);
            return;
        }
        long sum = 0;
        for (GameTables.SpecialEventRewardCfg r : rws) sum += Math.max(0, r.weight());
        GameTables.SpecialEventRewardCfg chosen = rws.get(0);
        if (sum > 0) {
            long pick = ThreadLocalRandom.current().nextLong(sum), cur = 0;
            for (GameTables.SpecialEventRewardCfg r : rws) {
                cur += Math.max(0, r.weight());
                if (pick < cur) { chosen = r; break; }
            }
        }
        save.setCounterMap("special_event_counts", sk, used + 1);
        if (chosen.effectType() >= 0 && chosen.effectType() <= 4) {
            int pct = Math.min(100, Math.max(0, chosen.param1()));
            for (int cid = 0; cid < 4; cid++) {
                String ck = String.valueOf(cid);
                if (save.getCounterMap("cattery_state", ck, 0) == 2) {
                    long endT = save.getLongCounterMap("cattery_end_time", ck, 0L);
                    if (endT > now) {
                        long newRem = (chosen.effectType() == 3 || chosen.effectType() == 4) ? 0L : ((endT - now) * (100L - pct)) / 100L;
                        save.setLongCounterMap("cattery_end_time", ck, now + newRem);
                    }
                    if (chosen.effectType() == 0 || chosen.effectType() == 2 || chosen.effectType() == 3) break;
                }
            }
        }
        sendPacket(out, 3820, ProtoWire.writer().writeInt(1, 0).writeInt(2, eventId).writeInt(3, chosen.id()).toByteArray(), seqId);
    }

    private long computePvePatchScore(GameTables.PveLevelCfg pcfg, long lastFailTs, long now) {
        if (pcfg == null || lastFailTs <= 0L || now <= lastFailTs) return 0L;
        long elapsed = now - lastFailTs;
        long bonus = 0L;
        for (int i = 0; i < 3; i++) {
            int t = pcfg.patchTimes()[i];
            int s = pcfg.patchScores()[i];
            if (t <= 0) continue;
            if (elapsed >= t) {
                elapsed -= t;
                bonus += s;
            } else {
                break;
            }
        }
        return bonus;
    }

    private List<Integer> evaluatePveConditions(LocalSave save, GameTables.PveLevelCfg pcfg,
                                                List<Integer> nekos, Map<Integer, List<Integer>> reqFashions,
                                                long totalScore, long sumAct, long sumNeko,
                                                long sumFashion, long sumEval) {
        List<Integer> passed = new ArrayList<>();
        if (pcfg == null) return Compat.listOf(1);
        for (int i = 0; i < pcfg.conditions().size(); i++) {
            GameTables.PveConditionCfg c = pcfg.conditions().get(i);
            if (c.type() <= 0) continue;
            boolean ok = switch (c.type()) {
                case 1 -> totalScore >= c.param1();
                case 2 -> nekos.size() >= c.param1();
                case 3 -> checkPveStarCond(save, nekos, c.param1(), c.param2());
                case 4 -> checkPveRouteCond(save, nekos, c.param1(), c.param2());
                case 5 -> checkPveTagCond(save, nekos, reqFashions, c.param1(), c.param2());
                case 6 -> sumAct >= c.param1();
                case 7 -> sumNeko >= c.param1();
                case 8 -> sumFashion >= c.param1();
                case 9 -> sumEval >= c.param1();
                default -> true;
            };
            if (ok) passed.add(i + 1);
        }
        return passed;
    }

    private boolean isPvePassed(GameTables.PveLevelCfg pcfg, List<Integer> passedConds, long totalScore) {
        if (pcfg == null || pcfg.conditions().isEmpty()) return totalScore > 0;
        GameTables.PveConditionCfg c1 = pcfg.conditions().get(0);
        if (c1.type() <= 0) return totalScore > 0;
        return passedConds.contains(1);
    }

    private boolean checkPveStarCond(LocalSave save, List<Integer> nekos, int targetNeko, int minStar) {
        int defStar = save.isFullTest() ? 5 : 1;
        if (targetNeko == 0) {
            for (int nid : nekos) {
                int st = save.getCounterMap("neko_star", String.valueOf((long) nid * 1000L + 1L), defStar);
                if (st < minStar) return false;
            }
            return !nekos.isEmpty();
        }
        if (!nekos.contains(targetNeko)) return false;
        return save.getCounterMap("neko_star", String.valueOf((long) targetNeko * 1000L + 1L), defStar) >= minStar;
    }

    private boolean checkPveRouteCond(LocalSave save, List<Integer> nekos, int targetNeko, int minRoutes) {
        if (targetNeko == 0) {
            for (int nid : nekos) {
                if (save.getIntList("neko_routes_" + nid, Compat.listOf()).size() < minRoutes) return false;
            }
            return !nekos.isEmpty();
        }
        return nekos.contains(targetNeko) && save.getIntList("neko_routes_" + targetNeko, Compat.listOf()).size() >= minRoutes;
    }

    private boolean checkPveTagCond(LocalSave save, List<Integer> nekos, Map<Integer, List<Integer>> reqFashions,
                                    int tagId, int minVal) {
        long sum = 0L;
        for (int nid : nekos) {
            List<Integer> fids = (reqFashions != null && reqFashions.containsKey(nid))
                    ? reqFashions.get(nid) : save.getWearingFashions(nid, 2);
            for (int fid : fids) {
                sum += tables.fashionTagScores.getOrDefault(fid, Compat.mapOf()).getOrDefault(tagId, 0);
            }
        }
        return sum >= minVal;
    }

    private void grantPveRewards(LocalSave save, ProtoWire.Writer rsp, int fieldNum,
                                 GameTables.PveLevelCfg pcfg, boolean firstClear) {
        if (!pcfg.hangonRewards().isEmpty()) {
            for (GameTables.CostItem hr : pcfg.hangonRewards()) {
                grantReward(save, rsp, fieldNum, hr.type(), hr.param(), hr.count());
            }
        } else if (pcfg.sweepDropId() > 0) {
            for (GameTables.CostItem d : tables.rollDropPackage(pcfg.sweepDropId())) {
                grantReward(save, rsp, fieldNum, d.type(), d.param(), d.count());
            }
        }
        if (firstClear) {
            for (GameTables.CostItem fr : pcfg.firstRewards()) {
                grantReward(save, rsp, fieldNum, fr.type(), fr.param(), fr.count());
            }
        }
    }

    private void handlePveThrowProps(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int propId = f.getInt(1, 0);
        int propCount = Math.max(1, f.getInt(2, 1));
        GameTables.DarragePropCfg dcfg = tables.darrageProps.get(propId);
        if (dcfg == null) {
            sendPacket(out, 3362, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        if (dcfg.costType() > 0 && dcfg.costValue() > 0) {
            if (!consumeCosts(save, Compat.listOf(new GameTables.CostItem(dcfg.costType(), dcfg.costType(), dcfg.costValue() * propCount)))) {
                sendPacket(out, 3362, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                return;
            }
        }
        long addScore = (long) dcfg.addScore() * propCount;
        long total = save.getLong("pve_cur_score", 0L) + addScore;
        save.put("pve_cur_score", total);

        int levelId = save.getInt("pve_cur_level", tables.allPveLevelIds.get(0));
        GameTables.PveLevelCfg pcfg = tables.pveLevels.get(levelId);
        int nCnt = Math.max(1, save.getInt("pve_cur_neko_count", 1));
        List<Integer> dummyNekos = new ArrayList<>(nCnt);
        for (int i = 0; i < nCnt; i++) dummyNekos.add(save.getLeadNekoTypeId());
        List<Integer> passedConds = evaluatePveConditions(save, pcfg, dummyNekos, null, total,
                save.getLong("pve_cur_act_score", 0L), save.getLong("pve_cur_neko_score", 0L),
                save.getLong("pve_cur_fashion_score", 0L), save.getLong("pve_cur_eval_score", 0L));
        boolean passed = isPvePassed(pcfg, passedConds, total);
        long lastFailTs = passed ? 0L : save.getLong("pve_last_fail_time_" + levelId, System.currentTimeMillis() / 1000L);
        save.put("pve_last_fail_time_" + levelId, lastFailTs);

        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, passed ? 1 : 0);
        for (int c : passedConds) rsp.writeInt(3, c);
        if (passed && levelId > 0) {
            List<Integer> passedBefore = save.getIntList("pve_passed_ids", Compat.listOf());
            boolean newlyPassed = !passedBefore.contains(levelId);
            if (newlyPassed && pcfg != null) {
                grantPveRewards(save, rsp, 4, pcfg, true);
                save.addUniqueInt("pve_passed_ids", levelId);
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                if (levelId == passingId) {
                    int idx = tables.allPveLevelIds.indexOf(levelId);
                    if (idx >= 0 && idx + 1 < tables.allPveLevelIds.size()) {
                        save.put("pve_passing_id", (long) tables.allPveLevelIds.get(idx + 1));
                    }
                }
                advanceEntrustByType(out, save, 3, levelId, 1);
            }
        }
        rsp.writeInt(5, lastFailTs).writeInt(6, addScore).writeInt(7, total).writeInt(8, propId).writeInt(9, propCount);
        sendPacket(out, 3362, rsp.toByteArray(), seqId);
    }

    private void handleArPhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long defaultUid = save.getMasterNekoUid();
        long uid = f.getLong(1, defaultUid);
        if (uid <= 0) uid = defaultUid;
        int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
        if (!isNekoOwned(save, typeId)) {
            sendPacket(out, 3046, ProtoWire.writer().writeInt(1, 1).writeInt(2, uid).toByteArray(), seqId);
            return;
        }
        int maxAr = Math.max(1, tables.commonInt("ARPHOTO_REWARD_NUM", 5));
        int maxGold = Math.max(1, tables.commonInt("ARPHOTO_GOLDCOIN_NUM", 5));
        int usedAr = save.getCounterMap("ar_photo_daily", "count", 0);
        int usedGold = save.getCounterMap("ar_gold_daily", "count", 0);
        int addFavor = 0;
        if (usedAr < maxAr) {
            int fmin = Math.max(1, tables.commonInt("ARPHOTO_REWARD_MIN", 1));
            int fmax = Math.max(fmin, tables.commonInt("ARPHOTO_REWARD_MAX", 3));
            addFavor = fmin == fmax ? fmin : ThreadLocalRandom.current().nextInt(fmin, fmax + 1);
            usedAr = save.incrementCounterMap("ar_photo_daily", "count", 1, 0);
            save.incrementCounterMap("neko_favor", String.valueOf(uid), addFavor, 0);
        }
        long addCoins = 0;
        if (usedGold < maxGold) {
            // commonConfig 仅定义了每日金币次数 ARPHOTO_GOLDCOIN_NUM=5，未下发单次金币数
            addCoins = 500;
            usedGold = save.incrementCounterMap("ar_gold_daily", "count", 1, 0);
            save.addAssetDelta(1, addCoins);
        }
        int finalFavor = save.getCounterMap("neko_favor", String.valueOf(uid), 0);
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0).writeInt(2, uid).writeInt(3, addFavor)
                .writeInt(4, Math.max(0, maxAr - usedAr));
        if (addCoins > 0) {
            rsp.writeMsg(5, ProtoWire.writer().writeInt(1, 1).writeSint(2, addCoins));
        }
        rsp.writeInt(6, Math.max(0, maxGold - usedGold)).writeInt(7, finalFavor);
        if (advanceDailyQuestByType(save, 21, 1)) { // DQT_VISIT_GET_VR_REWARD
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                    false, false, false, false, true, false), 0);
        }
        sendPacket(out, 3046, rsp.toByteArray(), seqId);
    }

    private void handleAskAllActionGroup(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (Map.Entry<Integer, List<Integer>> e : save.getActionGroupsSnapshot().entrySet()) {
            ProtoWire.Writer gi = ProtoWire.writer().writeInt(1, e.getKey());
            for (int act : e.getValue()) gi.writeInt(2, act);
            rsp.writeMsg(2, gi);
        }
        sendPacket(out, 3172, rsp.toByteArray(), seqId);
    }

    private static int secondsUntilDailyReset() {
        return Math.max(1, 86400 - LocalTime.now().toSecondOfDay());
    }

    private List<Integer> selectSpecialShopItems(int specialShopType) {
        List<GameTables.PreferentShopRule> rules = tables.preferentShopsByType.getOrDefault(specialShopType, Compat.listOf());
        List<Integer> out = new ArrayList<>();
        Set<Integer> seen = new LinkedHashSet<>();
        for (GameTables.PreferentShopRule rule : rules) {
            if (rule.refreshNum() <= 0) continue;
            List<Integer> list = tables.shopItemsByType.getOrDefault(rule.shopId(), Compat.listOf());
            int take = Math.min(rule.refreshNum(), list.size());
            for (int i = 0; i < take && out.size() < 30; i++) {
                if (seen.add(list.get(i))) out.add(list.get(i));
            }
            if (out.size() >= 30) break;
        }
        if (out.isEmpty()) {
            for (GameTables.PreferentShopRule rule : rules) {
                for (int iid : tables.shopItemsByType.getOrDefault(rule.shopId(), Compat.listOf())) {
                    if (seen.add(iid)) out.add(iid);
                    if (out.size() >= 30) break;
                }
                if (out.size() >= 30) break;
            }
        }
        return out;
    }

    private int shopCountdownSec(int shopIdOrType) {
        GameTables.PreferentShopRule rule = tables.preferentShopByShopId.get(shopIdOrType);
        if (rule != null && rule.offshelfHours() > 0) {
            return rule.offshelfHours() * 3600;
        }
        GameTables.ShopScheduleCfg pref = tables.preferentShopSchedules.get(shopIdOrType);
        if (pref != null && pref.refreshIntervalSec() > 0) {
            return pref.refreshIntervalSec();
        }
        return Math.max(60, secondsUntilDailyReset());
    }

    private void handleHearsayInfo(OutputStream out, LocalSave save, int seqId) throws IOException {
        if (tables.hearsays.isEmpty()) {
            sendPacket(out, 3098, ProtoWire.writer().writeInt(3, 0).toByteArray(), seqId);
            return;
        }
        int idx = save.getInt("hearsay_seed", 0) % tables.hearsays.size();
        GameTables.HearSayCfg h = tables.hearsays.get(Math.abs(idx));
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, h.id())
                .writeInt(3, 0)
                .writeInt(4, 1);
        for (int favProp : tables.giftFavorValues.keySet().stream().limit(3).collect(java.util.stream.Collectors.toList())) {
            rsp.writeInt(2, favProp);
        }
        save.put("hearsay_seed", (long) (idx + 1));
        sendPacket(out, 3098, rsp.toByteArray(), seqId);
    }

    private void handleShowLikeDegreeItems(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int hearsayId = tables.hearsays.isEmpty() ? 1 : tables.hearsays.get(0).id();
        int cnt = 0;
        for (Map.Entry<Integer, Integer> e : tables.giftFavorValues.entrySet()) {
            if (cnt++ >= 5) break;
            int likeDegreeId = tables.resolveCompanyLikeDegreeId(e.getValue());
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, likeDegreeId)
                    .writeInt(2, e.getKey())
                    .writeInt(3, hearsayId)
                    .writeInt(4, 1));
        }
        sendPacket(out, 3156, rsp.toByteArray(), seqId);
    }

    private List<GameTables.ArenaCfg> selectArenaGroup(LocalSave save, int seed) {
        int lv = save.getInt("level", 1);
        List<GameTables.ArenaCfg> pool = new ArrayList<>();
        for (GameTables.ArenaCfg a : tables.arenaConfigs.values()) {
            if (save.isFullTest() || lv >= a.unlockLevel()) pool.add(a);
        }
        if (pool.isEmpty()) pool.addAll(tables.arenaConfigs.values());
        List<GameTables.ArenaCfg> out = new ArrayList<>(3);
        if (!pool.isEmpty()) {
            int count = Math.min(3, pool.size());
            for (int i = 0; i < count; i++) {
                out.add(pool.get(Math.floorMod(seed + i, pool.size())));
            }
        }
        return out;
    }

    private void handleAskArenaInfo(OutputStream out, LocalSave save, int seqId) throws IOException {
        int seed = save.getInt("arena_seed", 0);
        int rented = save.getInt("rented_arena_id", 0);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (GameTables.ArenaCfg a : selectArenaGroup(save, seed)) {
            int price = tables.arenaPrices.getOrDefault(a.priceId(), 0);
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, a.arenaId())
                    .writeInt(2, price)
                    .writeInt(3, rented == a.arenaId() ? 1 : 0));
        }
        rsp.writeInt(3, secondsUntilDailyReset())
                .writeInt(4, save.getCounterMap("arena_refresh_daily", "count", 0));
        sendPacket(out, 3154, rsp.toByteArray(), seqId);
    }

    private void handleRefreshArena(OutputStream out, LocalSave save, int seqId) throws IOException {
        int cnt = save.getCounterMap("arena_refresh_daily", "count", 0);
        GameTables.CostItem cost = tables.arenaRefreshCosts.get(cnt + 1);
        if (cost != null && cost.count() > 0 && !consumeCosts(save, Compat.listOf(cost))) {
            sendPacket(out, 3152, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        int nextCnt = save.incrementCounterMap("arena_refresh_daily", "count", 1, 0);
        int seed = save.getInt("arena_seed", 0) + 1;
        save.put("arena_seed", (long) seed);
        int rented = save.getInt("rented_arena_id", 0);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (GameTables.ArenaCfg a : selectArenaGroup(save, seed)) {
            int price = tables.arenaPrices.getOrDefault(a.priceId(), 0);
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, a.arenaId())
                    .writeInt(2, price)
                    .writeInt(3, rented == a.arenaId() ? 1 : 0));
        }
        if (cost != null) {
            rsp.writeInt(3, cost.type()).writeInt(4, save.getAsset(cost.type()));
        }
        rsp.writeInt(5, nextCnt);
        sendPacket(out, 3152, rsp.toByteArray(), seqId);
    }

    private void handleRentArena(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int arenaId = f.getInt(1, 0);
        GameTables.ArenaCfg cfg = tables.arenaConfigs.get(arenaId);
        if (cfg == null && !save.isFullTest()) {
            sendPacket(out, 3704, ProtoWire.writer().writeInt(1, 1).writeInt(2, arenaId).toByteArray(), seqId);
            return;
        }
        int price = cfg != null ? tables.arenaPrices.getOrDefault(cfg.priceId(), 0) : 0;
        if (price > 0 && save.getInt("rented_arena_id", 0) != arenaId && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(1, 1, price)))) {
            sendPacket(out, 3704, ProtoWire.writer().writeInt(1, 1).writeInt(2, arenaId).toByteArray(), seqId);
            return;
        }
        save.put("rented_arena_id", (long) arenaId);
        sendPacket(out, 3704, ProtoWire.writer().writeInt(1, 0).writeInt(2, arenaId).toByteArray(), seqId);
    }

    private void handleAskDanceAction(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int musicId = f.getInt(1, 0);
        int arenaId = f.getInt(3, save.getInt("rented_arena_id", 1));
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, musicId);
        long totalScore = 0L;
        for (byte[] entryBytes : f.getBytesList(2)) {
            ProtoWire.DecodedFields ef = ProtoWire.decode(entryBytes);
            long nkUid = ef.getLong(1, save.getMasterNekoUid());
            int nekoType = (int) (nkUid > 10000 ? nkUid / 1000 : nkUid);
            List<Integer> actIds = ef.getIntList(2);
            if (actIds.isEmpty()) actIds = save.getUnlockedDanceActions(nekoType);
            ProtoWire.Writer info = ProtoWire.writer().writeInt(1, nkUid);
            int[] attrs = builders.getNekoAbilities(save, nekoType);
            int combo = 0;
            for (int aid : actIds) {
                int exp = save.getCounterMap("neko_action_exp", nekoType + "_" + aid, save.isFullTest() ? 100 : 0);
                int actLv = tables.actionLevelForExp(exp);
                combo++;
                totalScore += tables.computeActionScore(aid, exp, attrs);
                info.writeMsg(2, ProtoWire.writer()
                        .writeInt(1, aid)
                        .writeInt(2, 2) // 2=perfect
                        .writeInt(3, combo)
                        .writeInt(4, actLv)
                        .writeInt(5, combo == 1 ? 1 : 0));
            }
            info.writeInt(3, Math.min(actIds.size(), 3)).writeInt(4, 1);
            rsp.writeMsg(2, info);
        }
        save.put("dance_session_score_" + musicId, totalScore);
        save.put("dance_last_music_id", (long) musicId);
        rsp.writeInt(3, 0).writeInt(5, arenaId);
        sendPacket(out, 3160, rsp.toByteArray(), seqId);
    }

    private void handleAskDanceActionScore(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int musicId = f.getInt(1, save.getInt("dance_last_music_id", 1));
        int leadNeko = save.getLeadNekoTypeId();
        long score = save.getLong("dance_session_score_" + musicId, -1L);
        if (score < 0L) {
            score = ProtoWire.decode(builders.buildSingleNekoActions(save, leadNeko)).getLong(2, 0L);
        }
        long prevBest = save.getLong("dance_best_score", 0L);
        if (score > prevBest) save.put("dance_best_score", score);
        int scoreLv = tables.evaluateLevelForScore(score);
        int maxVid = Math.max(1, tables.commonInt("VIDEO_CONTRIBUTE_LIMIT", 5));
        int vidUsed = save.getCounterMap("video_upload_used", "count", 0);
        int itemAddUsed = save.getCounterMap("video_item_add_daily", "count", 0);
        int canUpload = Math.max(0, maxVid + itemAddUsed - vidUsed);
        int recoverSec = canUpload >= maxVid ? -1 : tables.commonInt("VEDIO_CONTRIBUTE_COUNT_CIRCLE_ADD", 480);
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, score)
                .writeInt(3, scoreLv)
                .writeMsg(4, ProtoWire.writer().writeInt(1, (long) leadNeko * 1000L + 1L).writeInt(2, score).writeInt(3, 4).writeInt(4, 4))
                .writeInt(5, canUpload)
                .writeInt(6, itemAddUsed)
                .writeInt(7, recoverSec);
        sendPacket(out, 3162, rsp.toByteArray(), seqId);
    }

    private void handleAskHotDance(OutputStream out, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int beginIdx = f.getInt(2, 0);
        long nkId = f.getLong(3, 0L);
        int endIdx = beginIdx + 2;
        sendPacket(out, 3166, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, nkId)
                .writeInt(3, endIdx)
                .writeInt(4, endIdx + 1)
                .toByteArray(), seqId);
    }

    private void handleAskUnlockDanceActions(OutputStream out, LocalSave save, int seqId) throws IOException {
        int nekoType = save.getLeadNekoTypeId();
        int defExp = save.isFullTest() ? 100 : 0;
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (int aid : save.getUnlockedDanceActions(nekoType)) {
            int exp = save.getCounterMap("neko_action_exp", nekoType + "_" + aid, defExp);
            rsp.writeMsg(2, ProtoWire.writer().writeInt(1, aid).writeInt(2, exp));
        }
        sendPacket(out, 3168, rsp.toByteArray(), seqId);
    }

    private void handleAskDancePlayback(OutputStream out, LocalSave save, int cmdId, int seqId) throws IOException {
        GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
        int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
        int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
        int neko = save.getLeadNekoTypeId();
        ProtoWire.Writer single = ProtoWire.writer().writeInt(1, neko)
                .writeInt(2, save.getLong("arena_last_score", 0L));
        for (int fid : save.getWearingFashions(neko, 2)) single.writeInt(4, fid);
        ProtoWire.Writer vinfo = ProtoWire.writer().writeInt(1, musicId).writeInt(2, arenaId).writeMsg(3, single);
        sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 0).writeMsg(2, vinfo).toByteArray(), seqId);
    }

    private void handleVideoUpload(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        int maxVid = Math.max(1, tables.commonInt("VIDEO_CONTRIBUTE_LIMIT", 5));
        int vidUsed = save.getCounterMap("video_upload_used", "count", 0);
        int itemAddUsed = save.getCounterMap("video_item_add_daily", "count", 0);
        if (vidUsed >= maxVid + itemAddUsed) {
            sendPacket(out, 3174, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        vidUsed = save.incrementCounterMap("video_upload_used", "count", 1, 0);
        int remain = Math.max(0, maxVid + itemAddUsed - vidUsed);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int lastMusicId = save.getInt("dance_last_music_id", 1);
        GameTables.DanceMusicCfg mcfg = tables.danceMusics.get(lastMusicId);
        int musicStar = mcfg != null ? Math.max(1, mcfg.star()) : 1;
        long lastScore = Math.max(save.getLong("dance_session_score_" + lastMusicId, 0L), save.getLong("dance_best_score", 0L));
        int scoreLv = Math.min(80, Math.max(10, tables.evaluateLevelForScore(lastScore) * 10));
        GameTables.VideoUploadAwardCfg award = tables.resolveVideoUploadAward(musicStar, scoreLv);
        if (award != null) {
            int formulaGold = Math.max(award.goldMin(),
                    (int) Math.min(50000L, Math.max(100L, lastScore / Math.max(1, tables.videoUploadFormula.p5()))));
            if (formulaGold > 0) {
                grantReward(save, rsp, 2, 1, 1, formulaGold);
                save.put("video_last_upload_gold", (long) formulaGold);
            }
            for (GameTables.CostItem item : award.items()) {
                grantReward(save, rsp, 2, item.type(), item.param(), item.count());
            }
        }
        rsp.writeInt(3, remain).writeInt(4, itemAddUsed);
        sendPacket(out, 3174, rsp.toByteArray(), seqId);
    }

    private void handleVideoUploadAddCount(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        int itemAddUsed = save.getCounterMap("video_item_add_daily", "count", 0);
        Integer itemId = tables.videoCountRefreshItems.get(itemAddUsed + 1);
        if (itemId != null && itemId > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(3, itemId, 1)))) {
            sendPacket(out, 3176, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        itemAddUsed = save.incrementCounterMap("video_item_add_daily", "count", 1, 0);
        int maxVid = Math.max(1, tables.commonInt("VIDEO_CONTRIBUTE_LIMIT", 5));
        int vidUsed = save.getCounterMap("video_upload_used", "count", 0);
        sendPacket(out, 3176, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, Math.max(0, maxVid + itemAddUsed - vidUsed))
                .writeInt(3, itemAddUsed).toByteArray(), seqId);
    }

    private void handleGetVideoUploadAward(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int lastMusicId = save.getInt("dance_last_music_id", 1);
        GameTables.DanceMusicCfg mcfg = tables.danceMusics.get(lastMusicId);
        int musicStar = mcfg != null ? Math.max(1, mcfg.star()) : 1;
        long lastScore = Math.max(save.getLong("dance_session_score_" + lastMusicId, 0L), save.getLong("dance_best_score", 0L));
        int scoreLv = Math.min(80, Math.max(10, tables.evaluateLevelForScore(lastScore) * 10));
        GameTables.VideoUploadAwardCfg award = tables.resolveVideoUploadAward(musicStar, scoreLv);
        int gold = Math.max(award != null ? award.goldMin() : 0,
                save.getInt("video_last_upload_gold",
                        (int) Math.min(50000L, Math.max(100L, lastScore / Math.max(1, tables.videoUploadFormula.p6())))));
        if (gold > 0) grantReward(save, rsp, 2, 1, 1, gold);
        sendPacket(out, 3178, rsp.toByteArray(), seqId);
    }

    private void settleDanceStudyResult(LocalSave save, int teacherId, long startT, long endT) {
        GameTables.DanceTeacherCfg teacher = findDanceTeacher(teacherId);
        int nekoId = save.getLeadNekoTypeId();
        long resId = endT > 0L ? endT : System.currentTimeMillis() / 1000L;
        PayloadBuilders.DanceBonus danceBonus = builders.computeDanceBonus(save, nekoId);
        long durSec = Math.max(60L, endT - startT);
        save.put("last_dance_study_result_id", resId);
        save.setCounterMap("dance_study_teacher", String.valueOf(resId), teacherId);
        save.setCounterMap("dance_study_neko", String.valueOf(resId), nekoId);
        save.setCounterMap("dance_study_duration", String.valueOf(resId), (int) durSec);
        if (teacher != null) {
            List<GameTables.WeightedId> cPool = !teacher.courses1().isEmpty() ? teacher.courses1()
                    : (!teacher.courses2().isEmpty() ? teacher.courses2() : teacher.courses3());
            int courseId = pickWeightedId(cPool);
            if (courseId > 0) {
                save.setCounterMap("dance_study_course", String.valueOf(resId), courseId);
                GameTables.DanceCourseCfg ccfg = teacher.teacherType() == 2
                        ? tables.actDanceCourses.getOrDefault(courseId, tables.baseDanceCourses.get(courseId))
                        : tables.baseDanceCourses.getOrDefault(courseId, tables.actDanceCourses.get(courseId));
                int actId = ccfg != null && !ccfg.actions().isEmpty() ? pickWeightedId(ccfg.actions()) : 0;
                if (actId <= 0 && !tables.allDanceActionIds.isEmpty()) {
                    actId = tables.allDanceActionIds.get(0);
                }
                int unlockProb = ccfg != null ? Math.min(1000, Math.max(200, ccfg.probMax()) + danceBonus.actionProbMaxAdd()) : 500;
                boolean unlockAction = actId > 0 && (save.getUnlockedDanceActions(nekoId).contains(actId)
                        || ThreadLocalRandom.current().nextInt(1000) < unlockProb);
                if (unlockAction && actId > 0) {
                    int baseExp = (ccfg != null && ccfg.expBase() > 1) ? ccfg.expBase()
                            : ((ccfg != null && ccfg.expMax() > 0) ? ccfg.expMax() : 50);
                    int gainExp = Math.max(10, (int) Math.round(baseExp * danceBonus.expFactor()));
                    int defActExp = save.isFullTest() ? 100 : 0;
                    int prevActExp = save.getCounterMap("neko_action_exp", nekoId + "_" + actId, defActExp);
                    save.setCounterMap("dance_study_action_old_exp", String.valueOf(resId), prevActExp);
                    save.setCounterMap("dance_study_action_id", String.valueOf(resId), actId);
                    save.setCounterMap("dance_study_action_exp", String.valueOf(resId), gainExp);
                    save.addUniqueInt("unlocked_dance_actions", actId);
                    save.addUniqueInt("neko_actions_" + nekoId, actId);
                    save.incrementCounterMap("neko_action_exp", nekoId + "_" + actId, gainExp, defActExp);
                }
                // 属性成长 (DanceClassCourseConfig base + TET_DANCE_CLASS_NEKO_ATTR(14))
                int[] curAb = builders.getNekoAbilities(save, nekoId);
                int ticks = Math.max(1, (int) Math.max(1L, durSec / 300L));
                float[] courseAb = ccfg != null
                        ? new float[]{ccfg.strBase(), ccfg.rhyBase(), ccfg.perfBase(), ccfg.harmBase()}
                        : new float[]{1f, 0f, 0f, 0f};
                String abKey = "neko_ability_" + nekoId;
                for (int abIdx = 1; abIdx <= 4; abIdx++) {
                    int gain = (courseAb[abIdx - 1] > 0f ? Math.max(1, Math.round(courseAb[abIdx - 1] * ticks)) : 0)
                            + (courseAb[abIdx - 1] > 0f ? danceBonus.attrGainPer5Min() * ticks : 0);
                    if (gain > 0) {
                        save.incrementCounterMap(abKey, String.valueOf(abIdx), gain, curAb[abIdx - 1]);
                        save.setCounterMap("dance_study_ab_gain_" + resId, String.valueOf(abIdx), gain);
                    }
                }
                if (ccfg != null && ccfg.tag() > 0) {
                    int[] curTags = builders.getNekoTags(save, nekoId);
                    int tGain = Math.max(1, Math.round(Math.max(1.0f, ccfg.tagRatio()) * ticks));
                    save.incrementCounterMap("neko_tag_" + nekoId, String.valueOf(ccfg.tag()), tGain, curTags[ccfg.tag() - 1]);
                    save.setCounterMap("dance_study_tag_" + resId, String.valueOf(ccfg.tag()), tGain);
                }
            }
        }
        save.addUniqueInt("dance_study_result_ids", (int) (resId & 0x7FFFFFFFL));
    }

    private int pickWeightedId(List<GameTables.WeightedId> list) {
        if (list == null || list.isEmpty()) return 0;
        int total = 0;
        for (GameTables.WeightedId w : list) total += Math.max(1, w.weight());
        int roll = ThreadLocalRandom.current().nextInt(Math.max(1, total));
        int acc = 0;
        for (GameTables.WeightedId w : list) {
            acc += Math.max(1, w.weight());
            if (roll < acc) return w.id();
        }
        return list.get(0).id();
    }

    private void handleDanceStudyResultsList(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        long lastId = save.getLong("last_dance_study_result_id", 0L);
        if (lastId > 0L) {
            int nekoId = save.getCounterMap("dance_study_neko", String.valueOf(lastId), save.getLeadNekoTypeId());
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, lastId)
                    .writeInt(2, 0)
                    .writeInt(3, lastId)
                    .writeInt(4, nekoId));
        }
        sendPacket(out, 3476, rsp.toByteArray(), seqId);
    }

    private void handleDanceStudyResultDetail(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long resId = f.getLong(1, 0L);
        if (resId <= 0L) {
            resId = save.getLong("last_dance_study_result_id", 0L);
        }
        int nekoId = save.getCounterMap("dance_study_neko", String.valueOf(resId), save.getLeadNekoTypeId());
        int teacherId = save.getCounterMap("dance_study_teacher", String.valueOf(resId), 1);
        int dur = save.getCounterMap("dance_study_duration", String.valueOf(resId), 3600);
        ProtoWire.Writer info = ProtoWire.writer()
                .writeInt(1, resId)
                .writeInt(2, nekoId)
                .writeInt(3, teacherId)
                .writeInt(7, dur)
                .writeInt(8, 0)
                .writeInt(9, 1);
        int actId = save.getCounterMap("dance_study_action_id", String.valueOf(resId), 0);
        int actExp = save.getCounterMap("dance_study_action_exp", String.valueOf(resId), 0);
        if (actId > 0 && actExp > 0) {
            int oldExp = save.getCounterMap("dance_study_action_old_exp", String.valueOf(resId), 0);
            int oldLv = tables.actionLevelForExp(oldExp);
            int newLv = tables.actionLevelForExp(oldExp + actExp);
            info.writeInt(4, actId);
            info.writeMsg(10, ProtoWire.writer()
                    .writeInt(1, actId)
                    .writeInt(2, actExp)
                    .writeInt(3, oldLv)
                    .writeInt(4, newLv));
        }
        for (Map.Entry<String, Long> ae : save.getCounterMapSnapshot("dance_study_ab_gain_" + resId).entrySet()) {
            try {
                int abId = Integer.parseInt(ae.getKey());
                int addVal = ae.getValue().intValue();
                if (abId > 0 && addVal > 0) {
                    int[] abVals = builders.getNekoAbilities(save, nekoId);
                    info.writeMsg(5, ProtoWire.writer().writeInt(1, abId).writeInt(2, abVals[abId - 1]).writeInt(3, addVal));
                }
            } catch (NumberFormatException ignored) {}
        }
        for (Map.Entry<String, Long> te : save.getCounterMapSnapshot("dance_study_tag_" + resId).entrySet()) {
            try {
                int tagId = Integer.parseInt(te.getKey());
                int addVal = te.getValue().intValue();
                if (tagId > 0 && addVal > 0) {
                    int[] tagVals = builders.getNekoTags(save, nekoId);
                    info.writeMsg(6, ProtoWire.writer().writeInt(1, tagId).writeInt(2, tagVals[tagId - 1]).writeInt(3, addVal));
                }
            } catch (NumberFormatException ignored) {}
        }
        sendPacket(out, 3478, ProtoWire.writer().writeInt(1, 0).writeMsg(2, info).toByteArray(), seqId);
    }

    private void handleRefineAddMaterial(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int defCnt = defaultPropCount(save);
        List<int[]> mats = new ArrayList<>();
        for (byte[] raw : f.getBytesList(1)) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(raw);
            int pid = (int) pf.getSint(1, 0), cnt = Math.max(1, (int) pf.getSint(2, 1));
            if (pid > 0) {
                if (save.getPropCount(pid, defCnt) < cnt) {
                    sendPacket(out, 4206, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    return;
                }
                mats.add(new int[]{pid, cnt});
            }
        }
        SyncSnapshot snap = snapshotSyncState(save);
        for (int[] m : mats) {
            save.consumeProp(m[0], m[1], defCnt);
            save.incrementCounterMap("alchemy_materials", String.valueOf(m[0]), m[1], 0);
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
        sendPacket(out, 4206, ProtoWire.resultOkSint(), seqId);
    }

    private void handleGardenAutoCollect(OutputStream out, LocalSave save, long now) {
        PayloadBuilders.GardenBonus bonus = builders.computeGardenBonus(save);
        for (Map.Entry<Integer, GameTables.GardenBlockCfg> ge : tables.gardenBlocks.entrySet()) {
            int bid = ge.getKey();
            String bk = String.valueOf(bid);
            long startTs = save.getLongCounterMap("garden_block_start_ts", bk, 0L);
            long cdSec = Math.max(60L, Math.round(ge.getValue().cooldownSec() / bonus.timeFactor()));
            if (startTs > 0L && now >= startTs + cdSec) {
                save.setLongCounterMap("garden_block_start_ts", bk, now);
                ProtoWire.Writer sink = ProtoWire.writer();
                for (GameTables.CostItem d : tables.rollGardenDrop(ge.getValue(), bonus.minAdd(), bonus.maxAdd())) {
                    grantReward(save, sink, 1, d.type(), d.param(), d.count());
                }
            }
        }
    }

    private boolean collectFinishedRefine(LocalSave save, long now, ProtoWire.Writer rsp) {
        long readyAt = save.getLong("alchemy_ready_at", 0L);
        if (readyAt <= 0L || now < readyAt) return false;
        int dropPkgId = save.getInt("alchemy_drop_pkg", 0);
        save.put("alchemy_ready_at", 0L);
        save.put("alchemy_start_at", 0L);
        save.put("alchemy_drop_pkg", 0L);
        PayloadBuilders.SmeltBonus smeltBonus = builders.computeSmeltBonus(save);
        int extraRolls = rollBonusRange(smeltBonus.minAdd(), smeltBonus.maxAdd());
        int totalRolls = 1 + extraRolls;
        for (int r = 0; r < totalRolls; r++) {
            for (GameTables.CostItem d : tables.rollDropPackage(dropPkgId)) {
                grantReward(save, rsp, 2, d.type(), d.param(), d.count());
            }
        }
        return true;
    }

    private boolean collectFoodWorkshopSlot(LocalSave save, int wbId, int realSlotId, int fallbackLegacyIdx,
                                            long now, ProtoWire.Writer rsp) {
        String key = wbId + "_" + realSlotId;
        long readyAt = save.getLongCounterMap("food_slot_ready_at", key, 0L);
        if (readyAt <= 0L && fallbackLegacyIdx > 0) {
            String legacyKey = wbId + "_" + fallbackLegacyIdx;
            long legacyReady = save.getLongCounterMap("food_slot_ready_at", legacyKey, 0L);
            if (legacyReady > 0L) {
                key = legacyKey;
                readyAt = legacyReady;
            }
        }
        if (readyAt <= 0L || now < readyAt) return false;
        int foodId = save.getCounterMap("food_slot_food_id", key, 0);
        int dropPkgId = save.getCounterMap("food_slot_drop_pkg", key, 0);
        save.removeCounterMapKey("food_slot_ready_at", key);
        save.removeCounterMapKey("food_slot_start_at", key);
        save.removeCounterMapKey("food_slot_food_id", key);
        save.removeCounterMapKey("food_slot_drop_pkg", key);
        PayloadBuilders.CookHouseBonus cookBonus = builders.computeCookHouseBonus(save);
        int extraRolls = rollBonusRange(cookBonus.minAdd(), cookBonus.maxAdd());
        int rolls = 1 + extraRolls;
        if (dropPkgId > 0) {
            if (tables.propConfigs.containsKey(dropPkgId) && !tables.dropPackages.containsKey(dropPkgId)) {
                grantReward(save, rsp, 2, 3, dropPkgId, rolls);
            } else {
                for (int r = 0; r < rolls; r++) {
                    for (GameTables.CostItem d : tables.rollDropPackage(dropPkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
            }
        }
        GameTables.FoodProduceCfg fcfg = tables.foodProduces.get(foodId);
        if (fcfg != null && fcfg.getExp() > 0) {
            save.incrementCounterMap("food_wb_exp", String.valueOf(wbId), fcfg.getExp(), 0);
        }
        return true;
    }

    private static int rollBonusRange(int minAdd, int maxAdd) {
        int lo = Math.max(0, minAdd);
        int hi = Math.max(lo, maxAdd);
        return hi > lo ? ThreadLocalRandom.current().nextInt(lo, hi + 1) : lo;
    }

    private void handleFoodWorkshopBackpack(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        SyncSnapshot snap = snapshotSyncState(save);
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
        boolean anyGathered = false;
        for (int wbId : tables.allFoodWorkshopIds) {
            List<Integer> slots = tables.foodWorkshopSlotsById.getOrDefault(wbId, Compat.listOf());
            for (int i = 0; i < slots.size(); i++) {
                if (collectFoodWorkshopSlot(save, wbId, slots.get(i), i + 1, now, rsp)) {
                    anyGathered = true;
                }
            }
        }
        if (anyGathered) {
            advanceDailyQuestByType(save, 27, 1); // DQT_COOKING
        }
        boolean eChg = anyGathered && updateEntrustProgress(save, 38, 0, 1); // EQT_FOOD_REPO
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, anyGathered, false);
        sendPacket(out, 64002, rsp.toByteArray(), seqId);
    }

    private static String luggageKey(long nkUid, int luggageType) {
        return luggageType <= 1 ? ("luggage_" + nkUid) : ("luggage_" + nkUid + "_" + luggageType);
    }

    private long resolveTravelDurationSec(LocalSave save, long nkUid) {
        long overrideSec = Long.getLong("neko.travelDurationSec", 0L);
        if (overrideSec > 0L) return overrideSec;
        int minTime = tables.commonInt("TRAVEL_MIN_BASIC_TIME", 10440);
        // Scale 2.9h-3.5h table durations to ~5s in local offline mode, then apply TravelPropAdditionConfig speed/time additions
        long baseSec = Math.max(4L, Math.min(8L, minTime / 2000L));
        PayloadBuilders.TravelBonus travelBonus = builders.computeTravelBonus(save, nkUid);
        return Math.max(2L, Math.round(baseSec / (travelBonus.speedFactor() * travelBonus.timeFactor())));
    }

    private boolean hasAnyLuggageItem(LocalSave save, String key) {
        return save.getCounterMapSnapshot(key).values().stream().anyMatch(v -> v != null && v > 0L);
    }

    private void consumeOneTravelBento(LocalSave save, long uid) {
        String lk = luggageKey(uid, 1);
        Map<String, Long> items = save.getCounterMapSnapshot(lk);
        int consumePid = 0;
        for (Map.Entry<String, Long> e : items.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0L) continue;
            try {
                int pid = Integer.parseInt(e.getKey());
                GameTables.PropCfg pc = tables.propConfigs.get(pid);
                if (pc != null && pc.propType() == 1) { // IT_TRAVEL_BENTO
                    consumePid = pid;
                    break;
                }
                if (consumePid == 0 && pid > 0) consumePid = pid;
            } catch (NumberFormatException ignored) {}
        }
        if (consumePid > 0) {
            save.incrementCounterMap(lk, String.valueOf(consumePid), -1, 0);
        }
    }

    /** 根据 TravelAmuletItemConfig.bytes 与 TET_TRAVEL_DIR_WEIGHT(88) 加权解析目标旅行路线组 */
    private int resolveTravelGroupId(LocalSave save, long nkUid, List<int[]> extraProps) {
        int nkType = (int) (nkUid > 10000L ? nkUid / 1000L : nkUid);
        List<int[]> candidates = new ArrayList<>();
        int totalWeight = 0;
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot(luggageKey(nkUid, 1)).entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0L) continue;
            try {
                int pid = Integer.parseInt(e.getKey());
                GameTables.TravelAmuletCfg ac = tables.travelAmulets.get(pid);
                if (ac != null && tables.travelRouteNodesByGroup.containsKey(ac.groupId())) {
                    int boostPct = builders.resolveTravelDirWeightBoostPct(save, nkType, ac.groupId());
                    int w = Math.max(1, (int) Math.round(ac.weight() * (100.0 + boostPct) / 100.0));
                    candidates.add(new int[]{ac.groupId(), w});
                    totalWeight += w;
                }
            } catch (NumberFormatException ignored) {}
        }
        if (extraProps != null) {
            for (int[] lp : extraProps) {
                if (lp.length < 2 || lp[0] <= 0 || lp[1] <= 0) continue;
                GameTables.TravelAmuletCfg ac = tables.travelAmulets.get(lp[0]);
                if (ac != null && tables.travelRouteNodesByGroup.containsKey(ac.groupId())) {
                    int boostPct = builders.resolveTravelDirWeightBoostPct(save, nkType, ac.groupId());
                    int w = Math.max(1, (int) Math.round(ac.weight() * (100.0 + boostPct) / 100.0));
                    candidates.add(new int[]{ac.groupId(), w});
                    totalWeight += w;
                }
            }
        }
        if (totalWeight > 0) {
            int roll = ThreadLocalRandom.current().nextInt(totalWeight);
            int acc = 0;
            for (int[] c : candidates) {
                acc += c[1];
                if (roll < acc) return c[0];
            }
            return candidates.get(candidates.size() - 1)[0];
        }
        int defGid = save.getInt("default_travel_group", tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
        List<int[]> dirCands = new ArrayList<>();
        int dirTotal = 0;
        for (int gid : tables.travelRouteGroups.keySet()) {
            int boostPct = builders.resolveTravelDirWeightBoostPct(save, nkType, gid);
            int w = (gid == defGid ? 100 : 0) + boostPct;
            if (w > 0 && tables.travelRouteNodesByGroup.containsKey(gid)) {
                dirCands.add(new int[]{gid, w});
                dirTotal += w;
            }
        }
        if (dirTotal > 0) {
            int roll = ThreadLocalRandom.current().nextInt(dirTotal);
            int acc = 0;
            for (int[] c : dirCands) {
                acc += c[1];
                if (roll < acc) return c[0];
            }
        }
        return defGid;
    }

    private void dispatchTravelForLuggage(LocalSave save, long nkUid, int nkType, long now) {
        if (!isNekoOwned(save, nkType)) return;
        Map<String, Long> activeTravels = save.getCounterMapSnapshot("neko_travel_end");
        boolean alreadyTraveling = activeTravels.getOrDefault(String.valueOf(nkUid), 0L) > now;
        int activeCount = 0;
        for (long endTs : activeTravels.values()) {
            if (endTs > now) activeCount++;
        }
        int maxTravels = Math.max(1, tables.commonInt("TRAVEL_NEKO_COUNT_MAX", 4));
        if (!alreadyTraveling && activeCount >= maxTravels) return;
        int routeGid = resolveTravelGroupId(save, nkUid, Compat.listOf());
        save.setCounterMap("travel_group", String.valueOf(nkUid), routeGid);
        long endT = now + resolveTravelDurationSec(save, nkUid);
        save.setLongCounterMap("neko_travel_end", String.valueOf(nkUid), endT);
        save.setCounterMap("neko_state", String.valueOf(nkUid), 1);
    }

    private void handleLuggageSingle(OutputStream out, LocalSave save, int cmdId, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long nkUid = f.getLong(1, save.getMasterNekoUid());
        int nkType = (int) (nkUid > 10000L ? nkUid / 1000L : nkUid);
        int luggageType = Math.max(1, f.getInt(4, 1));
        String lk = luggageKey(nkUid, luggageType);
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        byte[] itemRaw = f.getBytes(2);
        List<Integer> addedPids = new ArrayList<>();
        boolean mutated = false;
        if (itemRaw != null && itemRaw.length > 0) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(itemRaw);
            int pid = pf.getInt(2, 0);
            if (pid <= 0) pid = pf.getInt(1, 0);
            int cnt = Math.max(1, pf.getInt(3, 1));
            int defCnt = defaultPropCount(save);
            if (pid > 0) {
                if (cmdId == 3235 && save.getPropCount(pid, defCnt) >= cnt) {
                    save.consumeProp(pid, cnt, defCnt);
                    save.incrementCounterMap(lk, String.valueOf(pid), cnt, 0);
                    addedPids.add(pid);
                    mutated = true;
                } else if (cmdId == 3237 && save.getCounterMap(lk, String.valueOf(pid), 0) >= cnt) {
                    save.incrementCounterMap(lk, String.valueOf(pid), -cnt, 0);
                    grantReward(save, ProtoWire.writer(), 1, 3, pid, cnt);
                    mutated = true;
                }
            }
        }
        boolean chg = false;
        for (int pid : addedPids) chg |= updateEntrustLuggageEquip(save, nkType, pid);
        if (hasAnyLuggageItem(save, lk)) {
            chg |= updateEntrustProgress(save, 16, nkType, 1);
            if (luggageType == 1 && cmdId == 3235) {
                dispatchTravelForLuggage(save, nkUid, nkType, System.currentTimeMillis() / 1000L);
            }
        }
        boolean dqChg = (cmdId == 3235 && mutated) && advanceDailyQuestByType(save, 13, 1); // DQT_TRAVAL_PACK
        if (mutated || chg || dqChg) {
            syncCurrentEntrustProgress(save);
            Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkType),
                    Compat.listOf(), false, false, true, false, dqChg, false), 0);
        }
        sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkUid).writeInt(3, luggageType).toByteArray(), seqId);
    }

    private void handleQuickPutLuggage(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long nkUid = f.getLong(1, save.getMasterNekoUid());
        int nkType = (int) (nkUid > 10000L ? nkUid / 1000L : nkUid);
        int luggageType = Math.max(1, f.getInt(3, 1));
        String lk = luggageKey(nkUid, luggageType);
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        int defCnt = defaultPropCount(save);
        List<Integer> addedPids = new ArrayList<>();
        for (byte[] uRaw : f.getBytesList(2)) {
            ProtoWire.DecodedFields uf = ProtoWire.decode(uRaw);
            byte[] innerRaw = uf.getBytes(1);
            int pid;
            int cnt;
            if (innerRaw != null && innerRaw.length > 0) {
                ProtoWire.DecodedFields pf = ProtoWire.decode(innerRaw);
                pid = pf.getInt(2, 0);
                if (pid <= 0) pid = pf.getInt(1, 0);
                cnt = Math.max(1, pf.getInt(3, 1));
            } else {
                pid = uf.getInt(2, uf.getInt(1, 0));
                cnt = Math.max(1, uf.getInt(2, 1));
            }
            if (pid > 0 && save.getPropCount(pid, defCnt) >= cnt) {
                save.consumeProp(pid, cnt, defCnt);
                save.incrementCounterMap(lk, String.valueOf(pid), cnt, 0);
                addedPids.add(pid);
            }
        }
        if (!addedPids.isEmpty()) {
            for (int pid : addedPids) updateEntrustLuggageEquip(save, nkType, pid);
            if (hasAnyLuggageItem(save, lk)) {
                updateEntrustProgress(save, 16, nkType, 1);
                if (luggageType == 1) {
                    dispatchTravelForLuggage(save, nkUid, nkType, System.currentTimeMillis() / 1000L);
                }
            }
            syncCurrentEntrustProgress(save);
            Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkType),
                    Compat.listOf(), false, false, true), 0);
        }
        sendPacket(out, 3242, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkUid).writeInt(3, luggageType).toByteArray(), seqId);
    }

    private void handleClearTravelLuggage(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long raw = f.getLong(1, save.getLeadNekoTypeId());
        int nkType = (int) (raw > 10000L ? raw / 1000L : raw);
        long nkUid = raw > 10000L ? raw : (long) nkType * 1000L + 1L;
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        List<String> keysToClear = new ArrayList<>();
        keysToClear.add(luggageKey(nkUid, 1));
        keysToClear.add("luggage_" + nkType);
        for (int t = 2; t <= 5; t++) keysToClear.add(luggageKey(nkUid, t));
        for (String key : keysToClear) {
            for (Map.Entry<String, Long> e : save.getCounterMapSnapshot(key).entrySet()) {
                long val = e.getValue() != null ? e.getValue() : 0L;
                if (val <= 0L) continue;
                try {
                    int pid = Integer.parseInt(e.getKey());
                    if (pid > 0) grantReward(save, ProtoWire.writer(), 1, 3, pid, (int) Math.min(Integer.MAX_VALUE, val));
                } catch (NumberFormatException ignored) {}
            }
            save.clearCounterMap(key);
        }
        long now = System.currentTimeMillis() / 1000L;
        if (save.getLongCounterMap("neko_travel_end", String.valueOf(nkUid), 0L) <= now) {
            save.setCounterMap("neko_state", String.valueOf(nkUid), 0);
        }
        Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
        if (nkType > 0) {
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkType),
                    Compat.listOf(), false, false, false), 0);
        }
        sendPacket(out, 3246, ProtoWire.resultOkInt(), seqId);
    }

    private void handleChangeNekoState(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now, int seqId) throws IOException {
        long raw = f.getLong(1, save.getMasterNekoUid());
        long uid = raw > 10000L ? raw : raw * 1000L + 1L;
        int nkType = (int) (uid / 1000L);
        int newState = (int) f.getSint(2, 0);
        if (!isNekoOwned(save, nkType)) {
            sendPacket(out, 3076, ProtoWire.writer().writeInt(1, uid).writeSint(2, newState).writeSint(3, 1).toByteArray(), seqId);
            return;
        }
        if (newState == 1) {
            dispatchTravelForLuggage(save, uid, nkType, now);
        } else {
            if (newState == 0) {
                save.removeCounterMapKey("neko_travel_end", String.valueOf(uid));
            }
            save.setCounterMap("neko_state", String.valueOf(uid), Math.max(0, newState));
        }
        sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(nkType),
                Compat.listOf(), false, false, false), 0);
        sendPacket(out, 3076, ProtoWire.writer().writeInt(1, uid).writeSint(2, newState).writeSint(3, 0).toByteArray(), seqId);
    }

    private void handleUnlockNeko(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long raw = f.getLong(1, 0L);
        int typeId = (int) (raw > 10000L ? raw / 1000L : raw);
        GameTables.NekoBasicCfg bcfg = tables.nekoBasics.get(typeId);
        if (bcfg == null || isNekoOwned(save, typeId)) {
            sendPacket(out, 3220, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        int pieceId = bcfg.pieceId();
        int pieceNeed = bcfg.pieceCount() > 0 ? bcfg.pieceCount() : 20;
        int defCnt = defaultPropCount(save);
        if (pieceId > 0 && save.getPropCount(pieceId, defCnt) < pieceNeed) {
            sendPacket(out, 3220, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        if (pieceId > 0) save.consumeProp(pieceId, pieceNeed, defCnt);
        save.addUniqueInt("unlocked_nekos", typeId);
        long nUid = (long) typeId * 1000L + 1L;
        if (save.getCounterMap("neko_star", String.valueOf(nUid), 0) <= 0) {
            save.setCounterMap("neko_star", String.valueOf(nUid), 1);
        }
        if (save.getCounterMap("neko_motivation", String.valueOf(nUid), -1) < 0) {
            save.setCounterMap("neko_motivation", String.valueOf(nUid), save.defaultNekoMotivation());
        }
        if (save.getCounterMap("neko_hp", String.valueOf(nUid), 0) <= 0) {
            save.setCounterMap("neko_hp", String.valueOf(nUid), tables.commonInt("NEKO_BORN_HP_LIMIT", 1000));
        }
        boolean eChg = syncCurrentEntrustProgress(save);
        Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
        sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(typeId),
                Compat.listOf(), false, false, eChg), 0);
        sendPacket(out, 3220, ProtoWire.resultOkInt(), seqId);
    }

    private void handleGetNekoTravelPhotos(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int photoId = f.getInt(1, 0);
        int beginPos = f.getInt(2, 0);
        int endPos = f.getInt(3, 1);
        int ownedCnt = photoId > 0 ? save.getCounterMap("travel_photos", String.valueOf(photoId), 0) : 0;
        if (photoId <= 0 || ownedCnt <= 0) {
            sendPacket(out, 3564, ProtoWire.writer().writeInt(1, 1).writeInt(2, photoId)
                    .writeInt(3, beginPos).writeInt(4, endPos).toByteArray(), seqId);
            return;
        }
        save.setCounterMap("travel_photos_read", String.valueOf(photoId), 1);
        int leadNeko = save.getLeadNekoTypeId();
        int start = Math.max(0, beginPos);
        int end = endPos >= start ? Math.min(ownedCnt - 1, endPos) : Math.min(ownedCnt - 1, start + 19);
        if (start > end) {
            start = 0;
            end = Math.min(ownedCnt - 1, 19);
        }
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, photoId)
                .writeInt(3, beginPos)
                .writeInt(4, endPos);
        for (int idx = start; idx <= end; idx++) {
            rsp.writeMsg(5, builders.buildPhotoInfoMsg(save, leadNeko, photoId, (long) photoId * 1000L + idx + 1L));
        }
        sendPacket(out, 3564, rsp.toByteArray(), seqId);
    }

    private void recordTravelPhoto(LocalSave save, int nekoId, int photoId, int count) {
        if (photoId <= 0 || count <= 0) return;
        int owner = nekoId >= 1000 ? nekoId : save.getLeadNekoTypeId();
        save.incrementCounterMap("travel_photos", String.valueOf(photoId), count, 0);
        save.incrementCounterMap("neko_travel_photos_" + owner, String.valueOf(photoId), count, 0);
        int formId = builders.resolvePrimaryFormId(save, owner);
        if (formId > 0) {
            save.incrementCounterMap("neko_photo_forms_" + owner, photoId + "_" + formId, count, 0);
        }
    }

    private void handleAskPhotoAlbum(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        builders.writeNekoPhotosSummaryMsgs(save, rsp, 2);
        sendPacket(out, 3492, rsp.toByteArray(), seqId);
    }

    private void handleAskNekoPhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        int beginPos = Math.max(0, f.getInt(2, 0));
        int endPos = f.getInt(3, beginPos + 29);
        Map<Integer, Integer> owned = builders.collectOwnedNekoPhotoCounts(save).getOrDefault(nekoId, Compat.mapOf());
        List<long[]> flat = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : owned.entrySet()) {
            int pid = e.getKey(), cnt = e.getValue();
            for (int i = 0; i < cnt; i++) {
                flat.add(new long[]{(long) pid * 1000L + i + 1L, pid});
            }
        }
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0).writeInt(2, nekoId).writeInt(3, beginPos).writeInt(4, endPos);
        if (!flat.isEmpty() && beginPos < flat.size()) {
            int end = Math.min(flat.size() - 1, Math.max(beginPos, endPos));
            for (int i = beginPos; i <= end; i++) {
                rsp.writeMsg(5, builders.buildPhotoInfoMsg(save, nekoId, (int) flat.get(i)[1], flat.get(i)[0]));
            }
        }
        sendPacket(out, 3494, rsp.toByteArray(), seqId);
    }

    private void handleTravelSceneAlbum(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        Map<Integer, Integer> owned = builders.collectOwnedNekoPhotoCounts(save).getOrDefault(nekoId, Compat.mapOf());
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, nekoId);
        for (Map.Entry<Integer, Integer> e : owned.entrySet()) {
            if (e.getValue() > 0) {
                rsp.writeMsg(3, ProtoWire.writer().writeInt(1, e.getKey()).writeInt(2, e.getValue()));
            }
        }
        sendPacket(out, 3522, rsp.toByteArray(), seqId);
    }

    private void handleTravelScenePhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        int photoId = f.getInt(2, 0);
        int cnt = builders.collectOwnedNekoPhotoCounts(save).getOrDefault(nekoId, Compat.mapOf()).getOrDefault(photoId, 0);
        if (cnt <= 0) {
            cnt = save.getCounterMap("travel_photos", String.valueOf(photoId), 0);
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, nekoId).writeInt(3, photoId);
        for (int idx = 0; idx < cnt; idx++) {
            rsp.writeMsg(4, builders.buildPhotoInfoMsg(save, nekoId, photoId, (long) photoId * 1000L + idx + 1L));
        }
        sendPacket(out, 3524, rsp.toByteArray(), seqId);
    }

    private void handleCheckPhotoIsHave(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (int pid : f.getIntList(1)) {
            if (pid > 0 && (save.isFullTest() || save.getCounterMap("travel_photos", String.valueOf(pid), 0) > 0)) {
                rsp.writeInt(2, pid);
            }
        }
        sendPacket(out, 4272, rsp.toByteArray(), seqId);
    }

    private void handlePlayerTravelSceneAlbum(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        int playerId = f.getInt(2, (int) save.getAccountId());
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, nekoId)
                .writeInt(4, playerId);
        if (playerId <= 0 || playerId == save.getAccountId()) {
            builders.writePlayerTravelSceneAlbumPhotos(save, nekoId, rsp, 3);
        }
        sendPacket(out, 4316, rsp.toByteArray(), seqId);
    }

    private void handlePlotFetchHistory(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long nekoId = f.getSint(1, save.getLeadNekoTypeId());
        int plotType = f.getInt(2, 1);
        int startPos = Math.max(0, f.getInt(3, 0));
        int endPos = Math.max(startPos, f.getInt(4, startPos + 19));
        LinkedHashSet<Integer> candidates = new LinkedHashSet<>(save.getIntList("completed_plots", Compat.listOf()));
        candidates.addAll(save.getIntList("plot_oper_plots", Compat.listOf()));
        if (nekoId > 0) {
            candidates.addAll(save.getIntList((plotType == 1 ? "sms_plot_comp_" : "scene_plot_comp_") + nekoId, Compat.listOf()));
        }
        List<Integer> matched = new ArrayList<>();
        for (int pid : candidates) {
            if (pid <= 0) continue;
            int metaType = tables.plotSectionTypes.getOrDefault(pid, -1);
            int metaNeko = tables.plotSectionNekos.getOrDefault(pid, 0);
            boolean typeMatch = metaType == plotType;
            boolean nekoMatch = nekoId <= 0 || metaNeko == nekoId || (metaNeko == 0 && plotType == 1 && nekoId == 1002);
            if (typeMatch && nekoMatch) {
                matched.add(pid);
            }
        }
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeSint(1, 0)
                .writeSint(2, nekoId)
                .writeInt(3, plotType)
                .writeInt(4, startPos)
                .writeInt(5, endPos);
        if (!matched.isEmpty() && startPos < matched.size()) {
            int lastIdx = Math.min(matched.size() - 1, endPos);
            for (int idx = startPos; idx <= lastIdx; idx++) {
                rsp.writeMsg(6, builders.buildNkPlotDataMsg(save, matched.get(idx)));
            }
        }
        sendPacket(out, 3108, rsp.toByteArray(), seqId);
    }

    private void handlePlotLoadSession(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int plotId = f.getInt(1, 0);
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
        if (plotId > 0) {
            rsp.writeMsg(2, builders.buildNkPlotDataMsg(save, plotId));
        } else {
            rsp.writeMsg(2, ProtoWire.writer().writeInt(1, 0));
        }
        sendPacket(out, 3110, rsp.toByteArray(), seqId);
    }

    private static int resolveVisitGiftAssetType(GameTables.VisitGiftCfg matchedCfg, int rt) {
        if (matchedCfg != null && matchedCfg.assetType() > 0) return matchedCfg.assetType();
        return switch (rt) {
            case 1 -> 1;   // RT_COIN -> AT_COIN
            case 2 -> 2;   // RT_DIAMOND -> AT_DIAMOND
            case 6 -> 3;   // RT_UPVOTE -> AT_UPVOTE
            case 15 -> 4;  // RT_STEP -> AT_STEP
            case 28 -> 8;  // RT_WORSHIP
            case 31 -> 9;  // RT_WARM
            case 32 -> 10; // RT_CHEER -> AT_CHEER
            case 34 -> 11; // RT_NEKOLIGHT
            default -> 0;
        };
    }

    private void handleReturnVisitGift(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int giftType = f.getInt(2, 1);
        boolean isReturn = (giftType == 2);
        String countKey = isReturn ? "daily_visit_return_gift_count" : "daily_visit_gift_count";
        int maxCount = isReturn ? tables.commonInt("GIFT_SEND_MAX", 4) : tables.commonInt("GIFT_PLOT_MAX", 2);
        int curCount = save.getInt(countKey, 0);
        if (curCount >= maxCount) {
            sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50332).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
            return;
        }
        List<int[]> toConsume = new ArrayList<>();
        int defCnt = defaultPropCount(save);
        for (byte[] raw : f.getBytesList(5)) {
            ProtoWire.DecodedFields rf = ProtoWire.decode(raw);
            int rt = (int) rf.getSint(1, 0);
            int param = rf.getInt(3, 0);
            int cnt = Math.max(1, rf.getInt(4, 1));
            if (rt <= 0) continue;
            GameTables.VisitGiftCfg matched = null;
            for (GameTables.VisitGiftCfg vc : tables.visitGiftConfigs.values()) {
                if (vc.rewardType() == rt && vc.rewardId() == param) {
                    matched = vc;
                    break;
                }
            }
            int assetType = resolveVisitGiftAssetType(matched, rt);
            if (assetType > 0) {
                if (save.getAsset(assetType) < cnt && !save.isFullTest()) {
                    sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50331).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
                    return;
                }
                toConsume.add(new int[]{1, assetType, cnt});
            } else if (rt == 4 && param > 0) { // RT_CAT
                int repoCnt = save.getCounterMap("cat_repo", String.valueOf(param), 0);
                GameTables.CatBasicCfg ccfg = tables.catBasics.get(param);
                int propId = (ccfg != null && ccfg.propId() > 0) ? ccfg.propId() : param;
                if (repoCnt >= cnt) {
                    toConsume.add(new int[]{2, param, cnt});
                } else if (save.getPropCount(propId, defCnt) >= cnt) {
                    toConsume.add(new int[]{3, propId, cnt});
                } else if (!save.isFullTest()) {
                    sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50331).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
                    return;
                }
            } else if (param > 0) {
                if (save.getPropCount(param, defCnt) < cnt && !save.isFullTest()) {
                    sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50331).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
                    return;
                }
                toConsume.add(new int[]{3, param, cnt});
            }
        }
        SyncSnapshot snap = snapshotSyncState(save);
        boolean catChanged = false;
        for (int[] c : toConsume) {
            if (c[0] == 1) {
                save.addAssetDelta(c[1], -c[2]);
            } else if (c[0] == 2) {
                save.incrementCounterMap("cat_repo", String.valueOf(c[1]), -c[2], 0);
                catChanged = true;
            } else {
                save.consumeProp(c[1], c[2], defCnt);
            }
        }
        save.put(countKey, (long) (curCount + 1));
        int winW = Math.max(0, tables.commonInt("GIFT_SEND_WIN", 70));
        int loseW = Math.max(0, tables.commonInt("GIFT_SEND_LOSE", 20));
        int strikeW = Math.max(0, tables.commonInt("GIFT_SEND_STRIKE", 10));
        int totalW = Math.max(1, winW + loseW + strikeW);
        int roll = ThreadLocalRandom.current().nextInt(totalW);
        int giftResult = (roll < winW) ? 0 : (roll < winW + loseW ? 1 : 2);
        pushSyncIfChanged(out, save, snap, Compat.listOf(),
                false, false, false, catChanged, false, false);
        sendPacket(out, 4292, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, giftType)
                .writeInt(3, giftResult)
                .toByteArray(), seqId);
    }

    private void handleGetCustomPostcard(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int reqNeko = f.getInt(1, 0);
        boolean allNeko = f.getInt(2, 1) > 0;
        String ownerName = save.getString("player_name", save.isFullTest() ? "LocalPlayer" : "新晋铲屎官");
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        List<Map<String, Object>> list = save.getCustomPostcardsSnapshot();
        long idx = 1L;
        for (Map<String, Object> m : list) {
            int nid = (m.get("neko_id") instanceof Number n) ? n.intValue() : save.getLeadNekoTypeId();
            if (allNeko || reqNeko <= 0 || nid == reqNeko) {
                String msg = m.get("msg") != null ? String.valueOf(m.get("msg")) : "";
                long ts = (m.get("ts") instanceof Number t) ? t.longValue() : (System.currentTimeMillis() / 1000L);
                rsp.writeMsg(2, ProtoWire.writer()
                        .writeInt(1, idx)
                        .writeInt(2, nid)
                        .writeString(3, msg)
                        .writeString(4, "")
                        .writeString(5, ownerName)
                        .writeInt(6, ts));
            }
            idx++;
        }
        sendPacket(out, 4262, rsp.toByteArray(), seqId);
    }

    private int companyRemainGiveCount(LocalSave save, int favorVal) {
        GameTables.CompanyRelationCfg cfg = tables.resolveCompanyRelation(favorVal);
        int dailyMax = cfg != null ? Math.max(1, cfg.maxGiveGiftCount()) : 5;
        int used = save.getCounterMap("company_gift_daily", "count", 0);
        return Math.max(0, dailyMax - used);
    }

    private void handleAskCompanyRelationValue(OutputStream out, LocalSave save, int seqId) throws IOException {
        int val = save.getInt("company_relation_value", 0);
        sendPacket(out, 3100, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, val)
                .writeInt(3, companyRemainGiveCount(save, val))
                .toByteArray(), seqId);
    }

    private void handleCompanyGiveGift(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int defaultCnt = defaultPropCount(save);
        List<int[]> items = new ArrayList<>();
        int totalCount = 0;
        boolean enough = true;
        for (byte[] raw : f.getBytesList(1)) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(raw);
            int pid = pf.getInt(2, 0);
            int cnt = Math.max(1, pf.getInt(3, 1));
            if (pid > 0) {
                if (save.getPropCount(pid, defaultCnt) < cnt) {
                    enough = false;
                    break;
                }
                items.add(new int[]{pid, cnt});
                totalCount += cnt;
            }
        }
        int curVal = save.getInt("company_relation_value", 0);
        int remain = companyRemainGiveCount(save, curVal);
        if (!enough || items.isEmpty() || remain < totalCount) {
            sendPacket(out, 3096, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        int favorGain = 0;
        for (int[] it : items) {
            save.consumeProp(it[0], it[1], defaultCnt);
            int unit = tables.giftFavorValues.getOrDefault(it[0], 5);
            favorGain += unit * it[1];
        }
        save.incrementCounterMap("company_gift_daily", "count", totalCount, 0);
        int newVal = curVal + favorGain;
        save.put("company_relation_value", (long) newVal);
        int avgFavor = Math.round((float) favorGain / Math.max(1, totalCount));
        int likeDegreeId = tables.resolveCompanyLikeDegreeId(avgFavor);
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
        sendPacket(out, 3096, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, newVal)
                .writeInt(3, companyRemainGiveCount(save, newVal))
                .writeInt(4, likeDegreeId)
                .toByteArray(), seqId);
    }

    private void handleFetchPhotoAlchemyInfo(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int subNeko = f.getInt(2, save.getLeadNekoTypeId());
        Map<Integer, Map<Integer, Integer>> byNeko = builders.collectOwnedNekoPhotoCounts(save);
        int totalPhotos = Math.max(1, tables.allPhotoIds.size());
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        Set<Integer> seenMain = new LinkedHashSet<>();
        for (GameTables.AlchemyRecipeCfg rc : tables.alchemyRecipes.values()) {
            if (rc.type() != 2 || rc.materials().isEmpty()) continue;
            int mainProp = rc.materials().get(0).param();
            int mainNeko = tables.refinePropNekoIds.getOrDefault(mainProp, 0);
            if (mainNeko <= 0 || !seenMain.add(mainNeko)) continue;
            int ownedDistinct = byNeko.getOrDefault(mainNeko, Compat.mapOf()).size();
            int newCnt = Math.max(0, totalPhotos - ownedDistinct);
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, mainNeko)
                    .writeInt(2, subNeko)
                    .writeInt(3, newCnt)
                    .writeInt(4, totalPhotos));
        }
        sendPacket(out, 4288, rsp.toByteArray(), seqId);
    }

    private int pickNekoFormFashion(LocalSave save, int nekoId) {
        List<Integer> ownedForms = save.getIntList("unlocked_forms_" + nekoId, Compat.listOf());
        if (!ownedForms.isEmpty()) return ownedForms.get(0);
        List<GameTables.NekoFormCfg> cfgs = tables.nekoFormsByNeko.get(nekoId);
        if (cfgs != null && !cfgs.isEmpty()) return cfgs.get(0).fashionId();
        List<Integer> def = tables.defaultWearFashionIds(nekoId);
        return def.isEmpty() ? 0 : def.get(0);
    }

    private void handlePhotoAlchemy(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now, int seqId) throws IOException {
        int supNeko = f.getInt(1, 0);
        int times = Math.max(1, Math.min(20, f.getInt(2, 1)));
        byte[] mainRaw = f.getBytes(3);
        int mainPid = 0;
        if (mainRaw != null && mainRaw.length > 0) {
            mainPid = (int) ProtoWire.decode(mainRaw).getSint(1, 0);
        }
        int recipeId = f.getInt(5, 0);
        GameTables.AlchemyRecipeCfg rcfg = findAlchemyRecipe(recipeId);
        if (mainPid <= 0 && rcfg != null && !rcfg.materials().isEmpty()) {
            mainPid = rcfg.materials().get(0).param();
        }
        int mainNeko = tables.refinePropNekoIds.getOrDefault(mainPid, 0);
        if (supNeko < 1000 || !isNekoOwned(save, supNeko) || mainNeko <= 0 || mainNeko == supNeko
                || (rcfg != null && rcfg.type() != 2)) {
            sendPacket(out, 4284, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        long supUid = (long) supNeko * 1000L + 1L;
        int curStar = save.getCounterMap("neko_star", String.valueOf(supUid), save.isFullTest() ? 5 : 1);
        if (!save.isFullTest() && curStar < 5) {
            sendPacket(out, 4284, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        int defaultCnt = defaultPropCount(save);
        int mainUnit = (rcfg != null && !rcfg.materials().isEmpty()) ? Math.max(1, rcfg.materials().get(0).count()) : 1;
        int needMain = mainUnit * times;
        if (save.getPropCount(mainPid, defaultCnt) < needMain) {
            sendPacket(out, 4284, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        Map<Integer, Integer> extraMats = new LinkedHashMap<>();
        long weightSum = 0L;
        boolean enough = true;
        for (byte[] rawItem : f.getBytesList(4)) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(rawItem);
            int pid = (int) pf.getSint(1, 0);
            int cnt = Math.max(1, (int) pf.getSint(2, 1));
            if (pid > 0) {
                extraMats.merge(pid, cnt, Integer::sum);
                weightSum += (long) tables.refinePropValues.getOrDefault(pid, 10) * cnt;
            }
        }
        for (Map.Entry<Integer, Integer> e : extraMats.entrySet()) {
            int alreadyNeed = (e.getKey() == mainPid) ? needMain : 0;
            if (save.getPropCount(e.getKey(), defaultCnt) < alreadyNeed + e.getValue()) {
                enough = false;
                break;
            }
        }
        long needWeight = (long) (rcfg != null && rcfg.value() > 0 ? rcfg.value() : 300) * times;
        int alcType = rcfg != null ? rcfg.type() : 2;
        int baseHp = (rcfg != null && rcfg.hpReduce() > 0) ? rcfg.hpReduce() : 80;
        int hpCost = builders.computeAlchemyHpCost(save, alcType, supNeko, baseHp, times);
        if (!enough || weightSum < needWeight || !consumeNekoHp(save, supUid, hpCost, now)) {
            sendPacket(out, 4284, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        save.consumeProp(mainPid, needMain, defaultCnt);
        for (Map.Entry<Integer, Integer> e : extraMats.entrySet()) {
            save.consumeProp(e.getKey(), e.getValue(), defaultCnt);
        }
        int baseExp = (rcfg != null && rcfg.exp() > 0) ? rcfg.exp() : 200;
        int expAdd = builders.computeAlchemyExpGain(save, alcType, supNeko, baseExp, times);
        save.incrementCounterMap("alchemy_neko_exp", String.valueOf(supNeko), expAdd, 0);
        int formFashion = pickNekoFormFashion(save, mainNeko);
        Map<Integer, Integer> mainOwned = new LinkedHashMap<>(
                builders.collectOwnedNekoPhotoCounts(save).getOrDefault(mainNeko, Compat.mapOf()));
        List<Integer> unownedPool = new ArrayList<>();
        for (int pid : tables.allPhotoIds) {
            if (!mainOwned.containsKey(pid)) unownedPool.add(pid);
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (int t = 0; t < times; t++) {
            int pickedPid;
            boolean isNew = false;
            if (!unownedPool.isEmpty()) {
                int idx = ThreadLocalRandom.current().nextInt(unownedPool.size());
                pickedPid = unownedPool.remove(idx);
                isNew = true;
            } else if (!tables.allPhotoIds.isEmpty()) {
                pickedPid = tables.allPhotoIds.get(ThreadLocalRandom.current().nextInt(tables.allPhotoIds.size()));
            } else {
                pickedPid = 8001;
            }
            recordTravelPhoto(save, mainNeko, pickedPid, 1);
            int seqCnt = save.getCounterMap("travel_photos", String.valueOf(pickedPid), 1);
            long uid = (long) pickedPid * 1000L + seqCnt;
            ProtoWire.Writer tpi = ProtoWire.writer()
                    .writeInt(1, uid)
                    .writeInt(2, pickedPid)
                    .writeInt(3, 10101)
                    .writeInt(4, now)
                    .writeInt(5, isNew ? 1 : 0)
                    .writeInt(6, 1);
            rsp.writeMsg(2, ProtoWire.writer().writeInt(1, formFashion).writeMsg(2, tpi));
        }
        if (formFashion > 0) rsp.writeInt(3, formFashion);
        boolean eChg = updateEntrustProgress(save, 40, 2, times); // EQT_ALCHEMY type=2
        pushSyncIfChanged(out, save, snap, Compat.listOf(supNeko), false, false, eChg, false, false, false,
                false, false, false, false, false, true, true);
        sendPacket(out, 4284, rsp.toByteArray(), seqId);
    }

    private void handleGetCollectTravelPhotos(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int collectId = f.getInt(1, 1);
        int groupId = save.getInt("photo_collect_group_id", 1001);
        List<int[]> targets = new ArrayList<>();
        for (byte[] raw : f.getBytesList(2)) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(raw);
            int pid = pf.getInt(1, 0), fid = pf.getInt(2, 0);
            if (pid > 0) targets.add(new int[]{pid, fid});
        }
        if (targets.isEmpty()) {
            GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(groupId, collectId);
            if (cfg != null) targets.addAll(cfg.photoForms());
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, collectId);
        for (int[] t : targets) {
            int pid = t[0], fid = t[1];
            int ownedCnt = Math.max(save.getCounterMap("travel_photos", String.valueOf(pid), 0),
                    save.isFullTest() ? 1 : 0);
            long subUid = save.getLongCounterMap("photo_collect_submitted", groupId + "_" + collectId + "_" + pid + "_" + fid, 0L);
            if (ownedCnt > 0) {
                ProtoWire.Writer data = ProtoWire.writer().writeInt(1, pid).writeInt(2, fid);
                for (int idx = 0; idx < ownedCnt; idx++) {
                    long uid = (long) pid * 1000L + idx + 1L;
                    if (subUid > 0L && uid == subUid) continue;
                    data.writeInt(3, uid);
                }
                rsp.writeMsg(3, data);
            }
        }
        sendPacket(out, 3574, rsp.toByteArray(), seqId);
    }

    private void handleSubmitTravelPhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int collectId = f.getInt(1, 1);
        int pid = f.getInt(2, 0);
        int fid = f.getInt(3, 0);
        long photoUid = f.getLong(4, 0L);
        int groupId = save.getInt("photo_collect_group_id", 1001);
        GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(groupId, collectId);
        boolean inCfg = cfg == null;
        if (cfg != null) {
            for (int[] pf : cfg.photoForms()) {
                if (pf[0] == pid && (fid <= 0 || pf[1] == fid)) {
                    if (fid <= 0) fid = pf[1];
                    inCfg = true;
                    break;
                }
            }
        }
        String subKey = groupId + "_" + collectId + "_" + pid + "_" + fid;
        if (pid <= 0 || (!save.isFullTest() && (!inCfg || save.getCounterMap("travel_photos", String.valueOf(pid), 0) <= 0))
                || save.getLongCounterMap("photo_collect_submitted", subKey, 0L) > 0L) {
            sendPacket(out, 3568, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        save.setLongCounterMap("photo_collect_submitted", subKey, photoUid > 0L ? photoUid : (long) pid * 1000L + 1L);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int singlePkg = (cfg != null && cfg.singleDropPkgId() > 0) ? cfg.singleDropPkgId() : 700901;
        for (GameTables.CostItem d : tables.rollDropPackage(singlePkg)) {
            grantReward(save, rsp, 2, d.type(), d.param(), d.count());
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false, false, true, false, false);
        sendPacket(out, 3568, rsp.toByteArray(), seqId);
    }

    private int countPhotoCollectSubmitted(LocalSave save, int groupId, GameTables.TravelPhotoCollectCfg cfg) {
        if (cfg == null) return 0;
        int cnt = 0;
        for (int[] pf : cfg.photoForms()) {
            if (save.getLongCounterMap("photo_collect_submitted", groupId + "_" + cfg.collectId() + "_" + pf[0] + "_" + pf[1], 0L) > 0L) {
                cnt++;
            }
        }
        return cnt;
    }

    private void handleClaimPhotoCollectionReward(OutputStream out, LocalSave save, int cmdId, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int aid = f.getInt(1, 1);
        int groupId = save.getInt("photo_collect_group_id", 1001);
        String ak = (cmdId == 3569) ? ("3569_" + groupId + "_" + aid) : ("3571_" + aid);
        Integer pkgId;
        boolean ready;
        if (cmdId == 3569) {
            GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(groupId, aid);
            pkgId = cfg != null ? cfg.dropPkgId() : tables.photoCollectDropPkg.get(aid);
            int submitted = countPhotoCollectSubmitted(save, groupId, cfg);
            int need = cfg != null ? Math.max(1, cfg.needCount()) : 1;
            ready = save.isFullTest() || (cfg != null && submitted >= need);
        } else {
            pkgId = tables.photoCollectRateDropPkg.get(aid);
            boolean allPagesReady = true;
            for (int cid = 1; cid <= 3; cid++) {
                GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(aid, cid);
                if (cfg != null && countPhotoCollectSubmitted(save, aid, cfg) < Math.max(1, cfg.needCount())) {
                    allPagesReady = false;
                    break;
                }
            }
            ready = save.isFullTest() || allPagesReady;
        }
        if (pkgId == null || !ready || save.getCounterMap("one_shot_claimed", ak, 0) > 0
                || (cmdId == 3569 && save.getCounterMap("one_shot_claimed", "3569_" + aid, 0) > 0)) {
            sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).writeInt(2, aid).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        save.setCounterMap("one_shot_claimed", ak, 1);
        if (cmdId == 3569) {
            save.setCounterMap("one_shot_claimed", "3569_" + aid, 1);
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, aid);
        for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
            grantReward(save, rsp, 3, d.type(), d.param(), d.count());
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false, false, true, false, false);
        sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
    }

    private void handleGetFetters(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, nekoId);
        int eqFet = save.getCounterMap("neko_equip_fetter", String.valueOf(nekoId), 0);
        for (int fid : tables.allFetterIds) {
            int fNeko = tables.fetterNekoMap.getOrDefault(fid, 0);
            if (fNeko != nekoId) continue;
            if (!save.isFullTest() && !save.getIntList("unlocked_fetters", Compat.listOf()).contains(fid)) continue;
            int star = save.getCounterMap("fetter_star", String.valueOf(fid), save.isFullTest() ? 5 : 1);
            int lv = save.getCounterMap("fetter_level", String.valueOf(fid), save.isFullTest() ? 10 : 1);
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeSint(1, fid).writeSint(2, star).writeSint(3, lv)
                    .writeSint(4, eqFet == fid ? 1 : 0).writeSint(5, nekoId).writeInt(6, 0));
        }
        sendPacket(out, 62108, rsp.toByteArray(), seqId);
    }

    private void handleFetchRank(OutputStream out, LocalSave save, int cmdId, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int rtype = (int) f.getSint(1, 1);
        int sub = (int) f.getSint(2, 0);
        long score = cmdId == 3405 ? save.getLong("tour_total_score", 0L) : save.getLong("dance_best_score", 0L);
        ProtoWire.Writer brief = ProtoWire.writer()
                .writeInt(1, save.getAccountId())
                .writeString(2, save.getString("player_name", "新晋铲屎官"))
                .writeInt(3, save.getInt("icon_id", 1))
                .writeInt(4, save.getInt("level", 1));
        ProtoWire.Writer entry = ProtoWire.writer().writeMsg(1, brief).writeInt(2, score);
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeSint(1, 0).writeSint(2, rtype);
        if (cmdId == 3405) {
            rsp.writeSint(3, sub).writeInt(4, 0).writeInt(5, 1)
                    .writeInt(6, 1).writeInt(7, 1)
                    .writeMsg(8, entry).writeInt(9, 1).writeMsg(10, entry);
        } else {
            rsp.writeInt(3, 0).writeInt(4, 1)
                    .writeMsg(7, entry).writeInt(8, 1).writeSint(9, sub);
        }
        sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
    }

    private void handleFetchDanceRank(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int rtype = (int) f.getSint(1, 1);
        int sub = (int) f.getSint(2, 0);
        long score = save.getLong("dance_best_score", 0L);
        ProtoWire.Writer brief = ProtoWire.writer()
                .writeInt(1, save.getAccountId())
                .writeString(2, save.getString("player_name", "新晋铲屎官"))
                .writeInt(3, save.getInt("icon_id", 1))
                .writeInt(4, save.getInt("level", 1));
        ProtoWire.Writer entry = ProtoWire.writer().writeMsg(1, brief).writeInt(2, score);
        for (int nid : save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId()))) entry.writeInt(3, nid);
        sendPacket(out, 3404, ProtoWire.writer()
                .writeSint(1, 0).writeSint(2, rtype).writeSint(3, sub).writeInt(4, 0).writeInt(5, 1)
                .writeMsg(6, entry).writeInt(7, 1).writeMsg(8, entry).toByteArray(), seqId);
    }

    private void handleMonthCardPull(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
        for (GameTables.MonthCardCfg mc : tables.monthCards.values()) {
            long expAt = save.getLongCounterMap("month_card_expire", String.valueOf(mc.id()), 0L);
            if (expAt > now || save.isFullTest()) {
                String dayKey = "mc_" + mc.id() + "_" + LocalDate.now();
                int canDaily = save.getCounterMap("one_shot_claimed", dayKey, 0) == 0 ? 1 : 0;
                rsp.writeMsg(2, ProtoWire.writer()
                        .writeInt(1, mc.id())
                        .writeInt(2, save.getLongCounterMap("month_card_buy", String.valueOf(mc.id()), now))
                        .writeInt(3, expAt > now ? expAt : now + (long) Math.max(1, mc.days()) * 86400L)
                        .writeInt(5, canDaily));
            }
        }
        sendPacket(out, 61002, rsp.toByteArray(), seqId);
    }

    private void handleMallPullData(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        ProtoWire.Writer mallW = ProtoWire.writer();
        for (GameTables.MallItemCfg item : tables.mallItems.values()) {
            int bought = save.getCounterMap("mall_bought", String.valueOf(item.id()), 0);
            if (bought > 0) {
                mallW.writeMsg(2, ProtoWire.writer().writeInt(1, item.id()).writeInt(2, bought));
            }
            if (item.limitRule() > 0) {
                GameTables.MallLimitRuleCfg lr = tables.mallLimitRules.get(item.limitRule());
                if (lr != null && lr.limitNum() > 0) {
                    mallW.writeMsg(1, ProtoWire.writer()
                            .writeInt(1, item.id())
                            .writeInt(2, Math.max(0, lr.limitNum() - bought))
                            .writeInt(3, now));
                }
            }
        }
        for (GameTables.MonthCardCfg mc : tables.monthCards.values()) {
            long expAt = save.getLongCounterMap("month_card_expire", String.valueOf(mc.id()), 0L);
            if (expAt > now || save.isFullTest()) {
                mallW.writeMsg(3, ProtoWire.writer()
                        .writeInt(1, mc.id())
                        .writeInt(2, save.getLongCounterMap("month_card_buy", String.valueOf(mc.id()), now))
                        .writeInt(3, expAt > now ? expAt : now + (long) Math.max(1, mc.days()) * 86400L));
            }
        }
        sendPacket(out, 61006, ProtoWire.writer().writeSint(1, 0).writeMsg(2, mallW).toByteArray(), seqId);
    }

    private void handleMallPurchase(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now, int seqId) throws IOException {
        int itemId = f.getInt(1, 0);
        String channel = f.getString(2, "local");
        GameTables.MallItemCfg item = tables.mallItems.get(itemId);
        // 仅允许非人民币直购的站内货币购买，真实货币(currencyType==6)在离线模式下拒绝伪造发货
        if (item == null || item.currencyType() == 6) {
            sendPacket(out, 61008, ProtoWire.writer().writeSint(1, 1).writeString(2, channel).toByteArray(), seqId);
            return;
        }
        if (item.limitRule() > 0) {
            GameTables.MallLimitRuleCfg lr = tables.mallLimitRules.get(item.limitRule());
            int bought = save.getCounterMap("mall_bought", String.valueOf(itemId), 0);
            if (lr != null && lr.limitNum() > 0 && bought >= lr.limitNum()) {
                sendPacket(out, 61008, ProtoWire.writer().writeSint(1, 1).writeString(2, channel).toByteArray(), seqId);
                return;
            }
        }
        SyncSnapshot snap = snapshotSyncState(save);
        if (item.price() > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(item.currencyType(), item.currencyType(), item.price())))) {
            sendPacket(out, 61008, ProtoWire.writer().writeSint(1, 1).writeString(2, channel).toByteArray(), seqId);
            return;
        }
        save.incrementCounterMap("mall_bought", String.valueOf(itemId), 1, 0);
        String orderId = "LOCAL_" + save.getAccountId() + "_" + itemId + "_" + now;
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeString(2, channel).writeString(3, orderId);
        int dropId = item.normalDropGift() > 0 ? item.normalDropGift() : (item.itemType() == 11 ? item.itemParam() : 0);
        if (dropId > 0) {
            for (GameTables.CostItem d : tables.rollDropPackage(dropId)) {
                grantReward(save, rsp, 4, d.type(), d.param(), d.count());
            }
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
        sendPacket(out, 61008, rsp.toByteArray(), seqId);
    }

    private List<Integer> mergeChangedNekos(LocalSave save, Set<Integer> nekosBefore, Set<Integer> fashionsBefore) {
        LinkedHashSet<Integer> changed = new LinkedHashSet<>(collectFashionRewardNekoIds(save, fashionsBefore));
        for (int nid : save.getUnlockedNekoTypeIds()) {
            if (!nekosBefore.contains(nid)) changed.add(nid);
        }
        return Compat.copyList(changed);
    }

    private void recordLotteryEntry(LocalSave save, int recType, int floorType, int rt, int rp, int rc, long ts) {
        if (rt <= 0 || rc <= 0) return;
        String key = "lottery_records_" + recType;
        String cur = save.getString(key, "");
        String entry = floorType + "," + ts + "," + rt + "," + rp + "," + rc;
        List<String> list = new ArrayList<>();
        list.add(entry);
        if (!Compat.isBlank(cur)) {
            for (String s : cur.split(";")) {
                if (!s.isEmpty() && list.size() < 100) list.add(s);
            }
        }
        save.put(key, String.join(";", list));
    }

    private void handleLotteryRecord(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int recType = f.getInt(1, 0);
        int startPos = Math.max(0, f.getInt(2, 0));
        String cur = save.getString("lottery_records_" + recType, "");
        List<String> all = new ArrayList<>();
        if (!Compat.isBlank(cur)) {
            for (String s : cur.split(";")) {
                if (!s.isEmpty()) all.add(s);
            }
        }
        int total = all.size();
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, total)
                .writeInt(3, startPos)
                .writeInt(4, recType);
        int end = Math.min(total, startPos + 20);
        for (int i = startPos; i < end; i++) {
            String[] parts = all.get(i).split(",");
            if (parts.length < 5) continue;
            try {
                int fl = Integer.parseInt(parts[0]);
                long ts = Long.parseLong(parts[1]);
                int rt = Integer.parseInt(parts[2]);
                int rp = Integer.parseInt(parts[3]);
                int rc = Integer.parseInt(parts[4]);
                byte[] rwBytes = builders.buildRewardData(rt, rp, rc);
                rsp.writeMsg(5, ProtoWire.writer()
                        .writeBytes(1, rwBytes)
                        .writeInt(3, fl)
                        .writeInt(4, ts));
            } catch (NumberFormatException ignored) {}
        }
        sendPacket(out, 4252, rsp.toByteArray(), seqId);
    }

    private List<Integer> collectFashionRewardNekoIds(LocalSave save, Set<Integer> fashionsBefore) {
        LinkedHashSet<Integer> changed = new LinkedHashSet<>();
        for (int fid : save.getIntList("unlocked_fashions", Compat.listOf())) {
            if (!fashionsBefore.contains(fid)) {
                GameTables.FashionCfg fc = tables.fashionConfigs.get(fid);
                if (fc != null && fc.nekoId() > 0 && isNekoOwned(save, fc.nekoId())) {
                    changed.add(fc.nekoId());
                }
            }
        }
        return Compat.copyList(changed);
    }

    private record SyncSnapshot(
            Map<String, Long> bag,
            Set<Integer> nekos,
            Set<Integer> fashions,
            Map<String, Long> assets,
            Map<String, Long> attrs,
            Map<String, Long> photos,
            Map<String, Long> creditsAcc,
            List<Integer> treasures,
            int prayCur,
            int prayChip,
            int visitEnergy,
            int visitRecharges,
            List<Integer> frameRedDots,
            int pedCanUse,
            int pedTotal,
            int pedToday,
            Map<String, Long> alcExp,
            List<Integer> alcRecipes,
            int days,
            List<Integer> visionScenes,
            Set<Integer> unlockedCgs,
            Map<String, Long> visitedCgs,
            int formSignCount,
            List<Integer> opBtns,
            String playerName,
            String playerPortrait,
            String playerSignature,
            int playerSex,
            List<Integer> playerLabels,
            int playerFrame,
            int visitGiftCount,
            int visitReturnGiftCount,
            long alcReadyAt,
            long alcStartAt,
            Map<String, Long> foodReadyAt,
            Map<String, Long> foodWbExp) {}

    private SyncSnapshot snapshotSyncState(LocalSave save) {
        int stepDef = save.isFullTest() ? tables.commonInt("STEPS_CONVERT_LIMIT", 8000) : 0;
        String defName = save.isFullTest() ? "LocalPlayer" : "新晋铲屎官";
        return new SyncSnapshot(
                save.getCounterMapSnapshot("backpack"),
                new LinkedHashSet<>(save.getUnlockedNekoTypeIds()),
                new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf())),
                save.getAssets(),
                save.getCounterMapSnapshot("player_attrs"),
                save.getCounterMapSnapshot("travel_photos"),
                save.getCounterMapSnapshot("credits_acc"),
                Compat.copyList(save.getIntList("unlocked_treasures", Compat.listOf())),
                save.getInt("pray_power_cur", 0),
                save.getInt("pray_power_chip", 0),
                save.getInt("visit_energy", tables.commonInt("VISIT_ENERGY_LIMIT", 3)),
                save.getCounterMap("visit_recharge_daily", "count", 0),
                Compat.copyList(save.getIntList("frame_red_dots", Compat.listOf())),
                save.getInt("pedometer_can_use_step", stepDef),
                save.getInt("pedometer_total_step", stepDef),
                save.getInt("pedometer_today_step", 0),
                save.getCounterMapSnapshot("alchemy_neko_exp"),
                Compat.copyList(save.getIntList("alchemy_unlocked_recipes", Compat.listOf())),
                save.getInt("days", save.isFullTest() ? 7 : 1),
                Compat.copyList(save.getIntList("use_vision_scene", Compat.listOf())),
                new LinkedHashSet<>(save.getUnlockedCgIds()),
                save.getCounterMapSnapshot("visited_cgs"),
                save.getInt("form_daily_sign_count", 0),
                Compat.copyList(save.getIntList("operation_btn_list", Compat.listOf())),
                save.getString("player_name", defName),
                save.getString("player_portrait", ""),
                save.getString("player_signature", ""),
                save.getInt("player_sex", 0),
                Compat.copyList(save.getIntList("player_labels", Compat.listOf())),
                save.getInt("player_frame", 0),
                save.getInt("daily_visit_gift_count", 0),
                save.getInt("daily_visit_return_gift_count", 0),
                save.getLong("alchemy_ready_at", 0L),
                save.getLong("alchemy_start_at", 0L),
                save.getCounterMapSnapshot("food_slot_ready_at"),
                save.getCounterMapSnapshot("food_wb_exp"));
    }

    private static List<Integer> diffPositiveCountKeys(Map<String, Long> before, Map<String, Long> after) {
        List<Integer> changed = new ArrayList<>();
        for (Map.Entry<String, Long> e : after.entrySet()) {
            long cur = e.getValue() != null ? e.getValue() : 0L;
            long prev = before.getOrDefault(e.getKey(), 0L);
            if (cur > 0L && cur != prev) {
                try {
                    int id = Integer.parseInt(e.getKey());
                    if (id > 0) changed.add(id);
                } catch (NumberFormatException ignored) {}
            }
        }
        return changed;
    }

    private void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures) throws IOException {
        pushSyncIfChanged(out, save, before, extraNekos, includePrayPower, includeCredits,
                includeEntrust, includeCatteryAndRepo, includeDailyQuests, includeTreasures,
                false, false, false, false, false, false, false);
    }

    private void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures,
                                   boolean includeVisit, boolean includePhotoCollect,
                                   boolean includeFetters, boolean includeFrameRd) throws IOException {
        pushSyncIfChanged(out, save, before, extraNekos, includePrayPower, includeCredits,
                includeEntrust, includeCatteryAndRepo, includeDailyQuests, includeTreasures,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                false, false, false);
    }

    private void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures,
                                   boolean includeVisit, boolean includePhotoCollect,
                                   boolean includeFetters, boolean includeFrameRd,
                                   boolean includeLimitNums, boolean includePhotosInfo,
                                   boolean includeAlchemy) throws IOException {
        pushSyncIfChanged(out, save, before, extraNekos, includePrayPower, includeCredits,
                includeEntrust, includeCatteryAndRepo, includeDailyQuests, includeTreasures,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                includeLimitNums, includePhotosInfo, includeAlchemy,
                false, false, false, false);
    }

    private void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures,
                                   boolean includeVisit, boolean includePhotoCollect,
                                   boolean includeFetters, boolean includeFrameRd,
                                   boolean includeLimitNums, boolean includePhotosInfo,
                                   boolean includeAlchemy, boolean includeDays,
                                   boolean includeColorEgg, boolean includePanelEgg,
                                   boolean includeVisionScene) throws IOException {
        Map<Integer, Integer> changedProps = diffBackpackChanges(save, before.bag());
        LinkedHashSet<Integer> changedNekos = new LinkedHashSet<>(mergeChangedNekos(save, before.nekos(), before.fashions()));
        if (extraNekos != null) {
            for (int nid : extraNekos) {
                if (nid > 0 && isNekoOwned(save, nid)) changedNekos.add(nid);
            }
        }
        List<Integer> changedPhotos = diffPositiveCountKeys(before.photos(), save.getCounterMapSnapshot("travel_photos"));
        boolean photosInfoChg = includePhotosInfo || !changedPhotos.isEmpty();
        boolean assetsChg = !before.assets().equals(save.getAssets());
        boolean attrsChg = !before.attrs().equals(save.getCounterMapSnapshot("player_attrs"));
        boolean prayChg = includePrayPower
                || before.prayCur() != save.getInt("pray_power_cur", 0)
                || before.prayChip() != save.getInt("pray_power_chip", 0);
        boolean credChg = includeCredits || !before.creditsAcc().equals(save.getCounterMapSnapshot("credits_acc"));
        boolean treasChg = includeTreasures || !before.treasures().equals(save.getIntList("unlocked_treasures", Compat.listOf()));
        boolean visitChg = includeVisit
                || before.visitEnergy() != save.getInt("visit_energy", tables.commonInt("VISIT_ENERGY_LIMIT", 3))
                || before.visitRecharges() != save.getCounterMap("visit_recharge_daily", "count", 0);
        boolean frameChg = includeFrameRd
                || !before.frameRedDots().equals(save.getIntList("frame_red_dots", Compat.listOf()));
        int stepDef = save.isFullTest() ? tables.commonInt("STEPS_CONVERT_LIMIT", 8000) : 0;
        boolean limitChg = includeLimitNums
                || before.pedCanUse() != save.getInt("pedometer_can_use_step", stepDef)
                || before.pedTotal() != save.getInt("pedometer_total_step", stepDef)
                || before.pedToday() != save.getInt("pedometer_today_step", 0);
        boolean alcChg = includeAlchemy
                || !before.alcExp().equals(save.getCounterMapSnapshot("alchemy_neko_exp"))
                || !before.alcRecipes().equals(save.getIntList("alchemy_unlocked_recipes", Compat.listOf()));
        boolean daysChg = includeDays || before.days() != save.getInt("days", save.isFullTest() ? 7 : 1);
        boolean visionChg = includeVisionScene
                || !before.visionScenes().equals(save.getIntList("use_vision_scene", Compat.listOf()));
        boolean dailyTourChg = daysChg;
        boolean cgDataChg = !before.unlockedCgs().equals(new LinkedHashSet<>(save.getUnlockedCgIds()))
                || !before.visitedCgs().equals(save.getCounterMapSnapshot("visited_cgs"));
        boolean formSignChg = before.formSignCount() != save.getInt("form_daily_sign_count", 0);
        boolean opBtnChg = !before.opBtns().equals(save.getIntList("operation_btn_list", Compat.listOf()));
        String defName = save.isFullTest() ? "LocalPlayer" : "新晋铲屎官";
        boolean personalChg = !before.playerName().equals(save.getString("player_name", defName))
                || !before.playerPortrait().equals(save.getString("player_portrait", ""))
                || !before.playerSignature().equals(save.getString("player_signature", ""))
                || before.playerSex() != save.getInt("player_sex", 0)
                || !before.playerLabels().equals(save.getIntList("player_labels", Compat.listOf()))
                || before.playerFrame() != save.getInt("player_frame", 0);
        boolean visitGiftChg = before.visitGiftCount() != save.getInt("daily_visit_gift_count", 0)
                || before.visitReturnGiftCount() != save.getInt("daily_visit_return_gift_count", 0);
        boolean foodChg = !before.foodReadyAt().equals(save.getCounterMapSnapshot("food_slot_ready_at"))
                || !before.foodWbExp().equals(save.getCounterMapSnapshot("food_wb_exp"));
        boolean refineChg = before.alcReadyAt() != save.getLong("alchemy_ready_at", 0L)
                || before.alcStartAt() != save.getLong("alchemy_start_at", 0L);
        if (changedProps.isEmpty() && changedNekos.isEmpty() && changedPhotos.isEmpty()
                && !assetsChg && !attrsChg && !prayChg && !credChg
                && !includeEntrust && !includeCatteryAndRepo && !includeDailyQuests && !treasChg
                && !visitChg && !includePhotoCollect && !includeFetters && !frameChg
                && !limitChg && !photosInfoChg && !alcChg
                && !daysChg && !includeColorEgg && !includePanelEgg && !visionChg
                && !dailyTourChg && !cgDataChg
                && !formSignChg && !opBtnChg && !personalChg && !visitGiftChg
                && !foodChg && !refineChg) {
            return;
        }
        sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps,
                new ArrayList<>(changedNekos), changedPhotos,
                prayChg, credChg, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, treasChg, attrsChg,
                visitChg, includePhotoCollect, includeFetters, frameChg,
                limitChg, photosInfoChg, alcChg,
                daysChg, includeColorEgg, includePanelEgg, visionChg,
                dailyTourChg, cgDataChg,
                formSignChg, opBtnChg, personalChg, visitGiftChg,
                foodChg, refineChg), 0);
    }

    private Map<Integer, Integer> diffBackpackChanges(LocalSave save, Map<String, Long> before) {
        Map<String, Long> after = save.getCounterMapSnapshot("backpack");
        Map<Integer, Integer> diff = new LinkedHashMap<>();
        LinkedHashSet<String> allKeys = new LinkedHashSet<>(before.keySet());
        allKeys.addAll(after.keySet());
        for (String k : allKeys) {
            try {
                int pid = Integer.parseInt(k);
                int prev = before.getOrDefault(k, 0L).intValue();
                int cur = after.getOrDefault(k, 0L).intValue();
                if (pid > 0 && prev != cur) diff.put(pid, cur);
            } catch (NumberFormatException ignored) {}
        }
        return diff;
    }

    private void handleCompleteFeedProp(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        List<int[]> toBuy = new ArrayList<>();
        Map<Integer, Long> totalCosts = new LinkedHashMap<>();
        for (byte[] raw : f.getBytesList(1)) {
            ProtoWire.DecodedFields itf = ProtoWire.decode(raw);
            int pid = itf.getInt(2, itf.getInt(1, 0));
            int reqCnt = itf.getInt(3, 0);
            if (pid <= 0 || reqCnt <= 0) continue;
            GameTables.FeedPropCfg fcfg = tables.feedPropsByItemId.get(pid);
            if (fcfg == null || fcfg.compCount() <= 0 || fcfg.compPrice() <= 0) {
                sendPacket(out, 4248, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                return;
            }
            int batches = Math.max(1, (reqCnt + fcfg.compCount() - 1) / fcfg.compCount());
            int grantCnt = batches * fcfg.compCount();
            long cost = (long) batches * fcfg.compPrice();
            totalCosts.merge(fcfg.compAsset() > 0 ? fcfg.compAsset() : 1, cost, Long::sum);
            toBuy.add(new int[]{pid, grantCnt});
        }
        if (toBuy.isEmpty()) {
            sendPacket(out, 4248, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        for (Map.Entry<Integer, Long> ce : totalCosts.entrySet()) {
            if (save.getAsset(ce.getKey()) < ce.getValue()) {
                sendPacket(out, 4248, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                return;
            }
        }
        for (Map.Entry<Integer, Long> ce : totalCosts.entrySet()) {
            save.addAssetDelta(ce.getKey(), -ce.getValue());
        }
        int defCnt = defaultPropCount(save);
        Map<Integer, Integer> changedProps = new LinkedHashMap<>();
        for (int[] buy : toBuy) {
            int nv = save.getPropCount(buy[0], defCnt) + buy[1];
            save.setCounterMap("backpack", String.valueOf(buy[0]), nv);
            changedProps.put(buy[0], nv);
        }
        // Push 1999 before 4248 so UIPanelFeed updates BackpackMgr & clears notEnough before FillFeedSucc fires OnBtnFeedClick(true)
        sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                false, false, false), 0);
        sendPacket(out, 4248, ProtoWire.writer().writeInt(1, 0).toByteArray(), seqId);
    }

    private boolean handlePlotStartPrayCost(OutputStream out, LocalSave save, int pid) throws IOException {
        if (pid <= 0) return true;
        if (save.isFullTest() || save.getIntList("completed_plots", Compat.listOf()).contains(pid)
                || save.getCounterMap("plot_paid", String.valueOf(pid), 0) > 0) {
            return true;
        }
        int cost = tables.plotPrayPowerCosts.getOrDefault(pid, 0);
        if (cost > 0) {
            int cur = save.getInt("pray_power_cur", 0);
            if (cur < cost) return false;
            save.addPrayPower(-cost);
            save.setCounterMap("plot_paid", String.valueOf(pid), 1);
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                    true, false, false), 0);
        }
        return true;
    }

    private void finishPlotWithSnapshotSync(OutputStream out, LocalSave save, int pid,
                                              ProtoWire.Writer rsp, int rwFieldNum) throws IOException {
        if (pid <= 0) return;
        SyncSnapshot snap = snapshotSyncState(save);
        save.addUniqueInt("completed_plots", pid);
        int finRewardId = tables.plotFinishRewards.getOrDefault(pid, 0);
        if (finRewardId > 0 && save.getCounterMap("one_shot_claimed", "plot_fin_" + pid, 0) == 0) {
            save.setCounterMap("one_shot_claimed", "plot_fin_" + pid, 1);
            for (GameTables.CostItem rw : tables.generalRewards.getOrDefault(finRewardId, Compat.listOf())) {
                grantReward(save, rsp, rwFieldNum, rw.type(), rw.param(), rw.count());
            }
        }
        boolean eChg = updateEntrustPlotWatched(save, pid);
        pushSyncIfChanged(out, save, snap, Compat.listOf(), true, true, eChg, false, false, false);
    }

    private boolean consumeFashionUpgradeCosts(LocalSave save, List<GameTables.CostItem> costs, boolean useCommPiece) {
        return consumeFashionUpgradeCosts(save, -1, costs, useCommPiece);
    }

    private boolean consumeFashionUpgradeCosts(LocalSave save, int nekoId, List<GameTables.CostItem> costs, boolean useCommPiece) {
        if (costs == null || costs.isEmpty()) return true;
        int fragReduce = nekoId > 0 ? builders.computeFashionUpgradeFragReduce(save, nekoId)
                : builders.computeFashionUpgradeFragReduce(save, -1);
        List<GameTables.CostItem> effCosts = new ArrayList<>(costs.size());
        for (GameTables.CostItem c : costs) {
            int cnt = c.count();
            if (cnt > 0 && c.type() == 3 && fragReduce > 0) {
                GameTables.PropCfg pc = tables.propConfigs.get(c.param());
                if (pc != null && pc.propType() == 17) { // IT_FASHION_FRAG = 17, TET_FASHION_UPDATE_CHIP = 12
                    cnt = Math.max(0, cnt - fragReduce);
                }
            }
            if (cnt > 0) effCosts.add(new GameTables.CostItem(c.type(), c.param(), cnt));
        }
        if (effCosts.isEmpty() || consumeCosts(save, effCosts)) return true;
        if (!useCommPiece) return false;
        int defaultCnt = defaultPropCount(save);
        List<int[]> propPlan = new ArrayList<>(); // {propId, cnt}
        Map<Integer, Long> assetPlan = new LinkedHashMap<>();
        Map<Integer, Integer> tempProps = new LinkedHashMap<>();
        for (GameTables.CostItem c : effCosts) {
            if (c.count() <= 0) continue;
            if (c.type() != 3) {
                assetPlan.merge(c.type(), (long) c.count(), Long::sum);
                continue;
            }
            int avail = tempProps.computeIfAbsent(c.param(), pid -> save.getPropCount(pid, defaultCnt));
            if (avail >= c.count()) {
                tempProps.put(c.param(), avail - c.count());
                propPlan.add(new int[]{c.param(), c.count()});
            } else {
                GameTables.CommFashionPieceCfg cfp = tables.commFashionPieces.get(c.param());
                if (cfp == null || cfp.commPropId() <= 0) return false;
                if (avail > 0) {
                    tempProps.put(c.param(), 0);
                    propPlan.add(new int[]{c.param(), avail});
                }
                int missing = c.count() - Math.max(0, avail);
                int needComm = ((missing + Math.max(1, cfp.incrCnt()) - 1) / Math.max(1, cfp.incrCnt())) * Math.max(1, cfp.reduceCnt());
                int availComm = tempProps.computeIfAbsent(cfp.commPropId(), cid -> save.getPropCount(cid, defaultCnt));
                if (availComm < needComm) return false;
                tempProps.put(cfp.commPropId(), availComm - needComm);
                propPlan.add(new int[]{cfp.commPropId(), needComm});
            }
        }
        for (Map.Entry<Integer, Long> ae : assetPlan.entrySet()) {
            if (save.getAsset(ae.getKey()) < ae.getValue()) return false;
        }
        for (Map.Entry<Integer, Long> ae : assetPlan.entrySet()) {
            save.addAssetDelta(ae.getKey(), -ae.getValue());
        }
        for (int[] p : propPlan) {
            save.consumeProp(p[0], p[1], defaultCnt);
        }
        return true;
    }

    private boolean hasUnfinishedEntrustType(LocalSave save, int eqType) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc != null && sc.type() == eqType) {
                int target = PayloadBuilders.subQuestTarget(sc);
                if (save.getEntrustSubProgress(subId) < target) return true;
            }
        }
        return false;
    }

    private void advanceEntrustByType(OutputStream out, LocalSave save, int eqType, int param1, int delta) throws IOException {
        if (updateEntrustProgress(save, eqType, param1, delta)) {
            sendPacket(out, 1999, builders.buildPlayerDataSyncEntrust(save), 0);
        }
    }

    private boolean updateEntrustProgress(LocalSave save, int eqType, int param1, int delta) {
        return updateEntrustProgress(save, eqType, param1, -1, delta);
    }

    private boolean updateEntrustProgress(LocalSave save, int eqType, int param1, int param2, int delta) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != eqType) continue;
            if (sc.param1() > 0 && param1 > 0 && sc.param1() != param1) continue;
            if (sc.param1() > 0 && param1 <= 0) {
                // Reject specific-item mismatch when caller supplies no specific target id
                if (eqType == 10 || eqType == 53 || eqType == 55 || eqType == 18 || eqType == 31 || eqType == 28 || eqType == 56) {
                    continue;
                }
            }
            if (eqType == 18 && sc.param1() > 0 && param1 < sc.param1()) continue;
            if (eqType == 10 && sc.param2() > 0 && param2 > 0 && sc.param2() != param2) continue;
            int target = PayloadBuilders.subQuestTarget(sc);
            int cur = save.getEntrustSubProgress(subId);
            if (cur < target) {
                int next = Math.min(target, cur + Math.max(1, delta));
                save.setEntrustSubProgress(subId, next);
                changed = true;
                System.out.printf("[ENTRUST] qid=%d sub=%d (type=%d) progress %d -> %d/%d%n",
                        qid, subId, eqType, cur, next, target);
            }
        }
        return changed;
    }

    private boolean setEntrustProgress(LocalSave save, int eqType, int param1, int value) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != eqType) continue;
            if (sc.param1() > 0 && param1 > 0 && sc.param1() != param1) continue;
            int target = PayloadBuilders.subQuestTarget(sc);
            int clamped = Math.min(target, Math.max(0, value));
            int cur = save.getEntrustSubProgress(subId);
            if (clamped > cur) {
                save.setEntrustSubProgress(subId, clamped);
                changed = true;
                System.out.printf("[ENTRUST] qid=%d sub=%d (type=%d) set %d -> %d/%d%n",
                        qid, subId, eqType, cur, clamped, target);
            }
        }
        return changed;
    }

    private boolean updateEntrustPlotWatched(LocalSave save, int pid) {
        if (pid <= 0) return false;
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            boolean match21 = sc.type() == 21 && (sc.param1() == pid || (sc.supplyParam() > 0 && sc.supplyParam() == pid));
            boolean match22 = sc.type() == 22 && sc.param1() == pid;
            if (match21 || match22) {
                int target = PayloadBuilders.subQuestTarget(sc);
                if (save.getEntrustSubProgress(subId) < target) {
                    save.setEntrustSubProgress(subId, target);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private boolean updateEntrustLuggageEquip(LocalSave save, int nkType, int pid) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != 29) continue;
            if ((sc.param1() <= 0 || sc.param1() == nkType) && (sc.param2() <= 0 || sc.param2() == pid)) {
                if (save.getEntrustSubProgress(subId) < 1) {
                    save.setEntrustSubProgress(subId, 1);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private boolean updateEntrustRouteStageReward(LocalSave save, int gid, int stage) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != 50) continue;
            if ((sc.param1() <= 0 || sc.param1() == gid) && stage >= sc.param2()) {
                int target = PayloadBuilders.subQuestTarget(sc);
                if (save.getEntrustSubProgress(subId) < target) {
                    save.setEntrustSubProgress(subId, target);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private int creditRewardOrdinal(int assetType, int cid) {
        int idx = 0;
        for (GameTables.CreditRewardCfg cr : tables.creditRewards.values()) {
            if (cr.assetType() == assetType) {
                idx++;
                if (cr.id() == cid) return idx;
            }
        }
        return cid >= 1000 ? (cid % 100) : cid;
    }

    private boolean updateEntrustCreditExchange(LocalSave save, int cid, int ord) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != 58) continue;
            if (sc.param1() <= 0 || sc.param1() == cid || sc.param1() == ord) {
                if (save.getEntrustSubProgress(subId) < 1) {
                    save.setEntrustSubProgress(subId, 1);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private void syncWornFashionEntrusts(OutputStream out, LocalSave save, int nk) throws IOException {
        List<Integer> worn = save.getWearingFashions(nk, 1);
        if (updateFashionWearEntrusts(save, nk, worn)) {
            sendPacket(out, 1999, builders.buildPlayerDataSyncEntrust(save), 0);
        }
    }

    private static int autoDirectToRouteGroup(int autoDirect) {
        return switch (autoDirect) {
            case 7 -> 3;  // NEKO_ACT_STATE_NORTH -> 北方
            case 8 -> 4;  // NEKO_ACT_STATE_SOUTH -> 南方
            case 9 -> 2;  // NEKO_ACT_STATE_WEST -> 西方
            case 10 -> 1; // NEKO_ACT_STATE_EAST -> 东方
            case 11 -> 5; // NEKO_ACT_STATE_CHINA -> 华夏
            case 12 -> 6; // NEKO_ACT_STATE_GLOBAL -> 环球
            default -> autoDirect;
        };
    }

    private List<Integer> computeWornDirections(List<Integer> worn) {
        Map<Integer, Integer> weights = new LinkedHashMap<>();
        for (int fid : worn) {
            if (tables.nekoFormsByFashionId.containsKey(fid)) continue;
            int rawDir = tables.fashionAutoDirects.getOrDefault(fid, 0);
            int dir = autoDirectToRouteGroup(rawDir);
            int wgt = tables.fashionAutoWeights.getOrDefault(fid, 0);
            if (dir > 0 && wgt > 0) weights.merge(dir, wgt, Integer::sum);
        }
        List<Integer> dirs = new ArrayList<>(weights.keySet());
        dirs.sort((a, b) -> Integer.compare(weights.getOrDefault(b, 0), weights.getOrDefault(a, 0)));
        return dirs.size() > 3 ? dirs.subList(0, 3) : dirs;
    }

    private int computeWornTravelDistance(LocalSave save, List<Integer> worn) {
        int defLv = save.isFullTest() ? 5 : 1;
        int total = 0;
        for (int fid : worn) {
            if (tables.nekoFormsByFashionId.containsKey(fid)) continue;
            int lv = Math.max(1, save.getCounterMap("fashion_level", String.valueOf(fid), defLv));
            total += tables.fashionLevelTravels.getOrDefault(fid + "_" + lv, 0);
        }
        return total;
    }

    private boolean updateFashionWearEntrusts(LocalSave save, int nk, List<Integer> worn) {
        int dist = computeWornTravelDistance(save, worn);
        int prevBest = save.getCounterMap("neko_travel_max_dist", String.valueOf(nk), 0);
        if (dist > prevBest) save.setCounterMap("neko_travel_max_dist", String.valueOf(nk), dist);
        List<Integer> dirs = computeWornDirections(worn);
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            if (sc.type() == 25) {
                if ((sc.param1() <= 0 || sc.param1() == nk) && (sc.param2() <= 0 || worn.contains(sc.param2()))) {
                    if (save.getEntrustSubProgress(subId) < 1) {
                        save.setEntrustSubProgress(subId, 1);
                        changed = true;
                    }
                }
            } else if (sc.type() == 51) {
                if ((sc.param1() <= 0 || sc.param1() == nk) && dirs.contains(sc.param2())) {
                    if (save.getEntrustSubProgress(subId) < 1) {
                        save.setEntrustSubProgress(subId, 1);
                        changed = true;
                    }
                }
            } else if (sc.type() == 52) {
                if (sc.param1() <= 0 || sc.param1() == nk) {
                    int target = PayloadBuilders.subQuestTarget(sc);
                    int val = Math.min(target, Math.max(dist, save.getCounterMap("neko_travel_max_dist", String.valueOf(nk), 0)));
                    if (val > save.getEntrustSubProgress(subId)) {
                        save.setEntrustSubProgress(subId, val);
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private boolean isSuitCollected(LocalSave save, int suitId) {
        GameTables.FashionSuitCfg sc = tables.fashionCollections.get(suitId);
        if (sc == null || sc.fashionIds().isEmpty()) return false;
        for (int fid : sc.fashionIds()) {
            if (!isFashionOwned(save, sc.nekoId(), fid)) return false;
        }
        return true;
    }

    private int countCollectedSuits(LocalSave save, int nekoId) {
        int cnt = 0;
        for (GameTables.FashionSuitCfg sc : tables.fashionCollections.values()) {
            if (nekoId > 0 && sc.nekoId() != nekoId) continue;
            if (isSuitCollected(save, sc.suitId())) cnt++;
        }
        return cnt;
    }

    private boolean syncFashionCollectionProgress(LocalSave save, int fid) {
        boolean changed = false;
        List<Integer> sids = tables.fashionToSuitIds.getOrDefault(fid, Compat.listOf());
        for (int sid : sids) {
            if (isSuitCollected(save, sid)) {
                changed |= setEntrustProgress(save, 35, sid, 1);
            }
        }
        GameTables.FashionCfg fc = tables.fashionConfigs.get(fid);
        if (fc != null && fc.nekoId() > 0) {
            changed |= setEntrustProgress(save, 36, fc.nekoId(), countCollectedSuits(save, fc.nekoId()));
        }
        return changed;
    }

    private boolean applyFashionStarHandbookEntrusts(LocalSave save, int nk, List<Integer> starLvs, List<Integer> hbIds) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            if (sc.type() == 60) {
                if (sc.param1() <= 0 || sc.param1() == nk) {
                    int target = PayloadBuilders.subQuestTarget(sc);
                    for (int lv : starLvs) {
                        if (matchesFashionStarReward(nk, lv, sc.param1(), sc.param2())
                                && save.getEntrustSubProgress(subId) < target) {
                            save.setEntrustSubProgress(subId, target);
                            changed = true;
                        }
                    }
                }
            } else if (sc.type() == 61) {
                if (sc.param1() <= 0 && (!starLvs.isEmpty() || !hbIds.isEmpty())) {
                    if (save.getEntrustSubProgress(subId) < 1) {
                        save.setEntrustSubProgress(subId, 1);
                        changed = true;
                    }
                } else if (sc.param1() == nk) {
                    for (int hid : hbIds) {
                        if (matchesHandbookSuit(hid, sc.param1(), sc.param2())
                                && save.getEntrustSubProgress(subId) < 1) {
                            save.setEntrustSubProgress(subId, 1);
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }

    private boolean matchesFashionStarReward(int nk, int lv, int p1, int p2) {
        if (p1 > 0 && p1 != nk) return false;
        GameTables.NekoFashionStarRewardCfg rcfg = tables.fashionStarRewards.get(nk + "_" + lv);
        return rcfg != null
                ? (rcfg.needStar() >= p2 * 10 || (p2 <= 2 && lv >= p2))
                : (lv >= p2);
    }

    private boolean matchesHandbookSuit(int hbId, int p1, int p2) {
        GameTables.FashionHandbookCfg hcfg = tables.fashionHandbooks.get(hbId);
        return hcfg != null
                && (p1 <= 0 || hcfg.nekoId() == p1)
                && hcfg.condType() == 1
                && (p2 <= 0 || hcfg.awardLevel() >= p2);
    }

    private boolean syncCurrentEntrustProgress(LocalSave save) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        List<Integer> completedPlots = save.getIntList("completed_plots", Compat.listOf());
        List<Integer> unlockedCgs = save.getIntList("unlocked_cgs", Compat.listOf());
        List<Integer> ownedNekos = save.getUnlockedNekoTypeIds();
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            int target = PayloadBuilders.subQuestTarget(sc);
            int cur = save.getEntrustSubProgress(subId);
            if (cur >= target) continue;
            int computed = cur;
            int p1 = sc.param1();
            int p2 = sc.param2();
            switch (sc.type()) {
                case 2 -> { // EQT_WORK_TIMES
                    int cnt = save.getCounterMap("stats", "work_count", 0);
                    if (cnt > 0) computed = cnt;
                }
                case 3 -> { // EQT_PVE_LEVEL
                    List<Integer> passed = save.getIntList("pve_passed_ids", Compat.listOf());
                    if (p1 > 0 && passed.contains(p1)) computed = 1;
                    else if (p1 <= 0) computed = passed.size();
                }
                case 8 -> { // EQT_NEKO_STAR
                    int nk = p1 > 0 ? p1 : save.getLeadNekoTypeId();
                    if (isNekoOwned(save, nk)) {
                        computed = save.getCounterMap("neko_star", (nk * 1000L + 1L) + "", save.isFullTest() ? 5 : 1);
                    }
                }
                case 9 -> { // EQT_NEKO_FAVOR
                    int nk = p1 > 0 ? p1 : save.getLeadNekoTypeId();
                    if (isNekoOwned(save, nk)) {
                        computed = save.getCounterMap("neko_favor", (nk * 1000L + 1L) + "", 0);
                    }
                }
                case 10 -> { // EQT_BUY_FASHION
                    if (p1 > 0 && save.getIntList("unlocked_fashions", Compat.listOf()).contains(p1)) {
                        computed = 1;
                    }
                }
                case 15 -> { // EQT_FORM_QUALITY / EQT_FORM_UPGRADE
                    if (p1 > 0) {
                        int q = save.getCounterMap("neko_form_quality", String.valueOf(p1), save.isFullTest() ? 3 : 1);
                        GameTables.NekoFormCfg fc = tables.nekoFormsByFashionId.get(p1);
                        boolean ownedFormOrFashion = fc != null
                                ? isFashionOwned(save, fc.nekoId(), p1)
                                : save.getIntList("unlocked_fashions", Compat.listOf()).contains(p1);
                        int star = ownedFormOrFashion ? save.getCounterMap("fashion_level", String.valueOf(p1), 1) : 1;
                        computed = Math.max(q, star);
                    }
                }
                case 21 -> { // EQT_WATCH_STORY
                    if (completedPlots.contains(p1) || (sc.supplyParam() > 0 && completedPlots.contains(sc.supplyParam()))) {
                        computed = 1;
                    }
                }
                case 22 -> { // EQT_WATCH_NEKO_STORY
                    if (completedPlots.contains(p1)) computed = 1;
                }
                case 25 -> { // EQT_NEKO_SUIT_UP
                    List<Integer> cands = p1 > 0 ? Compat.listOf(p1) : ownedNekos;
                    for (int nk : cands) {
                        if (p2 <= 0 || save.getWearingFashions(nk, 1).contains(p2)) {
                            computed = 1;
                            break;
                        }
                    }
                }
                case 26 -> { // EQT_PLAYER_NAMED
                    String curName = save.getString("player_name", "");
                    if (save.getInt("player_named", 0) > 0 || (!Compat.isBlank(curName) && !"LocalPlayer".equals(curName))) {
                        computed = 1;
                    }
                }
                case 31 -> { // EQT_ACTIVE_TREASURE
                    if (p1 > 0 && save.getCounterMap("treasure_active", String.valueOf(p1), 0) > 0) computed = 1;
                }
                case 33 -> { // EQT_TRAVEL_ROUTE_DESCOVER
                    if (p1 > 0) {
                        computed = builders.computeRouteExploration(save, p1, builders.collectOwnedPhotosInGroup(save, p1));
                    }
                }
                case 34 -> { // EQT_ROUTE_PHOTO
                    computed = builders.countTotalPhotosInGroup(save, p1);
                }
                case 35 -> { // EQT_SUIT_COLLECT
                    if (p1 > 0 && isSuitCollected(save, p1)) computed = 1;
                }
                case 36 -> { // EQT_SUIT_COUNT
                    computed = countCollectedSuits(save, p1);
                }
                case 43 -> { // EQT_ADD_ABILITY
                    int cnt = save.getCounterMap("stats", "ability_spec_used_count", 0);
                    if (cnt > 0) computed = cnt;
                }
                case 48 -> { // EQT_FASHION_STAR
                    if (p1 > 0 && save.getIntList("unlocked_fashions", Compat.listOf()).contains(p1)) {
                        computed = save.getCounterMap("fashion_level", String.valueOf(p1), 1);
                    }
                }
                case 50 -> { // EQT_ROUTE_STAGE_REWARD
                    if (p1 > 0 && p2 > 0 && save.getCounterMap("one_shot_claimed", "3933_" + p1 + "_" + p2, 0) > 0) {
                        computed = target;
                    }
                }
                case 51 -> { // EQT_NEKO_DIRECTION
                    List<Integer> cands = p1 > 0 ? Compat.listOf(p1) : ownedNekos;
                    for (int nk : cands) {
                        if (computeWornDirections(save.getWearingFashions(nk, 1)).contains(p2)) {
                            computed = 1;
                            break;
                        }
                    }
                }
                case 52 -> { // EQT_TRAVEL_DISTANCE
                    List<Integer> cands = p1 > 0 ? Compat.listOf(p1) : ownedNekos;
                    int best = 0;
                    for (int nk : cands) {
                        best = Math.max(best, computeWornTravelDistance(save, save.getWearingFashions(nk, 1)));
                        best = Math.max(best, save.getCounterMap("neko_travel_max_dist", String.valueOf(nk), 0));
                    }
                    computed = best;
                }
                case 56 -> { // EQT_TRAVEL_CG
                    if (p1 > 0 && unlockedCgs.contains(p1)) computed = 1;
                }
                case 57 -> { // EQT_TRAVEL_ALBUM_PAGE
                    if (p1 > 0) {
                        if (p2 == 1) {
                            GameTables.TravelAlbumPageCfg ap = tables.travelAlbumPages.get(p1);
                            if (ap != null && !ap.photoIds().isEmpty()) {
                                boolean allOwned = true;
                                for (int pid : ap.photoIds()) {
                                    if (save.getCounterMap("travel_photos", String.valueOf(pid), 0) <= 0) {
                                        allOwned = false;
                                        break;
                                    }
                                }
                                if (allOwned) computed = 1;
                            }
                        } else if (save.getCounterMap("one_shot_claimed", "3565_" + p1, 0) > 0) {
                            computed = 1;
                        }
                    }
                }
                case 60 -> { // EQT_HANDBOOK_STAR
                    for (String k : save.getCounterMapSnapshot("fashion_star_reward_claimed").keySet()) {
                        int sep = k.indexOf('_');
                        if (sep <= 0) continue;
                        try {
                            int nk = Integer.parseInt(k.substring(0, sep));
                            int lv = Integer.parseInt(k.substring(sep + 1));
                            if (matchesFashionStarReward(nk, lv, p1, p2)) {
                                computed = Math.max(computed, target);
                                break;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
                case 61 -> { // EQT_HANDBOOK_SUIT
                    for (String k : save.getCounterMapSnapshot("fashion_handbook_claimed").keySet()) {
                        try {
                            int hbId = Integer.parseInt(k);
                            if (matchesHandbookSuit(hbId, p1, p2)) {
                                computed = 1;
                                break;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
                case 58 -> { // EQT_VIP_TREASURE
                    for (GameTables.CreditRewardCfg cr : tables.creditRewards.values()) {
                        if (save.getCounterMap("credit_exchanged", "4209_" + cr.id(), 0) > 0
                                && (p1 <= 0 || p1 == cr.id() || p1 == creditRewardOrdinal(cr.assetType(), cr.id()))) {
                            computed = 1;
                            break;
                        }
                    }
                    if (computed == 0) {
                        for (GameTables.VipLevelCfg vc : tables.vipLevels) {
                            if (save.getCounterMap("treasure_active", String.valueOf(vc.treasureId()), 0) > 0
                                    && (p1 <= 0 || p1 == vc.vipLevel() || p1 == vc.treasureId())) {
                                computed = 1;
                                break;
                            }
                        }
                    }
                }
                default -> {}
            }
            int clamped = Math.min(target, Math.max(cur, computed));
            if (clamped > cur) {
                save.setEntrustSubProgress(subId, clamped);
                changed = true;
            }
        }
        return changed;
    }
}
