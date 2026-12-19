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

/** 主线/随机剧情、活动与建筑科技协议。 */
public final class PlotModule extends LobbySupport implements LobbyModule {
    public PlotModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3101 -> {
                int pid = f.getInt(1, 0);
                if (!handlePlotStartPrayCost(out, save, pid)) {
                    sendPacket(out, 3102, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                    break;
                }
                sendPacket(out, 3102, ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).toByteArray(), seqId);
            }

            case 3103 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] inp = f.getBytes(1);
                int plotId = f.getInt(2, 0);
                if (inp != null && inp.length > 0) {
                    rsp.writeBytes(2, inp);
                    if (plotId > 0) {
                        ProtoWire.DecodedFields inf = ProtoWire.decode(inp);
                        int nodeId = inf.getInt(1, 0);
                        int opt = inf.getInt(2, 0);
                        if (nodeId > 0) {
                            save.setCounterMap("plot_history_" + plotId, String.valueOf(nodeId), opt);
                        }
                    }
                }
                rsp.writeInt(3, plotId);
                sendPacket(out, 3104, rsp.toByteArray(), seqId);
            }

            case 3105 -> {
                int pid = f.getInt(1, 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, pid);
                finishPlotWithSnapshotSync(out, save, pid, rsp, 3);
                sendPacket(out, 3106, rsp.toByteArray(), seqId);
            }

            case 3117 -> sendPacket(out, 3118, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1001)).writeSint(3, 1).toByteArray(), seqId);

            case 3119 -> sendPacket(out, 3120, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1001)).writeSint(3, 1).toByteArray(), seqId);

            case 3121 -> sendPacket(out, 3122, ProtoWire.writer().writeSint(1, 0).writeSint(2, f.getSint(1, 1)).writeSint(3, f.getSint(2, 1001)).toByteArray(), seqId);

            case 30101 -> {
                int pid = f.getInt(1, 0);
                if (!handlePlotStartPrayCost(out, save, pid)) {
                    sendPacket(out, 30102, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                    break;
                }
                sendPacket(out, 30102, ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).toByteArray(), seqId);
            }

            case 30103 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] oper = f.getBytes(1);
                int plotId = f.getInt(2, 0);
                if (oper != null && oper.length > 0) {
                    ProtoWire.DecodedFields inf = ProtoWire.decode(oper);
                    int nodeId = inf.getInt(1, 0);
                    int opt = inf.getInt(2, 0);
                    if (plotId > 0 && nodeId > 0) {
                        save.addUniqueInt("plot_oper_plots", plotId);
                        save.setCounterMap("plot_history_" + plotId, String.valueOf(nodeId), opt);
                        if (opt > 0) save.addUniqueInt("plot_done_opts_" + plotId + "_" + nodeId, opt);
                        ProtoWire.Writer ow = ProtoWire.writer().writeInt(1, nodeId).writeInt(2, opt);
                        for (int dopt : save.getIntList("plot_done_opts_" + plotId + "_" + nodeId, Compat.listOf())) {
                            ow.writeInt(3, dopt);
                        }
                        rsp.writeMsg(2, ow);
                    } else {
                        rsp.writeBytes(2, oper);
                    }
                }
                rsp.writeInt(3, plotId);
                sendPacket(out, 30104, rsp.toByteArray(), seqId);
            }

            case 30105 -> {
                int pid = f.getInt(1, 0);
                int nextPid = tables.plotNextIds.getOrDefault(pid, 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, pid).writeInt(3, nextPid);
                finishPlotWithSnapshotSync(out, save, pid, rsp, 4);
                GameTables.PlotSectionMeta meta = tables.plotSectionMetas.get(pid);
                byte[] reqCsRaw = f.getBytes(2);
                ProtoWire.DecodedFields reqCs = reqCsRaw != null ? ProtoWire.decode(reqCsRaw) : null;
                int nekoId = meta != null ? meta.nekoId() : (reqCs != null ? reqCs.getInt(1, 0) : 0);
                int chapter = meta != null ? meta.chapter() : (reqCs != null ? reqCs.getInt(2, 1) : 1);
                int curDefault = tables.plotDefaultReadyByNeko.getOrDefault(nekoId,
                        nekoId == 1 ? tables.commonInt("NOVICE_GUIDE_WOMAN_START_PLOTID", 20004)
                                    : tables.commonInt("NOVICE_GUIDE_MAN_START_PLOTID", 10001));
                int curReady = save.getInt("plot_ready_" + nekoId, curDefault);
                if (pid > 0 && (curReady == pid || curReady == curDefault || curReady <= 0)) {
                    save.put("plot_ready_" + nekoId, (long) nextPid);
                }
                if (pid > 0) {
                    save.addUniqueInt("plot_samsara_done_" + nekoId + "_" + chapter, pid);
                }
                rsp.writeMsg(5, builders.buildPlotChapterSamsaraMsg(save, nekoId, chapter, pid));
                sendPacket(out, 30106, rsp.toByteArray(), seqId);
            }

            case 30203 -> {
                int pid = f.getInt(1, 0);
                if (!handlePlotStartPrayCost(out, save, pid)) {
                    sendPacket(out, 30204, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                    break;
                }
                GameTables.RandomPlotMeta rm = tables.randomPlotMetas.get(pid);
                if (rm != null) {
                    if (rm.plotType() == 1) {
                        int maxSms = Math.max(1, tables.commonInt("MESSAGE_PLOT_TIME_MAX", 1));
                        int used = save.getCounterMap("daily_sms_plot_used", String.valueOf(rm.nekoId()), 0);
                        if (used >= maxSms && !save.isFullTest()) {
                            sendPacket(out, 30204, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                            break;
                        }
                        save.setCounterMap("daily_sms_plot_used", String.valueOf(rm.nekoId()), used + 1);
                        save.setCounterMap("sms_plot_start", String.valueOf(rm.nekoId()), pid);
                        save.setLongCounterMap("sms_plot_start_ts", String.valueOf(rm.nekoId()), now);
                    } else {
                        int maxScene = Math.max(1, tables.commonInt("RANDOM_PLOT_TIME_MAX", 1));
                        int used = save.getCounterMap("daily_scene_plot_used", String.valueOf(rm.nekoId()), 0);
                        if (used >= maxScene && !save.isFullTest()) {
                            sendPacket(out, 30204, ProtoWire.writer().writeSint(1, 1).writeInt(2, pid).toByteArray(), seqId);
                            break;
                        }
                        save.setCounterMap("daily_scene_plot_used", String.valueOf(rm.nekoId()), used + 1);
                        save.setCounterMap("scene_plot_start", String.valueOf(rm.nekoId()), pid);
                    }
                }
                sendPacket(out, 30204, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeInt(2, pid)
                        .writeMsg(3, builders.buildRandomPlotData(save, now))
                        .toByteArray(), seqId);
            }

            case 30205 -> {
                int pid = f.getInt(1, 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, pid);
                finishPlotWithSnapshotSync(out, save, pid, rsp, 3);
                GameTables.RandomPlotMeta rm = tables.randomPlotMetas.get(pid);
                if (rm != null) {
                    if (rm.plotType() == 1) {
                        if (save.getCounterMap("sms_plot_start", String.valueOf(rm.nekoId()), 0) == pid) {
                            save.setCounterMap("sms_plot_start", String.valueOf(rm.nekoId()), 0);
                        }
                        save.addUniqueInt("sms_plot_comp_" + rm.nekoId(), pid);
                        save.setLongCounterMap("plot_comp_ts", String.valueOf(pid), now);
                    } else {
                        if (save.getCounterMap("scene_plot_start", String.valueOf(rm.nekoId()), 0) == pid) {
                            save.setCounterMap("scene_plot_start", String.valueOf(rm.nekoId()), 0);
                        }
                        save.addUniqueInt("scene_plot_comp_" + rm.nekoId(), pid);
                    }
                }
                rsp.writeMsg(4, builders.buildRandomPlotData(save, now));
                sendPacket(out, 30206, rsp.toByteArray(), seqId);
            }

            case 3511 -> { // NK_RANDOM_EVENT_START_REQ (EventAllocationConfig + EventContentConfig branch weights)
                int ev = f.getInt(1, 1);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, ev);
                GameTables.EventRewardCfg ecfg = tables.eventRewards.get(ev);
                GameTables.EventContentCfg ccfg = ecfg != null ? tables.eventContents.get(ecfg.lineId()) : null;
                if (ccfg != null) {
                    int[] attrs = {ccfg.attr1(), ccfg.attr2(), ccfg.attr3()};
                    int[] counts = {ccfg.count1(), ccfg.count2(), ccfg.count3()};
                    int[] weights = {ccfg.weight1(), ccfg.weight2(), ccfg.weight3()};
                    int wrote = 0;
                    for (int i = 0; i < 3; i++) {
                        if (attrs[i] > 0) {
                            int base = weights[i] > 0 ? weights[i] : 50;
                            long abExp = save.getLongCounterMap("work_ability_exp", String.valueOf(attrs[i]), 0L);
                            int ratio = (counts[i] > 0 && abExp >= counts[i])
                                    ? Math.min(100, Math.max(base, base + 25))
                                    : Math.max(1, Math.min(100, base));
                            rsp.writeInt(3, ratio);
                            wrote++;
                        }
                    }
                    if (wrote == 0) rsp.writeInt(3, 50);
                } else {
                    rsp.writeInt(3, 50);
                }
                sendPacket(out, 3512, rsp.toByteArray(), seqId);
            }

            case 3513 -> { // NK_RANDOM_EVENT_STOP_REQ (validate EventAllocationConfig before incrementing daily cap)
                int ev = f.getInt(1, 0), br = f.getInt(2, 1);
                GameTables.EventRewardCfg ecfg = tables.eventRewards.get(ev);
                if (ecfg == null && !save.isFullTest()) {
                    sendPacket(out, 3514, ProtoWire.writer().writeInt(1, 1).writeInt(2, ev).writeInt(3, br).writeInt(5, 0).toByteArray(), seqId);
                    break;
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, ev).writeInt(3, br);
                int maxDailyEv = tables.commonInt("RANDOM_EVENT_MAX_COUNT", 10);
                int usedEv = save.getCounterMap("daily_random_event_used", "count", 0);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (usedEv < maxDailyEv && ecfg != null) {
                    save.setCounterMap("daily_random_event_used", "count", usedEv + 1);
                    GameTables.CostItem rw = (br == 2) ? ecfg.reward2() : (br == 3 ? ecfg.reward3() : ecfg.reward1());
                    if (rw == null) rw = (br == 2) ? ecfg.br2() : (br == 3 ? ecfg.br3() : ecfg.br1());
                    if (rw == null) rw = ecfg.reward1() != null ? ecfg.reward1() : ecfg.br1();
                    if (rw != null) {
                        grantReward(save, rsp, 4, rw.type(), rw.param(), rw.count());
                    }
                }
                boolean dqChg = advanceDailyQuestByType(save, 25, 1); // DQT_VISIT_RANDOM_EVENT_BUILD
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (dqChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            false, false, false, false, dqChg, false), 0);
                }
                rsp.writeInt(5, 0);
                sendPacket(out, 3514, rsp.toByteArray(), seqId);
            }

            case 3515 -> { // NK_UPDATE_BUILD_SCIENCE_REQ (require known science cost entry for fresh_new)
                int sci = f.getInt(1, 1);
                List<GameTables.CostItem> costs = tables.buildScienceCosts.get(sci);
                if ((costs == null && !save.isFullTest()) || (costs != null && !consumeCosts(save, costs))) {
                    sendPacket(out, 3516, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int lv = save.incrementCounterMap("build_sciences", String.valueOf(sci), 1, 0);
                ProtoWire.Writer sciMsg = ProtoWire.writer().writeInt(1, sci).writeInt(2, lv);
                sendPacket(out, 3516, ProtoWire.writer().writeInt(1, 0).writeInt(2, 1).writeMsg(3, sciMsg).toByteArray(), seqId);
            }

            case 3517 -> { // NK_REQUEST_UNLOCK_BUILD_REQ (validate BuildConfig ID)
                int bid = f.getInt(1, 0);
                if (bid <= 0 || (!tables.allBuildIds.isEmpty() && !tables.allBuildIds.contains(bid) && !save.isFullTest())) {
                    sendPacket(out, 3518, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                if (!save.getIntList("unlocked_builds", Compat.listOf()).contains(bid)) {
                    List<GameTables.CostItem> costs = tables.buildUnlockCosts.get(bid);
                    if (costs != null && !consumeCosts(save, costs)) {
                        sendPacket(out, 3518, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                    save.addUniqueInt("unlocked_builds", bid);
                }
                ProtoWire.Writer bmsg = ProtoWire.writer().writeInt(1, bid).writeInt(3, 1);
                sendPacket(out, 3518, ProtoWire.writer().writeInt(1, 0).writeMsg(2, bmsg).toByteArray(), seqId);
            }

            case 30201 -> sendPacket(out, 30202, ProtoWire.resultOkSint(), seqId); // NK_FETCH_RANDOM_PLOT

            case 3111 -> sendPacket(out, 3112, ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0)).writeInt(3, f.getInt(2, 0)).toByteArray(), seqId);

            case 3113 -> {
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                byte[] inp = f.getBytes(1);
                if (inp != null && inp.length > 0) rsp.writeBytes(2, inp);
                sendPacket(out, 3114, rsp.toByteArray(), seqId);
            }

            case 3115 -> { // NK_RANDOM_PLOT_STOP_REQ (DAILY_PLOT_MAX=10, no arbitrary 300-coin mint)
                int maxDailyPlot = tables.commonInt("DAILY_PLOT_MAX", 10);
                int usedPlot = save.getCounterMap("daily_random_plot_used", "count", 0);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, f.getInt(1, 0));
                if (usedPlot < maxDailyPlot) {
                    save.setCounterMap("daily_random_plot_used", "count", usedPlot + 1);
                }
                sendPacket(out, 3116, rsp.toByteArray(), seqId);
            }

            case 3107 -> handlePlotFetchHistory(out, save, f, seqId); // NK_PLOT_FETCH

            case 3109 -> handlePlotLoadSession(out, save, f, seqId); // NK_PLOT_LOAD_SESSION

            case 3123 -> { // NK_TARGET_PLOT_FETCH_DATA
                long nekoId = f.getSint(1, save.getLeadNekoTypeId());
                int plotId = f.getInt(2, 0);
                sendPacket(out, 3124, ProtoWire.writer()
                        .writeSint(1, 0)
                        .writeSint(2, nekoId)
                        .writeInt(3, plotId)
                        .writeMsg(4, builders.buildNkPlotDataMsg(save, plotId))
                        .toByteArray(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
    }

    private void handlePlotFetchHistory(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long nekoId = f.getSint(1, save.getLeadNekoTypeId());
        int plotType = f.getInt(2, 1);
        int startPos = Math.max(0, f.getInt(3, 0));
        int endPos = Math.max(startPos, f.getInt(4, startPos + 19));
        LinkedHashSet<Integer> candidates = new LinkedHashSet<>(save.getIntList("completed_plots", Compat.listOf()));
        candidates.addAll(save.getIntList("plot_oper_plots", Compat.listOf()));
        if (nekoId > 0) {
            candidates.addAll(save.getIntList((plotType == 1 ? "sms_plot_comp_" : "scene_plot_comp_") + nekoId, Compat.listOf()));
        }
        List<Integer> matched = new ArrayList<>();
        for (int pid : candidates) {
            if (pid <= 0) continue;
            int metaType = tables.plotSectionTypes.getOrDefault(pid, -1);
            int metaNeko = tables.plotSectionNekos.getOrDefault(pid, 0);
            boolean typeMatch = metaType == plotType;
            boolean nekoMatch = nekoId <= 0 || metaNeko == nekoId || (metaNeko == 0 && plotType == 1 && nekoId == 1002);
            if (typeMatch && nekoMatch) {
                matched.add(pid);
            }
        }
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeSint(1, 0)
                .writeSint(2, nekoId)
                .writeInt(3, plotType)
                .writeInt(4, startPos)
                .writeInt(5, endPos);
        if (!matched.isEmpty() && startPos < matched.size()) {
            int lastIdx = Math.min(matched.size() - 1, endPos);
            for (int idx = startPos; idx <= lastIdx; idx++) {
                rsp.writeMsg(6, builders.buildNkPlotDataMsg(save, matched.get(idx)));
            }
        }
        sendPacket(out, 3108, rsp.toByteArray(), seqId);
    }

    private void handlePlotLoadSession(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int plotId = f.getInt(1, 0);
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
        if (plotId > 0) {
            rsp.writeMsg(2, builders.buildNkPlotDataMsg(save, plotId));
        } else {
            rsp.writeMsg(2, ProtoWire.writer().writeInt(1, 0));
        }
        sendPacket(out, 3110, rsp.toByteArray(), seqId);
    }

    private boolean handlePlotStartPrayCost(OutputStream out, LocalSave save, int pid) throws IOException {
        if (pid <= 0) return true;
        if (save.isFullTest() || save.getIntList("completed_plots", Compat.listOf()).contains(pid)
                || save.getCounterMap("plot_paid", String.valueOf(pid), 0) > 0) {
            return true;
        }
        int cost = tables.plotPrayPowerCosts.getOrDefault(pid, 0);
        if (cost > 0) {
            int cur = save.getInt("pray_power_cur", 0);
            if (cur < cost) return false;
            save.addPrayPower(-cost);
            save.setCounterMap("plot_paid", String.valueOf(pid), 1);
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                    true, false, false), 0);
        }
        return true;
    }

    private void finishPlotWithSnapshotSync(OutputStream out, LocalSave save, int pid,
                                              ProtoWire.Writer rsp, int rwFieldNum) throws IOException {
        if (pid <= 0) return;
        SyncSnapshot snap = snapshotSyncState(save);
        save.addUniqueInt("completed_plots", pid);
        int finRewardId = tables.plotFinishRewards.getOrDefault(pid, 0);
        if (finRewardId > 0 && save.getCounterMap("one_shot_claimed", "plot_fin_" + pid, 0) == 0) {
            save.setCounterMap("one_shot_claimed", "plot_fin_" + pid, 1);
            for (GameTables.CostItem rw : tables.generalRewards.getOrDefault(finRewardId, Compat.listOf())) {
                grantReward(save, rsp, rwFieldNum, rw.type(), rw.param(), rw.count());
            }
        }
        boolean eChg = updateEntrustPlotWatched(save, pid);
        pushSyncIfChanged(out, save, snap, Compat.listOf(), true, true, eChg, false, false, false);
    }

    private boolean updateEntrustPlotWatched(LocalSave save, int pid) {
        if (pid <= 0) return false;
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            boolean match21 = sc.type() == 21 && (sc.param1() == pid || (sc.supplyParam() > 0 && sc.supplyParam() == pid));
            boolean match22 = sc.type() == 22 && sc.param1() == pid;
            if (match21 || match22) {
                int target = PayloadBuilders.subQuestTarget(sc);
                if (save.getEntrustSubProgress(subId) < target) {
                    save.setEntrustSubProgress(subId, target);
                    changed = true;
                }
            }
        }
        return changed;
    }
}
