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

/** 猫窝、猫灵喂食/孵化、猫蛋仓库与猫蛋回收放生协议。 */
public final class CatModule extends LobbySupport implements LobbyModule {
    public CatModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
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

            case 4001 -> { // USE_CAT_REQ (put cat from depot into idle unlocked cattery slot)
                int cid = (int) f.getSint(1, 0);
                String ck = String.valueOf(cid);
                int depotCnt = cid > 0 ? save.getCounterMap("cat_repo", ck, 0) : 0;
                int idleSlot = -1;
                if (cid > 0 && depotCnt > 0 && tables.catBasics.containsKey(cid)) {
                    for (int i = 0; i < 4; i++) {
                        if (save.getCounterMap("cattery_state", String.valueOf(i), 0) == 0
                                && builders.isCatterySlotUnlocked(save, i)) {
                            idleSlot = i;
                            break;
                        }
                    }
                }
                if (idleSlot < 0) {
                    sendPacket(out, 4002, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                save.incrementCounterMap("cat_repo", ck, -1, 0);
                String sk = String.valueOf(idleSlot);
                clearCatterySlot(save, sk, 1, cid);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                        false, false, false, true), 0);
                sendPacket(out, 4002, ProtoWire.resultOkSint(), seqId);
            }

            case 4229 -> { // RECYCLE_CAT_REQ (store unhatched/hatching cat from cattery slot into cat depot)
                int siteId = f.getInt(1, 0);
                if (siteId < 0 || siteId >= 4) {
                    sendPacket(out, 4230, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                String ck = String.valueOf(siteId);
                int state = save.getCounterMap("cattery_state", ck, 0);
                int breed = save.getCatteryBreed(ck);
                boolean validCat = (state == 1 || state == 2) && breed > 0 && tables.catBasics.containsKey(breed);
                int cap = builders.catDepotCapacity(save, now);
                if (!validCat || builders.countCatDepotCats(save) >= cap) {
                    sendPacket(out, 4230, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.incrementCounterMap("cat_repo", String.valueOf(breed), 1, 0);
                clearCatterySlot(save, ck, 0, 0);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                        false, false, false, true), 0);
                sendPacket(out, 4230, ProtoWire.resultOkInt(), seqId);
            }

            case 3707 -> { // NK_ASK_SYN_CATTERY_DATA_REQ
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int cid = 0; cid < 4; cid++) {
                    rsp.writeBytes(2, builders.buildSavedCattery(save, cid, now));
                }
                sendPacket(out, 3708, rsp.toByteArray(), seqId);
            }

            case 4247 -> handleCompleteFeedProp(out, save, f, seqId); // COMPLETE_FEED_PROP_REQ

            case 4231 -> { // CAT_FREE_REQ (release one cat from cat depot)
                int catId = f.getInt(1, 0);
                String ck = String.valueOf(catId);
                int depotCnt = catId > 0 ? save.getCounterMap("cat_repo", ck, 0) : 0;
                if (catId <= 0 || depotCnt <= 0) {
                    sendPacket(out, 4232, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.incrementCounterMap("cat_repo", ck, -1, 0);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(),
                        Compat.listOf(), false, false, false, true), 0);
                sendPacket(out, 4232, ProtoWire.resultOkInt(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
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
        save.removeCounterMapKey("cattery_type", slot);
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
        if (state == 0 && !builders.isCatterySlotUnlocked(save, catteryId)) {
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
}
