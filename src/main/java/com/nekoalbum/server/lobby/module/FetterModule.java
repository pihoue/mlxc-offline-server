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

/** 羁绊/遗物系统协议。 */
public final class FetterModule extends LobbySupport implements LobbyModule {
    public FetterModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 62107 -> handleGetFetters(out, save, f, seqId); // NK_GET_FETTER_REQ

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

            default -> {
                return false;
            }
        }
        return true;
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
}
