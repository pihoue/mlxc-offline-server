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

/** 打工与雇员协议。 */
public final class WorkModule extends LobbySupport implements LobbyModule {
    public WorkModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3251 -> { // NK_ASK_EMPLOY_INFO_REQ (EmployWorkRefreshTimeConfig.bytes, result=4)
                int refreshLeft = builders.computeWorkRefreshLeft(save);
                int[] rt = builders.computeWorkRuntime(save, now);
                int remainRefresh = tables.secondsUntilNextPeriod(tables.employRefreshTimes);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, remainRefresh).writeInt(2, refreshLeft);
                builders.writeEmployList(save, rsp, 3);
                rsp.writeInt(4, 0).writeInt(5, rt[0] > 0 ? 1 : 0);
                sendPacket(out, 3252, rsp.toByteArray(), seqId);
            }

            case 3253 -> { // NK_ASK_EMPLOY_REFRESH_INFO_RSP (EmployWorkRefreshTimeConfig.bytes + TET_WORK_REFRESH_TIME=61, result=3)
                int maxRefresh = builders.computeWorkRefreshLimit(save);
                int refreshLeft = builders.computeWorkRefreshLeft(save);
                int remainRefresh = tables.secondsUntilNextPeriod(tables.employRefreshTimes);
                if (refreshLeft <= 0) {
                    sendPacket(out, 3254, ProtoWire.writer().writeInt(1, remainRefresh).writeInt(2, 0).writeInt(3, 1).toByteArray(), seqId);
                    break;
                }
                int usedNow = (maxRefresh - refreshLeft) + 1;
                refreshLeft = Math.max(0, maxRefresh - usedNow);
                save.put("work_refresh_used", (long) usedNow);
                save.put("work_refresh_left", (long) refreshLeft);
                save.put("work_refresh_seed", (long) (save.getInt("work_refresh_seed", 0) + 1));
                sendPacket(out, 3254, ProtoWire.writer().writeInt(1, remainRefresh).writeInt(2, refreshLeft).writeInt(3, 0).toByteArray(), seqId);
            }

            case 3255 -> { // NK_ASK_CUR_WORK_INFO_REQ (result=6)
                int[] rt = builders.computeWorkRuntime(save, now);
                int st = rt[0], remain = rt[1], accrued = rt[2];
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, st).writeInt(2, remain).writeInt(3, accrued);
                if (st > 0) {
                    int wid = save.getInt("work_id", tables.allWorkIds.get(0));
                    int eid = save.getInt("work_employ_id", tables.allEmployIds.get(0));
                    int tickEarn = builders.computeEmployTickEarn(save, tables.workConfigs.get(wid));
                    rsp.writeMsg(5, ProtoWire.writer().writeInt(1, wid).writeInt(2, tickEarn).writeInt(3, eid).writeInt(4, 1));
                }
                rsp.writeInt(6, 0);
                sendPacket(out, 3256, rsp.toByteArray(), seqId);
            }

            case 3257 -> { // NK_GET_WORK_EARN_REQ (WorkMidStopConfig mid-stop ratio + WorkEarnFloat + dropItems + TET_PLAYER_WORK_INCOME)
                int[] rt = builders.computeWorkRuntime(save, now);
                int workState = rt[0];
                int accrued = rt[2];
                int fullEarn = rt[3];
                int wid = save.getInt("work_id", tables.allWorkIds.get(0));
                long startT = save.getLong("work_start_time", now);
                save.put("work_state", 0L);
                save.put("work_start_time", 0L);
                save.put("work_end_time", 0L);
                GameTables.WorkCfg wcfg = tables.workConfigs.get(wid);
                if (workState == 1 && accrued > 0) {
                    int dur = wcfg != null ? Math.max(1, wcfg.durationSec()) : 1;
                    long elapsed = Math.max(0L, Math.min(dur, now - startT));
                    int permille = (int) Math.min(1000L, (elapsed * 1000L) / dur);
                    int goldRatio = tables.resolveWorkMidStopGoldRatio(permille);
                    accrued = (int) Math.max(1L, Math.round(accrued * (goldRatio / 1000.0)));
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (accrued > 0) save.addAssetDelta(1, accrued);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, accrued)
                        .writeInt(3, fullEarn);
                if (accrued > 0) rsp.writeBytes(4, builders.buildRewardData(1, 1, accrued));
                if (workState == 2 && wcfg != null && !wcfg.dropItems().isEmpty()) {
                    for (GameTables.WorkDropItemCfg di : wcfg.dropItems()) {
                        if (ThreadLocalRandom.current().nextInt(1000) < di.probPermille()) {
                            grantReward(save, rsp, 4, 3, di.propId(), Math.max(1, di.maxCount()));
                        }
                    }
                }
                if (wcfg != null && accrued > 0) {
                    int period = wcfg.abilityPeriodSec() > 0 ? wcfg.abilityPeriodSec() : 1800;
                    double ticks = Math.max(1.0, (double) Math.max(period, wcfg.durationSec()) / period);
                    double ratio = fullEarn > 0 ? Math.min(1.0, (double) accrued / fullEarn) : 1.0;
                    if (!wcfg.abilityEarns().isEmpty()) {
                        for (GameTables.WorkAbilityEarnCfg ae : wcfg.abilityEarns()) {
                            GameTables.WorkAbilityCfg ac = tables.workAbilityConfigs.get(ae.abilityId());
                            long minExp = ac != null ? ac.minExp() : 0L;
                            long maxExp = (ac != null && ac.maxExp() > 0) ? ac.maxExp() : 99999L;
                            String abKey = String.valueOf(ae.abilityId());
                            long prevExp = Math.max(minExp, save.getLongCounterMap("work_ability_exp", abKey, minExp));
                            long rawGain = Math.max(1L, Math.round(ticks * ae.expPerPeriod() * ratio));
                            long nextExp = Math.min(maxExp, prevExp + rawGain);
                            long gainExp = Math.max(0L, nextExp - prevExp);
                            save.setLongCounterMap("work_ability_exp", abKey, nextExp);
                            rsp.writeMsg(5, ProtoWire.writer().writeInt(1, ae.abilityId()).writeInt(2, prevExp).writeInt(3, gainExp));
                        }
                    } else if (wcfg.workTypeId() > 0) {
                        int abType = ((wcfg.workTypeId() - 1) % 12) + 1;
                        long prevExp = save.getLongCounterMap("work_ability_exp", String.valueOf(abType), 0L);
                        long gainExp = Math.max(10L, accrued / 10L);
                        save.setLongCounterMap("work_ability_exp", String.valueOf(abType), prevExp + gainExp);
                        rsp.writeMsg(5, ProtoWire.writer().writeInt(1, abType).writeInt(2, prevExp).writeInt(3, gainExp));
                    }
                }
                rsp.writeInt(6, 0);
                save.incrementCounterMap("stats", "work_earn_count", 1, 0);
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (accrued > 0 || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            false, false, false), 0);
                }
                sendPacket(out, 3258, rsp.toByteArray(), seqId);
            }

            case 3261 -> { // NK_EMPLOY_WORK_REQ (enforce real work_state, WorkConfig.bytes & TET_WORK_SLOT/EXPEND)
                int[] curRt = builders.computeWorkRuntime(save, now);
                if (curRt[0] == 1 && curRt[1] > 0) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int eid = f.getInt(2, tables.allEmployIds.get(0));
                int wid = f.getInt(3, tables.allWorkIds.get(0));
                boolean slotUnlocked = save.isFullTest()
                        || (!tables.allEmployIds.isEmpty() && eid == tables.allEmployIds.get(0))
                        || save.getCounterMap("employ_unlocked", String.valueOf(eid), 0) > 0
                        || builders.isEmploySlotUnlockedByTreasure(save, eid);
                if (!slotUnlocked) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                GameTables.WorkCfg wcfg = tables.workConfigs.get(wid);
                if (wcfg == null) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int duration = wcfg.durationSec();
                int hpPeriod = Math.max(1, wcfg.energyPeriodSec());
                int tickEarn = builders.computeEmployTickEarn(save, wcfg);
                int hpTicks = Math.max(1, duration / hpPeriod);
                int perTickHpCost = Math.max(0, wcfg.energyPerTick() - builders.sumOwnedTreasureEffect(save, 1)); // TET_WORK_HP_EXPEND = 1
                int hpCost = perTickHpCost * hpTicks;
                if (!consumePlayerHp(save, hpCost, now)) {
                    sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.put("work_state", 1L); // real working state until work_end_time
                save.put("work_employ_id", (long) eid);
                save.put("work_id", (long) wid);
                save.put("work_start_time", now);
                save.put("work_end_time", now + duration);
                save.incrementCounterMap("stats", "work_count", 1, 0);
                boolean eChg = updateEntrustProgress(save, 2, 0, 1); // EQT_WORK
                boolean dqChg = advanceDailyQuestByType(save, 10, 1); // DQT_WORK
                if (eChg || dqChg) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                ProtoWire.Writer winfo = ProtoWire.writer().writeInt(1, wid).writeInt(2, tickEarn).writeInt(3, eid).writeInt(4, 1);
                sendPacket(out, 3262, ProtoWire.writer().writeInt(1, 0).writeMsg(2, winfo).toByteArray(), seqId);
            }

            case 3263 -> { // NK_UNLOCK_EMPLOY_REQ (require valid EmployConfig ID + unlock cost)
                int eid = f.getInt(2, 1);
                if (!save.isFullTest() && !tables.allEmployIds.contains(eid)) {
                    sendPacket(out, 3264, ProtoWire.writer().writeInt(1, 1).writeInt(2, eid).toByteArray(), seqId);
                    break;
                }
                if (save.getCounterMap("employ_unlocked", String.valueOf(eid), 0) == 0) {
                    GameTables.CostItem cost = tables.employUnlockCosts.get(eid);
                    if (cost != null && !consumeCosts(save, Compat.listOf(cost))) {
                        sendPacket(out, 3264, ProtoWire.writer().writeInt(1, 1).writeInt(2, eid).toByteArray(), seqId);
                        break;
                    }
                    save.setCounterMap("employ_unlocked", String.valueOf(eid), 1);
                }
                sendPacket(out, 3264, ProtoWire.writer().writeInt(1, 0).writeInt(2, eid).toByteArray(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
    }

    private boolean consumePlayerHp(LocalSave save, int cost, long now) {
        if (cost <= 0) return true;
        int[] status = builders.computePlayerWorkHpStatus(save, now);
        int curHp = status[0], maxHp = status[1];
        long ts = save.getLong("player_hp_ts", now);
        if (curHp < cost) return false;
        int nextHp = curHp - cost;
        save.put("player_hp", (long) nextHp);
        save.put("player_hp_ts", (curHp >= maxHp || ts <= 0L) ? now : ts);
        return true;
    }
}
