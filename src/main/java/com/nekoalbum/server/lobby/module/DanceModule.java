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

/** 音乐、动作组、PVE、竞技场、舞蹈课、巡游与排行协议。 */
public final class DanceModule extends LobbySupport implements LobbyModule {
    public DanceModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3701 -> { // NK_GET_UNLOCK_MUSIC_ID_REQ (isbornmusic == 1 + unlocked_musics; full_test = allMusicIds)
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                int lv = save.isFullTest() ? 5 : 0;
                int score = save.isFullTest() ? 999 : 0;
                int pct = save.isFullTest() ? 100 : 0;
                for (int mid : save.getUnlockedMusicIds()) {
                    int mLv = save.getCounterMap("music_max_level", String.valueOf(mid), lv);
                    int mCombo = save.getCounterMap("music_max_combo", String.valueOf(mid), score);
                    int mPerf = save.getCounterMap("music_perfect", String.valueOf(mid), pct);
                    int mCool = save.getCounterMap("music_cool", String.valueOf(mid), 0);
                    rsp.writeMsg(2, ProtoWire.writer().writeInt(1, mid).writeInt(2, mLv).writeInt(3, mCombo).writeInt(4, mPerf).writeInt(5, mCool));
                }
                sendPacket(out, 3702, rsp.toByteArray(), seqId);
            }

            case 3703 -> handleRentArena(out, save, f, seqId); // NK_ASK_RNDD_ARENA_REQ

            case 3705 -> { // NK_ADD_PV_REQ
                int pvId = f.getInt(1, 0);
                if (pvId > 0) save.addUniqueInt("unlocked_pvs", pvId);
                sendPacket(out, 3706, ProtoWire.resultOkInt(), seqId);
            }

