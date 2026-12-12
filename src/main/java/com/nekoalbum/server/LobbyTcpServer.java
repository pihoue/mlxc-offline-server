package com.nekoalbum.server;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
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
        Thread.ofVirtual().name("tcp-lobby-acceptor").start(() -> {
            while (running) {
                try {
                    Socket sock = serverSocket.accept();
                    sock.setTcpNoDelay(true);
                    executor.submit(() -> handleClient(sock));
                } catch (IOException e) {
                    if (running) System.err.println("[TCP-LOBBY] Accept error: " + e.getMessage());
                }
            }
        });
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
                long accNum = accounts.getActiveAccountId();
                if (!accStr.isBlank()) {
                    try { accNum = Long.parseLong(accStr.trim()); } catch (NumberFormatException ignored) {}
                }
                sessionAcc[0] = accNum;
                save = accounts.getSave(accNum);
                ensureDailyReset(save);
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
                if (!name.isBlank()) save.put("player_name", name);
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
                if (save.getString("player_name", "").isBlank()) {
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
            case 50101 -> sendPacket(out, 50102, ProtoWire.resultOkInt(), seqId); // NK_CODE_REPAIR_REQ

            // ---------- Catgirl Room, Touch, Travel, Hatch & Cattery ----------
            case 3001 -> { // NK_CAT_HATCH_REQ (require valid slot 0..3 and active cattery state != CS_IDLE)
                int catteryId = (int) f.getSint(1, 0);
                if (catteryId < 0 || catteryId >= 4) {
                    sendPacket(out, 3002, ProtoWire.writer().writeInt(4, 0).toByteArray(), seqId);
                    break;
                }
                String ck = String.valueOf(catteryId);
                int curState = save.getCounterMap("cattery_state", ck, 0);
                if (curState == 0) {
                    sendPacket(out, 3002, ProtoWire.writer().writeBytes(2, builders.buildCattery(catteryId, 0, 0, 0, 0)).writeInt(4, 0).toByteArray(), seqId);
                    break;
                }
                int catTypeId = save.getCounterMap("cattery_type", ck, 1010);
                long endT = save.getLongCounterMap("cattery_end_time", ck, 0L);
                if (endT > now) {
                    // Authentic FastHatchConfig diamond cost: 5 diamonds per 300s remaining
                    long remain = endT - now;
                    long diamondCost = ((remain + 299L) / 300L) * 5L;
                    if (save.getAsset(2) < diamondCost) {
                        sendPacket(out, 3002, ProtoWire.writer().writeInt(4, 0).toByteArray(), seqId);
                        break;
                    }
                    save.addAssetDelta(2, -diamondCost);
                }
                save.setCounterMap("cattery_state", ck, 0); // CS_IDLE
                save.removeCounterMapKey("cattery_end_time", ck);
                save.removeCounterMapKey("cattery_duration", ck);
                save.addUniqueInt("unlocked_nekos", catTypeId);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeBytes(1, builders.buildPlayerNekomm(save, catTypeId))
                        .writeBytes(2, builders.buildCattery(catteryId, 0, 0, 0, 0));
                rsp.writeInt(4, catTypeId);
                byte[] rspBytes = rsp.toByteArray();
                sendPacket(out, 3002, rspBytes, seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=3002 (NK_CAT_HATCH_RSP) cattery=%d type=%d len=%d%n", catteryId, catTypeId, rspBytes.length);
                sendPacket(out, 1999, builders.buildPlayerDataSyncNekomms(save), 0);
                advanceEntrustByType(out, save, 47, 0, 1); // EQT_CATTERY_REWARD
            }
            case 3003 -> { // NK_CAT_FEED_REQ (require valid slot 0..3, idle state, non-empty FeedPropsConfig food)
                int catteryId = (int) f.getSint(1, 0);
                if (catteryId < 0 || catteryId >= 4) {
                    sendPacket(out, 3004, ProtoWire.writer().writeBytes(1, builders.buildCattery(Math.max(0, catteryId), 0, 0, 0, 0)).toByteArray(), seqId);
                    break;
                }
                String ck = String.valueOf(catteryId);
                int curState = save.getCounterMap("cattery_state", ck, 0);
                if (curState != 0) {
                    int tid = save.getCounterMap("cattery_type", ck, 1010);
                    long curEnd = save.getLongCounterMap("cattery_end_time", ck, 0L);
                    int curDur = save.getCounterMap("cattery_duration", ck, 2250);
                    sendPacket(out, 3004, ProtoWire.writer().writeBytes(1, builders.buildCattery(catteryId, curState, tid, curEnd, curDur)).toByteArray(), seqId);
                    break;
                }
                int defaultCnt = defaultPropCount(save);
                int hatchDuration = 2250; // FeedPropsConfig default (37m 30s)
                List<int[]> feedProps = new ArrayList<>();
                boolean hasEnoughFood = true;
                for (byte[] rawProp : f.getBytesList(3)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(rawProp);
                    int pid = pf.getInt(2, pf.getInt(1, 0));
                    int cnt = Math.max(1, pf.getInt(3, 1));
                    if (pid > 0) {
                        if ((!save.isFullTest() && !tables.feedPropHatchSeconds.containsKey(pid)) || save.getPropCount(pid, defaultCnt) < cnt) {
                            hasEnoughFood = false;
                            break;
                        }
                        feedProps.add(new int[]{pid, cnt});
                    }
                }
                if (!hasEnoughFood || feedProps.isEmpty()) {
                    sendPacket(out, 3004, ProtoWire.writer().writeBytes(1, builders.buildCattery(catteryId, 0, 0, 0, 0)).toByteArray(), seqId);
                    break;
                }
                for (int[] fp : feedProps) {
                    save.consumeProp(fp[0], fp[1], defaultCnt);
                    Integer cfgSec = tables.feedPropHatchSeconds.get(fp[0]);
                    if (cfgSec != null && cfgSec > 0) hatchDuration = cfgSec;
                }
                List<Integer> owned = save.getUnlockedNekoTypeIds();
                int catTypeId = tables.allNekoTypeIds.get(ThreadLocalRandom.current().nextInt(tables.allNekoTypeIds.size()));
                int feedPity = save.incrementCounterMap("cattery_feed_pity", "global", 1, 0);
                int routinePity = tables.commonInt("HATCH_LOTTERY_GENERAL_POOL_ROUTINE_NUM", 10);
                if (feedPity >= routinePity) {
                    for (int nid : tables.allNekoTypeIds) {
                        if (!owned.contains(nid)) {
                            catTypeId = nid;
                            save.setCounterMap("cattery_feed_pity", "global", 0);
                            break;
                        }
                    }
                }
                long endT = now + hatchDuration;
                save.setCounterMap("cattery_state", ck, 2); // CS_HATCHING (real countdown)
                save.setCounterMap("cattery_type", ck, catTypeId);
                save.setLongCounterMap("cattery_end_time", ck, endT);
                save.setCounterMap("cattery_duration", ck, hatchDuration);
                byte[] rsp = ProtoWire.writer()
                        .writeBytes(1, builders.buildCattery(catteryId, 2, catTypeId, endT, hatchDuration))
                        .toByteArray();
                sendPacket(out, 3004, rsp, seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=3004 (NK_CAT_FEED_RSP) cattery=%d type=%d state=CS_HATCHING dur=%ds%n", catteryId, catTypeId, hatchDuration);
                advanceEntrustByType(out, save, 1, 0, 1); // EQT_FEED_CAT
                advanceDailyQuestByType(save, 7, 1); // DQT_FEED_CAT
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
                int minTime = tables.commonInt("TRAVEL_MIN_BASIC_TIME", 10440);
                int maxTime = Math.max(minTime, tables.commonInt("TRAVEL_MAX_BASIC_TIME", 12600));
                long travelDur = minTime + (maxTime > minTime ? ThreadLocalRandom.current().nextInt(maxTime - minTime + 1) : 0);
                long endT = now + travelDur;
                save.setLongCounterMap("neko_travel_end", String.valueOf(uid), endT);
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, uid).writeSint(2, 1).writeInt(3, endT).writeInt(4, endT).writeInt(5, endT)
                        .toByteArray();
                sendPacket(out, 3006, rsp, seqId);
                advanceDailyQuestByType(save, 4, 1); // DQT_TRAVAL_PACK
            }
            case 3015 -> { // NK_NEKOMM_TRAVEL_CANCEL_REQ (require catgirl ownership)
                long uid = f.getLong(1, 1001001L);
                int cancelTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (isNekoOwned(save, cancelTypeId)) {
                    save.removeCounterMapKey("neko_travel_end", String.valueOf(uid));
                }
                byte[] rsp = ProtoWire.writer().writeInt(1, uid).writeSint(2, 0).toByteArray();
                sendPacket(out, 3016, rsp, seqId);
            }
            case 3007 -> { // NK_NEKOMM_SWITCH_REQ (require catgirl ownership)
                long uid = f.getLong(1, 1001001L);
                if (uid <= 0) uid = 1001001L;
                int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, typeId)) {
                    sendPacket(out, 3008, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.put("master_nekomm", uid);
                byte[] rsp = ProtoWire.writer().writeInt(1, 0).writeBytes(2, builders.buildPlayerNekomm(save, typeId)).toByteArray();
                sendPacket(out, 3008, rsp, seqId);
            }
            case 3035 -> { // NK_NEKOMM_TOUCH_REQ (require catgirl ownership)
                long defaultUid = save.isFullTest() ? 1001001L : 1014001L;
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int touchTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, touchTypeId)) {
                    sendPacket(out, 3036, ProtoWire.writer().writeInt(1, 1).writeInt(2, uid).toByteArray(), seqId);
                    break;
                }
                int touchGain = tables.commonInt("FAVORABILITY_REWARD_NUM", 10);
                int maxTouches = 5;
                String uk = String.valueOf(uid);
                int used = save.getCounterMap("neko_touch_used", uk, 0);
                int added = 0;
                int favor = save.getCounterMap("neko_favor", uk, 0);
                if (used < maxTouches) {
                    used = save.incrementCounterMap("neko_touch_used", uk, 1, 0);
                    added = touchGain;
                    favor = save.incrementCounterMap("neko_favor", uk, touchGain, 0);
                }
                int remain = Math.max(0, maxTouches - used);
                int appearId = tables.allActionAppearIds.get(0);
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, uid).writeInt(3, appearId).writeInt(4, added)
                        .writeInt(5, remain).writeInt(7, remain).writeInt(8, favor)
                        .toByteArray();
                sendPacket(out, 3036, rsp, seqId);
                advanceEntrustByType(out, save, 19, touchTypeId, 1); // EQT_ADD_MOOD_VALUE
                advanceEntrustByType(out, save, 9, touchTypeId, 1);  // EQT_NEKO_FAVOR
                advanceDailyQuestByType(save, 3, 1); // DQT_INTERACT
            }
            case 3233 -> { // NK_ASK_REFRESH_NEKO_HP_REQ (NEKO_HP_RECORER_UINT_CIRCLE_TIME=300s)
                long defaultUid = save.isFullTest() ? 1001001L : 1014001L;
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int maxHp = tables.commonInt("NEKO_BORN_HP_LIMIT", 1000);
                int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
                int hpAdd = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_ADD", 5));
                String uk = String.valueOf(uid);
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
                    String ck = String.valueOf(cid);
                    int st = save.getCounterMap("cattery_state", ck, 0);
                    int tid = st == 0 ? 0 : save.getCounterMap("cattery_type", ck, 1010);
                    long endT = st == 0 ? 0L : save.getLongCounterMap("cattery_end_time", ck, 0L);
                    int dur = st == 0 ? 0 : save.getCounterMap("cattery_duration", ck, 2250);
                    if (st == 2 && endT > 0L && now >= endT) {
                        st = 3; // CS_HATCHED
                        save.setCounterMap("cattery_state", ck, 3);
                    }
                    rsp.writeBytes(2, builders.buildCattery(cid, st, tid, endT, dur));
                }
                sendPacket(out, 3284, rsp.toByteArray(), seqId);
            }
            case 3707 -> sendPacket(out, 3708, ProtoWire.resultOkInt(), seqId); // NK_ASK_SYN_CATTERY_DATA_REQ
            case 4001 -> { // USE_CAT_REQ
                int cid = f.getInt(1, 1);
                save.put("use_cat_id", (long) cid);
                sendPacket(out, 4002, ProtoWire.resultOkSint(), seqId);
            }
            case 4227 -> { // VISIT_NEKO_ROOM_REQ (require catgirl ownership)
                int nid = f.getInt(1, 0);
                if (nid <= 0 || !isNekoOwned(save, nid)) {
                    sendPacket(out, 4228, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.put("master_nekomm", (long) nid * 1000L + 1L);
                sendPacket(out, 4228, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 54, nid, 1); // EQT_VISIT_NEKO_ROOM
            }

            // ---------- Entrust Quest Rewards (3503/3504) ----------
            case 3503 -> { // NK_QUEST_ENTRUST_RECEIVE_REWARD_REQ (prevent duplicate claim + verify table & subtasks for fresh_new)
                int qid = f.getInt(1, save.getEntrustQuestId());
                if (qid <= 0) qid = save.getEntrustQuestId();
                if (save.getIntList("entrust_finished_quests", List.of()).contains(qid)) {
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
                        int target = (sc != null && sc.param2() > 0) ? sc.param2() : 1;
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
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, qid);
                if (cfg != null) {
                    grantEntrustReward(save, rsp, cfg.rt1(), cfg.rp1(), cfg.rc1());
                    grantEntrustReward(save, rsp, cfg.rt2(), cfg.rp2(), cfg.rc2());
                    grantEntrustReward(save, rsp, cfg.rt3(), cfg.rp3(), cfg.rc3());
                }
                sendPacket(out, 3504, rsp.toByteArray(), seqId);
                List<Integer> newlyUnlocked = save.advanceEntrustQuest(qid);
                System.out.printf("[TCP-LOBBY] SEND cmd=3504 (NK_QUEST_ENTRUST_RECEIVE_REWARD_RSP) qid=%d -> next=%d newlyUnlocked=%s%n",
                        qid, save.getEntrustQuestId(), newlyUnlocked);
                if (!newlyUnlocked.isEmpty()) {
                    ProtoWire.Writer uw = ProtoWire.writer();
                    for (int fid : newlyUnlocked) uw.writeSint(1, fid);
                    byte[] ubytes = uw.toByteArray();
                    sendPacket(out, 50010, ubytes, 0);
                    sendPacket(out, 50108, ubytes, 0);
                }
                sendPacket(out, 1999, builders.buildPlayerDataSyncEntrust(save), 0);
            }

            // ---------- Travel Rewards, Route & Postcards ----------
            case 3057 -> { // NK_GET_TRAVEL_REWARD_LIST_REQ
                settleFinishedTravels(save, now);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                Map<String, Long> pending = save.getCounterMapSnapshot("pending_travel_rewards");
                for (Map.Entry<String, Long> e : pending.entrySet()) {
                    try {
                        long rid = Long.parseLong(e.getKey());
                        long nekoUid = e.getValue();
                        long ts = rid > 10_000_000_000L ? (rid / 10000L) : rid;
                        ProtoWire.Writer mail = ProtoWire.writer()
                                .writeInt(1, nekoUid)
                                .writeInt(2, rid)
                                .writeInt(3, Math.min(ts, now))
                                .writeInt(6, 0);
                        rsp.writeMsg(2, mail);
                    } catch (NumberFormatException ignored) {}
                }
                if (pending.isEmpty() && hasUnfinishedEntrustType(save, 44)) { // EQT_TRAVEL_EMAIL
                    long masterUid = save.getLong("master_nekomm", 1014001L);
                    ProtoWire.Writer mail = ProtoWire.writer()
                            .writeInt(1, masterUid)
                            .writeInt(2, 10001L + save.getEntrustQuestId())
                            .writeInt(3, now - 60)
                            .writeInt(6, 0);
                    rsp.writeMsg(2, mail);
                }
                sendPacket(out, 3058, rsp.toByteArray(), seqId);
            }
            case 3059 -> { // NK_RECEIVE_TRAVEL_REWARD_REQ
                long rid = f.getLong(1, 0);
                long masterUid = save.getLong("master_nekomm", 1014001L);
                String rk = String.valueOf(rid);
                Map<String, Long> pending = save.getCounterMapSnapshot("pending_travel_rewards");
                boolean exists = pending.containsKey(rk) || hasUnfinishedEntrustType(save, 44);
                long nekoUid = pending.getOrDefault(rk, masterUid);
                save.removeCounterMapKey("pending_travel_rewards", rk);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, rid).writeInt(2, nekoUid);
                if (exists) {
                    int star = Math.max(1, Math.min(5, save.getCounterMap("neko_star", String.valueOf(nekoUid), 1)));
                    int coinReward = tables.travelBaseRevenue.getOrDefault(star, 81);
                    grantReward(save, rsp, 3, 1, 1, coinReward);
                }
                rsp.writeSint(4, 0);
                sendPacket(out, 3060, rsp.toByteArray(), seqId);
                if (exists) advanceEntrustByType(out, save, 44, 0, 1); // EQT_TRAVEL_EMAIL
            }
            case 3071 -> { // NK_GET_TRAVEL_REWARD_INFO_REQ
                long rid = f.getLong(1, 0);
                long masterUid = save.getLong("master_nekomm", 1014001L);
                long nekoUid = save.getLongCounterMap("pending_travel_rewards", String.valueOf(rid), masterUid);
                byte[] rsp = ProtoWire.writer().writeInt(1, rid).writeInt(2, nekoUid).writeSint(4, 0).toByteArray();
                sendPacket(out, 3072, rsp, seqId);
            }
            case 3125 -> { // NK_RECEIVE_TRAVEL_REWARD_ALL_REQ (sum per-neko star revenue from TravelRevenueConfig)
                Map<String, Long> pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
                int cnt = pendingAll.size();
                save.clearCounterMap("pending_travel_rewards");
                long totalCoin = 0L;
                for (long nekoUid : pendingAll.values()) {
                    int star = Math.max(1, Math.min(5, save.getCounterMap("neko_star", String.valueOf(nekoUid), 1)));
                    totalCoin += tables.travelBaseRevenue.getOrDefault(star, 81);
                }
                if (totalCoin > 0L) save.addAssetDelta(1, totalCoin);
                sendPacket(out, 3126, ProtoWire.resultOkInt(), seqId);
                if (cnt > 0) advanceEntrustByType(out, save, 44, 0, cnt); // EQT_TRAVEL_EMAIL
            }
            case 3127 -> { // NK_RECEIVE_TRAVEL_AND_STUDY_REWARD_ALL_REQ (result=5)
                Map<String, Long> pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
                int cnt = pendingAll.size();
                save.clearCounterMap("pending_travel_rewards");
                long totalCoin = 0L;
                for (long nekoUid : pendingAll.values()) {
                    int star = Math.max(1, Math.min(5, save.getCounterMap("neko_star", String.valueOf(nekoUid), 1)));
                    totalCoin += tables.travelBaseRevenue.getOrDefault(star, 81);
                }
                if (totalCoin > 0L) save.addAssetDelta(1, totalCoin);
                sendPacket(out, 3128, ProtoWire.writer().writeInt(5, 0).toByteArray(), seqId);
                if (cnt > 0) advanceEntrustByType(out, save, 44, 0, cnt); // EQT_TRAVEL_EMAIL
            }
            case 3931 -> { // NK_TRAVEL_ROUTE_DATA_REQ (TRAVEL_GIFT_INTERVAL_TIME=30min)
                long intervalSec = Math.max(60L, tables.commonInt("TRAVEL_GIFT_INTERVAL_TIME", 30) * 60L);
                long lastGiftTs = save.getLong("travel_route_gift_last_ts", 0L);
                long nextGiftTs = lastGiftTs > 0L ? Math.max(now, lastGiftTs + intervalSec) : now;
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(3, nextGiftTs).writeInt(5, 0).writeInt(7, 0).writeInt(8, 0)
                        .toByteArray();
                sendPacket(out, 3932, rsp, seqId);
            }
            case 4261 -> sendPacket(out, 4262, ProtoWire.resultOkInt(), seqId); // GET_CUSTOM_POSTCARD_REQ
            case 4263 -> { // CUSTOM_POSTCARD_REQ (EDIT_POSTCARD_COST=5000 coins, TEXTWORDS_POSTCARD_LIMIT=50, require catgirl ownership)
                int nid = f.getInt(1, 1001);
                if (nid >= 1000 && !isNekoOwned(save, nid)) {
                    sendPacket(out, 4264, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                String msg = f.getString(2, "");
                int maxLen = Math.max(1, tables.commonInt("TEXTWORDS_POSTCARD_LIMIT", 50));
                if (msg.length() > maxLen) msg = msg.substring(0, maxLen);
                int editCost = tables.commonInt("EDIT_POSTCARD_COST", 5000);
                if (!save.isFullTest() && editCost > 0 && !consumeCosts(save, List.of(new GameTables.CostItem(1, 1, editCost)))) {
                    sendPacket(out, 4264, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.addCustomPostcard(nid, msg);
                sendPacket(out, 4264, ProtoWire.resultOkInt(), seqId);
            }
            case 4285 -> { // NK_GET_VISIT_POSTCARD_REQ
                int nid = f.getInt(1, 1001);
                sendPacket(out, 4286, ProtoWire.writer().writeInt(1, 0).writeInt(2, nid).toByteArray(), seqId);
            }

            // ---------- Fashion & Dress-Up ----------
            case 3181 -> { // NK_QUERY_FASHION_REQ
                int scene = f.getInt(1, 1), nk = f.getInt(2, 1001);
                sendPacket(out, 3182, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }
            case 3183 -> { // NK_FASHION_WEAR_REQ (require ownership for fresh_new)
                int nk = f.getInt(1, 1001), fid = f.getInt(2, 0), scene = f.getInt(3, 1);
                if (fid > 0 && !isFashionOwned(save, nk, fid)) {
                    sendPacket(out, 3184, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> cur = new ArrayList<>(save.getWearingFashions(nk, scene));
                if (fid > 0 && !cur.contains(fid)) cur.add(fid);
                save.setWearingFashions(nk, scene, cur);
                sendPacket(out, 3184, builders.buildFashionListRsp(save, nk, scene, false), seqId);
                advanceEntrustByType(out, save, 25, nk, 1); // EQT_NEKO_SUIT_UP
            }
            case 3185 -> { // NK_FASHION_TAKE_OFF_REQ
                int nk = f.getInt(1, 1001), fid = f.getInt(2, 0), scene = f.getInt(3, 1);
                List<Integer> cur = new ArrayList<>(save.getWearingFashions(nk, scene));
                cur.removeIf(x -> x == fid);
                save.setWearingFashions(nk, scene, cur);
                sendPacket(out, 3186, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }
            case 3187 -> { // NK_QUERY_WEARING_FASHION_REQ
                int scene = f.getInt(1, 1), nk = f.getInt(2, 1001);
                sendPacket(out, 3188, builders.buildFashionListRsp(save, nk, scene, true), seqId);
            }
            case 3189 -> { // NK_FASHION_TAKE_OFF_ALL_REQ
                int nk = f.getInt(1, 1001), scene = f.getInt(2, 1);
                save.setWearingFashions(nk, scene, List.of());
                sendPacket(out, 3190, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }
            case 3239 -> { // NK_FASHION_SUGGEST_WEAR_REQ (filter to owned fashions)
                int nk = f.getInt(1, 1001), scene = f.getInt(3, 1);
                List<Integer> filtered = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nk, fid)) filtered.add(fid);
                }
                save.setWearingFashions(nk, scene, filtered);
                sendPacket(out, 3240, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }

            // ---------- Items, Gashapon & Shops ----------
            case 3193 -> { // NK_ITEM_USE_REQ (nk_item_use_req: repeated player_prop_item specs = 1; uint64 neko_uid = 2)
                List<byte[]> specBytes = f.getBytesList(1);
                long targetNekoUid = f.getLong(2, 0L);
                if (targetNekoUid <= 0L) targetNekoUid = save.getLong("master_nekomm", save.isFullTest() ? 1001001L : 1014001L);
                int targetNekoType = (int) (targetNekoUid > 10000 ? targetNekoUid / 1000 : targetNekoUid);
                if (f.getLong(2, 0L) > 0L && !isNekoOwned(save, targetNekoType)) {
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
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                for (int[] item : toUse) {
                    int pid = item[0], cnt = item[1];
                    save.consumeProp(pid, cnt, defaultCnt);
                    GameTables.PropEffectCfg eff = tables.propEffects.get(pid);
                    if (eff != null) {
                        if (eff.effectType() == 6) { // IT_HP recovery
                            restoreNekoHp(save, targetNekoUid, eff.effectParam() * cnt, now);
                        } else if (eff.effectType() == 7) { // IT_MOTIVATION recovery
                            restoreNekoMotivation(save, targetNekoUid, eff.effectParam() * cnt);
                        } else if (eff.effectType() == 2) { // Gift pack / drop package
                            for (int t = 0; t < cnt; t++) {
                                GameTables.CostItem rolled = tables.rollPropGenGroup(eff.effectParam());
                                if (rolled != null) {
                                    grantReward(save, rsp, 2, rolled.type(), rolled.param(), rolled.count());
                                } else {
                                    for (GameTables.CostItem d : tables.rollDropPackage(eff.effectParam())) {
                                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                                    }
                                }
                            }
                        }
                    }
                }
                sendPacket(out, 3194, rsp.toByteArray(), seqId);
            }
            case 3211 -> { // NK_GET_SHOP_REQ (CommodityConfig.bytes only, no hardcoded 6001..6004 fallback)
                int shopType = f.getInt(1, 1);
                List<Integer> items = tables.shopItemsByType.getOrDefault(shopType, List.of());
                ProtoWire.Writer shop = ProtoWire.writer();
                for (int i = 0; i < Math.min(60, items.size()); i++) {
                    int iid = items.get(i);
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    int limit = c != null ? c.buyLimit() : 99;
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    int remain = Math.max(0, limit - bought);
                    shop.writeMsg(1, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain));
                }
                shop.writeInt(2, shopType).writeInt(3, 86400);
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
                    int limit = c != null ? c.buyLimit() : 99;
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    if (bought + inum > limit) {
                        ok = false;
                        break;
                    }
                    if (c != null && c.sellPrice() > 0) {
                        totalCosts.merge(c.assetType(), (long) c.sellPrice() * inum, Long::sum);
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
                rsp.writeInt(1, 0);
                for (ProtoWire.DecodedFields itf : reqItems) {
                    int iid = itf.getInt(1, 6001), inum = Math.max(1, itf.getInt(2, 1));
                    totalBought += inum;
                    int boughtNow = save.incrementCounterMap("shop_bought", String.valueOf(iid), inum, 0);
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    int limit = c != null ? c.buyLimit() : 99;
                    int remain = Math.max(0, limit - boughtNow);
                    if (c != null) {
                        if (c.sellPrice() > 0) save.addAssetDelta(c.assetType(), -(long) c.sellPrice() * inum);
                        int addCnt = c.sellNum() * inum;
                        grantReward(save, rsp, 3, 3, c.propId(), addCnt);
                    } else {
                        save.addAssetDelta(1, -10L * inum);
                        grantReward(save, rsp, 3, 3, iid, inum);
                    }
                    rsp.writeMsg(2, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain));
                }
                sendPacket(out, 3214, rsp.toByteArray(), seqId);
                if (totalBought > 0) {
                    advanceEntrustByType(out, save, 4, 0, totalBought);  // EQT_STORE_BUY
                    advanceEntrustByType(out, save, 13, 0, totalBought); // EQT_SACRIFICE_SHOP
                    advanceDailyQuestByType(save, 6, totalBought);       // DQT_STORE_BUY
                }
            }
            case 3811 -> { // NK_GASHAPON_MACHINES_REQ (GashaponMachinesConfig.bytes: ticket only, no arbitrary 150-diamond fallback)
                int gid = f.getInt(1, 100000);
                int times = f.getInt(3, 1);
                if (times != 1 && times != 10) times = times > 1 ? 10 : 1;
                GameTables.GashaponMachineCfg mcfg = tables.gashaponMachines.get(gid);
                if (mcfg == null && !save.isFullTest()) {
                    sendPacket(out, 3812, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int ticketPropId = mcfg != null ? mcfg.ticketPropId() : 300007;
                int ticketNeed = (mcfg != null ? mcfg.ticketCount() : 1) * times;
                int defaultCnt = defaultPropCount(save);
                int ownedTickets = save.getPropCount(ticketPropId, defaultCnt);
                if (ownedTickets >= ticketNeed) {
                    save.consumeProp(ticketPropId, ticketNeed, defaultCnt);
                } else {
                    sendPacket(out, 3812, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int total = save.incrementCounterMap("gashapon_pulls", String.valueOf(gid), times, 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                List<Integer> pool = (mcfg != null && mcfg.nekoId() >= 1000)
                        ? tables.nekoFashions.getOrDefault(mcfg.nekoId(), tables.allFashionIds)
                        : tables.allFashionIds;
                if (pool.isEmpty()) pool = List.of(139900000);
                for (int i = 1; i <= times; i++) {
                    int fid = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
                    save.addUniqueInt("unlocked_fashions", fid);
                    byte[] rdata = builders.buildRewardData(18, fid, 1);
                    rsp.writeMsg(2, ProtoWire.writer().writeInt(1, i).writeInt(2, 0).writeBytes(3, rdata));
                }
                rsp.writeInt(3, gid).writeInt(4, total).writeInt(5, 0);
                sendPacket(out, 3812, rsp.toByteArray(), seqId);
                advanceEntrustByType(out, save, 5, 0, times); // EQT_GASHAPON
            }
            case 3813 -> { // NK_HATCH_LOTTERY_REQ (HatchLotteryConfig + commonConfig pity)
                int poolId = f.getInt(1, 100000);
                int times = f.getInt(2, 1);
                if (times != 1 && times != 10) times = times > 1 ? 10 : 1;
                GameTables.HatchLotteryCfg hcfg = tables.hatchLotteries.get(poolId);
                if (hcfg == null && !save.isFullTest()) {
                    sendPacket(out, 3814, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int ticketPropId = hcfg != null ? hcfg.ticketPropId() : 300008;
                int assetType = hcfg != null ? hcfg.assetType() : 2;
                long assetCost = (long) (hcfg != null ? hcfg.assetCost() : 160) * times;
                int defaultCnt = defaultPropCount(save);
                int ownedTickets = save.getPropCount(ticketPropId, defaultCnt);
                if (ownedTickets >= times) {
                    save.consumeProp(ticketPropId, times, defaultCnt);
                } else if (save.getAsset(assetType) >= assetCost) {
                    save.addAssetDelta(assetType, -assetCost);
                } else {
                    sendPacket(out, 3814, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int hardPity = tables.commonInt("HATCH_LOTTERY_GENERAL_POOL_MINIMUM_NUM", 90);
                int softPity = tables.commonInt("HATCH_LOTTERY_GENERAL_POOL_CHANCE_UP_NUM", 60);
                String pk = String.valueOf(poolId);
                int pity = save.getCounterMap("hatch_lottery_pity", pk, 0);
                List<Integer> ownedNekos = save.getUnlockedNekoTypeIds();
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int i = 0; i < times; i++) {
                    pity++;
                    boolean hitNeko = pity >= hardPity || (pity >= softPity && ThreadLocalRandom.current().nextInt(100) < 10)
                            || ThreadLocalRandom.current().nextInt(100) < 2;
                    if (hitNeko && !tables.allNekoTypeIds.isEmpty()) {
                        pity = 0;
                        int nid = tables.allNekoTypeIds.get(ThreadLocalRandom.current().nextInt(tables.allNekoTypeIds.size()));
                        for (int cand : tables.allNekoTypeIds) {
                            if (!ownedNekos.contains(cand)) { nid = cand; break; }
                        }
                        grantReward(save, rsp, 2, 14, nid, 1);
                    } else if (!tables.allFashionIds.isEmpty()) {
                        int fid = tables.allFashionIds.get(ThreadLocalRandom.current().nextInt(tables.allFashionIds.size()));
                        grantReward(save, rsp, 2, 18, fid, 1);
                    }
                }
                save.setCounterMap("hatch_lottery_pity", pk, pity);
                rsp.writeInt(3, poolId).writeInt(4, pity);
                sendPacket(out, 3814, rsp.toByteArray(), seqId);
            }
            case 3815 -> { // NK_GET_SPECIAL_SHOP_REQ
                int shopType = f.getInt(1, 0);
                int lookupShop = shopType > 0 ? shopType : 6;
                List<Integer> items = tables.shopItemsByType.getOrDefault(lookupShop, List.of(6001, 6002, 6003, 6004));
                ProtoWire.Writer shop = ProtoWire.writer().writeInt(1, shopType);
                for (int i = 0; i < Math.min(20, items.size()); i++) {
                    int iid = items.get(i);
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    int limit = c != null ? c.buyLimit() : 99;
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    int remain = Math.max(0, limit - bought);
                    shop.writeMsg(2, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain).writeInt(3, 86400));
                }
                sendPacket(out, 3816, ProtoWire.writer().writeInt(1, 0).writeMsg(2, shop).toByteArray(), seqId);
            }
            case 3817 -> { // NK_SPECIAL_SHOP_REQ (reject unknown commodities for fresh_new)
                int iid = f.getInt(1, 6001), inum = Math.max(1, f.getInt(2, 1));
                GameTables.CommodityCfg c = tables.commodities.get(iid);
                int limit = c != null ? c.buyLimit() : 99;
                int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                if ((c == null && !save.isFullTest())
                        || bought + inum > limit
                        || (c != null && c.sellPrice() > 0 && save.getAsset(c.assetType()) < (long) c.sellPrice() * inum)) {
                    sendPacket(out, 3818, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int boughtNow = save.incrementCounterMap("shop_bought", String.valueOf(iid), inum, 0);
                int remain = Math.max(0, limit - boughtNow);
                ProtoWire.Writer good = ProtoWire.writer().writeInt(1, iid).writeInt(2, remain).writeInt(3, 86400);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeMsg(2, good);
                if (c != null) {
                    if (c.sellPrice() > 0) save.addAssetDelta(c.assetType(), -(long) c.sellPrice() * inum);
                    grantReward(save, rsp, 3, 3, c.propId(), c.sellNum() * inum);
                } else {
                    grantReward(save, rsp, 3, 3, iid, inum);
                }
                sendPacket(out, 3818, rsp.toByteArray(), seqId);
                advanceEntrustByType(out, save, 4, 0, inum); // EQT_STORE_BUY
                advanceDailyQuestByType(save, 6, inum);      // DQT_STORE_BUY
            }

            // ---------- Dance Music, Action Groups, PVE & Arena ----------
            case 3701 -> { // NK_GET_UNLOCK_MUSIC_ID_REQ
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                int lv = save.isFullTest() ? 5 : 0;
                int score = save.isFullTest() ? 999 : 0;
                int pct = save.isFullTest() ? 100 : 0;
                for (int mid : tables.allMusicIds) {
                    rsp.writeMsg(2, ProtoWire.writer().writeInt(1, mid).writeInt(2, lv).writeInt(3, score).writeInt(4, pct).writeInt(5, 0));
                }
                sendPacket(out, 3702, rsp.toByteArray(), seqId);
            }
            case 3169 -> { // NK_ASK_SAVE_ACTION_GROUP_REQ
                save.putActionGroup(f.getInt(1, 1), f.getIntList(2));
                sendPacket(out, 3170, ProtoWire.resultOkInt(), seqId);
            }
            case 3351 -> { // NK_ASK_PVE_INFO_REQ
                List<Integer> passed = save.getIntList("pve_passed_ids", List.of());
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int pid : passed) rsp.writeInt(2, pid);
                rsp.writeInt(3, passingId).writeInt(4, 0);
                sendPacket(out, 3352, rsp.toByteArray(), seqId);
            }
            case 3353 -> { // NK_ASK_PVE_BEGIN_DANCE_PERFORMANCE_REQ (stage progression gate + catgirl HP cost)
                List<Integer> nekos = f.getIntList(2);
                if (nekos.isEmpty()) nekos = List.of(1001);
                int targetId = f.getInt(3, tables.allPveLevelIds.get(0));
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                List<Integer> passedBefore = save.getIntList("pve_passed_ids", List.of());
                GameTables.PveLevelCfg pcfg = tables.pveLevels.get(targetId);
                if (!save.isFullTest() && (pcfg == null || !isNekoOwned(save, nekos.get(0)) || (targetId > passingId && !passedBefore.contains(targetId)))) {
                    sendPacket(out, 3354, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                long leadUid = (long) nekos.get(0) * 1000L + 1L;
                if (!consumeNekoHp(save, leadUid, 20, now)) {
                    sendPacket(out, 3354, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int nid : nekos) rsp.writeBytes(2, builders.buildSingleNekoActions(nid));
                rsp.writeInt(3, 1)
                        .writeInt(4, 1).writeInt(4, 2).writeInt(4, 3);
                boolean firstClear = targetId > 0 && !passedBefore.contains(targetId);
                if (pcfg != null) {
                    grantReward(save, rsp, 5, 1, 1, pcfg.clearCoin());
                    List<GameTables.CostItem> pkgDrops = pcfg.dropPkgId() > 0 ? tables.rollDropPackage(pcfg.dropPkgId()) : List.of();
                    if (!pkgDrops.isEmpty()) {
                        for (GameTables.CostItem d : pkgDrops) grantReward(save, rsp, 5, d.type(), d.param(), d.count());
                    } else if (pcfg.dropPropId() > 0) {
                        grantReward(save, rsp, 5, 3, pcfg.dropPropId(), 1);
                    }
                    if (firstClear) {
                        if (pcfg.firstRt1() > 0 && pcfg.firstRc1() > 0) grantReward(save, rsp, 5, pcfg.firstRt1(), pcfg.firstRp1(), pcfg.firstRc1());
                        if (pcfg.firstRt2() > 0 && pcfg.firstRc2() > 0) grantReward(save, rsp, 5, pcfg.firstRt2(), pcfg.firstRp2(), pcfg.firstRc2());
                    }
                }
                for (byte[] fr : f.getBytesList(4)) rsp.writeBytes(6, fr);
                rsp.writeInt(8, 30000L * nekos.size());
                for (int aid : f.getIntList(6)) rsp.writeInt(10, aid);

                if (targetId > 0) {
                    save.addUniqueInt("pve_passed_ids", targetId);
                    if (targetId == passingId) {
                        int idx = tables.allPveLevelIds.indexOf(targetId);
                        if (idx >= 0 && idx + 1 < tables.allPveLevelIds.size()) {
                            save.put("pve_passing_id", (long) tables.allPveLevelIds.get(idx + 1));
                        }
                    }
                }
                sendPacket(out, 3354, rsp.toByteArray(), seqId);
                advanceEntrustByType(out, save, 3, targetId, 1); // EQT_PVE_LEVEL
                advanceDailyQuestByType(save, 2, 1);             // DQT_EXPERIENCE
            }
            case 3355 -> { // NK_ASK_PVE_END_DANCE_PERFORMANCE_REQ (clear rewards already granted by 3353)
                sendPacket(out, 3356, ProtoWire.resultOkInt(), seqId);
            }
            case 3357 -> { // NK_GET_PVE_HOOK_REWARD_REQ (PVE_HOOK_REWARD_PERIOD=5min, cap 24h)
                long lastClaim = save.getLong("pve_hook_last_claim", 0L);
                long minPeriodSec = Math.max(60L, tables.commonInt("PVE_HOOK_REWARD_PERIOD", 5) * 60L);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                long elapsedSec = (lastClaim <= 0L) ? 3600L : Math.max(0L, now - lastClaim);
                if (elapsedSec >= minPeriodSec) {
                    save.put("pve_hook_last_claim", now);
                    long minutes = Math.min(1440L, elapsedSec / 60L);
                    int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                    GameTables.PveLevelCfg pcfg = tables.pveLevels.get(passingId);
                    int coinPerMin = Math.max(5, (pcfg != null ? pcfg.clearCoin() : 40) / 4);
                    grantReward(save, rsp, 2, 1, 1, (int) Math.min(50000L, minutes * coinPerMin));
                }
                sendPacket(out, 3358, rsp.toByteArray(), seqId);
            }
            case 3359 -> { // NK_SWEEP_PVE_LEVEL_REQ (require valid cleared level + catgirl ownership + HP cost)
                int level = f.getInt(1, tables.allPveLevelIds.get(0));
                int times = Math.max(1, Math.min(20, f.getInt(2, 1)));
                List<Integer> nekos = f.getIntList(3);
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                GameTables.PveLevelCfg sweepCfg = tables.pveLevels.get(level);
                if (!save.isFullTest() && (sweepCfg == null || level >= passingId || (!nekos.isEmpty() && !isNekoOwned(save, nekos.get(0))))) {
                    sendPacket(out, 3360, ProtoWire.writer().writeInt(1, 1).writeInt(2, level).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                int hpCost = 20 * times;
                long sweepUid = !nekos.isEmpty() ? (long) nekos.get(0) * 1000L + 1L : save.getLong("master_nekomm", save.isFullTest() ? 1001001L : 1014001L);
                if (!consumeNekoHp(save, sweepUid, hpCost, now)) {
                    sendPacket(out, 3360, ProtoWire.writer().writeInt(1, 1).writeInt(2, level).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, level).writeInt(3, times);
                for (int nid : nekos) rsp.writeInt(4, nid);
                int sweepCoin = sweepCfg != null ? sweepCfg.clearCoin() : 0;
                int dropProp = sweepCfg != null ? sweepCfg.dropPropId() : 0;
                int dropPkg = sweepCfg != null ? sweepCfg.dropPkgId() : 0;
                for (int i = 0; i < times; i++) {
                    ProtoWire.Writer item = ProtoWire.writer();
                    grantReward(save, item, 1, 1, 1, sweepCoin);
                    List<GameTables.CostItem> pkgDrops = dropPkg > 0 ? tables.rollDropPackage(dropPkg) : List.of();
                    if (!pkgDrops.isEmpty()) {
                        for (GameTables.CostItem d : pkgDrops) grantReward(save, item, 1, d.type(), d.param(), d.count());
                    } else if (dropProp > 0) {
                        grantReward(save, item, 1, 3, dropProp, 1);
                    }
                    rsp.writeMsg(5, item);
                }
                sendPacket(out, 3360, rsp.toByteArray(), seqId);
                advanceDailyQuestByType(save, 2, times); // DQT_EXPERIENCE
            }
            case 3451 -> { // NK_ASK_ARENA_DANCE_INFO_REQ
                List<Integer> arenaNekos = save.getIntList("arena_neko_ids", List.of(1001));
                int musicId = tables.allMusicIds.isEmpty() ? 1001 : tables.allMusicIds.get(0);
                ProtoWire.Writer prep = ProtoWire.writer().writeInt(1, 1).writeInt(2, musicId);
                for (int nid : arenaNekos) prep.writeMsg(3, ProtoWire.writer().writeInt(1, nid));
                sendPacket(out, 3452, ProtoWire.writer().writeInt(1, 0).writeInt(2, 2).writeMsg(4, prep).toByteArray(), seqId);
            }
            case 3453 -> { // NK_ASK_CHANGE_DANCE_NEKO_REQ (require catgirl ownership)
                int nid = f.getInt(1, 1001), idx = f.getInt(2, -1);
                if (!isNekoOwned(save, nid)) {
                    sendPacket(out, 3454, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> arenaNekos = new ArrayList<>(save.getIntList("arena_neko_ids", List.of(1001)));
                if (idx >= 0 && idx < arenaNekos.size()) arenaNekos.set(idx, nid);
                else if (!arenaNekos.contains(nid) && arenaNekos.size() < 5) arenaNekos.add(nid);
                List<Long> saveList = new ArrayList<>();
                for (int x : arenaNekos) saveList.add((long) x);
                save.put("arena_neko_ids", saveList);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int x : arenaNekos) rsp.writeMsg(2, ProtoWire.writer().writeInt(1, x));
                sendPacket(out, 3454, rsp.toByteArray(), seqId);
            }
            case 3461 -> { // NK_ASK_BEGIN_ARENA_DANCE_REQ (daily cap 5 + HP cost + DanceSegmentConfig coin)
                List<Integer> nekos = f.getIntList(2);
                if (nekos.isEmpty()) nekos = List.of(1001);
                int musicId = tables.allMusicIds.isEmpty() ? 1001 : tables.allMusicIds.get(0);
                int usedArena = save.getCounterMap("daily_arena_dance_used", "count", 0);
                int maxArena = 5;
                long leadUid = (long) nekos.get(0) * 1000L + 1L;
                if (!isNekoOwned(save, nekos.get(0)) || usedArena >= maxArena || !consumeNekoHp(save, leadUid, 20, now)) {
                    sendPacket(out, 3462, ProtoWire.writer().writeInt(1, 1).writeInt(7, usedArena).toByteArray(), seqId);
                    break;
                }
                int nextUsed = usedArena + 1;
                save.setCounterMap("daily_arena_dance_used", "count", nextUsed);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int nid : nekos) rsp.writeBytes(2, builders.buildSingleNekoActions(nid));
                for (byte[] fr : f.getBytesList(3)) rsp.writeBytes(3, fr);
                rsp.writeInt(4, musicId).writeInt(5, 1);
                int segCoin = tables.danceSegmentCoins.getOrDefault(1, 1100);
                grantReward(save, rsp, 6, 1, 1, segCoin);
                rsp.writeInt(7, nextUsed).writeInt(8, 30000L * nekos.size()).writeInt(9, 1);
                sendPacket(out, 3462, rsp.toByteArray(), seqId);
                advanceDailyQuestByType(save, 8, 1); // DQT_DANCE
            }
            case 3475 -> sendPacket(out, 3476, ProtoWire.resultOkInt(), seqId);
            case 3477 -> sendPacket(out, 3478, ProtoWire.resultOkInt(), seqId);

            // ---------- Plots (Classic, 4.0, Random, Week) & Events & Buildings ----------
            case 3101 -> sendPacket(out, 3102, ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0)).toByteArray(), seqId);
            case 3103 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] inp = f.getBytes(1);
                if (inp != null && inp.length > 0) rsp.writeBytes(2, inp);
                rsp.writeInt(3, f.getInt(2, 0));
                sendPacket(out, 3104, rsp.toByteArray(), seqId);
            }
            case 3105 -> {
                int pid = f.getInt(1, 0);
                if (pid > 0) save.addUniqueInt("completed_plots", pid);
                sendPacket(out, 3106, ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).toByteArray(), seqId);
            }
            case 3117 -> sendPacket(out, 3118, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1001)).writeSint(3, 1).toByteArray(), seqId);
            case 3119 -> sendPacket(out, 3120, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1001)).writeSint(3, 1).toByteArray(), seqId);
            case 3121 -> sendPacket(out, 3122, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1)).writeSint(3, f.getSint(2, 1001)).toByteArray(), seqId);
            case 30101 -> sendPacket(out, 30102, ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0)).toByteArray(), seqId);
            case 30103 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] oper = f.getBytes(1);
                if (oper != null && oper.length > 0) rsp.writeBytes(2, oper);
                rsp.writeInt(3, f.getInt(2, 0));
                sendPacket(out, 30104, rsp.toByteArray(), seqId);
            }
            case 30105 -> {
                int pid = f.getInt(1, 0);
                if (pid > 0) save.addUniqueInt("completed_plots", pid);
                sendPacket(out, 30106, ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).writeInt(3, pid > 0 ? pid + 1 : 0).toByteArray(), seqId);
            }
            case 30203 -> sendPacket(out, 30204, ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0)).toByteArray(), seqId);
            case 30205 -> sendPacket(out, 30206, ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0)).toByteArray(), seqId);
            case 3511 -> { // NK_RANDOM_EVENT_START_REQ
                int ev = f.getInt(1, 1);
                sendPacket(out, 3512, ProtoWire.writer().writeInt(1, 0).writeInt(2, ev).writeInt(3, 50).writeInt(3, 50).toByteArray(), seqId);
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
                if (usedEv < maxDailyEv && ecfg != null) {
                    save.setCounterMap("daily_random_event_used", "count", usedEv + 1);
                    GameTables.CostItem rw = (br == 2) ? ecfg.br2() : (br == 3 ? ecfg.br3() : ecfg.br1());
                    if (rw == null) rw = ecfg.br1();
                    if (rw != null) {
                        grantReward(save, rsp, 4, rw.type(), rw.param(), rw.count());
                    }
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
                if (!save.getIntList("unlocked_builds", List.of()).contains(bid)) {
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
            case 4201 -> { // NK_REFINE_PRODUCE_REQ (prevent busy overwrite + empty input + REFINE_NEKO_HP_RATE=50)
                if (save.getLong("alchemy_ready_at", 0L) > now) {
                    sendPacket(out, 4202, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                int times = Math.max(0, (int) f.getSint(2, 0));
                int defaultCnt = defaultPropCount(save);
                List<int[]> inputs = new ArrayList<>();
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
                        inputs.add(new int[]{pid, cnt});
                    }
                }
                int refineHp = tables.commonInt("REFINE_NEKO_HP_RATE", 50);
                long masterUid = save.getLong("master_nekomm", 1014001L);
                if (!enough || inputs.isEmpty() || !consumeNekoHp(save, masterUid, refineHp, now)) {
                    sendPacket(out, 4202, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                int totalVal = 0;
                for (int[] inp : inputs) {
                    save.consumeProp(inp[0], inp[1], defaultCnt);
                    totalVal += tables.refinePropValues.getOrDefault(inp[0], 10) * inp[1];
                }
                int dropPkgId = tables.findRefineDropPkg(totalVal);
                int baseSec = tables.commonInt("REFINE_DEFAULT_TIME", 3600);
                int stepSec = tables.commonInt("REFINE_TIME_ADDITION_STEP", 1800);
                int maxSec = tables.commonInt("REFINE_TIME_ADDITION_LIMIT", 43200);
                int workSec = Math.min(maxSec, baseSec + times * stepSec);
                save.put("alchemy_ready_at", now + workSec);
                save.put("alchemy_start_at", now);
                save.put("alchemy_drop_pkg", (long) dropPkgId);
                sendPacket(out, 4202, ProtoWire.resultOkSint(), seqId);
            }
            case 4203 -> { // NK_REFINE_COLLECT_REQ
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                long readyAt = save.getLong("alchemy_ready_at", 0L);
                if (readyAt > 0L && now >= readyAt) {
                    int dropPkgId = save.getInt("alchemy_drop_pkg", 500001);
                    save.put("alchemy_ready_at", 0L);
                    save.put("alchemy_start_at", 0L);
                    save.put("alchemy_drop_pkg", 0L);
                    List<GameTables.CostItem> drops = tables.rollDropPackage(dropPkgId);
                    for (GameTables.CostItem d : drops) grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                }
                sendPacket(out, 4204, rsp.toByteArray(), seqId);
            }
            case 4205 -> sendPacket(out, 4206, ProtoWire.resultOkSint(), seqId);
            case 4207 -> sendPacket(out, 4208, ProtoWire.resultOkSint(), seqId);
            case 4211 -> { // NK_UNLOCK_CG_REQ (sync both unlocked_cgs and KV key 1)
                int cgId = f.getInt(1, 0);
                if (cgId > 0) {
                    save.addUniqueInt("unlocked_cgs", cgId);
                    save.addKv(1, List.of(cgId));
                }
                sendPacket(out, 4212, ProtoWire.resultOkSint(), seqId);
            }
            case 4213 -> sendPacket(out, 4214, ProtoWire.writer().writeSint(1, 0).writeSint(2, 0).toByteArray(), seqId);
            case 63001 -> { // GARDEN_COLLECT_REQ (require valid GardenBlockConfig + cooldown + HP/motivation)
                int blockId = Math.max(1, f.getInt(1, 1));
                String bk = String.valueOf(blockId);
                GameTables.GardenBlockCfg bcfg = tables.gardenBlocks.get(blockId);
                if (bcfg == null && !save.isFullTest()) {
                    sendPacket(out, 63002, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                long readyAt = save.getLongCounterMap("garden_block_ready_at", bk, 0L);
                int cdSec = bcfg != null ? bcfg.cooldownSec() : tables.commonInt("GARDEN_NEKO_WORK_TIME", 2700);
                if (readyAt == 0L || now >= readyAt) {
                    long masterUid = save.getLong("master_nekomm", 1014001L);
                    int gardenHp = tables.commonInt("GARDEN_NEKO_HP_RATE", 50);
                    int gardenMot = tables.commonInt("GARDEN_NEKO_MOTIVATION_RATE", 15);
                    if (!consumeNekoHp(save, masterUid, gardenHp, now)) {
                        sendPacket(out, 63002, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    consumeNekoMotivation(save, masterUid, gardenMot);
                    save.setLongCounterMap("garden_block_ready_at", bk, now + cdSec);
                    if (bcfg != null) {
                        grantReward(save, rsp, 2, bcfg.rt(), bcfg.rp(), bcfg.rc());
                    }
                }
                sendPacket(out, 63002, rsp.toByteArray(), seqId);
            }
            case 63003 -> sendPacket(out, 63004, ProtoWire.resultOkSint(), seqId);
            case 64001 -> sendPacket(out, 64002, ProtoWire.resultOkSint(), seqId);
            case 64003 -> { // PRODUCE_FOOD_WORKSHOP_FOOD_REQ (prevent busy overwrite + COOKHOUSE_NEKO_HP/MOTIVATION_RATE)
                int wbId = f.getInt(1, 101);
                int slotId = f.getInt(2, 1);
                int foodId = f.getInt(3, 1001);
                String sk = wbId + "_" + slotId;
                if (save.getLongCounterMap("food_slot_ready_at", sk, 0L) > now) {
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                long masterUid = save.getLong("master_nekomm", 1014001L);
                int cookHp = tables.commonInt("COOKHOUSE_NEKO_HP_RATE", 50);
                int cookMot = tables.commonInt("COOKHOUSE_NEKO_MOTIVATION_RATE", 5);
                GameTables.FoodProduceCfg fcfg = tables.foodProduces.get(foodId);
                if (fcfg == null && !save.isFullTest()) {
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                if (!consumeNekoHp(save, masterUid, cookHp, now)) {
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                if (fcfg != null && !fcfg.costs().isEmpty() && !consumeCosts(save, fcfg.costs())) {
                    restoreNekoHp(save, masterUid, cookHp, now);
                    sendPacket(out, 64004, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                consumeNekoMotivation(save, masterUid, cookMot);
                int durSec = fcfg != null ? fcfg.durationSec() : tables.commonInt("COOKHOUSE_NEKO_WORK_TIME", 3600);
                int dropPkgId = fcfg != null ? fcfg.dropPkgId() : 400001;
                save.setLongCounterMap("food_slot_ready_at", sk, now + durSec);
                save.setLongCounterMap("food_slot_start_at", sk, now);
                save.setCounterMap("food_slot_food_id", sk, foodId);
                save.setCounterMap("food_slot_drop_pkg", sk, dropPkgId);
                sendPacket(out, 64004, ProtoWire.resultOkSint(), seqId);
            }
            case 64005 -> { // GATHER_FOOD_WORKSHOP_FOOD_REQ
                int wbId = f.getInt(1, 101);
                int slotId = f.getInt(2, 1);
                String sk = wbId + "_" + slotId;
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                long readyAt = save.getLongCounterMap("food_slot_ready_at", sk, 0L);
                if (readyAt > 0L && now >= readyAt) {
                    int dropPkgId = save.getCounterMap("food_slot_drop_pkg", sk, 400001);
                    save.removeCounterMapKey("food_slot_ready_at", sk);
                    save.removeCounterMapKey("food_slot_start_at", sk);
                    save.removeCounterMapKey("food_slot_food_id", sk);
                    save.removeCounterMapKey("food_slot_drop_pkg", sk);
                    List<GameTables.CostItem> drops = tables.rollDropPackage(dropPkgId);
                    for (GameTables.CostItem d : drops) grantReward(save, rsp, 2, d.type(), d.param(), d.count());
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
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, mid).writeSint(2, mt);
                Map<String, Object> claimed = save.claimMailAttachment(mid);
                if (claimed != null) {
                    int rt = (claimed.get("reward_type") instanceof Number n) ? n.intValue() : 0;
                    int rp = (claimed.get("reward_param") instanceof Number n) ? n.intValue() : 0;
                    int rc = (claimed.get("reward_count") instanceof Number n) ? n.intValue() : 0;
                    grantReward(save, rsp, 3, rt, rp, rc);
                }
                rsp.writeSint(4, 0);
                sendPacket(out, 3308, rsp.toByteArray(), seqId);
            }
            case 3309 -> { // NK_DELETE_MAILS_REQ
                long mt = f.getSint(1, 1);
                save.deleteReadMails(mt);
                sendPacket(out, 3310, ProtoWire.writer().writeSint(1, mt).writeSint(2, 0).toByteArray(), seqId);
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
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (!save.getIntList("sign_in_days", List.of()).contains(day)) {
                    save.addUniqueInt("sign_in_days", day);
                    GameTables.SevenDayRewardCfg cfg = tables.sevenDayRewards.get(day);
                    if (cfg != null) {
                        grantReward(save, rsp, 2, cfg.rt1(), cfg.rp1(), cfg.rc1());
                        grantReward(save, rsp, 2, cfg.rt2(), cfg.rp2(), cfg.rc2());
                        grantReward(save, rsp, 2, cfg.rt3(), cfg.rp3(), cfg.rc3());
                    }
                }
                sendPacket(out, 3136, rsp.toByteArray(), seqId);
            }
            case 3139 -> { // NK_CUMULATIVE_SIGN_IN_REQ (gate by real login days & 1..7 range)
                int day = Math.max(1, f.getInt(1, 1));
                int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
                if (day > 7 || (!save.isFullTest() && day > curDays)) {
                    sendPacket(out, 3140, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (!save.getIntList("cumulative_sign_in_days", List.of()).contains(day)) {
                    save.addUniqueInt("cumulative_sign_in_days", day);
                    GameTables.SevenDayRewardCfg cfg = tables.sevenDayRewards.get(day);
                    if (cfg != null) {
                        grantReward(save, rsp, 2, cfg.rt1(), cfg.rp1(), cfg.rc1());
                        grantReward(save, rsp, 2, cfg.rt2(), cfg.rp2(), cfg.rc2());
                        grantReward(save, rsp, 2, cfg.rt3(), cfg.rp3(), cfg.rc3());
                    }
                }
                sendPacket(out, 3140, rsp.toByteArray(), seqId);
            }
            case 4243 -> sendPacket(out, 4244, ProtoWire.resultOkInt(), seqId);
            case 4273 -> sendPacket(out, 4274, ProtoWire.resultOkInt(), seqId);
            case 3079 -> sendPacket(out, 3080, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).toByteArray(), seqId);
            case 3091 -> sendPacket(out, 3092, ProtoWire.resultOkSint(), seqId);
            case 3087 -> sendPacket(out, 3088, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).writeInt(3, 0).writeInt(5, 0).writeInt(6, 0).toByteArray(), seqId);
            case 3027 -> { // NK_PERSONAL_MOMENT_INFO_REQ
                ProtoWire.Writer info = ProtoWire.writer()
                        .writeInt(1, sessionAcc[0]).writeString(2, save.getString("player_name", "LocalPlayer"))
                        .writeString(3, "").writeString(4, save.getString("player_signature", "")).writeSint(5, 0);
                sendPacket(out, 3028, ProtoWire.writer().writeMsg(1, info).writeInt(2, 0).writeInt(3, 0).writeInt(4, 0).toByteArray(), seqId);
            }
            case 3491 -> sendPacket(out, 3492, ProtoWire.resultOkInt(), seqId);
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
                ProtoWire.Writer val = ProtoWire.writer();
                for (int x : cur) val.writeMsg(1, ProtoWire.writer().writeInt(1, x));
                sendPacket(out, 41004, ProtoWire.writer().writeInt(1, 0).writeInt(2, kvKey).writeMsg(3, val).toByteArray(), seqId);
            }
            case 60005 -> { // NK_ACTIVITY_PULL_VERSION_REQ
                String key = f.getString(1, "");
                sendPacket(out, 60006, ProtoWire.writer().writeSint(1, 0).writeInt(2, 2).writeString(3, key).writeString(4, "").toByteArray(), seqId);
            }
            case 60007 -> sendPacket(out, 60008, ProtoWire.writer().writeSint(1, 0).writeInt(2, 2).toByteArray(), seqId); // omit data so DynamicActivityManager cleanly initializes without empty AB error
            case 62107 -> sendPacket(out, 62108, ProtoWire.writer().writeInt(1, f.getInt(1, 1001)).toByteArray(), seqId);

            // ---------- Liuli Grocery Shop Events, Suit-Up, Quests, Treasures & Work/Employ ----------
            case 4215 -> { // NK_SUIT_UP_REQ (require catgirl & fashion ownership for fresh_new)
                int nkId = f.getInt(3, 1001);
                if (!isNekoOwned(save, nkId)) {
                    sendPacket(out, 4216, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> filtered = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nkId, fid)) filtered.add(fid);
                }
                if (!filtered.isEmpty()) save.setWearingFashions(nkId, 1, filtered);
                sendPacket(out, 4216, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 25, nkId, 1); // EQT_NEKO_SUIT_UP
            }
            case 4217 -> { // QUEST_GROUP_REWARD (verify group completion for fresh_new; EntrustQuestGroupConfig -> DropPackageConfig)
                int gid = f.getInt(1, 1);
                String gk = String.valueOf(gid);
                if (!save.isFullTest()) {
                    List<Integer> finished = save.getIntList("entrust_finished_quests", List.of());
                    boolean groupDone = true;
                    boolean hasAny = false;
                    for (GameTables.EntrustQuestCfg eq : tables.entrustQuests.values()) {
                        if (eq.groupId() == gid) {
                            hasAny = true;
                            if (!finished.contains(eq.id())) {
                                groupDone = false;
                                break;
                            }
                        }
                    }
                    if (!hasAny || !groupDone) {
                        sendPacket(out, 4218, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                Integer pkgId = tables.entrustGroupDropPkg.get(gid);
                if (pkgId != null && save.getCounterMap("quest_group_claimed", gk, 0) == 0) {
                    save.setCounterMap("quest_group_claimed", gk, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
                sendPacket(out, 4218, rsp.toByteArray(), seqId);
            }
            case 4219 -> sendPacket(out, 4220, ProtoWire.writer().writeInt(2, 0).toByteArray(), seqId); // SHOP_EVENT_OPTION_RSP (result=2, fixes Liuli Grocery Shop!)
            case 4221 -> { // SHOP_EVENT_REWARD_REQ (ShopEventOption.bytes + daily cap RANDOM_EVENT_MAX_COUNT=10, result=2)
                int optId = f.getInt(1, 0);
                int maxEv = tables.commonInt("RANDOM_EVENT_MAX_COUNT", 10);
                int usedEv = save.getCounterMap("daily_shop_event_used", "count", 0);
                ProtoWire.Writer rsp = ProtoWire.writer();
                GameTables.CostItem rew = tables.shopEventRewards.get(optId);
                if (rew != null && usedEv < maxEv) {
                    save.setCounterMap("daily_shop_event_used", "count", usedEv + 1);
                    grantReward(save, rsp, 1, rew.type(), rew.param(), rew.count());
                }
                rsp.writeInt(2, 0).writeInt(3, 1).writeInt(4, optId);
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
                int siteId = Math.max(0, f.getInt(1, 0));
                String ck = String.valueOf(siteId);
                save.setCounterMap("cattery_state", ck, 0);
                save.removeCounterMapKey("cattery_type", ck);
                save.removeCounterMapKey("cattery_end_time", ck);
                save.removeCounterMapKey("cattery_duration", ck);
                sendPacket(out, 4230, ProtoWire.resultOkInt(), seqId);
            }
            case 3021 -> sendPacket(out, 3022, ProtoWire.writer().writeInt(3, 0).toByteArray(), seqId); // NK_SUBSCRIBE_RSP (result=3)
            case 4401 -> sendPacket(out, 4402, ProtoWire.resultOkInt(), seqId); // NK_QUICK_UNSUBSCRIBE
            case 3075 -> sendPacket(out, 3076, ProtoWire.writer().writeSint(3, 0).toByteArray(), seqId); // NK_NEKOMM_CHANGE_STATE_RSP (result=3)
            case 3097 -> sendPacket(out, 3098, ProtoWire.writer().writeInt(3, 0).toByteArray(), seqId); // NK_ASK_HEARSAY_INFO_RSP (result=3)
            case 3159 -> sendPacket(out, 3160, ProtoWire.writer().writeInt(3, 0).toByteArray(), seqId); // NK_ASK_ARENA_MUSIC_DANCE_ACTION_RSP (result=3)
            case 3161 -> sendPacket(out, 3162, ProtoWire.resultOkInt(), seqId);
            case 3163 -> sendPacket(out, 3164, ProtoWire.resultOkInt(), seqId);
            case 3165 -> sendPacket(out, 3166, ProtoWire.resultOkInt(), seqId);
            case 3167 -> sendPacket(out, 3168, ProtoWire.resultOkInt(), seqId);
            case 3251 -> { // NK_ASK_EMPLOY_INFO_REQ (result=4)
                int maxRefresh = tables.commonInt("WORK_REFRESH_COUNT_MAX", 3);
                int refreshLeft = save.getInt("work_refresh_left", maxRefresh);
                int[] rt = builders.computeWorkRuntime(save, now);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 3600).writeInt(2, refreshLeft);
                builders.writeEmployList(save, rsp, 3);
                rsp.writeInt(4, 0).writeInt(5, rt[0] > 0 ? 1 : 0);
                sendPacket(out, 3252, rsp.toByteArray(), seqId);
            }
            case 3253 -> { // NK_ASK_EMPLOY_REFRESH_INFO_RSP (reject when refreshLeft <= 0, result=3)
                int maxRefresh = tables.commonInt("WORK_REFRESH_COUNT_MAX", 3);
                int refreshLeft = save.getInt("work_refresh_left", maxRefresh);
                if (refreshLeft <= 0) {
                    sendPacket(out, 3254, ProtoWire.writer().writeInt(1, 3600).writeInt(2, 0).writeInt(3, 1).toByteArray(), seqId);
                    break;
                }
                refreshLeft--;
                save.put("work_refresh_left", (long) refreshLeft);
                save.put("work_refresh_seed", (long) (save.getInt("work_refresh_seed", 0) + 1));
                sendPacket(out, 3254, ProtoWire.writer().writeInt(1, 3600).writeInt(2, refreshLeft).writeInt(3, 0).toByteArray(), seqId);
            }
            case 3255 -> { // NK_ASK_CUR_WORK_INFO_REQ (result=6)
                int[] rt = builders.computeWorkRuntime(save, now);
                int st = rt[0], remain = rt[1], accrued = rt[2], fullEarn = rt[3];
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, st).writeInt(2, remain).writeInt(3, accrued);
                if (st > 0) {
                    int wid = save.getInt("work_id", tables.allWorkIds.get(0));
                    int eid = save.getInt("work_employ_id", tables.allEmployIds.get(0));
                    rsp.writeMsg(5, ProtoWire.writer().writeInt(1, wid).writeInt(2, fullEarn).writeInt(3, eid).writeInt(4, 1));
                }
                rsp.writeInt(6, 0);
                sendPacket(out, 3256, rsp.toByteArray(), seqId);
            }
            case 3257 -> { // NK_GET_WORK_EARN_REQ (result=6)
                int[] rt = builders.computeWorkRuntime(save, now);
                int accrued = rt[2];
                int fullEarn = rt[3];
                save.put("work_state", 0L);
                save.put("work_start_time", 0L);
                save.put("work_end_time", 0L);
                if (accrued > 0) save.addAssetDelta(1, accrued);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, accrued)
                        .writeInt(3, fullEarn);
                if (accrued > 0) rsp.writeBytes(4, builders.buildRewardData(1, 1, accrued));
                rsp.writeInt(6, 0);
                sendPacket(out, 3258, rsp.toByteArray(), seqId);
            }
            case 3261 -> { // NK_EMPLOY_WORK_REQ (enforce real work_state & neko HP cost from WorkConfig)
                int[] curRt = builders.computeWorkRuntime(save, now);
                if (curRt[0] == 1 && curRt[1] > 0) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int eid = f.getInt(2, tables.allEmployIds.get(0));
                int wid = f.getInt(3, tables.allWorkIds.get(0));
                boolean slotUnlocked = save.isFullTest()
                        || (!tables.allEmployIds.isEmpty() && eid == tables.allEmployIds.get(0))
                        || save.getCounterMap("employ_unlocked", String.valueOf(eid), 0) > 0;
                if (!slotUnlocked) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                GameTables.WorkCfg wcfg = tables.workConfigs.get(wid);
                if (wcfg == null && !save.isFullTest()) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int duration = wcfg != null ? wcfg.durationSec() : 21600;
                int interval = wcfg != null ? Math.max(1, wcfg.intervalSec()) : 1800;
                int earnPerTick = wcfg != null ? wcfg.earnPerTick() : 300;
                int ticksCount = Math.max(1, duration / interval);
                int fullEarn = Math.max(earnPerTick, ticksCount * earnPerTick);
                int hpCost = wcfg != null && wcfg.energyPerTick() > 0 ? wcfg.energyPerTick() * ticksCount : 50;
                if (!consumePlayerHp(save, hpCost, now)) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.put("work_state", 1L); // real working state until work_end_time
                save.put("work_employ_id", (long) eid);
                save.put("work_id", (long) wid);
                save.put("work_start_time", now);
                save.put("work_end_time", now + duration);
                ProtoWire.Writer winfo = ProtoWire.writer().writeInt(1, wid).writeInt(2, fullEarn).writeInt(3, eid).writeInt(4, 1);
                sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 0).writeMsg(2, winfo).toByteArray(), seqId);
                advanceDailyQuestByType(save, 1, 1); // DQT_WORK
            }
            case 3263 -> { // NK_UNLOCK_EMPLOY_REQ (require valid EmployConfig ID + unlock cost)
                int eid = f.getInt(2, 1);
                if (!save.isFullTest() && !tables.allEmployIds.contains(eid)) {
                    sendPacket(out, 3264, ProtoWire.writer().writeInt(1, 1).writeInt(2, eid).toByteArray(), seqId);
                    break;
                }
                if (save.getCounterMap("employ_unlocked", String.valueOf(eid), 0) == 0) {
                    GameTables.CostItem cost = tables.employUnlockCosts.get(eid);
                    if (cost != null && !consumeCosts(save, List.of(cost))) {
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
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, qid).writeSint(2, 0);
                if (already == 0 && prog >= target) {
                    save.setCounterMap("daily_quest_rewarded", qk, 1);
                    if (dq.rc1() > 0 || dq.rc2() > 0) {
                        grantReward(save, rsp, 3, dq.rt1(), dq.rp1(), dq.rc1());
                        grantReward(save, rsp, 3, dq.rt2(), dq.rp2(), dq.rc2());
                    }
                }
                sendPacket(out, 3502, rsp.toByteArray(), seqId);
            }
            case 3505 -> { // NK_QUEST_RECEIVE_ALL_REWARD_REQ
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
                    String qk = String.valueOf(dq.id());
                    int prog = save.getCounterMap("daily_quest_progress", qk, 0);
                    if (save.getCounterMap("daily_quest_rewarded", qk, 0) == 0 && prog >= dq.targetValue()) {
                        save.setCounterMap("daily_quest_rewarded", qk, 1);
                        ProtoWire.Writer item = ProtoWire.writer().writeInt(1, dq.id());
                        if (dq.rc1() > 0 || dq.rc2() > 0) {
                            grantReward(save, item, 2, dq.rt1(), dq.rp1(), dq.rc1());
                            grantReward(save, item, 2, dq.rt2(), dq.rp2(), dq.rc2());
                        }
                        rsp.writeMsg(2, item);
                    }
                }
                sendPacket(out, 3506, rsp.toByteArray(), seqId);
            }
            case 62001 -> { // TREASURE_UPDATE_REQ (require activated treasure + valid level entry, result=2)
                int tid = (int) f.getSint(2, 0);
                if (tid > 0) {
                    if (!save.isFullTest() && save.getCounterMap("treasure_active", String.valueOf(tid), 0) == 0) {
                        sendPacket(out, 62002, ProtoWire.writer().writeSint(2, 1).toByteArray(), seqId);
                        break;
                    }
                    int curLv = save.getCounterMap("treasure_level", String.valueOf(tid), 1);
                    List<GameTables.CostItem> costs = tables.treasureUpdateCosts.get(tid + "_" + curLv);
                    if ((costs == null && curLv > 1 && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                        sendPacket(out, 62002, ProtoWire.writer().writeSint(2, 1).toByteArray(), seqId);
                        break;
                    }
                    save.incrementCounterMap("treasure_level", String.valueOf(tid), 1, 1);
                }
                sendPacket(out, 62002, ProtoWire.writer().writeSint(2, 0).toByteArray(), seqId);
            }
            case 62003 -> { // TREASURE_ACTIVE_REQ (TreasureConfig.bytes: valid ID + coin/shard cost, result=2)
                int tid = (int) f.getSint(2, 0);
                if (!save.isFullTest() && (tid <= 0 || !tables.allTreasureIds.contains(tid))) {
                    sendPacket(out, 62004, ProtoWire.writer().writeSint(1, tid).writeSint(2, 1).toByteArray(), seqId);
                    break;
                }
                if (tid > 0 && save.getCounterMap("treasure_active", String.valueOf(tid), 0) == 0) {
                    List<GameTables.CostItem> costs = tables.treasureActiveCosts.get(tid);
                    if (costs != null && !consumeCosts(save, costs)) {
                        sendPacket(out, 62004, ProtoWire.writer().writeSint(1, tid).writeSint(2, 1).toByteArray(), seqId);
                        break;
                    }
                    save.setCounterMap("treasure_active", String.valueOf(tid), 1);
                    if (save.getCounterMap("treasure_level", String.valueOf(tid), 0) == 0) {
                        save.setCounterMap("treasure_level", String.valueOf(tid), 1);
                    }
                }
                sendPacket(out, 62004, ProtoWire.writer().writeSint(1, tid).writeSint(2, 0).toByteArray(), seqId);
            }
            case 62005 -> { // GET_VIP_TREASURE_REQ (enforce TreasureConfig ID + cost for fresh_new)
                int tid = (int) f.getSint(1, 0);
                if (!save.isFullTest() && (tid <= 0 || !tables.allTreasureIds.contains(tid))) {
                    sendPacket(out, 62006, ProtoWire.writer().writeSint(1, 1).writeSint(2, tid).toByteArray(), seqId);
                    break;
                }
                if (tid > 0 && save.getCounterMap("treasure_active", String.valueOf(tid), 0) == 0) {
                    if (!save.isFullTest()) {
                        List<GameTables.CostItem> costs = tables.treasureActiveCosts.get(tid);
                        if (costs != null && !consumeCosts(save, costs)) {
                            sendPacket(out, 62006, ProtoWire.writer().writeSint(1, 1).writeSint(2, tid).toByteArray(), seqId);
                            break;
                        }
                    }
                    save.setCounterMap("treasure_active", String.valueOf(tid), 1);
                    if (save.getCounterMap("treasure_level", String.valueOf(tid), 0) == 0) {
                        save.setCounterMap("treasure_level", String.valueOf(tid), 1);
                    }
                }
                sendPacket(out, 62006, ProtoWire.writer().writeSint(1, 0).writeSint(2, tid).toByteArray(), seqId);
            }

            // ---------- Fetter / Relic System (4329..4332, 62101..62106) ----------
            case 4329 -> sendPacket(out, 4330, ProtoWire.resultOkInt(), seqId); // FETTER_RED_DOT
            case 4331 -> { // FETTER_TRANSFER (no free coin mint)
                sendPacket(out, 4332, ProtoWire.writer().writeInt(1, 0).toByteArray(), seqId);
            }
            case 62101, 62103, 62105 -> { // NK_FETTER_UPDATE_STAR / LEVEL / EQUIP (enforce FetterConfig + FetterStar/LevelConfig)
                long fid = f.getSint(1, 1);
                if (!save.isFullTest() && !tables.allFetterIds.contains((int) fid)) {
                    sendPacket(out, cmdId + 1, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                String fk = String.valueOf(fid);
                int curStar = save.getCounterMap("fetter_star", fk, 1);
                int curLv = save.getCounterMap("fetter_level", fk, 1);
                long masterUid = save.getLong("master_nekomm", 1014001L);
                int nekoType = (int) (masterUid > 10000 ? masterUid / 1000 : masterUid);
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
                    int fNeko = fid >= 10000000L ? (int) (fid / 10000L) : nekoType;
                    List<GameTables.CostItem> costs = tables.fetterLevelCosts.get(fNeko + "_" + curLv);
                    if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                        sendPacket(out, 62104, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                        break;
                    }
                    curLv = save.incrementCounterMap("fetter_level", fk, 1, 1);
                }
                int equip = (cmdId == 62105) ? 1 : 0;
                if (cmdId == 62105) {
                    save.setCounterMap("neko_equip_fetter", String.valueOf(nekoType), (int) fid);
                }
                ProtoWire.Writer info = ProtoWire.writer()
                        .writeSint(1, fid).writeSint(2, curStar).writeSint(3, curLv)
                        .writeSint(4, equip).writeSint(5, nekoType).writeInt(6, 0);
                sendPacket(out, cmdId + 1, ProtoWire.writer().writeSint(1, 0).writeMsg(2, info).toByteArray(), seqId);
            }

            // ---------- Catgirl Progression, Gifts, Profile & Room ----------
            case 3017 -> { // NK_UPGRADE_REQ (field 1 is uid; require ownership)
                long uid = f.getLong(1, 1001001L);
                int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
                int defaultStar = save.isFullTest() ? 5 : 1;
                int curStar = save.getCounterMap("neko_star", String.valueOf(uid), defaultStar);
                if (!isNekoOwned(save, typeId) || curStar >= 5) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                int nextStar = curStar + 1;
                Integer tableCoinCost = tables.nekoStarCoinCosts.get(typeId + "_" + nextStar);
                if (tableCoinCost == null && !save.isFullTest()) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                int coinCost = tableCoinCost != null ? tableCoinCost : 500;
                if (save.getAsset(1) < coinCost) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                save.addAssetDelta(1, -coinCost);
                int star = save.incrementCounterMap("neko_star", String.valueOf(uid), 1, defaultStar);
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, uid).writeInt(2, star).writeInt(3, 100).writeInt(4, 100).toByteArray();
                sendPacket(out, 3018, rsp, seqId);
            }
            case 3025 -> { // NK_PLAYER_EDIT_INFO_REQ (clamp name <= 20, signature <= PLAYER_SUGGEST_MAX_WORDS)
                byte[] infoRaw = f.getBytes(1);
                if (infoRaw != null && infoRaw.length > 0) {
                    ProtoWire.DecodedFields inf = ProtoWire.decode(infoRaw);
                    String newName = inf.getString(2, "").trim();
                    if (newName.length() > 20) newName = newName.substring(0, 20);
                    if (!newName.isBlank()) save.put("player_name", newName);
                    String newSig = inf.getString(4, null);
                    if (newSig != null) {
                        int maxSig = Math.max(1, tables.commonInt("PLAYER_SUGGEST_MAX_WORDS", 70));
                        String trimmedSig = newSig.trim();
                        if (trimmedSig.length() > maxSig) trimmedSig = trimmedSig.substring(0, maxSig);
                        save.put("player_signature", trimmedSig);
                    }
                }
                sendPacket(out, 3026, ProtoWire.writer().writeSint(1, 0).toByteArray(), seqId);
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
                        totalDeltaFavor = (perGift != null ? perGift : 25) * count;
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
                        int perGift = tables.giftFavorValues.getOrDefault((int) propUid, 25);
                        totalDeltaFavor += perGift * count;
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
                sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=%d (FAVOR_GIFT_RSP) uid=%d delta=%d finalFavor=%d propsUpdated=%d%n",
                        cmdId + 1, uid, totalDeltaFavor, favor, updatedProps.size());
                advanceEntrustByType(out, save, 19, giftTypeId, 1); // EQT_ADD_MOOD_VALUE
                advanceEntrustByType(out, save, 9, giftTypeId, 1);  // EQT_NEKO_FAVOR
                advanceDailyQuestByType(save, 5, 1); // DQT_GIVE_GIFTS
            }
            case 3191 -> sendPacket(out, 3192, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getLong(1, 100001L)).writeInt(3, f.getLong(2, 0)).toByteArray(), seqId); // NK_CLICK_BUBBLE
            case 3195 -> { // NK_FASHION_UPGRADE (require fashion ownership)
                int nk = f.getInt(1, 1001), fid = f.getInt(2, 0);
                int defaultLv = save.isFullTest() ? 5 : 1;
                int curLv = save.getCounterMap("fashion_level", String.valueOf(fid), defaultLv);
                if (!isFashionOwned(save, nk, fid) || curLv >= 5) {
                    sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, fid).writeInt(4, curLv).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                List<GameTables.CostItem> costs = tables.fashionUpgradeCosts.get(fid + "_" + curLv);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                    sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, fid).writeInt(4, curLv).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                int nextLv = save.incrementCounterMap("fashion_level", String.valueOf(fid), 1, defaultLv);
                sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 0).writeInt(2, nk).writeInt(3, fid).writeInt(4, nextLv).writeInt(5, 0).toByteArray(), seqId);
            }
            case 3197 -> { // NK_FASHION_STAR_REWARD (nk_fashion_star_reward_req: repeated level=2, handbook_id=4; attr bonus, no fake 230 coin)
                int nk = f.getInt(1, 1001);
                List<Integer> levels = f.getIntList(2);
                List<Integer> handbooks = f.getIntList(4);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, nk);
                for (int lv : levels) {
                    String sk = nk + "_" + lv;
                    if (save.getCounterMap("fashion_star_reward_claimed", sk, 0) == 0) {
                        save.setCounterMap("fashion_star_reward_claimed", sk, 1);
                        rsp.writeInt(3, lv);
                    }
                }
                for (int hb : handbooks) {
                    String hk = "hb_" + nk + "_" + hb;
                    if (save.getCounterMap("fashion_star_reward_claimed", hk, 0) == 0) {
                        save.setCounterMap("fashion_star_reward_claimed", hk, 1);
                        rsp.writeInt(5, hb);
                    }
                }
                sendPacket(out, 3198, rsp.toByteArray(), seqId);
            }
            case 3199 -> { // NK_FORM_QUALITY_UPGRADE (NekoFormQualityConfig.bytes, cap 3)
                int formId = f.getInt(1, 0);
                int curQ = save.getCounterMap("neko_form_quality", String.valueOf(formId), save.isFullTest() ? 3 : 1);
                if (curQ >= 3) {
                    sendPacket(out, 3200, ProtoWire.writer().writeSint(1, 1).writeInt(2, formId).toByteArray(), seqId);
                    break;
                }
                List<GameTables.CostItem> costs = tables.formQualityCosts.get(formId + "_" + curQ);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                    sendPacket(out, 3200, ProtoWire.writer().writeSint(1, 1).writeInt(2, formId).toByteArray(), seqId);
                    break;
                }
                save.incrementCounterMap("neko_form_quality", String.valueOf(formId), 1, curQ);
                sendPacket(out, 3200, ProtoWire.writer().writeSint(1, 0).writeInt(2, formId).toByteArray(), seqId);
            }
            case 4233 -> sendPacket(out, 4234, ProtoWire.resultOkInt(), seqId); // VISIT_NEKO_NEW_FORM
            case 4235 -> sendPacket(out, 4236, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getInt(1, 0)).toByteArray(), seqId); // VISIT_CG
            case 4249 -> sendPacket(out, 4250, ProtoWire.resultOkInt(), seqId); // NEKO_STAY_HOME
            case 4317 -> { // CHANGE_NEKO_ROOM_BACKGROUND_REQ (require catgirl ownership)
                int nk = f.getInt(1, 1001), bg = f.getInt(2, 1);
                if (!isNekoOwned(save, nk)) {
                    sendPacket(out, 4318, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, bg).toByteArray(), seqId);
                    break;
                }
                save.put("room_bg_" + nk, (long) bg);
                sendPacket(out, 4318, ProtoWire.writer().writeInt(1, 0).writeInt(2, nk).writeInt(3, bg).toByteArray(), seqId);
            }

            // ---------- Dance Class (3471..3484), World Tour (3371..3374) & Snow Dance (4321..4326) ----------
            case 3471 -> { // NK_DANCE_CLASS_REQ (real study timer lifecycle)
                int seats = save.getInt("dance_class_seats", 1);
                int refreshCnt = save.getInt("dance_class_refresh_count", 0);
                int chosenTeacherId = save.getInt("dance_class_teacher_id", 0);
                long startT = save.getLong("dance_class_start_time", 0L);
                long endT = save.getLong("dance_class_end_time", 0L);
                if (chosenTeacherId > 0 && endT > 0L && now >= endT) {
                    chosenTeacherId = 0;
                    save.put("dance_class_teacher_id", 0L);
                    save.put("dance_class_start_time", 0L);
                    save.put("dance_class_end_time", 0L);
                }
                int status = chosenTeacherId > 0 ? 1 : 0;
                long openTime = status == 1 && startT > 0L ? startT : now;
                long closeTime = status == 1 && endT > 0L ? endT : now + 86400;
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, status).writeInt(3, openTime).writeInt(4, closeTime)
                        .writeInt(5, seats).writeInt(6, refreshCnt);
                writeDanceTeachers(rsp, 7, refreshCnt);
                if (chosenTeacherId > 0) {
                    GameTables.DanceTeacherCfg chosen = findDanceTeacher(chosenTeacherId);
                    if (chosen != null) rsp.writeMsg(8, buildDanceTeacherMsg(chosen));
                }
                sendPacket(out, 3472, rsp.toByteArray(), seqId);
            }
            case 3473 -> { // NK_GET_DANCE_TEACHER_APPOINT (prevent duplicate appoint + set DanceClassTeacherConfig studyTimeSec)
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
                if (chosen.assetValue() > 0) save.addAssetDelta(chosen.assetType(), -chosen.assetValue());
                save.put("dance_class_teacher_id", (long) chosen.id());
                save.put("dance_class_start_time", now);
                save.put("dance_class_end_time", now + Math.max(60, chosen.studyTimeSec()));
                sendPacket(out, 3474, ProtoWire.resultOkInt(), seqId);
            }
            case 3481 -> { // NK_DANCE_CLASS_REFRESH (DanceClassRefreshConfig.bytes: 1st free, 2nd+=20..100 diamonds)
                int nextCnt = save.getInt("dance_class_refresh_count", 0) + 1;
                if (nextCnt >= 2) {
                    GameTables.CostItem rcost = tables.danceRefreshCosts.get(nextCnt);
                    if (rcost == null && !tables.danceRefreshCosts.isEmpty()) {
                        rcost = tables.danceRefreshCosts.getOrDefault(10, new GameTables.CostItem(2, 2, 100));
                    }
                    if (rcost != null && !consumeCosts(save, List.of(rcost))) {
                        sendPacket(out, 3482, ProtoWire.writer().writeInt(1, 1).writeInt(3, nextCnt - 1).toByteArray(), seqId);
                        break;
                    }
                }
                save.put("dance_class_refresh_count", (long) nextCnt);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                writeDanceTeachers(rsp, 2, nextCnt);
                rsp.writeInt(3, nextCnt);
                sendPacket(out, 3482, rsp.toByteArray(), seqId);
            }
            case 3483 -> { // NK_DANCE_CLASS_BUY_SEAT (enforce DanceClassSeatConfig max seat cap)
                int curSeats = save.getInt("dance_class_seats", 1);
                int maxSeats = Math.max(1, tables.danceSeats.size());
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
            case 3371 -> { // NK_WORLD_TOUR_INFO_REQ (persisted stage)
                int wtStage = save.getInt("world_tour_stage", 1);
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, 90000).writeInt(3, wtStage).writeInt(4, 1).writeInt(5, 1).toByteArray();
                sendPacket(out, 3372, rsp, seqId);
            }
            case 3373 -> { // NK_WORLD_TOUR_BEGIN_DANCE_PERFORMANCE_REQ (WorldTourLocalConfig + catgirl HP cost + stage persistence)
                int localId = f.getInt(1, 1);
                Integer wtPkg = tables.worldTourDropPkg.get(localId);
                if (wtPkg == null && !save.isFullTest()) {
                    sendPacket(out, 3374, ProtoWire.writer().writeInt(1, 1).writeInt(2, localId).toByteArray(), seqId);
                    break;
                }
                List<byte[]> fInfos = f.getBytesList(3);
                int leadNeko = fInfos.isEmpty() ? 1001 : ProtoWire.decode(fInfos.get(0)).getInt(1, 1001);
                long leadUid = (long) leadNeko * 1000L + 1L;
                if (!consumeNekoHp(save, leadUid, 20, now)) {
                    sendPacket(out, 3374, ProtoWire.writer().writeInt(1, 1).writeInt(2, localId).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, localId);
                if (fInfos.isEmpty()) {
                    rsp.writeBytes(3, builders.buildSingleNekoActions(1001));
                } else {
                    for (byte[] fi : fInfos) {
                        int nid = ProtoWire.decode(fi).getInt(1, 1001);
                        rsp.writeBytes(3, builders.buildSingleNekoActions(nid));
                        rsp.writeBytes(4, fi);
                    }
                }
                rsp.writeInt(5, 5000).writeInt(6, 3000).writeInt(7, 38000).writeBool(8, true);
                if (wtPkg != null) {
                    for (GameTables.CostItem d : tables.rollDropPackage(wtPkg)) {
                        grantReward(save, rsp, 9, d.type(), d.param(), d.count());
                    }
                }
                int curStage = save.getInt("world_tour_stage", 1);
                if (localId >= curStage) {
                    save.put("world_tour_stage", (long) (localId + 1));
                }
                sendPacket(out, 3374, rsp.toByteArray(), seqId);
                advanceDailyQuestByType(save, 8, 1); // DQT_DANCE
            }
            case 4321 -> { // SNOW_DANCE_CHALLENGE_TIME (SNOWDANCING_CHALLENGE_NUM=5)
                int maxSnow = tables.commonInt("SNOWDANCING_CHALLENGE_NUM", 5);
                int usedSnow = save.getCounterMap("daily_snow_dance_used", "count", 0);
                int remainSnow = Math.max(0, maxSnow - usedSnow);
                sendPacket(out, 4322, ProtoWire.writer().writeInt(1, 0).writeInt(2, remainSnow).writeInt(3, 0).toByteArray(), seqId);
            }
            case 4323 -> { // SNOW_DANCE_PERFORMANCE_REQ (SNOWDANCING_CHALLENGE_NUM=5)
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
                if (fInfos.isEmpty()) {
                    rsp.writeBytes(3, builders.buildSingleNekoActions(1001));
                } else {
                    for (byte[] fi : fInfos) {
                        int nid = ProtoWire.decode(fi).getInt(1, 1001);
                        rsp.writeBytes(3, builders.buildSingleNekoActions(nid));
                        rsp.writeBytes(4, fi);
                    }
                }
                rsp.writeInt(7, 35000).writeInt(11, 1).writeInt(12, 3).writeInt(14, 1000);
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
            case 3235, 3237, 3241, 3243, 3245 -> sendPacket(out, cmdId + 1, ProtoWire.resultOkInt(), seqId);
            case 3521 -> sendPacket(out, 3522, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getInt(1, 1001)).toByteArray(), seqId); // NK_TRAVEL_SCENE_ALBUM
            case 3523 -> sendPacket(out, 3524, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getInt(1, 1001)).writeInt(3, f.getInt(2, 0)).toByteArray(), seqId); // NK_TRAVEL_SCENE_PHOTO
            case 4315 -> sendPacket(out, 4316, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getInt(1, 1001)).writeInt(4, f.getInt(2, 100001)).toByteArray(), seqId); // PLAYER_TRAVEL_SCENE_ALBUM
            case 3561 -> sendPacket(out, 3562, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getInt(1, 1)).writeInt(4, 0).toByteArray(), seqId); // NK_TRAVEL_ALBUM_PAGE
            case 3563, 3567, 3573 -> sendPacket(out, cmdId + 1, ProtoWire.resultOkInt(), seqId);
            case 3565 -> { // NK_TRAVEL_ALBUM_UNLOCK_REWARD_REQ (TravelAlbumConfig.bytes -> DropPackageConfig, no fake 500 coin fallback)
                int aid = f.getInt(1, 1);
                String ak = "3565_" + aid;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, aid);
                Integer pkgId = tables.travelAlbumDropPkg.get(aid);
                if (pkgId != null && save.getCounterMap("one_shot_claimed", ak, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", ak, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 3, d.type(), d.param(), d.count());
                    }
                }
                sendPacket(out, 3566, rsp.toByteArray(), seqId);
            }
            case 3569, 3571 -> { // NK_GET_TRAVEL_PHOTO_COLLECT(_RATE)_REWARD_REQ (TravelPhotoCollect*.bytes, no fake 500 coin fallback)
                int aid = f.getInt(1, 1);
                String ak = cmdId + "_" + aid;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                Integer pkgId = (cmdId == 3569)
                        ? tables.photoCollectDropPkg.get(aid)
                        : tables.photoCollectRateDropPkg.get(aid);
                if (pkgId != null && save.getCounterMap("one_shot_claimed", ak, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", ak, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
                sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
            }
            case 3575 -> sendPacket(out, 3576, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getInt(1, 1)).toByteArray(), seqId); // NK_TRAVEL_ALBUM_UNLOCK
            case 3921 -> { // NK_WORSHIP_FASHION_STARTS_REWARDS_REQ (CatGodRewardconfig.bytes + needStars check)
                List<Integer> rids = f.getIntList(1);
                int ownedStars = save.isFullTest() ? Integer.MAX_VALUE : countOwnedFashionStars(save);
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
                sendPacket(out, 3922, rsp.toByteArray(), seqId);
            }
            case 3933 -> { // TravelTimesRewardConfig.bytes -> DropPackageConfig (no fake 500 coin fallback)
                int tid = f.getInt(1, 1), sub = f.getInt(2, 1);
                String tk = "3933_" + tid + "_" + sub;
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, tid).writeInt(3, sub);
                Integer pkgId = tables.travelTimesDropPkg.get(tid);
                if (pkgId != null && save.getCounterMap("one_shot_claimed", tk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", tk, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                    }
                }
                sendPacket(out, 3934, rsp.toByteArray(), seqId);
            }
            case 3935 -> { // NK_GET_TRAVEL_ROUTE_GIFT_REQ (TRAVEL_GIFT_INTERVAL_TIME=30min)
                long intervalSec = Math.max(60L, tables.commonInt("TRAVEL_GIFT_INTERVAL_TIME", 30) * 60L);
                long lastGiftTs = save.getLong("travel_route_gift_last_ts", 0L);
                if (lastGiftTs > 0L && now - lastGiftTs < intervalSec) {
                    sendPacket(out, 3936, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                save.put("travel_route_gift_last_ts", now);
                sendPacket(out, 3936, ProtoWire.resultOkSint(), seqId);
                advanceEntrustByType(out, save, 49, 0, 1); // EQT_TRAVEL_ROUTE_GIFT
            }
            case 3937 -> { // NK_SPEEDUP_TRAVEL_ROUTE_GIFT_REQ (TRAVEL_GIFT_SPEEDUP_COST=50 diamonds, limit=5/day)
                int limit = tables.commonInt("TRAVEL_GIFT_SPEED_TIMES_LIMIT", 5);
                int used = save.getCounterMap("daily_travel_gift_speedup_used", "count", 0);
                int cost = tables.commonInt("TRAVEL_GIFT_SPEEDUP_COST", 50);
                if (used >= limit || !consumeCosts(save, List.of(new GameTables.CostItem(2, 2, cost)))) {
                    sendPacket(out, 3938, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("daily_travel_gift_speedup_used", "count", used + 1);
                long speedSec = Math.max(60L, tables.commonInt("TRAVEL_GIFT_SPEEDUP_TIME", 3) * 3600L);
                long lastGiftTs = save.getLong("travel_route_gift_last_ts", now);
                save.put("travel_route_gift_last_ts", Math.max(0L, lastGiftTs - speedSec));
                sendPacket(out, 3938, ProtoWire.resultOkSint(), seqId);
            }

            // ---------- Alchemy Extended (4293..4300) & Random Plot (30201, 3111..3116) ----------
            case 4293 -> { // MATERIAL_PRODUCE_REQ (AlchemyConfig.bytes -> DropPackageConfig)
                int recipeId = f.getInt(4, 10001);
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
                GameTables.AlchemyRecipeCfg rcfg = tables.alchemyRecipes.get(recipeId);
                int supNeko = f.getInt(1, 0);
                if ((rcfg == null && !save.isFullTest()) || (supNeko >= 1000 && !isNekoOwned(save, supNeko))) {
                    sendPacket(out, 4294, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                long nekoUid = supNeko >= 1000 ? (long) supNeko * 1000L + 1L : save.getLong("master_nekomm", 1001001L);
                int hpCost = (rcfg != null && rcfg.hpReduce() > 0 ? rcfg.hpReduce() : 60) * times;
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
                sendPacket(out, 4294, rsp.toByteArray(), seqId);
            }
            case 4295 -> { // RECIPE_ALCHEMY_REQ (AlchemyConfig.bytes -> hpReduce + drops)
                int recipeId = f.getInt(1, 20001);
                int nekoId = f.getInt(2, 0);
                int times = Math.max(1, Math.min(20, f.getInt(3, 1)));
                GameTables.AlchemyRecipeCfg rcfg = tables.alchemyRecipes.get(recipeId);
                long nekoUid = nekoId >= 1000 ? (long) nekoId * 1000L + 1L : save.getLong("master_nekomm", 1001001L);
                int hpCost = (rcfg != null && rcfg.hpReduce() > 0 ? rcfg.hpReduce() : 200) * times;
                if (rcfg == null || (nekoId >= 1000 && !isNekoOwned(save, nekoId)) || !consumeNekoHp(save, nekoUid, hpCost, now)) {
                    sendPacket(out, 4296, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (rcfg.dropPkgId() > 0) {
                    for (int t = 0; t < times; t++) {
                        for (GameTables.CostItem d : tables.rollDropPackage(rcfg.dropPkgId())) {
                            grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                        }
                    }
                } else if (rcfg.outRt() > 0 && rcfg.outRc() > 0) {
                    int rt = rcfg.outRt() == 6 ? 3 : rcfg.outRt();
                    grantReward(save, rsp, 2, rt, rcfg.outRp(), rcfg.outRc() * times);
                }
                sendPacket(out, 4296, rsp.toByteArray(), seqId);
            }
            case 4297 -> { // RECIPE_RESEARCH_REQ
                int defaultCnt = defaultPropCount(save);
                List<int[]> mats = new ArrayList<>();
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
                        mats.add(new int[]{pid, cnt});
                    }
                }
                if (!enough || mats.isEmpty()) {
                    sendPacket(out, 4298, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                for (int[] m : mats) save.consumeProp(m[0], m[1], defaultCnt);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, 20001).writeInt(3, 1);
                int failDropPkg = tables.commonInt("ALCHEMY_RESEARCH_FAILURE_REWARD", 500043);
                for (GameTables.CostItem d : tables.rollDropPackage(failDropPkg)) {
                    grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                }
                rsp.writeInt(5, 1);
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
            case 4239 -> { // EXCHANGE_COUPON_CODE (explicit offline whitelist, no arbitrary diamond mint)
                String code = f.getString(1, "").trim().toUpperCase(Locale.ROOT);
                String ck = "coupon_" + code;
                boolean allowed = code.equals("LOCAL") || code.equals("MLXC2026") || code.equals("NEKO");
                if (!allowed || save.getCounterMap("redeemed_codes", ck, 0) > 0) {
                    sendPacket(out, 4240, ProtoWire.writer().writeInt(1, 1).writeString(2, code).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("redeemed_codes", ck, 1);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeString(2, code);
                grantReward(save, rsp, 3, 2, 2, 100);
                sendPacket(out, 4240, rsp.toByteArray(), seqId);
            }
            case 4241 -> sendPacket(out, 4242, ProtoWire.writer().writeInt(1, 0).writeInt(2, 0).writeInt(4, 0).writeInt(5, f.getInt(1, 0)).toByteArray(), seqId);
            case 55001 -> { // LOBBY_EXCHANGE_REDEEM_CODE (explicit offline whitelist, no arbitrary diamond mint)
                String code = f.getString(1, "").trim().toUpperCase(Locale.ROOT);
                String ck = "redeem_" + code;
                boolean allowed = code.equals("LOCAL") || code.equals("MLXC2026") || code.equals("NEKO");
                if (!allowed || save.getCounterMap("redeemed_codes", ck, 0) > 0) {
                    sendPacket(out, 55002, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("redeemed_codes", ck, 1);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                grantReward(save, rsp, 2, 2, 2, 100);
                sendPacket(out, 55002, rsp.toByteArray(), seqId);
            }
            case 60001 -> sendPacket(out, 60002, ProtoWire.resultOkSint(), seqId); // NK_ACTIVITY_INFO
            case 60003 -> { // NK_ACTIVITY_RECEIVE_REWARD (no arbitrary 500-coin mint without activity reward table)
                int actId = f.getInt(1, 0);
                int idx = f.getInt(2, 0);
                String ak = actId + "_" + idx;
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                if (save.getCounterMap("activity_claimed", ak, 0) == 0) {
                    save.setCounterMap("activity_claimed", ak, 1);
                }
                sendPacket(out, 60004, rsp.toByteArray(), seqId);
            }
            case 61001, 61005, 61007, 61009, 61013 -> sendPacket(out, cmdId + 1, ProtoWire.resultOkSint(), seqId); // MONTH_CARD / MALL
            case 61003 -> { // MONTH_CARD daily claim (MonthCard.bytes -> DropPackageConfig, no fake fallback for unknown cardId)
                int cardId = Math.max(1, f.getInt(1, 1));
                String dayKey = "mc_" + cardId + "_" + java.time.LocalDate.now();
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                Integer pkgId = tables.monthCardDailyDropPkg.get(cardId);
                if (pkgId != null && save.getCounterMap("one_shot_claimed", dayKey, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", dayKey, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
                sendPacket(out, 61004, rsp.toByteArray(), seqId);
            }

            // ---------- Extended Plots, Tutorials, Arena & Rankings ----------
            case 3107 -> sendPacket(out, 3108, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1001)).writeInt(3, f.getInt(2, 1)).writeInt(4, 0).writeInt(5, 20).toByteArray(), seqId); // NK_PLOT_FETCH
            case 3109 -> sendPacket(out, 3110, ProtoWire.writer().writeSint(1, 0).toByteArray(), seqId); // NK_PLOT_LOAD_SESSION
            case 3123 -> sendPacket(out, 3124, ProtoWire.resultOkSint(), seqId); // NK_TARGET_PLOT_FETCH_DATA
            case 3133 -> { // PLAYER_TUTORIAL_COMPLETED_REQ
                int tid = f.getInt(1, 0);
                if (tid > 0) save.addUniqueInt("tutorial_ids", tid);
                sendPacket(out, 3134, ProtoWire.resultOkInt(), seqId);
            }
            case 3137 -> { // PLAYER_TUTORIAL_SKIP_REQ
                save.put("tutorial_skip", 1L);
                save.put("new_create", false);
                sendPacket(out, 3138, ProtoWire.resultOkInt(), seqId);
            }
            case 3151, 3153, 3155, 3157 -> sendPacket(out, cmdId + 1, ProtoWire.resultOkInt(), seqId); // ARENA_INFO / REFRESH
            case 3401, 3405 -> sendPacket(out, cmdId + 1, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1)).writeInt(3, 0).writeInt(4, 0).writeInt(8, 1).toByteArray(), seqId); // RANK / WORLD_TOUR_RANK
            case 3403 -> sendPacket(out, 3404, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1)).writeInt(7, 1).toByteArray(), seqId); // DANCE_RANK
            case 3407 -> sendPacket(out, 3408, ProtoWire.writer().writeSint(1, 0).writeSint(2, 1).writeSint(3, 1).writeSint(4, 1).writeSint(5, 1).toByteArray(), seqId); // SEASON_SEGMENT

            // ---------- Fleet Activity (4301..4314) & Misc Economy / Photos / Color Eggs ----------
            case 4301 -> { // FLEET_ENERGY_CHARGE (commonConfig TICKET/DIAMOND/COIN_EXCHANGE_ENERGY_RATE, no free coin mint)
                int nid = f.getInt(1, 1001);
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
                ensureDailyReset(save);
                sendPacket(out, 3216, ProtoWire.resultOkInt(), seqId);
            }
            case 3217, 3219 -> sendPacket(out, cmdId + 1, ProtoWire.resultOkInt(), seqId); // ADD_PHOTO / UNLOCK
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
                    int unitPrice = tables.refinePropValues.getOrDefault(s[0], 10) * 10;
                    profit += (long) unitPrice * s[1];
                }
                if (profit > 0L) {
                    save.addAssetDelta(1, profit);
                    advanceEntrustByType(out, save, 12, 0, 1); // EQT_SACRIFICE_COIN
                }
                sendPacket(out, 3222, ProtoWire.writer().writeInt(1, 0).writeInt(2, profit).toByteArray(), seqId);
            }
            case 4021, 4023 -> { // COLOR_EGG_REWARD (ColorEggConfig.bytes, no fake 200 coin fallback for unknown eggId)
                int eggId = (int) f.getSint(1, 1);
                String ek = cmdId + "_" + eggId;
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeSint(2, eggId);
                GameTables.ColorEggCfg ecfg = tables.colorEggs.get(eggId);
                if (ecfg != null && save.getCounterMap("color_egg_claimed", ek, 0) == 0) {
                    save.setCounterMap("color_egg_claimed", ek, 1);
                    if (ecfg.coinReward() > 0) grantReward(save, rsp, 3, 1, 1, ecfg.coinReward());
                    if (ecfg.propId() > 0 && ecfg.propCount() > 0) grantReward(save, rsp, 3, 3, ecfg.propId(), ecfg.propCount());
                }
                sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
            }
            case 4101 -> sendPacket(out, 4102, ProtoWire.resultOkSint(), seqId); // NK_YARD_LOGS
            case 4209 -> { // NK_CREDITS_EXCHANGE_REQ (CreditReward.bytes: assetType=11 cost + buyLimit + DropPackageConfig)
                int cid = f.getInt(1, 1001);
                GameTables.CreditRewardCfg crcfg = tables.creditRewards.get(cid);
                String ck = "4209_" + cid;
                int bought = save.getCounterMap("credit_exchanged", ck, 0);
                if (crcfg == null || bought >= crcfg.buyLimit()
                        || (crcfg.cost() > 0 && !consumeCosts(save, List.of(new GameTables.CostItem(crcfg.assetType(), crcfg.assetType(), crcfg.cost()))))) {
                    sendPacket(out, 4210, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("credit_exchanged", ck, bought + 1);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (GameTables.CostItem d : tables.rollDropPackage(crcfg.dropPkgId())) {
                    grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                }
                sendPacket(out, 4210, rsp.toByteArray(), seqId);
            }
            case 4279, 4283, 4287 -> sendPacket(out, cmdId + 1, ProtoWire.resultOkInt(), seqId); // PLAYER_PHOTO_INFO / PHOTO_REFINE / NEKO_PRODUCE_PHOTO
            case 4289 -> { // GET_GIFT_BAG_REWARD (no arbitrary free coin mint for unconfigured offline IAP mall_id)
                sendPacket(out, 4290, ProtoWire.writer().writeInt(1, 0).toByteArray(), seqId);
            }
            case 4291 -> sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 0).writeInt(2, 1).writeInt(3, 0).toByteArray(), seqId); // NK_RETURN_VISIT_GIFT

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
        if (save.getIntList("unlocked_fashions", List.of()).contains(fid)) return true;
        List<Integer> nf = tables.nekoFashions.getOrDefault(nk, List.of());
        return !nf.isEmpty() && nf.get(0) == fid;
    }

    private int countOwnedFashionStars(LocalSave save) {
        LinkedHashSet<Integer> owned = new LinkedHashSet<>(save.getIntList("unlocked_fashions", List.of()));
        for (int nid : save.getUnlockedNekoTypeIds()) {
            List<Integer> nf = tables.nekoFashions.getOrDefault(nid, List.of());
            if (!nf.isEmpty()) owned.add(nf.get(0));
        }
        int total = 0;
        for (int fid : owned) {
            total += Math.max(1, save.getCounterMap("fashion_level", String.valueOf(fid), 1));
        }
        return total;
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
        if (rt == 1) { // AT_COIN
            save.addAssetDelta(1, rc);
        } else if (rt == 2) { // AT_DIAMOND
            save.addAssetDelta(2, rc);
        } else if (rt == 3 && rp > 0) { // RT_PROP
            int defaultPropCount = defaultPropCount(save);
            int cur = save.getPropCount(rp, defaultPropCount);
            save.setCounterMap("backpack", String.valueOf(rp), cur + rc);
        } else if (rt == 14 && rp > 0) { // RT_NEKO
            save.addUniqueInt("unlocked_nekos", rp);
        } else if (rt == 18 && rp > 0) { // RT_FASHION
            save.addUniqueInt("unlocked_fashions", rp);
        } else if (rt > 0 && rp > 0 && rt < 30) {
            save.addAssetDelta(rt, rc);
        }
    }

    private boolean consumeNekoHp(LocalSave save, long uid, int cost, long now) {
        if (cost <= 0) return true;
        int maxHp = tables.commonInt("NEKO_BORN_HP_LIMIT", 1000);
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_ADD", 5));
        String uk = String.valueOf(uid);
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
        int bornLimit = tables.commonInt("NEKO_BORN_HP_LIMIT", 1000);
        int hardMax = tables.commonInt("NEKO_HP_MAX_LIMIT", 5000);
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_ADD", 5));
        String uk = String.valueOf(uid);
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
        int cur = save.getCounterMap("neko_motivation", uk, maxMot);
        save.setCounterMap("neko_motivation", uk, Math.min(maxMot, cur + add));
    }

    private void consumeNekoMotivation(LocalSave save, long uid, int cost) {
        if (cost <= 0) return;
        int maxMot = tables.commonInt("NEKO_MOTIVATION_MAX_VALUE", 200);
        String uk = String.valueOf(uid);
        int cur = save.getCounterMap("neko_motivation", uk, maxMot);
        save.setCounterMap("neko_motivation", uk, Math.max(0, cur - cost));
    }

    private boolean consumePlayerHp(LocalSave save, int cost, long now) {
        if (cost <= 0) return true;
        int maxHp = tables.commonInt("PLAYER_BORN_HP_LIMIT", 2000);
        int circle = Math.max(1, tables.commonInt("PLAYER_HP_RECORER_UINT_CIRCLE_TIME", 200));
        int add = Math.max(1, tables.commonInt("PLAYER_HP_RECORER_UINT_CIRCLE_COUNT", 5));
        int curHp = save.getInt("player_hp", maxHp);
        long ts = save.getLong("player_hp_ts", 0L);
        if (curHp < maxHp && ts > 0L && now > ts) {
            long ticks = (now - ts) / circle;
            if (ticks > 0L) {
                curHp = (int) Math.min(maxHp, curHp + ticks * add);
                ts += ticks * circle;
            }
        }
        if (curHp < cost) return false;
        int nextHp = curHp - cost;
        save.put("player_hp", (long) nextHp);
        save.put("player_hp_ts", (curHp >= maxHp || ts <= 0L) ? now : ts);
        return true;
    }

    private void ensureDailyReset(LocalSave save) {
        String today = java.time.LocalDate.now().toString();
        String last = save.getString("last_daily_reset_date", "");
        if (today.equals(last)) return;
        save.put("last_daily_reset_date", today);
        if (!last.isBlank()) {
            int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
            save.put("days", (long) (curDays + 1));
            save.put("neko_touch_used", new LinkedHashMap<>());
            save.put("daily_quest_progress", new LinkedHashMap<>());
            save.put("daily_quest_rewarded", new LinkedHashMap<>());
            save.put("daily_random_event_used", new LinkedHashMap<>());
            save.put("daily_shop_event_used", new LinkedHashMap<>());
            save.put("daily_random_plot_used", new LinkedHashMap<>());
            save.put("daily_gift_used", new LinkedHashMap<>());
            save.put("daily_arena_dance_used", new LinkedHashMap<>());
            save.put("daily_snow_dance_used", new LinkedHashMap<>());
            save.put("daily_travel_gift_speedup_used", new LinkedHashMap<>());
            save.put("shop_bought", new LinkedHashMap<>());
            save.put("dance_class_refresh_count", 0L);
            save.put("work_refresh_left", (long) tables.commonInt("WORK_REFRESH_COUNT_MAX", 3));
            System.out.printf("[DAILY-RESET] Reset daily counters for date=%s (prev=%s)%n", today, last);
        }
    }

    private void settleFinishedTravels(LocalSave save, long now) {
        Map<String, Long> active = save.getCounterMapSnapshot("neko_travel_end");
        for (Map.Entry<String, Long> e : active.entrySet()) {
            long endT = e.getValue();
            if (endT > 0L && now >= endT) {
                try {
                    long uid = Long.parseLong(e.getKey());
                    save.removeCounterMapKey("neko_travel_end", e.getKey());
                    long rid = endT * 10000L + (Math.abs(uid / 1000L) % 10000L);
                    save.setLongCounterMap("pending_travel_rewards", String.valueOf(rid), uid);
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    private void advanceDailyQuestByType(LocalSave save, int dqType, int delta) {
        for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
            if (dq.type() != dqType) continue;
            String qk = String.valueOf(dq.id());
            int cur = save.getCounterMap("daily_quest_progress", qk, 0);
            if (cur < dq.targetValue()) {
                save.setCounterMap("daily_quest_progress", qk, Math.min(dq.targetValue(), cur + Math.max(1, delta)));
            }
        }
    }

    private GameTables.DanceTeacherCfg findDanceTeacher(int teacherId) {
        for (GameTables.DanceTeacherCfg t : tables.danceTeachers) {
            if (t.id() == teacherId) return t;
        }
        return null;
    }

    private ProtoWire.Writer buildDanceTeacherMsg(GameTables.DanceTeacherCfg t) {
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, t.id())
                .writeInt(2, t.level())
                .writeInt(3, t.studyTimeSec())
                .writeInt(4, t.assetType())
                .writeInt(5, t.assetValue());
        int cCount = Math.min(3, tables.allDanceCourseIds.size());
        for (int i = 0; i < cCount; i++) {
            int cid = tables.allDanceCourseIds.get((t.id() + i) % tables.allDanceCourseIds.size());
            w.writeMsg(6, ProtoWire.writer().writeInt(1, cid));
        }
        w.writeInt(7, t.teacherType());
        return w;
    }

    private void writeDanceTeachers(ProtoWire.Writer rsp, int fieldNum, int refreshSeed) {
        if (tables.danceTeachers.isEmpty()) return;
        int n = Math.min(3, tables.danceTeachers.size());
        for (int i = 0; i < n; i++) {
            GameTables.DanceTeacherCfg t = tables.danceTeachers.get((refreshSeed * 3 + i) % tables.danceTeachers.size());
            rsp.writeMsg(fieldNum, buildDanceTeacherMsg(t));
        }
    }

    private boolean hasUnfinishedEntrustType(LocalSave save, int eqType) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc != null && sc.type() == eqType) {
                int target = sc.param2() > 0 ? sc.param2() : 1;
                if (save.getEntrustSubProgress(subId) < target) return true;
            }
        }
        return false;
    }

    private void advanceEntrustByType(OutputStream out, LocalSave save, int eqType, int param1, int delta) throws IOException {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != eqType) continue;
            if (sc.param1() > 0 && param1 > 0 && sc.param1() != param1) continue;
            int target = sc.param2() > 0 ? sc.param2() : 1;
            int cur = save.getEntrustSubProgress(subId);
            if (cur < target) {
                int next = Math.min(target, cur + Math.max(1, delta));
                save.setEntrustSubProgress(subId, next);
                changed = true;
                System.out.printf("[ENTRUST] qid=%d sub=%d (type=%d) progress %d -> %d/%d%n",
                        qid, subId, eqType, cur, next, target);
            }
        }
        if (changed) {
            sendPacket(out, 1999, builders.buildPlayerDataSyncEntrust(save), 0);
        }
    }
}
