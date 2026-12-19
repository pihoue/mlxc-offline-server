package com.nekoalbum.server.lobby.module;

import com.nekoalbum.server.*;
import com.nekoalbum.server.lobby.LobbyModule;
import com.nekoalbum.server.lobby.LobbySupport;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;

/** 登录、角色创建、功能解锁与教程标记协议。 */
public final class LoginModule extends LobbySupport implements LobbyModule {
    public LoginModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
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

            default -> {
                return false;
            }
        }
        return true;
    }
}
