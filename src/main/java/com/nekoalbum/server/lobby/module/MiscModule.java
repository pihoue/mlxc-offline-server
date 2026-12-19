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

/** 零散系统：KV、订阅、反馈、能量与图鉴红点等协议。 */
public final class MiscModule extends LobbySupport implements LobbyModule {
    public MiscModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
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

            case 3021 -> sendPacket(out, 3022, ProtoWire.writer().writeInt(1, f.getLong(1, 0)).writeSint(2, f.getSint(2, 1)).writeInt(3, 0).toByteArray(), seqId); // NK_SUBSCRIBE_RSP

            case 4401 -> sendPacket(out, 4402, ProtoWire.resultOkInt(), seqId); // NK_QUICK_UNSUBSCRIBE

            case 3097 -> handleHearsayInfo(out, save, seqId); // NK_ASK_HEARSAY_INFO_REQ (HearSayConfig.bytes)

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

            case 4101 -> sendPacket(out, 4102, ProtoWire.writer().writeSint(1, 0).writeMsg(2, ProtoWire.writer()).toByteArray(), seqId); // NK_YARD_LOGS

            case 4279 -> sendPacket(out, 4280, ProtoWire.resultOkInt(), seqId); // PLAYER_PHOTO_INFO

            case 3231 -> sendPacket(out, 3232, ProtoWire.resultOkSint(), seqId); // NK_ASK_REFRESH_DAY_TASK_POST_PROCESS_REQ

            case 3551 -> { // NK_VISIT_LAUNDEY_REQ
                sendPacket(out, 3552, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 6, 0, 1); // EQT_VISIT_LAUNDRY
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

            default -> {
                return false;
            }
        }
        return true;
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
}