            case 3801 -> { // NK_ASK_VR_REQ
                int mid = f.getInt(1, 0);
                if (mid > 0) save.put("vr_last_music_id", (long) mid);
                if (advanceDailyQuestByType(save, 21, 1)) { // DQT_VISIT_GET_VR_REWARD
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, false, false, true, false), 0);
                }
                sendPacket(out, 3802, ProtoWire.resultOkInt(), seqId);
            }

            case 3169 -> { // NK_ASK_SAVE_ACTION_GROUP_REQ
                save.putActionGroup(f.getInt(1, 1), f.getIntList(2));
                sendPacket(out, 3170, ProtoWire.resultOkInt(), seqId);
            }

            case 3351 -> { // NK_ASK_PVE_INFO_REQ
                List<Integer> passed = save.getIntList("pve_passed_ids", Compat.listOf());
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int pid : passed) rsp.writeInt(2, pid);
                rsp.writeInt(3, passingId).writeInt(4, 0);
                sendPacket(out, 3352, rsp.toByteArray(), seqId);
            }

            case 3353 -> { // NK_ASK_PVE_BEGIN_DANCE_PERFORMANCE_REQ (stage gate + HP cost + real table score/conditions)
                List<Integer> nekos = f.getIntList(2);
                if (nekos.isEmpty()) nekos = Compat.listOf(save.getLeadNekoTypeId());
                int targetId = f.getInt(3, tables.allPveLevelIds.get(0));
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                List<Integer> passedBefore = save.getIntList("pve_passed_ids", Compat.listOf());
                GameTables.PveLevelCfg pcfg = tables.pveLevels.get(targetId);
                if (!save.isFullTest() && (pcfg == null || !isNekoOwned(save, nekos.get(0)) || (targetId > passingId && !passedBefore.contains(targetId)))) {
                    sendPacket(out, 3354, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                long leadUid = (long) nekos.get(0) * 1000L + 1L;
                int hpCost = (pcfg != null && pcfg.hpLimit() > 0) ? Math.min(tables.danceBaseInt("dance_hp", 100), pcfg.hpLimit()) : tables.danceBaseInt("dance_hp", 100);
                if (!consumeNekoHp(save, leadUid, hpCost, now)) {
                    sendPacket(out, 3354, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                Map<Integer, List<Integer>> reqFashions = new LinkedHashMap<>();
                for (byte[] fr : f.getBytesList(4)) {
                    ProtoWire.DecodedFields ff = ProtoWire.decode(fr);
                    int fnid = ff.getInt(1, 0);
                    if (fnid > 0) reqFashions.put(fnid, ff.getIntList(2));
                }
                long lastFailTs = save.getLong("pve_last_fail_time_" + targetId, 0L);
                long failFixScore = computePvePatchScore(pcfg, lastFailTs, now);

                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                long pveBaseScore = 0L, sumAct = 0L, sumNeko = 0L, sumFashion = 0L, sumEval = 0L;
                long[] nSum = new long[7];
                for (int nid : nekos) {
                    byte[] actBytes = builders.buildPveSingleNekoActions(save, nid, pcfg, reqFashions.get(nid), nSum);
                    rsp.writeBytes(2, actBytes);
                    pveBaseScore += nSum[0];
                    sumAct += nSum[1];
                    sumNeko += nSum[2];
                    sumFashion += nSum[3];
                    sumEval += nSum[4];
                }
                long totalScore = pveBaseScore + failFixScore;
                List<Integer> passedConds = evaluatePveConditions(save, pcfg, nekos, reqFashions, totalScore, sumAct, sumNeko, sumFashion, sumEval);
                boolean passed = isPvePassed(pcfg, passedConds, totalScore);
                long nextFailTs = passed ? 0L : (lastFailTs > 0L ? lastFailTs : now);

                rsp.writeInt(3, passed ? 1 : 0);
                for (int condIdx : passedConds) rsp.writeInt(4, condIdx);

                SyncSnapshot snap = snapshotSyncState(save);
                boolean firstClear = passed && targetId > 0 && !passedBefore.contains(targetId);
                if (passed && pcfg != null) {
                    grantPveRewards(save, rsp, 5, pcfg, firstClear);
                }
                for (byte[] fr : f.getBytesList(4)) rsp.writeBytes(6, fr);
                save.put("pve_cur_level", (long) targetId);
                save.put("pve_cur_score", totalScore);
                save.put("pve_cur_neko_count", (long) nekos.size());
                save.put("pve_cur_act_score", sumAct);
                save.put("pve_cur_neko_score", sumNeko);
                save.put("pve_cur_fashion_score", sumFashion);
                save.put("pve_cur_eval_score", sumEval);
                save.put("pve_last_fail_time_" + targetId, nextFailTs);

                rsp.writeInt(7, 0)              // special_pve_id
                        .writeInt(8, totalScore) // total_score
                        .writeInt(9, nextFailTs); // last_fail_time
                for (int aid : f.getIntList(6)) rsp.writeInt(10, aid);
                rsp.writeInt(11, failFixScore);  // fail_fix_score

                if (passed && targetId > 0) {
                    save.addUniqueInt("pve_passed_ids", targetId);
                    if (targetId == passingId) {
                        int idx = tables.allPveLevelIds.indexOf(targetId);
                        if (idx >= 0 && idx + 1 < tables.allPveLevelIds.size()) {
                            save.put("pve_passing_id", (long) tables.allPveLevelIds.get(idx + 1));
                        }
                    }
                }
                boolean eChg = passed && updateEntrustProgress(save, 3, targetId, 1); // EQT_PVE_LEVEL
                boolean dqChg = advanceDailyQuestByType(save, 11, 1); // DQT_EXPERIENCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, dqChg, false);
                sendPacket(out, 3354, rsp.toByteArray(), seqId);
            }

            case 3355 -> { // NK_ASK_PVE_END_DANCE_PERFORMANCE_REQ (clear rewards already granted by 3353)
                sendPacket(out, 3356, ProtoWire.resultOkInt(), seqId);
            }

            case 3357 -> { // NK_GET_PVE_HOOK_REWARD_REQ (PVE_HOOK_REWARD_PERIOD=5min + TET_HOOK_REWARD=10, cap 24h)
                long lastClaim = save.getLong("pve_hook_last_claim", 0L);
                long minPeriodSec = Math.max(60L, tables.commonInt("PVE_HOOK_REWARD_PERIOD", 5) * 60L);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                long elapsedSec = (lastClaim <= 0L) ? 3600L : Math.max(0L, now - lastClaim);
                if (elapsedSec >= minPeriodSec) {
                    save.put("pve_hook_last_claim", now);
                    long ticks = Math.min(288L, elapsedSec / minPeriodSec);
                    int hookGoldBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 10)); // TET_HOOK_REWARD = 10
                    int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                    GameTables.PveLevelCfg pcfg = tables.pveLevels.get(passingId);
                    if (pcfg != null && !pcfg.hangonRewards().isEmpty()) {
                        boolean grantedGold = false;
                        for (GameTables.CostItem hr : pcfg.hangonRewards()) {
                            long perTick = Math.max(1, hr.count());
                            if (hr.type() == 1 && hr.param() == 1) {
                                perTick += hookGoldBonus;
                                grantedGold = true;
                            }
                            int gain = (int) Math.min(200000L, ticks * perTick);
                            grantReward(save, rsp, 2, hr.type(), hr.param(), gain);
                        }
                        if (!grantedGold && hookGoldBonus > 0) {
                            grantReward(save, rsp, 2, 1, 1, (int) Math.min(200000L, ticks * (long) hookGoldBonus));
                        }
                    } else {
                        grantReward(save, rsp, 2, 1, 1, (int) Math.min(200000L, ticks * (50L + hookGoldBonus)));
                    }
                }
                sendPacket(out, 3358, rsp.toByteArray(), seqId);
            }

            case 3359 -> { // NK_SWEEP_PVE_LEVEL_REQ (res_dance_pve_level_config.bytes sweephp - TET_VR_NEKO_HP_EXPEND(6))
                int level = f.getInt(1, tables.allPveLevelIds.get(0));
                int times = Math.max(1, Math.min(20, f.getInt(2, 1)));
                List<Integer> nekos = f.getIntList(3);
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                GameTables.PveLevelCfg sweepCfg = tables.pveLevels.get(level);
                if (!save.isFullTest() && (sweepCfg == null || level >= passingId || (!nekos.isEmpty() && !isNekoOwned(save, nekos.get(0))))) {
                    sendPacket(out, 3360, ProtoWire.writer().writeInt(1, 1).writeInt(2, level).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                long sweepUid = !nekos.isEmpty() ? (long) nekos.get(0) * 1000L + 1L : save.getLong("master_nekomm", save.isFullTest() ? 1001001L : 1014001L);
                int sweepType = (int) (sweepUid > 10000 ? sweepUid / 1000 : sweepUid);
                int baseSingleHp = (sweepCfg != null && sweepCfg.sweepHp() > 0) ? sweepCfg.sweepHp() : 40;
                int hpReduce = Math.max(0, builders.sumOwnedTreasureEffect(save, 6, sweepType, -1)); // TET_VR_NEKO_HP_EXPEND = 6
                int singleHp = Math.max(0, baseSingleHp - hpReduce);
                int hpCost = singleHp * times;
                if (!consumeNekoHp(save, sweepUid, hpCost, now)) {
                    sendPacket(out, 3360, ProtoWire.writer().writeInt(1, 1).writeInt(2, level).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, level).writeInt(3, times);
                for (int nid : nekos) rsp.writeInt(4, nid);
                int dropPkg = sweepCfg != null ? sweepCfg.sweepDropId() : 0;
                for (int i = 0; i < times; i++) {
                    ProtoWire.Writer item = ProtoWire.writer();
                    if (dropPkg > 0) {
                        for (GameTables.CostItem d : tables.rollDropPackage(dropPkg)) {
                            grantReward(save, item, 1, d.type(), d.param(), d.count());
                        }
                    }
                    if (sweepCfg != null) {
                        for (GameTables.CostItem hr : sweepCfg.hangonRewards()) {
                            grantReward(save, item, 1, hr.type(), hr.param(), hr.count());
                        }
                    }
                    rsp.writeMsg(5, item);
                }
                boolean eChg = updateEntrustProgress(save, 23, level, times); // EQT_SWEEP_PVE
                boolean dqChg = advanceDailyQuestByType(save, 24, times) // DQT_SWEEP_PVE
                        | advanceDailyQuestByType(save, 11, times);       // DQT_EXPERIENCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(sweepType), false, false, eChg, false, dqChg, false);
                sendPacket(out, 3360, rsp.toByteArray(), seqId);
            }

            case 3451 -> { // NK_ASK_ARENA_DANCE_INFO_REQ (DailyArenaAndMusicConfig)
                List<Integer> arenaNekos = save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId()));
                GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
                int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
                int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
                ProtoWire.Writer prep = ProtoWire.writer().writeInt(1, arenaId).writeInt(2, musicId);
                for (int nid : arenaNekos) prep.writeMsg(3, ProtoWire.writer().writeInt(1, nid));
                sendPacket(out, 3452, ProtoWire.writer().writeInt(1, 0).writeInt(2, 2).writeMsg(4, prep).toByteArray(), seqId);
            }

            case 3453 -> { // NK_ASK_CHANGE_DANCE_NEKO_REQ (require catgirl ownership)
                int nid = f.getInt(1, save.getLeadNekoTypeId()), idx = f.getInt(2, -1);
                if (!isNekoOwned(save, nid)) {
                    sendPacket(out, 3454, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                List<Integer> arenaNekos = new ArrayList<>(save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId())));
                if (idx >= 0 && idx < arenaNekos.size()) arenaNekos.set(idx, nid);
                else if (!arenaNekos.contains(nid) && arenaNekos.size() < 5) arenaNekos.add(nid);
                List<Long> saveList = new ArrayList<>();
                for (int x : arenaNekos) saveList.add((long) x);
                save.put("arena_neko_ids", saveList);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int x : arenaNekos) rsp.writeMsg(2, ProtoWire.writer().writeInt(1, x));
                sendPacket(out, 3454, rsp.toByteArray(), seqId);
            }

            case 3455, 3459 -> handleAskDancePlayback(out, save, cmdId, seqId); // ASK_NEKO_DANCE_ACTIONS / PLAYBACK

            case 3457 -> { // ASK_BEGIN_DANCE_PERFORMANCE_REQ
                GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
                int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
                int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
                List<Integer> arenaNekos = save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId()));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                for (int nid : arenaNekos) rsp.writeBytes(2, builders.buildSingleNekoActions(save, nid));
                rsp.writeInt(3, musicId).writeInt(4, arenaId);
                sendPacket(out, 3458, rsp.toByteArray(), seqId);
            }

            case 3461 -> { // NK_ASK_BEGIN_ARENA_DANCE_REQ (DanceBaseConfig.pvpdance_num_limit/pvpdance_hp + Action score + DanceGradeConfig)
                List<Integer> nekos = f.getIntList(2);
                if (nekos.isEmpty()) nekos = Compat.listOf(save.getLeadNekoTypeId());
                GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
                int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
                int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
                int usedArena = save.getCounterMap("daily_arena_dance_used", "count", 0);
                int maxArena = Math.max(1, tables.danceBaseInt("pvpdance_num_limit", 5));
                int pvpHp = Math.max(1, tables.danceBaseInt("pvpdance_hp", 50));
                long leadUid = (long) nekos.get(0) * 1000L + 1L;
                if (!isNekoOwned(save, nekos.get(0)) || usedArena >= maxArena || !consumeNekoHp(save, leadUid, pvpHp, now)) {
                    sendPacket(out, 3462, ProtoWire.writer().writeInt(1, 1).writeInt(7, usedArena).toByteArray(), seqId);
                    break;
                }
                int nextUsed = usedArena + 1;
                save.setCounterMap("daily_arena_dance_used", "count", nextUsed);
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                long totalScore = 0L;
                for (int nid : nekos) {
                    byte[] actBytes = builders.buildSingleNekoActions(save, nid);
                    rsp.writeBytes(2, actBytes);
                    totalScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                }
                for (byte[] fr : f.getBytesList(3)) rsp.writeBytes(3, fr);
                rsp.writeInt(4, musicId).writeInt(5, arenaId);
                int segCoin = tables.danceSegmentCoins.getOrDefault(1, 0);
                if (segCoin > 0) grantReward(save, rsp, 6, 1, 1, segCoin);
                int dropPkg = tables.dropPkgForDanceScore(totalScore);
                for (GameTables.CostItem d : tables.rollDropPackage(dropPkg)) {
                    grantReward(save, rsp, 6, d.type(), d.param(), d.count());
                }
                long bestScore = Math.max(totalScore, save.getLong("dance_best_score", 0L));
                save.put("dance_best_score", bestScore);
                save.put("arena_last_score", totalScore);
                int evalLv = tables.evaluateLevelForScore(totalScore);
                rsp.writeInt(7, nextUsed).writeInt(8, totalScore).writeInt(9, evalLv);
                boolean dqChg = advanceDailyQuestByType(save, 17, 1); // DQT_DANCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, dqChg, false);
                sendPacket(out, 3462, rsp.toByteArray(), seqId);
            }

            case 3475 -> handleDanceStudyResultsList(out, save, seqId);

            case 3477 -> handleDanceStudyResultDetail(out, save, f, seqId);

            case 3159 -> handleAskDanceAction(out, save, f, seqId); // NK_ASK_ARENA_MUSIC_DANCE_ACTION_REQ

            case 3161 -> handleAskDanceActionScore(out, save, f, seqId); // NK_ASK_ARENA_MUSIC_DANCE_ACTION_RESULT_REQ

            case 3163 -> sendPacket(out, 3164, ProtoWire.resultOkInt(), seqId); // NK_ASK_ARENA_STOP_MUSIC_DANCE_ACTION_REQ

            case 3165 -> handleAskHotDance(out, f, seqId); // NK_ASK_ARENA_STOP_MUSIC_DANCE_ACTION_HOT_REQ

            case 3167 -> handleAskUnlockDanceActions(out, save, seqId); // NK_ASK_ARENA_UNLOCK_DANCE_ACTION_REQ

            case 3173 -> handleVideoUpload(out, save, now, seqId); // NK_VIDEO_UPLOAD_REQ

            case 3175 -> handleVideoUploadAddCount(out, save, now, seqId); // NK_VIDEO_UPLOAD_COUNT_ADD_REQ

            case 3177 -> handleGetVideoUploadAward(out, save, seqId); // NK_GET_VIDEO_UPLOAD_AWARD_REQ

            case 3471 -> { // NK_DANCE_CLASS_REQ (real study timer lifecycle + DanceStudyResult generation)
                int seats = save.getInt("dance_class_seats", 1);
                int refreshCnt = save.getInt("dance_class_refresh_count", 0);
                int chosenTeacherId = save.getInt("dance_class_teacher_id", 0);
                long startT = save.getLong("dance_class_start_time", 0L);
                long endT = save.getLong("dance_class_end_time", 0L);
                if (chosenTeacherId > 0 && endT > 0L && now >= endT) {
                    settleDanceStudyResult(save, chosenTeacherId, startT, endT);
                    chosenTeacherId = 0;
                    save.put("dance_class_teacher_id", 0L);
                    save.put("dance_class_start_time", 0L);
                    save.put("dance_class_end_time", 0L);
                }
                int status = chosenTeacherId > 0 ? 2 : 1; // 1=DANCE_ClASS_PREPARE, 2=DANCE_CLASS_STUDY
                long openTime = (status == 2 && startT > 0L) ? startT : (now + 3600L);
                long closeTime = (status == 2 && endT > 0L) ? endT : (now + secondsUntilDailyReset());
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, status).writeInt(3, openTime).writeInt(4, closeTime)
                        .writeInt(5, seats).writeInt(6, refreshCnt);
                writeDanceTeachers(save, rsp, 7, refreshCnt);
                if (chosenTeacherId > 0) {
                    GameTables.DanceTeacherCfg chosen = findDanceTeacher(chosenTeacherId);
                    if (chosen != null) rsp.writeMsg(8, buildDanceTeacherMsg(save, chosen));
                }
                boolean dqChg = advanceDailyQuestByType(save, 22, 1); // DQT_VISIT_DANCE_CLASS
                boolean eChg = updateEntrustProgress(save, 7, 0, 1);  // EQT_VISIT_DANCE_CLASS
                if (dqChg || eChg) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                sendPacket(out, 3472, rsp.toByteArray(), seqId);
            }

            case 3473 -> { // NK_GET_DANCE_TEACHER_APPOINT (prevent duplicate appoint + set DanceClassStudyTimeConfig)
                int curTeacher = save.getInt("dance_class_teacher_id", 0);
                long curEnd = save.getLong("dance_class_end_time", 0L);
                if (curTeacher > 0 && curEnd > now) {
                    sendPacket(out, 3474, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int tid = f.getInt(1, 0);
                GameTables.DanceTeacherCfg chosen = findDanceTeacher(tid);
                if (chosen == null) {
                    sendPacket(out, 3474, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                if (chosen.assetValue() > 0 && save.getAsset(chosen.assetType()) < chosen.assetValue()) {
                    sendPacket(out, 3474, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                if (chosen.assetValue() > 0) save.addAssetDelta(chosen.assetType(), -chosen.assetValue());
                long masterUid = save.getMasterNekoUid();
                int nekoType = (int) (masterUid > 10000 ? masterUid / 1000 : masterUid);
                GameTables.DanceStudyTimeCfg stCfg = tables.danceStudyTimes.get(nekoType);
                int baseStudySec = (stCfg != null && stCfg.baseTimeSec() > 0) ? stCfg.baseTimeSec() : chosen.periodSec();
                PayloadBuilders.DanceBonus danceBonus = builders.computeDanceBonus(save);
                int studySec = Math.max(60, (int) Math.round(baseStudySec / danceBonus.timeFactor()));
                save.put("dance_class_teacher_id", (long) chosen.id());
                save.put("dance_class_start_time", now);
                save.put("dance_class_end_time", now + Math.max(60, studySec));
                boolean eChg = updateEntrustProgress(save, 18, chosen.level(), 1); // EQT_APPOINT_DANCE_TEACHER
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3474, ProtoWire.resultOkInt(), seqId);
            }

            case 3481 -> { // NK_DANCE_CLASS_REFRESH (DanceClassRefreshConfig + DanceClassBaseConfig.dance_class_refresh free limit=1)
                int freeRefreshes = Math.max(1, tables.danceClassInt("dance_class_refresh", 1));
                int nextCnt = save.getInt("dance_class_refresh_count", 0) + 1;
                SyncSnapshot snap = snapshotSyncState(save);
                if (nextCnt > freeRefreshes) {
                    GameTables.CostItem rcost = tables.danceRefreshCosts.get(nextCnt);
                    if (rcost == null && !tables.danceRefreshCosts.isEmpty()) {
                        rcost = tables.danceRefreshCosts.values().stream()
                                .reduce((first, second) -> second).orElse(null);
                    }
                    if (rcost != null) {
                        int feeOff = Math.max(0, builders.sumOwnedTreasureEffect(save, 57)); // TET_TEACHER_FEE = 57
                        int effCount = Math.max(0, rcost.count() - feeOff);
                        if (effCount > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(rcost.type(), rcost.param(), effCount)))) {
                            sendPacket(out, 3482, ProtoWire.writer().writeInt(1, 1).writeInt(3, nextCnt - 1).toByteArray(), seqId);
                            break;
                        }
                    }
                }
                save.put("dance_class_refresh_count", (long) nextCnt);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                writeDanceTeachers(save, rsp, 2, nextCnt);
                rsp.writeInt(3, nextCnt);
                boolean eChg = updateEntrustProgress(save, 17, 0, 1); // EQT_REFRESH_DANCE_TEACHER
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3482, rsp.toByteArray(), seqId);
            }

            case 3483 -> { // NK_DANCE_CLASS_BUY_SEAT (enforce DanceClassSeatConfig max seat cap + TET_CLASS_SLOT=28)
                int curSeats = save.getInt("dance_class_seats", 1);
                int maxSeats = 1 + tables.danceSeats.size();
                if (curSeats >= maxSeats) {
                    sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                    break;
                }
                int reqSeat = f.getInt(1, curSeats + 1);
                int nextSeat = Math.min(maxSeats, Math.max(curSeats + 1, reqSeat));
                GameTables.DanceSeatCfg scfg = tables.danceSeats.get(nextSeat);
                if (scfg == null && !save.isFullTest()) {
                    sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                    break;
                }
                if (scfg != null && scfg.unlockType() == 2 && !save.isFullTest()
                        && !builders.isDanceSeatUnlockedByTreasure(save, nextSeat)) {
                    sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                    break;
                }
                if (scfg != null && scfg.cost() > 0) {
                    if (save.getAsset(scfg.assetType()) < scfg.cost()) {
                        sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 1).writeInt(2, curSeats).toByteArray(), seqId);
                        break;
                    }
                    save.addAssetDelta(scfg.assetType(), -scfg.cost());
                }
                save.put("dance_class_seats", (long) nextSeat);
                sendPacket(out, 3484, ProtoWire.writer().writeInt(1, 0).writeInt(2, nextSeat).toByteArray(), seqId);
            }

            case 3371 -> { // NK_WORLD_TOUR_INFO_REQ (nk_world_tour_info_rsp fields 1..6 + TourConfig stages)
                long totalScore = save.getLong("tour_total_score", 0L);
                int ranking = totalScore > 0L ? save.getInt("tour_ranking", 1) : 0;
                int groupLevel = save.getInt("tour_group_level", 1);
                int actGroup = save.getInt("tour_activity_id", tables.defaultTourActivityId());
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, totalScore)
                        .writeInt(3, ranking)
                        .writeInt(4, groupLevel)
                        .writeInt(5, actGroup);
                for (GameTables.TourCfg stage : tables.tourStagesByGroup.getOrDefault(actGroup, Compat.listOf())) {
                    long bestScore = save.getLong("tour_best_score_" + stage.id(), 0L);
                    long endPrepare = save.getLong("tour_end_prepare_time_" + stage.id(), 0L);
                    rsp.writeMsg(6, ProtoWire.writer()
                            .writeInt(1, stage.id())
                            .writeInt(2, bestScore)
                            .writeInt(3, endPrepare));
                }
                sendPacket(out, 3372, rsp.toByteArray(), seqId);
            }

            case 3373 -> { // NK_WORLD_TOUR_BEGIN_DANCE_PERFORMANCE_REQ (TourConfig + WorldTourLocalConfig + catgirl HP cost + Action score)
                int localId = f.getInt(1, 1);
                Integer wtPkg = tables.worldTourDropPkg.get(localId);
                if (wtPkg == null && !save.isFullTest()) {
                    sendPacket(out, 3374, ProtoWire.writer().writeInt(1, 1).writeInt(2, localId).toByteArray(), seqId);
                    break;
                }
                List<byte[]> fInfos = f.getBytesList(3);
                int leadNeko = fInfos.isEmpty() ? save.getLeadNekoTypeId() : ProtoWire.decode(fInfos.get(0)).getInt(1, save.getLeadNekoTypeId());
                long leadUid = (long) leadNeko * 1000L + 1L;
                int hpCost = tables.danceBaseInt("dance_hp", 100);
                SyncSnapshot snap = snapshotSyncState(save);
                if (!consumeNekoHp(save, leadUid, hpCost, now)) {
                    sendPacket(out, 3374, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, localId);
                long nekosScore = 0L;
                if (fInfos.isEmpty()) {
                    byte[] actBytes = builders.buildSingleNekoActions(save, leadNeko);
                    rsp.writeBytes(3, actBytes);
                    nekosScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                } else {
                    for (byte[] fi : fInfos) {
                        int nid = ProtoWire.decode(fi).getInt(1, leadNeko);
                        byte[] actBytes = builders.buildSingleNekoActions(save, nid);
                        rsp.writeBytes(3, actBytes);
                        rsp.writeBytes(4, fi);
                        nekosScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                    }
                }
                long itemsScore = 0L;
                for (byte[] itB : f.getBytesList(2)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(itB);
                    int pid = pf.getInt(1, 0), cnt = Math.max(1, pf.getInt(2, 1));
                    itemsScore += (long) tables.tourItemAdds.getOrDefault(pid, 0) * cnt;
                }
                int actGroup = save.getInt("tour_activity_id", tables.defaultTourActivityId());
                int groupLevel = save.getInt("tour_group_level", 1);
                GameTables.TourCfg tcfg = tables.tourConfigs.get(localId);
                long sceneScore = tcfg != null ? tcfg.score() : 0L;
                long totalTourScore = nekosScore + itemsScore + sceneScore;
                long prevBest = save.getLong("tour_best_score_" + localId, 0L);
                boolean isNewRecord = totalTourScore > prevBest;
                if (isNewRecord) save.put("tour_best_score_" + localId, totalTourScore);
                save.put("tour_total_score", save.getLong("tour_total_score", 0L) + totalTourScore);
                rsp.writeInt(5, sceneScore).writeInt(6, itemsScore).writeInt(7, totalTourScore).writeBool(8, isNewRecord);
                if (wtPkg != null) {
                    for (GameTables.CostItem d : tables.rollDropPackage(wtPkg)) {
                        grantReward(save, rsp, 9, d.type(), d.param(), d.count());
                    }
                }
                int stdScore = tables.worldTourStandardScore(actGroup, groupLevel, 200000);
                List<Integer> groupDrops = tables.worldTourGroupDrops(actGroup, groupLevel);
                if (!groupDrops.isEmpty() && stdScore > 0) {
                    int tierIdx = Math.max(0, Math.min(groupDrops.size() - 1, (int) (totalTourScore / stdScore)));
                    int dropId = groupDrops.get(tierIdx);
                    for (GameTables.CostItem d : tables.rollDropPackage(dropId)) {
                        grantReward(save, rsp, 9, d.type(), d.param(), d.count());
                    }
                }
                int curStage = save.getInt("world_tour_stage", 1);
                if (localId >= curStage) {
                    save.put("world_tour_stage", (long) (localId + 1));
                }
                boolean dqChg = advanceDailyQuestByType(save, 17, 1); // DQT_DANCE
                pushSyncIfChanged(out, save, snap, Compat.listOf(leadNeko), false, false, false, false, dqChg, false);
                sendPacket(out, 3374, rsp.toByteArray(), seqId);
            }

            case 4321 -> { // SNOW_DANCE_CHALLENGE_TIME (SNOWDANCING_CHALLENGE_NUM=5)
                int maxSnow = tables.commonInt("SNOWDANCING_CHALLENGE_NUM", 5);
                int usedSnow = save.getCounterMap("daily_snow_dance_used", "count", 0);
                int remainSnow = Math.max(0, maxSnow - usedSnow);
                sendPacket(out, 4322, ProtoWire.writer().writeInt(1, 0).writeInt(2, remainSnow).writeInt(3, 0).toByteArray(), seqId);
            }

            case 4323 -> { // SNOW_DANCE_PERFORMANCE_REQ (SNOWDANCING_CHALLENGE_NUM=5, Action score)
                int maxSnow = tables.commonInt("SNOWDANCING_CHALLENGE_NUM", 5);
                int usedSnow = save.getCounterMap("daily_snow_dance_used", "count", 0);
                int levelId = f.getInt(1, 1);
                if (usedSnow >= maxSnow) {
                    sendPacket(out, 4324, ProtoWire.writer().writeInt(1, 1).writeInt(2, levelId).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("daily_snow_dance_used", "count", usedSnow + 1);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, levelId);
                List<byte[]> fInfos = f.getBytesList(3);
                long snowScore = 0L;
                int defNeko = save.getLeadNekoTypeId();
                if (fInfos.isEmpty()) {
                    byte[] actBytes = builders.buildSingleNekoActions(save, defNeko);
                    rsp.writeBytes(3, actBytes);
                    snowScore = ProtoWire.decode(actBytes).getLong(2, 0L);
                } else {
                    for (byte[] fi : fInfos) {
                        int nid = ProtoWire.decode(fi).getInt(1, defNeko);
                        byte[] actBytes = builders.buildSingleNekoActions(save, nid);
                        rsp.writeBytes(3, actBytes);
                        rsp.writeBytes(4, fi);
                        snowScore += ProtoWire.decode(actBytes).getLong(2, 0L);
                    }
                }
                int credit = (int) Math.max(100L, snowScore / 10L);
                rsp.writeInt(7, snowScore).writeInt(11, 1).writeInt(12, 3).writeInt(14, credit);
                sendPacket(out, 4324, rsp.toByteArray(), seqId);
            }

            case 4325 -> { // SNOW_DANCE_FINAL_REWARD (no arbitrary 1000-coin mint without reward table)
                int step = f.getInt(1, 1);
                String sk = "snow_" + step;
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
                if (save.getCounterMap("one_shot_claimed", sk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", sk, 1);
                }
                rsp.writeInt(3, 1);
                sendPacket(out, 4326, rsp.toByteArray(), seqId);
            }

            case 3151 -> handleRefreshArena(out, save, seqId); // NK_REFRESH_ARENA_REQ

            case 3153 -> handleAskArenaInfo(out, save, seqId); // NK_ASK_ARENA_INFO_REQ

            case 3157 -> sendPacket(out, 3158, ProtoWire.resultOkInt(), seqId);

            case 3401, 3405 -> handleFetchRank(out, save, cmdId, f, seqId); // RANK / WORLD_TOUR_RANK

            case 3403 -> handleFetchDanceRank(out, save, f, seqId); // DANCE_RANK

            case 3407 -> { // NK_FETCH_SEASON_SEGMENT_REQ (DancePVPSeasonLevelConfig.bytes)
                int zoneId = Math.max(1, save.getInt("arena_zone_id", 1));
                long bestScore = Math.max(save.getLong("arena_best_score", 0L), save.getLong("dance_best_score", 0L));
                long lastScore = save.getLong("arena_last_score", bestScore);
                GameTables.DanceSeasonLevelCfg curSeg = tables.resolveSeasonSegment(zoneId, bestScore);
                GameTables.DanceSeasonLevelCfg lastSeg = tables.resolveSeasonSegment(zoneId, lastScore);
                sendPacket(out, 3408, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeSint(2, lastSeg.segmentId())
                        .writeSint(3, curSeg.segmentId())
                        .writeSint(4, curSeg.zoneId())
                        .writeSint(5, lastSeg.zoneId()).toByteArray(), seqId);
            }

            case 3361 -> handlePveThrowProps(out, save, f, seqId); // NK_ASK_PVE_THROW_PROPS_REQ (PVE应援道具投掷)

            case 3171 -> handleAskAllActionGroup(out, save, seqId); // NK_ASK_GET_ALL_ACTION_GROUP_REQ (动作组列表)

            default -> {
                return false;
            }
        }
        return true;
    }

    private GameTables.DanceTeacherCfg findDanceTeacher(int teacherId) {
        for (GameTables.DanceTeacherCfg t : tables.danceTeachers) {
            if (t.id() == teacherId) return t;
        }
        return null;
    }

    private ProtoWire.Writer buildDanceTeacherMsg(LocalSave save, GameTables.DanceTeacherCfg t) {
        long masterUid = save.getMasterNekoUid();
        int nekoType = (int) (masterUid / 1000L);
        GameTables.DanceStudyTimeCfg stCfg = tables.danceStudyTimes.get(nekoType);
        int baseStudySec = (stCfg != null && stCfg.baseTimeSec() > 0) ? stCfg.baseTimeSec() : t.periodSec();
        int studySec = Math.max(60, (int) Math.round(baseStudySec / builders.computeDanceBonus(save).timeFactor()));
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, t.id())
                .writeInt(2, t.level())
                .writeInt(3, studySec)
                .writeInt(4, t.assetType())
                .writeInt(5, t.assetValue());
        List<GameTables.WeightedId> pool = !t.courses1().isEmpty() ? t.courses1()
                : (!t.courses2().isEmpty() ? t.courses2() : t.courses3());
        if (!pool.isEmpty()) {
            int limit = Math.min(3, pool.size());
            for (int i = 0; i < limit; i++) {
                w.writeMsg(6, ProtoWire.writer().writeInt(1, pool.get(i).id()));
            }
        } else if (!tables.allDanceCourseIds.isEmpty()) {
            int cCount = Math.min(3, tables.allDanceCourseIds.size());
            for (int i = 0; i < cCount; i++) {
                int cid = tables.allDanceCourseIds.get((t.id() + i) % tables.allDanceCourseIds.size());
                w.writeMsg(6, ProtoWire.writer().writeInt(1, cid));
            }
        }
        w.writeInt(7, t.teacherType());
        return w;
    }

    private void writeDanceTeachers(LocalSave save, ProtoWire.Writer rsp, int fieldNum, int refreshSeed) {
        if (tables.danceTeachers.isEmpty()) return;
        List<GameTables.DanceTeacherCfg> basePool = new ArrayList<>();
        List<GameTables.DanceTeacherCfg> actPool = new ArrayList<>();
        for (GameTables.DanceTeacherCfg t : tables.danceTeachers) {
            if (t.teacherType() == 2) {
                actPool.add(t);
            } else {
                basePool.add(t);
            }
        }
        writeDanceTeacherGroup(save, rsp, fieldNum, basePool, refreshSeed);
        writeDanceTeacherGroup(save, rsp, fieldNum, actPool, refreshSeed);
    }

    private void writeDanceTeacherGroup(LocalSave save, ProtoWire.Writer rsp, int fieldNum,
                                        List<GameTables.DanceTeacherCfg> pool, int refreshSeed) {
        if (pool.isEmpty()) return;
        LinkedHashSet<Integer> emittedIds = new LinkedHashSet<>();
        for (int lv = 1; lv <= 3; lv++) {
            List<GameTables.DanceTeacherCfg> byLv = new ArrayList<>();
            for (GameTables.DanceTeacherCfg t : pool) {
                if (t.level() == lv) byLv.add(t);
            }
            if (!byLv.isEmpty()) {
                GameTables.DanceTeacherCfg picked = byLv.get(Math.floorMod(refreshSeed + lv - 1, byLv.size()));
                if (emittedIds.add(picked.id())) {
                    rsp.writeMsg(fieldNum, buildDanceTeacherMsg(save, picked));
                }
            }
        }
        for (int i = 0; i < pool.size() && emittedIds.size() < 3; i++) {
            GameTables.DanceTeacherCfg t = pool.get(Math.floorMod(refreshSeed * 3 + i, pool.size()));
            if (emittedIds.add(t.id())) {
                rsp.writeMsg(fieldNum, buildDanceTeacherMsg(save, t));
            }
        }
    }

    private long computePvePatchScore(GameTables.PveLevelCfg pcfg, long lastFailTs, long now) {
        if (pcfg == null || lastFailTs <= 0L || now <= lastFailTs) return 0L;
        long elapsed = now - lastFailTs;
        long bonus = 0L;
        for (int i = 0; i < 3; i++) {
            int t = pcfg.patchTimes()[i];
            int s = pcfg.patchScores()[i];
            if (t <= 0) continue;
            if (elapsed >= t) {
                elapsed -= t;
                bonus += s;
            } else {
                break;
            }
        }
        return bonus;
    }

    private List<Integer> evaluatePveConditions(LocalSave save, GameTables.PveLevelCfg pcfg,
                                                List<Integer> nekos, Map<Integer, List<Integer>> reqFashions,
                                                long totalScore, long sumAct, long sumNeko,
                                                long sumFashion, long sumEval) {
        List<Integer> passed = new ArrayList<>();
        if (pcfg == null) return Compat.listOf(1);
        for (int i = 0; i < pcfg.conditions().size(); i++) {
            GameTables.PveConditionCfg c = pcfg.conditions().get(i);
            if (c.type() <= 0) continue;
            boolean ok = switch (c.type()) {
                case 1 -> totalScore >= c.param1();
                case 2 -> nekos.size() >= c.param1();
                case 3 -> checkPveStarCond(save, nekos, c.param1(), c.param2());
                case 4 -> checkPveRouteCond(save, nekos, c.param1(), c.param2());
                case 5 -> checkPveTagCond(save, nekos, reqFashions, c.param1(), c.param2());
                case 6 -> sumAct >= c.param1();
                case 7 -> sumNeko >= c.param1();
                case 8 -> sumFashion >= c.param1();
                case 9 -> sumEval >= c.param1();
                default -> true;
            };
            if (ok) passed.add(i + 1);
        }
        return passed;
    }

    private boolean isPvePassed(GameTables.PveLevelCfg pcfg, List<Integer> passedConds, long totalScore) {
        if (pcfg == null || pcfg.conditions().isEmpty()) return totalScore > 0;
        GameTables.PveConditionCfg c1 = pcfg.conditions().get(0);
        if (c1.type() <= 0) return totalScore > 0;
        return passedConds.contains(1);
    }

    private boolean checkPveStarCond(LocalSave save, List<Integer> nekos, int targetNeko, int minStar) {
        int defStar = save.isFullTest() ? 5 : 1;
        if (targetNeko == 0) {
            for (int nid : nekos) {
                int st = save.getCounterMap("neko_star", String.valueOf((long) nid * 1000L + 1L), defStar);
                if (st < minStar) return false;
            }
            return !nekos.isEmpty();
        }
        if (!nekos.contains(targetNeko)) return false;
        return save.getCounterMap("neko_star", String.valueOf((long) targetNeko * 1000L + 1L), defStar) >= minStar;
    }

    private boolean checkPveRouteCond(LocalSave save, List<Integer> nekos, int targetNeko, int minRoutes) {
        if (targetNeko == 0) {
            for (int nid : nekos) {
                if (save.getIntList("neko_routes_" + nid, Compat.listOf()).size() < minRoutes) return false;
            }
            return !nekos.isEmpty();
        }
        return nekos.contains(targetNeko) && save.getIntList("neko_routes_" + targetNeko, Compat.listOf()).size() >= minRoutes;
    }

    private boolean checkPveTagCond(LocalSave save, List<Integer> nekos, Map<Integer, List<Integer>> reqFashions,
                                    int tagId, int minVal) {
        long sum = 0L;
        for (int nid : nekos) {
            List<Integer> fids = (reqFashions != null && reqFashions.containsKey(nid))
                    ? reqFashions.get(nid) : save.getWearingFashions(nid, 2);
            for (int fid : fids) {
                sum += tables.fashionTagScores.getOrDefault(fid, Compat.mapOf()).getOrDefault(tagId, 0);
            }
        }
        return sum >= minVal;
    }

    private void grantPveRewards(LocalSave save, ProtoWire.Writer rsp, int fieldNum,
                                 GameTables.PveLevelCfg pcfg, boolean firstClear) {
        if (!pcfg.hangonRewards().isEmpty()) {
            for (GameTables.CostItem hr : pcfg.hangonRewards()) {
                grantReward(save, rsp, fieldNum, hr.type(), hr.param(), hr.count());
            }
        } else if (pcfg.sweepDropId() > 0) {
            for (GameTables.CostItem d : tables.rollDropPackage(pcfg.sweepDropId())) {
                grantReward(save, rsp, fieldNum, d.type(), d.param(), d.count());
            }
        }
        if (firstClear) {
            for (GameTables.CostItem fr : pcfg.firstRewards()) {
                grantReward(save, rsp, fieldNum, fr.type(), fr.param(), fr.count());
            }
        }
    }

    private void handlePveThrowProps(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int propId = f.getInt(1, 0);
        int propCount = Math.max(1, f.getInt(2, 1));
        GameTables.DarragePropCfg dcfg = tables.darrageProps.get(propId);
        if (dcfg == null) {
            sendPacket(out, 3362, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        if (dcfg.costType() > 0 && dcfg.costValue() > 0) {
            if (!consumeCosts(save, Compat.listOf(new GameTables.CostItem(dcfg.costType(), dcfg.costType(), dcfg.costValue() * propCount)))) {
                sendPacket(out, 3362, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                return;
            }
        }
        long addScore = (long) dcfg.addScore() * propCount;
        long total = save.getLong("pve_cur_score", 0L) + addScore;
        save.put("pve_cur_score", total);

        int levelId = save.getInt("pve_cur_level", tables.allPveLevelIds.get(0));
        GameTables.PveLevelCfg pcfg = tables.pveLevels.get(levelId);
        int nCnt = Math.max(1, save.getInt("pve_cur_neko_count", 1));
        List<Integer> dummyNekos = new ArrayList<>(nCnt);
        for (int i = 0; i < nCnt; i++) dummyNekos.add(save.getLeadNekoTypeId());
        List<Integer> passedConds = evaluatePveConditions(save, pcfg, dummyNekos, null, total,
                save.getLong("pve_cur_act_score", 0L), save.getLong("pve_cur_neko_score", 0L),
                save.getLong("pve_cur_fashion_score", 0L), save.getLong("pve_cur_eval_score", 0L));
        boolean passed = isPvePassed(pcfg, passedConds, total);
        long lastFailTs = passed ? 0L : save.getLong("pve_last_fail_time_" + levelId, System.currentTimeMillis() / 1000L);
        save.put("pve_last_fail_time_" + levelId, lastFailTs);

        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, passed ? 1 : 0);
        for (int c : passedConds) rsp.writeInt(3, c);
        if (passed && levelId > 0) {
            List<Integer> passedBefore = save.getIntList("pve_passed_ids", Compat.listOf());
            boolean newlyPassed = !passedBefore.contains(levelId);
            if (newlyPassed && pcfg != null) {
                grantPveRewards(save, rsp, 4, pcfg, true);
                save.addUniqueInt("pve_passed_ids", levelId);
                int passingId = save.getInt("pve_passing_id", tables.allPveLevelIds.get(0));
                if (levelId == passingId) {
                    int idx = tables.allPveLevelIds.indexOf(levelId);
                    if (idx >= 0 && idx + 1 < tables.allPveLevelIds.size()) {
                        save.put("pve_passing_id", (long) tables.allPveLevelIds.get(idx + 1));
                    }
                }
                advanceEntrustByType(out, save, 3, levelId, 1);
            }
        }
        rsp.writeInt(5, lastFailTs).writeInt(6, addScore).writeInt(7, total).writeInt(8, propId).writeInt(9, propCount);
        sendPacket(out, 3362, rsp.toByteArray(), seqId);
    }

    private void handleAskAllActionGroup(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (Map.Entry<Integer, List<Integer>> e : save.getActionGroupsSnapshot().entrySet()) {
            ProtoWire.Writer gi = ProtoWire.writer().writeInt(1, e.getKey());
            for (int act : e.getValue()) gi.writeInt(2, act);
            rsp.writeMsg(2, gi);
        }
        sendPacket(out, 3172, rsp.toByteArray(), seqId);
    }

    private List<GameTables.ArenaCfg> selectArenaGroup(LocalSave save, int seed) {
        int lv = save.getInt("level", 1);
        List<GameTables.ArenaCfg> pool = new ArrayList<>();
        for (GameTables.ArenaCfg a : tables.arenaConfigs.values()) {
            if (save.isFullTest() || lv >= a.unlockLevel()) pool.add(a);
        }
        if (pool.isEmpty()) pool.addAll(tables.arenaConfigs.values());
        List<GameTables.ArenaCfg> out = new ArrayList<>(3);
        if (!pool.isEmpty()) {
            int count = Math.min(3, pool.size());
            for (int i = 0; i < count; i++) {
                out.add(pool.get(Math.floorMod(seed + i, pool.size())));
            }
        }
        return out;
    }

    private void handleAskArenaInfo(OutputStream out, LocalSave save, int seqId) throws IOException {
        int seed = save.getInt("arena_seed", 0);
        int rented = save.getInt("rented_arena_id", 0);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (GameTables.ArenaCfg a : selectArenaGroup(save, seed)) {
            int price = tables.arenaPrices.getOrDefault(a.priceId(), 0);
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, a.arenaId())
                    .writeInt(2, price)
                    .writeInt(3, rented == a.arenaId() ? 1 : 0));
        }
        rsp.writeInt(3, secondsUntilDailyReset())
                .writeInt(4, save.getCounterMap("arena_refresh_daily", "count", 0));
        sendPacket(out, 3154, rsp.toByteArray(), seqId);
    }

    private void handleRefreshArena(OutputStream out, LocalSave save, int seqId) throws IOException {
        int cnt = save.getCounterMap("arena_refresh_daily", "count", 0);
        GameTables.CostItem cost = tables.arenaRefreshCosts.get(cnt + 1);
        if (cost != null && cost.count() > 0 && !consumeCosts(save, Compat.listOf(cost))) {
            sendPacket(out, 3152, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        int nextCnt = save.incrementCounterMap("arena_refresh_daily", "count", 1, 0);
        int seed = save.getInt("arena_seed", 0) + 1;
        save.put("arena_seed", (long) seed);
        int rented = save.getInt("rented_arena_id", 0);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (GameTables.ArenaCfg a : selectArenaGroup(save, seed)) {
            int price = tables.arenaPrices.getOrDefault(a.priceId(), 0);
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, a.arenaId())
                    .writeInt(2, price)
                    .writeInt(3, rented == a.arenaId() ? 1 : 0));
        }
        if (cost != null) {
            rsp.writeInt(3, cost.type()).writeInt(4, save.getAsset(cost.type()));
        }
        rsp.writeInt(5, nextCnt);
        sendPacket(out, 3152, rsp.toByteArray(), seqId);
    }

    private void handleRentArena(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int arenaId = f.getInt(1, 0);
        GameTables.ArenaCfg cfg = tables.arenaConfigs.get(arenaId);
        if (cfg == null && !save.isFullTest()) {
            sendPacket(out, 3704, ProtoWire.writer().writeInt(1, 1).writeInt(2, arenaId).toByteArray(), seqId);
            return;
        }
        int price = cfg != null ? tables.arenaPrices.getOrDefault(cfg.priceId(), 0) : 0;
        if (price > 0 && save.getInt("rented_arena_id", 0) != arenaId && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(1, 1, price)))) {
            sendPacket(out, 3704, ProtoWire.writer().writeInt(1, 1).writeInt(2, arenaId).toByteArray(), seqId);
            return;
        }
        save.put("rented_arena_id", (long) arenaId);
        sendPacket(out, 3704, ProtoWire.writer().writeInt(1, 0).writeInt(2, arenaId).toByteArray(), seqId);
    }

    private void handleAskDanceAction(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int musicId = f.getInt(1, 0);
        int arenaId = f.getInt(3, save.getInt("rented_arena_id", 1));
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, musicId);
        long totalScore = 0L;
        for (byte[] entryBytes : f.getBytesList(2)) {
            ProtoWire.DecodedFields ef = ProtoWire.decode(entryBytes);
            long nkUid = ef.getLong(1, save.getMasterNekoUid());
            int nekoType = (int) (nkUid > 10000 ? nkUid / 1000 : nkUid);
            List<Integer> actIds = ef.getIntList(2);
            if (actIds.isEmpty()) actIds = save.getUnlockedDanceActions(nekoType);
            ProtoWire.Writer info = ProtoWire.writer().writeInt(1, nkUid);
            int[] attrs = builders.getNekoAbilities(save, nekoType);
            int combo = 0;
            for (int aid : actIds) {
                int exp = save.getCounterMap("neko_action_exp", nekoType + "_" + aid, save.isFullTest() ? 100 : 0);
                int actLv = tables.actionLevelForExp(exp);
                combo++;
                totalScore += tables.computeActionScore(aid, exp, attrs);
                info.writeMsg(2, ProtoWire.writer()
                        .writeInt(1, aid)
                        .writeInt(2, 2) // 2=perfect
                        .writeInt(3, combo)
                        .writeInt(4, actLv)
                        .writeInt(5, combo == 1 ? 1 : 0));
            }
            info.writeInt(3, Math.min(actIds.size(), 3)).writeInt(4, 1);
            rsp.writeMsg(2, info);
        }
        save.put("dance_session_score_" + musicId, totalScore);
        save.put("dance_last_music_id", (long) musicId);
        rsp.writeInt(3, 0).writeInt(5, arenaId);
        sendPacket(out, 3160, rsp.toByteArray(), seqId);
    }

    private void handleAskDanceActionScore(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int musicId = f.getInt(1, save.getInt("dance_last_music_id", 1));
        int leadNeko = save.getLeadNekoTypeId();
        long score = save.getLong("dance_session_score_" + musicId, -1L);
        if (score < 0L) {
            score = ProtoWire.decode(builders.buildSingleNekoActions(save, leadNeko)).getLong(2, 0L);
        }
        long prevBest = save.getLong("dance_best_score", 0L);
        if (score > prevBest) save.put("dance_best_score", score);
        int scoreLv = tables.evaluateLevelForScore(score);
        int maxVid = Math.max(1, tables.commonInt("VIDEO_CONTRIBUTE_LIMIT", 5));
        int vidUsed = save.getCounterMap("video_upload_used", "count", 0);
        int itemAddUsed = save.getCounterMap("video_item_add_daily", "count", 0);
        int canUpload = Math.max(0, maxVid + itemAddUsed - vidUsed);
        int recoverSec = canUpload >= maxVid ? -1 : tables.commonInt("VEDIO_CONTRIBUTE_COUNT_CIRCLE_ADD", 480);
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, score)
                .writeInt(3, scoreLv)
                .writeMsg(4, ProtoWire.writer().writeInt(1, (long) leadNeko * 1000L + 1L).writeInt(2, score).writeInt(3, 4).writeInt(4, 4))
                .writeInt(5, canUpload)
                .writeInt(6, itemAddUsed)
                .writeInt(7, recoverSec);
        sendPacket(out, 3162, rsp.toByteArray(), seqId);
    }

    private void handleAskHotDance(OutputStream out, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int beginIdx = f.getInt(2, 0);
        long nkId = f.getLong(3, 0L);
        int endIdx = beginIdx + 2;
        sendPacket(out, 3166, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, nkId)
                .writeInt(3, endIdx)
                .writeInt(4, endIdx + 1)
                .toByteArray(), seqId);
    }

    private void handleAskUnlockDanceActions(OutputStream out, LocalSave save, int seqId) throws IOException {
        int nekoType = save.getLeadNekoTypeId();
        int defExp = save.isFullTest() ? 100 : 0;
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (int aid : save.getUnlockedDanceActions(nekoType)) {
            int exp = save.getCounterMap("neko_action_exp", nekoType + "_" + aid, defExp);
            rsp.writeMsg(2, ProtoWire.writer().writeInt(1, aid).writeInt(2, exp));
        }
        sendPacket(out, 3168, rsp.toByteArray(), seqId);
    }

    private void handleAskDancePlayback(OutputStream out, LocalSave save, int cmdId, int seqId) throws IOException {
        GameTables.DailyArenaMusicCfg dam = tables.todayArenaMusic();
        int arenaId = save.getInt("rented_arena_id", dam != null ? dam.arenaId() : 1);
        int musicId = dam != null ? dam.musicId() : (tables.allMusicIds.isEmpty() ? 1 : tables.allMusicIds.get(0));
        int neko = save.getLeadNekoTypeId();
        ProtoWire.Writer single = ProtoWire.writer().writeInt(1, neko)
                .writeInt(2, save.getLong("arena_last_score", 0L));
        for (int fid : save.getWearingFashions(neko, 2)) single.writeInt(4, fid);
        ProtoWire.Writer vinfo = ProtoWire.writer().writeInt(1, musicId).writeInt(2, arenaId).writeMsg(3, single);
        sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 0).writeMsg(2, vinfo).toByteArray(), seqId);
    }

    private void handleVideoUpload(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        int maxVid = Math.max(1, tables.commonInt("VIDEO_CONTRIBUTE_LIMIT", 5));
        int vidUsed = save.getCounterMap("video_upload_used", "count", 0);
        int itemAddUsed = save.getCounterMap("video_item_add_daily", "count", 0);
        if (vidUsed >= maxVid + itemAddUsed) {
            sendPacket(out, 3174, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        vidUsed = save.incrementCounterMap("video_upload_used", "count", 1, 0);
        int remain = Math.max(0, maxVid + itemAddUsed - vidUsed);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int lastMusicId = save.getInt("dance_last_music_id", 1);
        GameTables.DanceMusicCfg mcfg = tables.danceMusics.get(lastMusicId);
        int musicStar = mcfg != null ? Math.max(1, mcfg.star()) : 1;
        long lastScore = Math.max(save.getLong("dance_session_score_" + lastMusicId, 0L), save.getLong("dance_best_score", 0L));
        int scoreLv = Math.min(80, Math.max(10, tables.evaluateLevelForScore(lastScore) * 10));
        GameTables.VideoUploadAwardCfg award = tables.resolveVideoUploadAward(musicStar, scoreLv);
        if (award != null) {
            int formulaGold = Math.max(award.goldMin(),
                    (int) Math.min(50000L, Math.max(100L, lastScore / Math.max(1, tables.videoUploadFormula.p5()))));
            if (formulaGold > 0) {
                grantReward(save, rsp, 2, 1, 1, formulaGold);
                save.put("video_last_upload_gold", (long) formulaGold);
            }
            for (GameTables.CostItem item : award.items()) {
                grantReward(save, rsp, 2, item.type(), item.param(), item.count());
            }
        }
        rsp.writeInt(3, remain).writeInt(4, itemAddUsed);
        sendPacket(out, 3174, rsp.toByteArray(), seqId);
    }

    private void handleVideoUploadAddCount(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        int itemAddUsed = save.getCounterMap("video_item_add_daily", "count", 0);
        Integer itemId = tables.videoCountRefreshItems.get(itemAddUsed + 1);
        if (itemId != null && itemId > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(3, itemId, 1)))) {
            sendPacket(out, 3176, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        itemAddUsed = save.incrementCounterMap("video_item_add_daily", "count", 1, 0);
        int maxVid = Math.max(1, tables.commonInt("VIDEO_CONTRIBUTE_LIMIT", 5));
        int vidUsed = save.getCounterMap("video_upload_used", "count", 0);
        sendPacket(out, 3176, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, Math.max(0, maxVid + itemAddUsed - vidUsed))
                .writeInt(3, itemAddUsed).toByteArray(), seqId);
    }

    private void handleGetVideoUploadAward(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int lastMusicId = save.getInt("dance_last_music_id", 1);
        GameTables.DanceMusicCfg mcfg = tables.danceMusics.get(lastMusicId);
        int musicStar = mcfg != null ? Math.max(1, mcfg.star()) : 1;
        long lastScore = Math.max(save.getLong("dance_session_score_" + lastMusicId, 0L), save.getLong("dance_best_score", 0L));
        int scoreLv = Math.min(80, Math.max(10, tables.evaluateLevelForScore(lastScore) * 10));
        GameTables.VideoUploadAwardCfg award = tables.resolveVideoUploadAward(musicStar, scoreLv);
        int gold = Math.max(award != null ? award.goldMin() : 0,
                save.getInt("video_last_upload_gold",
                        (int) Math.min(50000L, Math.max(100L, lastScore / Math.max(1, tables.videoUploadFormula.p6())))));
        if (gold > 0) grantReward(save, rsp, 2, 1, 1, gold);
        sendPacket(out, 3178, rsp.toByteArray(), seqId);
    }

    private void settleDanceStudyResult(LocalSave save, int teacherId, long startT, long endT) {
        GameTables.DanceTeacherCfg teacher = findDanceTeacher(teacherId);
        int nekoId = save.getLeadNekoTypeId();
        long resId = endT > 0L ? endT : System.currentTimeMillis() / 1000L;
        PayloadBuilders.DanceBonus danceBonus = builders.computeDanceBonus(save, nekoId);
        long durSec = Math.max(60L, endT - startT);
        save.put("last_dance_study_result_id", resId);
        save.setCounterMap("dance_study_teacher", String.valueOf(resId), teacherId);
        save.setCounterMap("dance_study_neko", String.valueOf(resId), nekoId);
        save.setCounterMap("dance_study_duration", String.valueOf(resId), (int) durSec);
        if (teacher != null) {
            List<GameTables.WeightedId> cPool = !teacher.courses1().isEmpty() ? teacher.courses1()
                    : (!teacher.courses2().isEmpty() ? teacher.courses2() : teacher.courses3());
            int courseId = pickWeightedId(cPool);
            if (courseId > 0) {
                save.setCounterMap("dance_study_course", String.valueOf(resId), courseId);
                GameTables.DanceCourseCfg ccfg = teacher.teacherType() == 2
                        ? tables.actDanceCourses.getOrDefault(courseId, tables.baseDanceCourses.get(courseId))
                        : tables.baseDanceCourses.getOrDefault(courseId, tables.actDanceCourses.get(courseId));
                int actId = ccfg != null && !ccfg.actions().isEmpty() ? pickWeightedId(ccfg.actions()) : 0;
                if (actId <= 0 && !tables.allDanceActionIds.isEmpty()) {
                    actId = tables.allDanceActionIds.get(0);
                }
                int unlockProb = ccfg != null ? Math.min(1000, Math.max(200, ccfg.probMax()) + danceBonus.actionProbMaxAdd()) : 500;
                boolean unlockAction = actId > 0 && (save.getUnlockedDanceActions(nekoId).contains(actId)
                        || ThreadLocalRandom.current().nextInt(1000) < unlockProb);
                if (unlockAction && actId > 0) {
                    int baseExp = (ccfg != null && ccfg.expBase() > 1) ? ccfg.expBase()
                            : ((ccfg != null && ccfg.expMax() > 0) ? ccfg.expMax() : 50);
                    int gainExp = Math.max(10, (int) Math.round(baseExp * danceBonus.expFactor()));
                    int defActExp = save.isFullTest() ? 100 : 0;
                    int prevActExp = save.getCounterMap("neko_action_exp", nekoId + "_" + actId, defActExp);
                    save.setCounterMap("dance_study_action_old_exp", String.valueOf(resId), prevActExp);
                    save.setCounterMap("dance_study_action_id", String.valueOf(resId), actId);
                    save.setCounterMap("dance_study_action_exp", String.valueOf(resId), gainExp);
                    save.addUniqueInt("unlocked_dance_actions", actId);
                    save.addUniqueInt("neko_actions_" + nekoId, actId);
                    save.incrementCounterMap("neko_action_exp", nekoId + "_" + actId, gainExp, defActExp);
                }
                // 属性成长 (DanceClassCourseConfig base + TET_DANCE_CLASS_NEKO_ATTR(14))
                int[] curAb = builders.getNekoAbilities(save, nekoId);
                int ticks = Math.max(1, (int) Math.max(1L, durSec / 300L));
                float[] courseAb = ccfg != null
                        ? new float[]{ccfg.strBase(), ccfg.rhyBase(), ccfg.perfBase(), ccfg.harmBase()}
                        : new float[]{1f, 0f, 0f, 0f};
                String abKey = "neko_ability_" + nekoId;
                for (int abIdx = 1; abIdx <= 4; abIdx++) {
                    int gain = (courseAb[abIdx - 1] > 0f ? Math.max(1, Math.round(courseAb[abIdx - 1] * ticks)) : 0)
                            + (courseAb[abIdx - 1] > 0f ? danceBonus.attrGainPer5Min() * ticks : 0);
                    if (gain > 0) {
                        save.incrementCounterMap(abKey, String.valueOf(abIdx), gain, curAb[abIdx - 1]);
                        save.setCounterMap("dance_study_ab_gain_" + resId, String.valueOf(abIdx), gain);
                    }
                }
                if (ccfg != null && ccfg.tag() > 0) {
                    int[] curTags = builders.getNekoTags(save, nekoId);
                    int tGain = Math.max(1, Math.round(Math.max(1.0f, ccfg.tagRatio()) * ticks));
                    save.incrementCounterMap("neko_tag_" + nekoId, String.valueOf(ccfg.tag()), tGain, curTags[ccfg.tag() - 1]);
                    save.setCounterMap("dance_study_tag_" + resId, String.valueOf(ccfg.tag()), tGain);
                }
            }
        }
        save.addUniqueInt("dance_study_result_ids", (int) (resId & 0x7FFFFFFFL));
    }

    private int pickWeightedId(List<GameTables.WeightedId> list) {
        if (list == null || list.isEmpty()) return 0;
        int total = 0;
        for (GameTables.WeightedId w : list) total += Math.max(1, w.weight());
        int roll = ThreadLocalRandom.current().nextInt(Math.max(1, total));
        int acc = 0;
        for (GameTables.WeightedId w : list) {
            acc += Math.max(1, w.weight());
            if (roll < acc) return w.id();
        }
        return list.get(0).id();
    }

    private void handleDanceStudyResultsList(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        long lastId = save.getLong("last_dance_study_result_id", 0L);
        if (lastId > 0L) {
            int nekoId = save.getCounterMap("dance_study_neko", String.valueOf(lastId), save.getLeadNekoTypeId());
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, lastId)
                    .writeInt(2, 0)
                    .writeInt(3, lastId)
                    .writeInt(4, nekoId));
        }
        sendPacket(out, 3476, rsp.toByteArray(), seqId);
    }

    private void handleDanceStudyResultDetail(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long resId = f.getLong(1, 0L);
        if (resId <= 0L) {
            resId = save.getLong("last_dance_study_result_id", 0L);
        }
        int nekoId = save.getCounterMap("dance_study_neko", String.valueOf(resId), save.getLeadNekoTypeId());
        int teacherId = save.getCounterMap("dance_study_teacher", String.valueOf(resId), 1);
        int dur = save.getCounterMap("dance_study_duration", String.valueOf(resId), 3600);
        ProtoWire.Writer info = ProtoWire.writer()
                .writeInt(1, resId)
                .writeInt(2, nekoId)
                .writeInt(3, teacherId)
                .writeInt(7, dur)
                .writeInt(8, 0)
                .writeInt(9, 1);
        int actId = save.getCounterMap("dance_study_action_id", String.valueOf(resId), 0);
        int actExp = save.getCounterMap("dance_study_action_exp", String.valueOf(resId), 0);
        if (actId > 0 && actExp > 0) {
            int oldExp = save.getCounterMap("dance_study_action_old_exp", String.valueOf(resId), 0);
            int oldLv = tables.actionLevelForExp(oldExp);
            int newLv = tables.actionLevelForExp(oldExp + actExp);
            info.writeInt(4, actId);
            info.writeMsg(10, ProtoWire.writer()
                    .writeInt(1, actId)
                    .writeInt(2, actExp)
                    .writeInt(3, oldLv)
                    .writeInt(4, newLv));
        }
        for (Map.Entry<String, Long> ae : save.getCounterMapSnapshot("dance_study_ab_gain_" + resId).entrySet()) {
            try {
                int abId = Integer.parseInt(ae.getKey());
                int addVal = ae.getValue().intValue();
                if (abId > 0 && addVal > 0) {
                    int[] abVals = builders.getNekoAbilities(save, nekoId);
                    info.writeMsg(5, ProtoWire.writer().writeInt(1, abId).writeInt(2, abVals[abId - 1]).writeInt(3, addVal));
                }
            } catch (NumberFormatException ignored) {}
        }
        for (Map.Entry<String, Long> te : save.getCounterMapSnapshot("dance_study_tag_" + resId).entrySet()) {
            try {
                int tagId = Integer.parseInt(te.getKey());
                int addVal = te.getValue().intValue();
                if (tagId > 0 && addVal > 0) {
                    int[] tagVals = builders.getNekoTags(save, nekoId);
                    info.writeMsg(6, ProtoWire.writer().writeInt(1, tagId).writeInt(2, tagVals[tagId - 1]).writeInt(3, addVal));
                }
            } catch (NumberFormatException ignored) {}
        }
        sendPacket(out, 3478, ProtoWire.writer().writeInt(1, 0).writeMsg(2, info).toByteArray(), seqId);
    }

    private void handleFetchRank(OutputStream out, LocalSave save, int cmdId, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int rtype = (int) f.getSint(1, 1);
        int sub = (int) f.getSint(2, 0);
        long score = cmdId == 3405 ? save.getLong("tour_total_score", 0L) : save.getLong("dance_best_score", 0L);
        ProtoWire.Writer brief = ProtoWire.writer()
                .writeInt(1, save.getAccountId())
                .writeString(2, save.getString("player_name", "新晋铲屎官"))
                .writeInt(3, save.getInt("icon_id", 1))
                .writeInt(4, save.getInt("level", 1));
        ProtoWire.Writer entry = ProtoWire.writer().writeMsg(1, brief).writeInt(2, score);
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeSint(1, 0).writeSint(2, rtype);
        if (cmdId == 3405) {
            rsp.writeSint(3, sub).writeInt(4, 0).writeInt(5, 1)
                    .writeInt(6, 1).writeInt(7, 1)
                    .writeMsg(8, entry).writeInt(9, 1).writeMsg(10, entry);
        } else {
            rsp.writeInt(3, 0).writeInt(4, 1)
                    .writeMsg(7, entry).writeInt(8, 1).writeSint(9, sub);
        }
        sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
    }

    private void handleFetchDanceRank(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int rtype = (int) f.getSint(1, 1);
        int sub = (int) f.getSint(2, 0);
        long score = save.getLong("dance_best_score", 0L);
        ProtoWire.Writer brief = ProtoWire.writer()
                .writeInt(1, save.getAccountId())
                .writeString(2, save.getString("player_name", "新晋铲屎官"))
                .writeInt(3, save.getInt("icon_id", 1))
                .writeInt(4, save.getInt("level", 1));
        ProtoWire.Writer entry = ProtoWire.writer().writeMsg(1, brief).writeInt(2, score);
        for (int nid : save.getIntList("arena_neko_ids", Compat.listOf(save.getLeadNekoTypeId()))) entry.writeInt(3, nid);
        sendPacket(out, 3404, ProtoWire.writer()
                .writeSint(1, 0).writeSint(2, rtype).writeSint(3, sub).writeInt(4, 0).writeInt(5, 1)
                .writeMsg(6, entry).writeInt(7, 1).writeMsg(8, entry).toByteArray(), seqId);
    }
}
