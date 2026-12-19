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

/** 运营活动、活动抽奖与舰队活动协议。 */
public final class ActivityModule extends LobbySupport implements LobbyModule {
    public ActivityModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 4333 -> sendPacket(out, 4334, ProtoWire.resultOkInt(), seqId);

            case 60005 -> { // NK_ACTIVITY_PULL_VERSION_REQ (ver="0" matches bundled ActivityVersion.txt)
                String key = f.getString(1, "");
                sendPacket(out, 60006, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).writeString(3, key).writeString(4, "").toByteArray(), seqId);
            }

            case 60007 -> sendPacket(out, 60008, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).toByteArray(), seqId);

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

            case 3819 -> handleSpecialEvent(out, save, f, now, seqId); // NK_SPECIAL_EVENT_REQ (特殊事件)

            default -> {
                return false;
            }
        }
        return true;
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
}
