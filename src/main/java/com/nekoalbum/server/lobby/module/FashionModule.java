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

/** 时装穿戴、升级、形态与展示场景协议。 */
public final class FashionModule extends LobbySupport implements LobbyModule {
    public FashionModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3181 -> { // NK_QUERY_FASHION_REQ
                int scene = f.getInt(1, 1), nk = f.getInt(2, save.getLeadNekoTypeId());
                sendPacket(out, 3182, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }

            case 3183 -> { // NK_FASHION_WEAR_REQ (require ownership for fresh_new)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), fid = f.getInt(2, 0), scene = f.getInt(3, 1);
                if (fid > 0 && !isFashionOwned(save, nk, fid)) {
                    sendPacket(out, 3184, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> cur = new ArrayList<>(save.getWearingFashions(nk, scene));
                if (fid > 0 && !cur.contains(fid)) cur.add(fid);
                save.setWearingFashions(nk, scene, cur);
                syncWornFashionEntrusts(out, save, nk);
                sendPacket(out, 3184, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }

            case 3185 -> { // NK_FASHION_TAKE_OFF_REQ
                int nk = f.getInt(1, save.getLeadNekoTypeId()), fid = f.getInt(2, 0), scene = f.getInt(3, 1);
                List<Integer> cur = new ArrayList<>(save.getWearingFashions(nk, scene));
                cur.removeIf(x -> x == fid);
                save.setWearingFashions(nk, scene, cur);
                sendPacket(out, 3186, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }

            case 3187 -> { // NK_QUERY_WEARING_FASHION_REQ
                int scene = f.getInt(1, 1), nk = f.getInt(2, save.getLeadNekoTypeId());
                sendPacket(out, 3188, builders.buildFashionListRsp(save, nk, scene, true), seqId);
            }

            case 3189 -> { // NK_FASHION_TAKE_OFF_ALL_REQ
                int nk = f.getInt(1, save.getLeadNekoTypeId()), scene = f.getInt(2, 1);
                save.setWearingFashions(nk, scene, Compat.listOf());
                sendPacket(out, 3190, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }

            case 3239 -> { // NK_FASHION_SUGGEST_WEAR_REQ (filter to owned fashions)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), scene = f.getInt(3, 1);
                List<Integer> filtered = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nk, fid)) filtered.add(fid);
                }
                save.setWearingFashions(nk, scene, filtered);
                syncWornFashionEntrusts(out, save, nk);
                sendPacket(out, 3240, builders.buildFashionListRsp(save, nk, scene, false), seqId);
            }

            case 4215 -> { // NK_SUIT_UP_REQ (require catgirl & fashion ownership for fresh_new)
                int nkId = f.getInt(3, save.getLeadNekoTypeId());
                if (!isNekoOwned(save, nkId)) {
                    sendPacket(out, 4216, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> filtered = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nkId, fid)) filtered.add(fid);
                }
                if (!filtered.isEmpty()) save.setWearingFashions(nkId, 1, filtered);
                syncWornFashionEntrusts(out, save, nkId);
                sendPacket(out, 4216, ProtoWire.resultOkInt(), seqId);
            }

            case 3195 -> { // NK_FASHION_UPGRADE (require fashion ownership, support use_comm_piece)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), fid = f.getInt(2, 0);
                boolean useCommPiece = f.getInt(4, 0) > 0;
                int defaultLv = save.isFullTest() ? 5 : 1;
                int curLv = save.getCounterMap("fashion_level", String.valueOf(fid), defaultLv);
                if (!isFashionOwned(save, nk, fid) || curLv >= 5) {
                    sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, fid).writeInt(4, curLv).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                List<GameTables.CostItem> costs = tables.fashionUpgradeCosts.get(fid + "_" + curLv);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeFashionUpgradeCosts(save, nk, costs, useCommPiece))) {
                    sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, fid).writeInt(4, curLv).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                int nextLv = save.incrementCounterMap("fashion_level", String.valueOf(fid), 1, defaultLv);
                boolean eChg = updateEntrustProgress(save, 11, fid, 1); // EQT_FASHION_UPGRADE
                eChg |= setEntrustProgress(save, 48, fid, nextLv);      // EQT_FASHION_STAR
                if (tables.nekoFormsByFashionId.containsKey(fid) || fid >= 129900000) {
                    eChg |= setEntrustProgress(save, 15, fid, nextLv);  // EQT_FORM_UPGRADE
                }
                eChg |= updateFashionWearEntrusts(save, nk, save.getWearingFashions(nk, 1)); // EQT 52 distance update
                boolean dqChg = advanceDailyQuestByType(save, 20, 1); // DQT_UPDATE_FASHION
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (eChg || dqChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                sendPacket(out, 3196, ProtoWire.writer().writeInt(1, 0).writeInt(2, nk).writeInt(3, fid).writeInt(4, nextLv).writeInt(5, 0).toByteArray(), seqId);
                sendPacket(out, 50110, ProtoWire.writer().writeInt(2, builders.countOwnedFashionStars(save)).toByteArray(), 0);
            }

            case 3197 -> { // NK_FASHION_STAR_REWARD (NekoFashionStarRewardConfig + FashionHandbookConfig)
                int nk = f.getInt(1, save.getLeadNekoTypeId());
                List<Integer> levels = f.getIntList(2);
                List<Integer> handbooks = f.getIntList(4);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, nk);
                List<Integer> claimedStarLvs = new ArrayList<>();
                List<Integer> claimedHbIds = new ArrayList<>();
                int nekoStars = save.isFullTest() ? Integer.MAX_VALUE : builders.countNekoOwnedFashionStars(save, nk);
                int worshipReduce = Math.max(0, builders.sumOwnedTreasureEffect(save, 45, nk, -1)); // TET_WORSHIP_COND = 45
                for (int lv : levels) {
                    String sk = nk + "_" + lv;
                    if (save.getCounterMap("fashion_star_reward_claimed", sk, 0) == 0) {
                        GameTables.NekoFashionStarRewardCfg scfg = tables.fashionStarRewards.get(sk);
                        int reqStars = scfg != null ? Math.max(0, scfg.needStar() - worshipReduce) : 0;
                        if (scfg != null && nekoStars < reqStars) continue;
                        save.setCounterMap("fashion_star_reward_claimed", sk, 1);
                        claimedStarLvs.add(lv);
                        rsp.writeInt(3, lv);
                        if (scfg != null) {
                            if (scfg.strength() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 1).writeInt(2, scfg.strength()));
                            if (scfg.rhythm() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 2).writeInt(2, scfg.rhythm()));
                            if (scfg.performance() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 3).writeInt(2, scfg.performance()));
                            if (scfg.harmony() > 0) rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 4).writeInt(2, scfg.harmony()));
                        }
                    }
                }
                for (int hb : handbooks) {
                    String hk = String.valueOf(hb);
                    if (save.getCounterMap("fashion_handbook_claimed", hk, 0) == 0) {
                        GameTables.FashionHandbookCfg hcfg = tables.fashionHandbooks.get(hb);
                        save.setCounterMap("fashion_handbook_claimed", hk, 1);
                        claimedHbIds.add(hb);
                        rsp.writeInt(5, hb);
                        if (hcfg != null) {
                            if (hcfg.rewardType() == 2 && hcfg.rewardParam() > 0) {
                                for (GameTables.CostItem d : tables.rollDropPackage(hcfg.rewardParam())) {
                                    grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                                }
                            } else if (hcfg.rewardType() == 1 && hcfg.rewardParam() > 0) {
                                rsp.writeMsg(6, ProtoWire.writer().writeInt(1, 1).writeInt(2, hcfg.rewardParam()));
                            }
                        }
                    }
                }
                boolean eChg = applyFashionStarHandbookEntrusts(save, nk, claimedStarLvs, claimedHbIds);
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (eChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            true, false, eChg), 0);
                }
                sendPacket(out, 3198, rsp.toByteArray(), seqId);
            }

            case 3199 -> { // NK_FORM_QUALITY_UPGRADE (nk_form_quality_upgrade_req: neko_id=1, form_fashion_id=2)
                int nkId = f.getInt(1, save.getLeadNekoTypeId());
                int formId = f.getInt(2, 0);
                if (formId <= 0 && nkId >= 1000000) {
                    formId = nkId;
                    nkId = save.getLeadNekoTypeId();
                }
                int curQ = save.getCounterMap("neko_form_quality", String.valueOf(formId), save.isFullTest() ? 3 : 1);
                if (formId <= 0 || curQ >= 3) {
                    sendPacket(out, 3200, ProtoWire.writer().writeSint(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                List<GameTables.CostItem> costs = tables.formQualityCosts.get(formId + "_" + curQ);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                    sendPacket(out, 3200, ProtoWire.writer().writeSint(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                int nextQ = save.incrementCounterMap("neko_form_quality", String.valueOf(formId), 1, curQ);
                boolean eChg = setEntrustProgress(save, 15, formId, nextQ); // EQT_FORM_QUALITY
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (eChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkId), Compat.listOf(),
                            false, false, eChg), 0);
                }
                sendPacket(out, 3200, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeInt(2, nkId)
                        .writeMsg(3, ProtoWire.writer().writeInt(1, formId).writeInt(2, nextQ))
                        .toByteArray(), seqId);
            }

            case 3921 -> { // NK_WORSHIP_FASHION_STARTS_REWARDS_REQ (CatGodRewardconfig.bytes + needStars check)
                List<Integer> rids = f.getIntList(1);
                int ownedStars = save.isFullTest() ? Integer.MAX_VALUE : builders.countOwnedFashionStars(save);
                SyncSnapshot snap = snapshotSyncState(save);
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
                boolean eChg = updateEntrustProgress(save, 24, 0, 1); // EQT_WORSHIP_FASHION_STARS
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3922, rsp.toByteArray(), seqId);
            }

            case 4253 -> { // VISION_FASHION_CHANGE_REQ
                int nkId = f.getInt(1, save.getLeadNekoTypeId());
                if (!isNekoOwned(save, nkId)) {
                    sendPacket(out, 4254, ProtoWire.writer().writeInt(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                List<Long> vis = new ArrayList<>();
                for (int fid : f.getIntList(2)) {
                    if (isFashionOwned(save, nkId, fid)) vis.add((long) fid);
                }
                save.put("visual_fashions_" + nkId, vis);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(nkId),
                        Compat.listOf(), false, false, false), 0);
                sendPacket(out, 4254, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkId).toByteArray(), seqId);
            }

            case 4255 -> { // SET_USE_VISION_SCENE_REQ (UVS_PVE=1, UVS_WORLD=2, UVS_ARENA=3, UVS_ROOM=4)
                int nkId = f.getInt(1, 0);
                int scene = f.getInt(2, 0);
                int opType = f.getInt(3, 0);
                if (scene == 4) {
                    if (nkId <= 0) nkId = save.getLeadNekoTypeId();
                    if (isNekoOwned(save, nkId)) {
                        save.setCounterMap("visual_use_scene", String.valueOf(nkId), opType > 0 ? 1 : 0);
                        sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(nkId),
                                Compat.listOf(), false, false, false), 0);
                    }
                } else if (scene > 0) {
                    if (opType > 0) save.addUniqueInt("use_vision_scene", scene);
                    else save.removeInt("use_vision_scene", scene);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(),
                            Compat.listOf(), false, false, false, false, false, false, false,
                            false, false, false, false, false, false, false,
                            false, false, false, true), 0);
                }
                sendPacket(out, 4256, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkId).toByteArray(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
    }

    private boolean consumeFashionUpgradeCosts(LocalSave save, List<GameTables.CostItem> costs, boolean useCommPiece) {
        return consumeFashionUpgradeCosts(save, -1, costs, useCommPiece);
    }

    private boolean consumeFashionUpgradeCosts(LocalSave save, int nekoId, List<GameTables.CostItem> costs, boolean useCommPiece) {
        if (costs == null || costs.isEmpty()) return true;
        int fragReduce = nekoId > 0 ? builders.computeFashionUpgradeFragReduce(save, nekoId)
                : builders.computeFashionUpgradeFragReduce(save, -1);
        List<GameTables.CostItem> effCosts = new ArrayList<>(costs.size());
        for (GameTables.CostItem c : costs) {
            int cnt = c.count();
            if (cnt > 0 && c.type() == 3 && fragReduce > 0) {
                GameTables.PropCfg pc = tables.propConfigs.get(c.param());
                if (pc != null && pc.propType() == 17) { // IT_FASHION_FRAG = 17, TET_FASHION_UPDATE_CHIP = 12
                    cnt = Math.max(0, cnt - fragReduce);
                }
            }
            if (cnt > 0) effCosts.add(new GameTables.CostItem(c.type(), c.param(), cnt));
        }
        if (effCosts.isEmpty() || consumeCosts(save, effCosts)) return true;
        if (!useCommPiece) return false;
        int defaultCnt = defaultPropCount(save);
        List<int[]> propPlan = new ArrayList<>(); // {propId, cnt}
        Map<Integer, Long> assetPlan = new LinkedHashMap<>();
        Map<Integer, Integer> tempProps = new LinkedHashMap<>();
        for (GameTables.CostItem c : effCosts) {
            if (c.count() <= 0) continue;
            if (c.type() != 3) {
                assetPlan.merge(c.type(), (long) c.count(), Long::sum);
                continue;
            }
            int avail = tempProps.computeIfAbsent(c.param(), pid -> save.getPropCount(pid, defaultCnt));
            if (avail >= c.count()) {
                tempProps.put(c.param(), avail - c.count());
                propPlan.add(new int[]{c.param(), c.count()});
            } else {
                GameTables.CommFashionPieceCfg cfp = tables.commFashionPieces.get(c.param());
                if (cfp == null || cfp.commPropId() <= 0) return false;
                if (avail > 0) {
                    tempProps.put(c.param(), 0);
                    propPlan.add(new int[]{c.param(), avail});
                }
                int missing = c.count() - Math.max(0, avail);
                int needComm = ((missing + Math.max(1, cfp.incrCnt()) - 1) / Math.max(1, cfp.incrCnt())) * Math.max(1, cfp.reduceCnt());
                int availComm = tempProps.computeIfAbsent(cfp.commPropId(), cid -> save.getPropCount(cid, defaultCnt));
                if (availComm < needComm) return false;
                tempProps.put(cfp.commPropId(), availComm - needComm);
                propPlan.add(new int[]{cfp.commPropId(), needComm});
            }
        }
        for (Map.Entry<Integer, Long> ae : assetPlan.entrySet()) {
            if (save.getAsset(ae.getKey()) < ae.getValue()) return false;
        }
        for (Map.Entry<Integer, Long> ae : assetPlan.entrySet()) {
            save.addAssetDelta(ae.getKey(), -ae.getValue());
        }
        for (int[] p : propPlan) {
            save.consumeProp(p[0], p[1], defaultCnt);
        }
        return true;
    }

    private void syncWornFashionEntrusts(OutputStream out, LocalSave save, int nk) throws IOException {
        List<Integer> worn = save.getWearingFashions(nk, 1);
        if (updateFashionWearEntrusts(save, nk, worn)) {
            sendPacket(out, 1999, builders.buildPlayerDataSyncEntrust(save), 0);
        }
    }

    private boolean updateFashionWearEntrusts(LocalSave save, int nk, List<Integer> worn) {
        int dist = computeWornTravelDistance(save, worn);
        int prevBest = save.getCounterMap("neko_travel_max_dist", String.valueOf(nk), 0);
        if (dist > prevBest) save.setCounterMap("neko_travel_max_dist", String.valueOf(nk), dist);
        List<Integer> dirs = computeWornDirections(worn);
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            if (sc.type() == 25) {
                if ((sc.param1() <= 0 || sc.param1() == nk) && (sc.param2() <= 0 || worn.contains(sc.param2()))) {
                    if (save.getEntrustSubProgress(subId) < 1) {
                        save.setEntrustSubProgress(subId, 1);
                        changed = true;
                    }
                }
            } else if (sc.type() == 51) {
                if ((sc.param1() <= 0 || sc.param1() == nk) && dirs.contains(sc.param2())) {
                    if (save.getEntrustSubProgress(subId) < 1) {
                        save.setEntrustSubProgress(subId, 1);
                        changed = true;
                    }
                }
            } else if (sc.type() == 52) {
                if (sc.param1() <= 0 || sc.param1() == nk) {
                    int target = PayloadBuilders.subQuestTarget(sc);
                    int val = Math.min(target, Math.max(dist, save.getCounterMap("neko_travel_max_dist", String.valueOf(nk), 0)));
                    if (val > save.getEntrustSubProgress(subId)) {
                        save.setEntrustSubProgress(subId, val);
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private boolean applyFashionStarHandbookEntrusts(LocalSave save, int nk, List<Integer> starLvs, List<Integer> hbIds) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            if (sc.type() == 60) {
                if (sc.param1() <= 0 || sc.param1() == nk) {
                    int target = PayloadBuilders.subQuestTarget(sc);
                    for (int lv : starLvs) {
                        if (matchesFashionStarReward(nk, lv, sc.param1(), sc.param2())
                                && save.getEntrustSubProgress(subId) < target) {
                            save.setEntrustSubProgress(subId, target);
                            changed = true;
                        }
                    }
                }
            } else if (sc.type() == 61) {
                if (sc.param1() <= 0 && (!starLvs.isEmpty() || !hbIds.isEmpty())) {
                    if (save.getEntrustSubProgress(subId) < 1) {
                        save.setEntrustSubProgress(subId, 1);
                        changed = true;
                    }
                } else if (sc.param1() == nk) {
                    for (int hid : hbIds) {
                        if (matchesHandbookSuit(hid, sc.param1(), sc.param2())
                                && save.getEntrustSubProgress(subId) < 1) {
                            save.setEntrustSubProgress(subId, 1);
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }
}
