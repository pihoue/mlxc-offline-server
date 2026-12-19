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

/** 秘宝激活、升级与 VIP 秘宝协议。 */
public final class TreasureModule extends LobbySupport implements LobbyModule {
    public TreasureModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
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
                boolean alreadyActive = tid > 0 && save.getCounterMap("treasure_active", String.valueOf(tid), 0) > 0;
                if (!save.isFullTest() && (tid <= 0 || !tables.allTreasureIds.contains(tid))) {
                    sendPacket(out, 62004, ProtoWire.writer().writeSint(1, tid).writeSint(2, 1).toByteArray(), seqId);
                    break;
                }
                if (!save.isFullTest() && !alreadyActive && !isTreasureOwned(save, tid)) {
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

            default -> {
                return false;
            }
        }
        return true;
    }

    private boolean isTreasureOwned(LocalSave save, int tid) {
        if (tid <= 0) return false;
        if (save.isFullTest()) return true;
        if (save.getUnlockedTreasureIds().contains(tid)) return true;
        if (save.getCounterMap("treasure_active", String.valueOf(tid), 0) > 0) return true;
        GameTables.PropCfg pc = tables.propConfigs.get(tid);
        return pc != null && pc.propType() == 30
                && save.getCounterMap("backpack", String.valueOf(tid), 0) > 0;
    }
}
