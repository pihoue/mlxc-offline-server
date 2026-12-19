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

/** 委托任务、每日任务、签到与任务组奖励协议。 */
public final class QuestModule extends LobbySupport implements LobbyModule {
    public QuestModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3503 -> { // NK_QUEST_ENTRUST_RECEIVE_REWARD_REQ (prevent duplicate claim + verify table & subtasks for fresh_new)
                int qid = f.getInt(1, save.getEntrustQuestId());
                if (qid <= 0) qid = save.getEntrustQuestId();
                if (save.getIntList("entrust_finished_quests", Compat.listOf()).contains(qid)) {
                    sendPacket(out, 3504, ProtoWire.writer().writeSint(1, 1).writeInt(2, qid).toByteArray(), seqId);
                    break;
                }
                GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
                if (cfg == null && !save.isFullTest()) {
                    sendPacket(out, 3504, ProtoWire.writer().writeSint(1, 1).writeInt(2, qid).toByteArray(), seqId);
                    break;
                }
                if (!save.isFullTest() && cfg != null && !cfg.subTaskIds().isEmpty()) {
                    boolean allDone = true;
                    for (int subId : cfg.subTaskIds()) {
                        GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
                        int target = PayloadBuilders.subQuestTarget(sc);
                        if (save.getEntrustSubProgress(subId) < target) {
                            allDone = false;
                            break;
                        }
                    }
                    if (!allDone) {
                        sendPacket(out, 3504, ProtoWire.writer().writeSint(1, 1).writeInt(2, qid).toByteArray(), seqId);
                        break;
                    }
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                Set<Integer> nekosBefore = new LinkedHashSet<>(save.getUnlockedNekoTypeIds());
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, qid);
                if (cfg != null) {
                    grantEntrustReward(save, rsp, cfg.rt1(), cfg.rp1(), cfg.rc1());
                    grantEntrustReward(save, rsp, cfg.rt2(), cfg.rp2(), cfg.rc2());
                    grantEntrustReward(save, rsp, cfg.rt3(), cfg.rp3(), cfg.rc3());
                }
                sendPacket(out, 3504, rsp.toByteArray(), seqId);
                List<Integer> newlyUnlocked = save.advanceEntrustQuest(qid);
                checkAndQueueTravelTutorialRewards(save, 0, qid, now);
                ensureTutorialTravelBaseline(save, now);
                syncCurrentEntrustProgress(save);
                System.out.printf("[TCP-LOBBY] SEND cmd=3504 (NK_QUEST_ENTRUST_RECEIVE_REWARD_RSP) qid=%d -> next=%d newlyUnlocked=%s%n",
                        qid, save.getEntrustQuestId(), newlyUnlocked);
                if (!newlyUnlocked.isEmpty()) {
                    ProtoWire.Writer uw = ProtoWire.writer();
                    for (int fid : newlyUnlocked) uw.writeSint(1, fid);
                    byte[] ubytes = uw.toByteArray();
                    sendPacket(out, 50010, ubytes, 0);
                    sendPacket(out, 50108, ubytes, 0);
                }
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                List<Integer> changedNekos = mergeChangedNekos(save, nekosBefore, fashBefore);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                        true, true, true, false, false, false), 0);
            }

            case 3135 -> { // PLAYER_SIGN_IN_REQ (gate by real login days & 1..7 range)
                int day = Math.max(1, f.getInt(1, 1));
                int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
                if (day > 7 || (!save.isFullTest() && day > curDays)) {
                    sendPacket(out, 3136, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (!save.getIntList("sign_in_days", Compat.listOf()).contains(day)) {
                    save.addUniqueInt("sign_in_days", day);
                    GameTables.SevenDayRewardCfg cfg = tables.sevenDayRewards.get(day);
                    if (cfg != null) {
                        for (GameTables.CostItem rw : cfg.rewards()) {
                            grantReward(save, rsp, 2, rw.type(), rw.param(), rw.count());
                        }
                    }
                    incrementFormDailySignIfOwned(save);
                }
                boolean eChg = updateEntrustProgress(save, 20, day, 1); // EQT_SIGN_IN
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3136, rsp.toByteArray(), seqId);
            }

            case 3139 -> { // NK_CUMULATIVE_SIGN_IN_REQ (gate by real login days & 1..7 range)
                int day = Math.max(1, f.getInt(1, 1));
                int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
                if (day > 7 || (!save.isFullTest() && day > curDays)) {
                    sendPacket(out, 3140, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (!save.getIntList("cumulative_sign_in_days", Compat.listOf()).contains(day)) {
                    save.addUniqueInt("cumulative_sign_in_days", day);
                    GameTables.SevenDayRewardCfg cfg = tables.sevenDayRewards.get(day);
                    if (cfg != null) {
                        for (GameTables.CostItem rw : cfg.rewards()) {
                            grantReward(save, rsp, 2, rw.type(), rw.param(), rw.count());
                        }
                    }
                }
                boolean eChg = updateEntrustProgress(save, 20, day, 1); // EQT_SIGN_IN
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3140, rsp.toByteArray(), seqId);
            }

            case 4243 -> { // RECEIVE_SIGN_FORM_REWARD_REQ (FormEffectConfig + FormEffect + DropPackageConfig)
                GameTables.FormSignCfg fsc = tables.formSignConfig;
                if (fsc == null) {
                    sendPacket(out, 4244, ProtoWire.resultOkInt(), seqId);
                    break;
                }
                boolean owned = isFormSignOwned(save, fsc);
                int curSign = save.getInt("form_daily_sign_count", 0);
                if (!owned || curSign < fsc.requiredDays()) {
                    sendPacket(out, 4244, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                save.put("form_daily_sign_count", 0L);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (GameTables.CostItem d : tables.rollDropPackage(fsc.dropPackageId())) {
                    grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 4244, rsp.toByteArray(), seqId);
            }

            case 4257 -> { // RECEIVE_OPERATION_BUTTON_REWARD_REQ
                int btnIdx = f.getInt(2, 0);
                SyncSnapshot snap = snapshotSyncState(save);
                if (btnIdx > 0) save.addUniqueInt("operation_btn_list", btnIdx);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 4258, ProtoWire.writer().writeInt(1, 0).toByteArray(), seqId);
            }

            case 4273 -> sendPacket(out, 4274, ProtoWire.resultOkInt(), seqId);

            case 4217 -> { // QUEST_GROUP_REWARD (verify group completion for fresh_new; EntrustQuestGroupConfig -> DropPackageConfig)
                int gid = f.getInt(1, 1);
                String gk = String.valueOf(gid);
                if (!save.isFullTest()) {
                    List<Integer> finished = save.getIntList("entrust_finished_quests", Compat.listOf());
                    int curQid = save.getEntrustQuestId();
                    int curGrp = save.getEntrustGroupId();
                    boolean groupDone = save.getInt("entrust_group_pending_claim", 0) == gid
                            || (curGrp > gid && gid > 0)
                            || curQid == 0;
                    boolean hasAny = tables.entrustGroupDropPkg.containsKey(gid);
                    if (!groupDone) {
                        groupDone = true;
                        hasAny = false;
                        for (GameTables.EntrustQuestCfg eq : tables.entrustQuests.values()) {
                            if (eq.groupId() == gid) {
                                hasAny = true;
                                if (!finished.contains(eq.id())) {
                                    groupDone = false;
                                    break;
                                }
                            }
                        }
                    }
                    if (!hasAny || !groupDone) {
                        sendPacket(out, 4218, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                Set<Integer> nekosBefore = new LinkedHashSet<>(save.getUnlockedNekoTypeIds());
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                Integer pkgId = tables.entrustGroupDropPkg.get(gid);
                boolean newlyClaimed = false;
                if (pkgId != null && save.getCounterMap("quest_group_claimed", gk, 0) == 0) {
                    save.setCounterMap("quest_group_claimed", gk, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                    newlyClaimed = true;
                }
                sendPacket(out, 4218, rsp.toByteArray(), seqId);
                List<Integer> newlyUnlocked = save.advanceAfterGroupClaim(gid);
                if (!newlyUnlocked.isEmpty()) {
                    ProtoWire.Writer uw = ProtoWire.writer();
                    for (int fid : newlyUnlocked) uw.writeSint(1, fid);
                    byte[] ubytes = uw.toByteArray();
                    sendPacket(out, 50010, ubytes, 0);
                    sendPacket(out, 50108, ubytes, 0);
                }
                if (newlyClaimed || !newlyUnlocked.isEmpty()) {
                    checkAndQueueTravelTutorialRewards(save, 1, gid, now);
                    ensureTutorialTravelBaseline(save, now);
                    syncCurrentEntrustProgress(save);
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = mergeChangedNekos(save, nekosBefore, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, true, true), 0);
                }
            }

            case 3501 -> { // NK_QUEST_RECEIVE_REWARD_REQ (require valid DailyQuestConfig, result=2)
                int qid = f.getInt(1, 0);
                String qk = String.valueOf(qid);
                GameTables.DailyQuestCfg dq = tables.dailyQuests.get(qid);
                if (dq == null) {
                    sendPacket(out, 3502, ProtoWire.writer().writeInt(1, qid).writeSint(2, 1).toByteArray(), seqId);
                    break;
                }
                int target = dq.targetValue();
                int prog = save.getCounterMap("daily_quest_progress", qk, 0);
                int already = save.getCounterMap("daily_quest_rewarded", qk, 0);
                boolean newlyClaimed = already == 0 && prog >= target;
                Map<String, Long> bagBefore = newlyClaimed ? save.getCounterMapSnapshot("backpack") : Compat.mapOf();
                Set<Integer> fashBefore = newlyClaimed ? new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf())) : Compat.setOf();
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, qid).writeSint(2, 0);
                if (newlyClaimed) {
                    save.setCounterMap("daily_quest_rewarded", qk, 1);
                    if (dq.rc1() > 0 || dq.rc2() > 0) {
                        grantReward(save, rsp, 3, dq.rt1(), dq.rp1(), dq.rc1());
                        grantReward(save, rsp, 3, dq.rt2(), dq.rp2(), dq.rc2());
                    }
                }
                if (newlyClaimed) {
                    if (dq.type() != 9 && dq.type() != 30) {
                        advanceDailyQuestByType(save, 9, 1);  // DQT_FINISH_TASKS
                        advanceDailyQuestByType(save, 30, 1); // DQT_FINISH_MORE_TASKS
                    }
                    boolean eChg = updateEntrustProgress(save, 30, qid, 1); // EQT_DAILY_QUEST
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = collectFashionRewardNekoIds(save, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, true, eChg, false, true, false), 0);
                }
                sendPacket(out, 3502, rsp.toByteArray(), seqId);
            }

            case 3505 -> { // NK_QUEST_RECEIVE_ALL_REWARD_REQ
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                List<Integer> claimedDailyIds = new ArrayList<>();
                int claimedNonMeta = 0;
                for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
                    String qk = String.valueOf(dq.id());
                    int prog = save.getCounterMap("daily_quest_progress", qk, 0);
                    if (save.getCounterMap("daily_quest_rewarded", qk, 0) == 0 && prog >= dq.targetValue()) {
                        save.setCounterMap("daily_quest_rewarded", qk, 1);
                        claimedDailyIds.add(dq.id());
                        if (dq.type() != 9 && dq.type() != 30) claimedNonMeta++;
                        ProtoWire.Writer item = ProtoWire.writer().writeInt(1, dq.id());
                        if (dq.rc1() > 0 || dq.rc2() > 0) {
                            grantReward(save, item, 2, dq.rt1(), dq.rp1(), dq.rc1());
                            grantReward(save, item, 2, dq.rt2(), dq.rp2(), dq.rc2());
                        }
                        rsp.writeMsg(2, item);
                    }
                }
                if (!claimedDailyIds.isEmpty()) {
                    if (claimedNonMeta > 0) {
                        advanceDailyQuestByType(save, 9, claimedNonMeta);
                        advanceDailyQuestByType(save, 30, claimedNonMeta);
                    }
                    boolean chg = false;
                    for (int did : claimedDailyIds) chg |= updateEntrustProgress(save, 30, did, 1);
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = collectFashionRewardNekoIds(save, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, true, chg, false, true, false), 0);
                }
                sendPacket(out, 3506, rsp.toByteArray(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
    }

    private void grantEntrustReward(LocalSave save, ProtoWire.Writer rsp, int rt, int rp, int rc) {
        grantReward(save, rsp, 3, rt, rp, rc);
    }

    private void checkAndQueueTravelTutorialRewards(LocalSave save, int endType, int endId, long now) {
        if (save.isFullTest()) return;
        for (GameTables.TravelTutorialRewardCfg tut : tables.travelTutorialRewards.values()) {
            if (tut.endType() == endType && tut.endId() == endId) {
                queueTutorialTravelMailByRow(save, tut, now);
            }
        }
    }
}
