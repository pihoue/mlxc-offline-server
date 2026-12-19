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

/** 扭蛋机与孵化抽卡协议。 */
public final class GachaModule extends LobbySupport implements LobbyModule {
    public GachaModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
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
                            int[] rw = resolveNekoReward(save, d.type(), d.param(), d.count());
                            grantReward(save, gr, 3, rw[0], rw[1], rw[2]);
                            recordLotteryEntry(save, gashRecType, smallPity ? 1 : 0, rw[0], rw[1], rw[2], now);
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
                if (times == 10) {
                    // 十连卡池的 tenAwardGroup / tenBigFloorGroup 本身就是一个含 10 个生成组的整包
                    // （1 个高阶池 + 9 个常规池），必须整包展开而不是逐次只取第一条掉落。
                    boolean triggerBigFloor = false;
                    for (int i = 1; i <= times; i++) {
                        int p = pity + i;
                        if (p >= hardPity || (p >= softPity && ThreadLocalRandom.current().nextInt(100) < 15)) {
                            triggerBigFloor = true;
                            break;
                        }
                    }
                    pity += times;
                    int curDrop = dropGroup;
                    if (triggerBigFloor && hcfg != null) {
                        if (firstBigFloor == 0) {
                            curDrop = hcfg.firstTenBigFloorGroup();
                            firstBigFloor = 1;
                            save.setCounterMap("hatch_first_big_floor", pk, 1);
                        } else {
                            curDrop = hcfg.tenBigFloorGroup();
                        }
                        if (curDrop <= 0) curDrop = dropGroup;
                    }
                    List<int[]> rewards = new ArrayList<>();
                    for (GameTables.CostItem d : tables.rollDropPackage(curDrop)) {
                        int[] rw = resolveHatchLotteryDrop(d, triggerBigFloor);
                        if (rw != null) rewards.add(rw);
                    }
                    while (rewards.size() < times) {
                        rewards.add(rollHatchLotterySingle(dropGroup, triggerBigFloor));
                    }
                    boolean gotNeko = false;
                    for (int[] rw : rewards) {
                        if (rw[0] == 14) gotNeko = true;
                        int[] actual = resolveNekoReward(save, rw[0], rw[1], rw[2]);
                        grantReward(save, rsp, 2, actual[0], actual[1], actual[2]);
                        recordLotteryEntry(save, hatchRecType, triggerBigFloor ? 1 : 0, actual[0], actual[1], actual[2], now);
                    }
                    if (gotNeko) pity = 0;
                } else {
                    for (int i = 0; i < times; i++) {
                        pity++;
                        boolean triggerBigFloor = pity >= hardPity || (pity >= softPity && ThreadLocalRandom.current().nextInt(100) < 15);
                        int curDrop = dropGroup;
                        if (triggerBigFloor && hcfg != null) {
                            if (firstBigFloor == 0) {
                                curDrop = hcfg.firstSingleBigFloorGroup();
                                firstBigFloor = 1;
                                save.setCounterMap("hatch_first_big_floor", pk, 1);
                            } else {
                                curDrop = hcfg.singleBigFloorGroup();
                            }
                            if (curDrop <= 0) curDrop = dropGroup;
                        }
                        int[] rw = rollHatchLotterySingle(curDrop, triggerBigFloor);
                        if (rw[0] == 14) pity = 0;
                        int[] actual = resolveNekoReward(save, rw[0], rw[1], rw[2]);
                        grantReward(save, rsp, 2, actual[0], actual[1], actual[2]);
                        recordLotteryEntry(save, hatchRecType, triggerBigFloor ? 1 : 0, actual[0], actual[1], actual[2], now);
                    }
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

            case 4251 -> handleLotteryRecord(out, save, f, seqId); // LOTTERY_RECORD_REQ

            default -> {
                return false;
            }
        }
        return true;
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

    private int[] resolveHatchLotteryDrop(GameTables.CostItem d, boolean floorGuaranteed) {
        if (d == null || d.type() <= 0 || d.count() <= 0) return null;
        if (d.type() == 4) {
            GameTables.CatBasicCfg ccfg = tables.catBasics.get(d.param());
            if (ccfg != null && ccfg.jackpotId() > 0) {
                return rollJackpotReward(ccfg.jackpotId());
            }
            return new int[]{14, d.param(), d.count()};
        }
        return new int[]{d.type(), d.param(), d.count()};
    }

    private int[] rollHatchLotterySingle(int dropGroup, boolean floorGuaranteed) {
        List<GameTables.CostItem> drops = tables.rollDropPackage(dropGroup);
        for (GameTables.CostItem d : drops) {
            int[] rw = resolveHatchLotteryDrop(d, floorGuaranteed);
            if (rw != null) return rw;
        }
        if (floorGuaranteed && !tables.playableNekoTypeIds.isEmpty()) {
            int nid = tables.playableNekoTypeIds.get(ThreadLocalRandom.current().nextInt(tables.playableNekoTypeIds.size()));
            return new int[]{14, nid, 1};
        }
        return rollJackpotReward(floorGuaranteed ? 201 : 101);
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
}
