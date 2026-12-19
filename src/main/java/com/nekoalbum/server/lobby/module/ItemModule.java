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

/** 背包道具使用、碎片转换、兑换与资产转换协议。 */
public final class ItemModule extends LobbySupport implements LobbyModule {
    public ItemModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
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

            case 4289 -> { // GET_GIFT_BAG_REWARD (no arbitrary free coin mint for unconfigured offline IAP mall_id)
                sendPacket(out, 4290, ProtoWire.writer().writeInt(1, 0).toByteArray(), seqId);
            }

            case 3081 -> handleUseSpec(out, save, f, seqId); // NK_USE_SPEC_REQ (特产/碎片供奉)

            case 4259 -> handleTransformCommPiece(out, save, f, seqId); // TRANSFORM_COMM_PIECE_REQ (通用碎片转换)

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
                return false;
            }
        }
        return true;
    }

    private void restoreNekoMotivation(LocalSave save, long uid, int add) {
        if (add <= 0) return;
        int maxMot = tables.commonInt("NEKO_MOTIVATION_MAX_VALUE", 200);
        String uk = String.valueOf(uid);
        int cur = save.getCounterMap("neko_motivation", uk, save.defaultNekoMotivation());
        save.setCounterMap("neko_motivation", uk, Math.min(maxMot, cur + add));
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
}
