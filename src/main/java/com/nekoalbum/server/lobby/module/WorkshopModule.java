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

/** 炼金工坊、秘密花园与料理工坊协议。 */
public final class WorkshopModule extends LobbySupport implements LobbyModule {
    public WorkshopModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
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

            case 4283 -> handlePhotoAlchemy(out, save, f, now, seqId); // PHOTO_REFINE_REQ

            case 4287 -> handleFetchPhotoAlchemyInfo(out, save, f, seqId); // NEKO_PRODUCE_PHOTO_REQ

            default -> {
                return false;
            }
        }
        return true;
    }

    private void consumeNekoMotivation(LocalSave save, long uid, int cost) {
        if (cost <= 0) return;
        String uk = String.valueOf(uid);
        int cur = save.getCounterMap("neko_motivation", uk, save.defaultNekoMotivation());
        save.setCounterMap("neko_motivation", uk, Math.max(0, cur - cost));
    }

    private GameTables.AlchemyRecipeCfg findAlchemyRecipe(int idOrFormulaId) {
        GameTables.AlchemyRecipeCfg cfg = tables.alchemyRecipes.get(idOrFormulaId);
        if (cfg != null) return cfg;
        return tables.alchemyByFormulaId.get(idOrFormulaId);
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
}
