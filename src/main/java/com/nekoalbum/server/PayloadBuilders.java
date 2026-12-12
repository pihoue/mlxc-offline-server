package com.nekoalbum.server;

import java.time.*;
import java.util.*;

/**
 * Constructs core Protobuf payloads for login, catgirls, fashions, dance performances, and rewards.
 */
public final class PayloadBuilders {
    private final GameTables tables;
    private final AccountManager accounts;

    public PayloadBuilders(GameTables tables, AccountManager accounts) {
        this.tables = tables;
        this.accounts = accounts;
    }

    private LocalSave activeSave() {
        return accounts.getActiveSave();
    }

    public byte[] buildPingRsp(long pingId) {
        long nowS = System.currentTimeMillis() / 1000L;
        long nowNs = System.nanoTime();
        return ProtoWire.writer()
                .writeInt(1, pingId)
                .writeInt(2, nowS)
                .writeInt(3, nowNs)
                .toByteArray();
    }

    public byte[] buildUnlockFunctionListRsp(LocalSave save) {
        ProtoWire.Writer w = ProtoWire.writer();
        for (int fid : save.getUnlockedFunctionIds()) {
            w.writeSint(1, fid);
        }
        return w.toByteArray();
    }

    public byte[] buildRewardData(int type, int typeId, int count) {
        return ProtoWire.writer()
                .writeSint(1, type)
                .writeInt(3, typeId)
                .writeInt(4, Math.max(1, count))
                .toByteArray();
    }

    public byte[] buildSingleNekoActions(int nekoId) {
        ProtoWire.Writer acts = ProtoWire.writer();
        for (int g = 1; g <= 4; g++) {
            ProtoWire.Writer sa = ProtoWire.writer()
                    .writeInt(1, 1000 + g)
                    .writeInt(2, 1)
                    .writeInt(3, 1)
                    .writeInt(4, 5000)
                    .writeInt(5, g)
                    .writeInt(6, 0)
                    .writeInt(7, 100)
                    .writeInt(8, 500);
            acts.writeMsg(1, sa);
        }
        acts.writeInt(2, 30000)
                .writeInt(3, nekoId)
                .writeInt(4, 20000)
                .writeInt(5, 5000)
                .writeInt(6, 3000)
                .writeInt(7, 2000);
        return acts.toByteArray();
    }

    public byte[] buildFashionListRsp(int nkId, int sceneId, boolean onlyWearing) {
        return buildFashionListRsp(activeSave(), nkId, sceneId, onlyWearing);
    }

    public byte[] buildFashionListRsp(LocalSave save, int nkId, int sceneId, boolean onlyWearing) {
        Set<Integer> wearing = new HashSet<>(save.getWearingFashions(nkId, sceneId));
        List<Integer> allFids = tables.nekoFashions.getOrDefault(nkId, List.of());
        Set<Integer> unlocked = save.isFullTest() ? null : new HashSet<>(save.getIntList("unlocked_fashions", List.of()));
        int defaultLv = save.isFullTest() ? 5 : 1;
        ProtoWire.Writer w = ProtoWire.writer().writeSint(1, 0);
        for (int i = 0; i < allFids.size(); i++) {
            int fid = allFids.get(i);
            if (unlocked != null && i > 0 && !unlocked.contains(fid)) continue;
            if (onlyWearing && !wearing.contains(fid)) continue;
            int lv = save.getCounterMap("fashion_level", String.valueOf(fid), defaultLv);
            ProtoWire.Writer fi = ProtoWire.writer()
                    .writeInt(1, fid)
                    .writeInt(2, wearing.contains(fid) ? 1 : 0)
                    .writeInt(3, lv);
            w.writeMsg(2, fi);
        }
        w.writeInt(3, nkId).writeInt(4, sceneId);
        return w.toByteArray();
    }

    public byte[] buildPlayerNekomm(int typeId) {
        return buildPlayerNekomm(activeSave(), typeId);
    }

    public byte[] buildPlayerNekomm(LocalSave save, int typeId) {
        long uid = (long) typeId * 1000L + 1L;
        long now = System.currentTimeMillis() / 1000L;
        long travelEnd = save.getLongCounterMap("neko_travel_end", String.valueOf(uid), 0L);
        int nekoState = travelEnd > now ? 1 : 0; // 1 = NS_TRAVEL, 0 = NS_IDLE
        long endTime = travelEnd > now ? travelEnd : 0L;
        int star = save.getCounterMap("neko_star", String.valueOf(uid), save.isFullTest() ? 5 : 1);
        int favor = save.getCounterMap("neko_favor", String.valueOf(uid), 0);
        int equipFetter = save.getCounterMap("neko_equip_fetter", String.valueOf(typeId), 0);
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, uid)       // uid
                .writeInt(2, typeId)    // type_id
                .writeSint(3, nekoState)// state
                .writeInt(4, endTime)   // end_time
                .writeInt(5, star)      // star
                .writeMsg(6, ProtoWire.writer().writeSint(1, 1).writeSint(2, favor)) // attrs[NAT_FAVOR]
                .writeInt(7, 0);        // step_num

        for (int fid : save.getWearingFashions(typeId, 1)) {
            w.writeInt(8, fid);         // normalFashion
        }
        for (int fid : save.getWearingFashions(typeId, 2)) {
            w.writeInt(9, fid);         // arenaFashion
        }
        List<Integer> allFashions = tables.nekoFashions.getOrDefault(typeId, List.of());
        if (save.isFullTest()) {
            for (int fid : allFashions) {
                int flv = save.getCounterMap("fashion_level", String.valueOf(fid), 5);
                w.writeMsg(10, ProtoWire.writer().writeInt(1, fid).writeInt(2, flv)); // own_fashion
            }
        } else {
            Set<Integer> unlockedFashions = new HashSet<>(save.getIntList("unlocked_fashions", List.of()));
            for (int i = 0; i < allFashions.size(); i++) {
                int fid = allFashions.get(i);
                if (i == 0 || unlockedFashions.contains(fid)) {
                    int flv = save.getCounterMap("fashion_level", String.valueOf(fid), 1);
                    w.writeMsg(10, ProtoWire.writer().writeInt(1, fid).writeInt(2, flv)); // own_fashion
                }
            }
        }
        int maxHp = tables.commonInt("NEKO_BORN_HP_LIMIT", 1000);
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_ADD", 5));
        int storedHp = save.getCounterMap("neko_hp", String.valueOf(uid), maxHp);
        long hpTs = save.getLongCounterMap("neko_hp_ts", String.valueOf(uid), 0L);
        int curHp = storedHp;
        if (curHp < maxHp && hpTs > 0L && now > hpTs) {
            long ticks = (now - hpTs) / hpCircle;
            if (ticks > 0L) {
                curHp = (int) Math.min(maxHp, curHp + ticks * hpAdd);
                save.setCounterMap("neko_hp", String.valueOf(uid), curHp);
                save.setLongCounterMap("neko_hp_ts", String.valueOf(uid), hpTs + ticks * hpCircle);
            }
        }
        int maxMot = tables.commonInt("NEKO_MOTIVATION_MAX_VALUE", 200);
        int curMot = save.getCounterMap("neko_motivation", String.valueOf(uid), maxMot);
        w.writeInt(11, maxHp)           // max_hp (NEKO_BORN_HP_LIMIT=1000)
                .writeInt(12, curHp)    // hp (real time-recovered)
                .writeInt(13, curMot)   // motivation (persisted, max NEKO_MOTIVATION_MAX_VALUE=200)
                .writeInt(14, 0);       // is_injuryed
        int actCount = Math.min(6, tables.allDanceActionIds.size());
        int defActLv = save.isFullTest() ? 100 : 1;
        int defActProf = save.isFullTest() ? 100 : 0;
        for (int i = 0; i < actCount; i++) {
            w.writeMsg(17, ProtoWire.writer()
                    .writeInt(1, tables.allDanceActionIds.get(i))
                    .writeInt(2, defActLv)
                    .writeInt(3, defActProf)); // dance_action_container
        }
        List<Integer> nf = tables.nekoFashions.getOrDefault(typeId, List.of());
        if (!nf.isEmpty()) {
            int formId = nf.get(0);
            int formQuality = save.getCounterMap("neko_form_quality", String.valueOf(formId), save.isFullTest() ? 3 : 1);
            w.writeMsg(26, ProtoWire.writer().writeInt(1, formId).writeInt(2, formQuality)); // form_info
        }
        if (equipFetter > 0) {
            w.writeInt(36, equipFetter);
        }
        return w.toByteArray();
    }

    /**
     * Builds cmd=1999 (NK_PLAYER_DATA_SYNC) pushing unlocked nekomms so FashionDataMgr.ownfashions1/2
     * is populated via RefreshNekoFashion right after login or role creation.
     */
    public byte[] buildPlayerDataSyncNekomms(LocalSave save) {
        ProtoWire.Writer datas = ProtoWire.writer();
        Map<Integer, Integer> fetterToNeko = new HashMap<>();
        for (int typeId : save.getUnlockedNekoTypeIds()) {
            datas.writeBytes(5, buildPlayerNekomm(save, typeId));
            int eq = save.getCounterMap("neko_equip_fetter", String.valueOf(typeId), 0);
            if (eq > 0) fetterToNeko.put(eq, typeId);
        }
        Map<String, Long> fStars = save.getCounterMapSnapshot("fetter_star");
        Map<String, Long> fLevels = save.getCounterMapSnapshot("fetter_level");
        LinkedHashSet<Integer> syncedFetters = new LinkedHashSet<>(fetterToNeko.keySet());
        for (String k : fStars.keySet()) {
            try { syncedFetters.add(Integer.parseInt(k)); } catch (NumberFormatException ignored) {}
        }
        for (String k : fLevels.keySet()) {
            try { syncedFetters.add(Integer.parseInt(k)); } catch (NumberFormatException ignored) {}
        }
        for (int fid : syncedFetters) {
            if (fid <= 0) continue;
            String fk = String.valueOf(fid);
            int star = save.getCounterMap("fetter_star", fk, 1);
            int lv = save.getCounterMap("fetter_level", fk, 1);
            int nekoId = fetterToNeko.getOrDefault(fid, 0);
            datas.writeMsg(59, ProtoWire.writer()
                    .writeSint(1, fid)
                    .writeSint(2, star)
                    .writeSint(3, lv)
                    .writeSint(4, nekoId > 0 ? 1 : 0)
                    .writeSint(5, nekoId)
                    .writeInt(6, 0));
        }
        return ProtoWire.writer().writeMsg(1, datas).toByteArray();
    }

    public byte[] buildEntrustQuestData(LocalSave save) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) {
            return ProtoWire.writer().writeInt(1, 0).toByteArray();
        }
        ProtoWire.Writer w = ProtoWire.writer().writeInt(1, qid);
        boolean allDone = !cfg.subTaskIds().isEmpty();
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            int target = (sc != null && sc.param2() > 0) ? sc.param2() : 1;
            int prog = save.getEntrustSubProgress(subId);
            boolean done = prog >= target;
            if (!done) allDone = false;
            ProtoWire.Writer sw = ProtoWire.writer()
                    .writeInt(1, subId)
                    .writeInt(2, Math.min(prog, target))
                    .writeSint(3, done ? 1 : 0)
                    .writeInt(4, done ? 1 : 0);
            w.writeMsg(4, sw);
        }
        w.writeSint(2, allDone ? 1 : 0)
                .writeSint(3, 0)
                .writeSint(5, cfg.groupId());
        for (int fqid : save.getIntList("entrust_finished_quests", List.of())) {
            w.writeSint(6, fqid);
        }
        w.writeSint(7, 0).writeSint(8, 0);
        return w.toByteArray();
    }

    /**
     * Builds cmd=1999 (NK_PLAYER_DATA_SYNC) pushing updated entrust_quests (field 21) and assets (field 2).
     */
    public byte[] buildPlayerDataSyncEntrust(LocalSave save) {
        ProtoWire.Writer datas = ProtoWire.writer();
        for (Map.Entry<String, Long> e : save.getAssets().entrySet()) {
            datas.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, Integer.parseInt(e.getKey()))
                    .writeSint(2, e.getValue()));
        }
        datas.writeBytes(21, buildEntrustQuestData(save));
        return ProtoWire.writer().writeMsg(1, datas).toByteArray();
    }

    public byte[] buildCattery(int catteryId, int state, int typeId, long endTime, int duration) {
        return ProtoWire.writer()
                .writeSint(1, catteryId)
                .writeInt(2, catteryId)
                .writeInt(3, typeId)
                .writeSint(4, state)
                .writeInt(5, endTime)
                .writeSint(6, duration)
                .toByteArray();
    }

    public byte[] buildBackpack(LocalSave save) {
        ProtoWire.Writer backpack = ProtoWire.writer();
        if (save.isFullTest()) {
            LinkedHashSet<Integer> allPids = new LinkedHashSet<>(tables.starterPropIds);
            for (String k : save.getCounterMapSnapshot("backpack").keySet()) {
                try { allPids.add(Integer.parseInt(k)); } catch (NumberFormatException ignored) {}
            }
            for (int pid : allPids) {
                int cnt = save.getPropCount(pid, 99);
                if (cnt > 0) {
                    backpack.writeMsg(1, ProtoWire.writer().writeInt(1, pid).writeInt(2, pid).writeInt(3, cnt));
                }
            }
        } else {
            for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("backpack").entrySet()) {
                try {
                    int pid = Integer.parseInt(e.getKey());
                    int cnt = e.getValue().intValue();
                    if (pid > 0 && cnt > 0) {
                        backpack.writeMsg(1, ProtoWire.writer().writeInt(1, pid).writeInt(2, pid).writeInt(3, cnt));
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        return backpack.toByteArray();
    }

    /**
     * Builds cmd=2001 (NK_PLAYER_BACKPACK_DATA_SYNC) which must be pushed BEFORE cmd=20002
     * so CmdLobbyLogin.lua picks up BackpackMgrIns:GetBackpackLoginData().
     */
    public byte[] buildBackpackDataSync(long accountId, LocalSave save) {
        return ProtoWire.writer()
                .writeInt(1, accountId)
                .writeBytes(2, buildBackpack(save))
                .toByteArray();
    }

    public void writeEmployList(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        int refreshSeed = save.getInt("work_refresh_seed", 0);
        for (int i = 0; i < tables.allEmployIds.size(); i++) {
            int employId = tables.allEmployIds.get(i);
            int workIdx = (i + refreshSeed * Math.max(1, tables.allEmployIds.size())) % tables.allWorkIds.size();
            int workId = tables.allWorkIds.get(workIdx);
            GameTables.WorkCfg wcfg = tables.workConfigs.get(workId);
            int fullEarn = wcfg != null
                    ? (wcfg.durationSec() / Math.max(1, wcfg.intervalSec())) * wcfg.earnPerTick()
                    : 3600;
            int unlocked = save.getCounterMap("employ_unlocked", String.valueOf(employId), i == 0 ? 1 : 0);
            target.writeMsg(fieldNum, ProtoWire.writer()
                    .writeInt(1, workId)
                    .writeInt(2, fullEarn)
                    .writeInt(3, employId)
                    .writeInt(4, unlocked));
        }
    }

    public int[] computeWorkRuntime(LocalSave save, long now) {
        int workState = save.getInt("work_state", 0);
        if (workState == 0) return new int[]{0, 0, 0, 0};
        long startT = save.getLong("work_start_time", now);
        long endT = save.getLong("work_end_time", startT);
        int wid = save.getInt("work_id", tables.allWorkIds.get(0));
        GameTables.WorkCfg wcfg = tables.workConfigs.get(wid);
        int interval = wcfg != null ? Math.max(1, wcfg.intervalSec()) : 1800;
        int earnPerTick = wcfg != null ? wcfg.earnPerTick() : 300;
        int duration = wcfg != null ? wcfg.durationSec() : 21600;
        int fullEarn = Math.max(earnPerTick, (duration / interval) * earnPerTick);
        int remain = (int) Math.max(0L, endT - now);
        if (workState == 1 && remain == 0) {
            workState = 2; // finished, ready to claim
            save.put("work_state", 2L);
        }
        long elapsed = Math.max(0L, Math.min(duration, now - startT));
        int accrued = (workState == 2) ? fullEarn : Math.min(fullEarn, (int) (elapsed / interval) * earnPerTick);
        return new int[]{workState, remain, accrued, fullEarn};
    }

    public byte[] buildWorkInfo(LocalSave save) {
        long now = System.currentTimeMillis() / 1000L;
        int[] rt = computeWorkRuntime(save, now);
        int workState = rt[0];
        int remain = rt[1];
        int accrued = rt[2];
        int fullEarn = rt[3];
        int maxRefresh = tables.commonInt("WORK_REFRESH_COUNT_MAX", 3);
        int refreshLeft = save.getInt("work_refresh_left", maxRefresh);
        int maxPlayerHp = tables.commonInt("PLAYER_BORN_HP_LIMIT", 2000);
        int pCircle = Math.max(1, tables.commonInt("PLAYER_HP_RECORER_UINT_CIRCLE_TIME", 200));
        int pAdd = Math.max(1, tables.commonInt("PLAYER_HP_RECORER_UINT_CIRCLE_COUNT", 5));
        int curPlayerHp = save.getInt("player_hp", maxPlayerHp);
        long pTs = save.getLong("player_hp_ts", 0L);
        int remainRecover = 0;
        if (curPlayerHp < maxPlayerHp) {
            if (pTs > 0L && now > pTs) {
                long ticks = (now - pTs) / pCircle;
                if (ticks > 0L) {
                    curPlayerHp = (int) Math.min(maxPlayerHp, curPlayerHp + ticks * pAdd);
                    pTs += ticks * pCircle;
                    save.put("player_hp", (long) curPlayerHp);
                    save.put("player_hp_ts", pTs);
                }
            } else if (pTs <= 0L) {
                pTs = now;
                save.put("player_hp_ts", pTs);
            }
            if (curPlayerHp < maxPlayerHp) {
                remainRecover = (int) Math.max(1L, pCircle - Math.max(0L, now - pTs));
            }
        }
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, curPlayerHp)
                .writeInt(2, maxPlayerHp)
                .writeInt(3, remainRecover)
                .writeInt(4, workState)
                .writeInt(5, remain)
                .writeInt(6, accrued);
        if (workState > 0) {
            int wid = save.getInt("work_id", tables.allWorkIds.get(0));
            int eid = save.getInt("work_employ_id", tables.allEmployIds.get(0));
            w.writeMsg(8, ProtoWire.writer()
                    .writeInt(1, wid).writeInt(2, fullEarn).writeInt(3, eid).writeInt(4, 1));
        }
        w.writeInt(9, 3600).writeInt(10, refreshLeft);
        writeEmployList(save, w, 11);
        w.writeInt(12, 0);
        return w.toByteArray();
    }

    public byte[] buildPlayerInfo(long accountId, LocalSave save) {
        long now = System.currentTimeMillis() / 1000L;
        long zeroTime = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond();

        String playerName = save.getString("player_name", save.isFullTest() ? "LocalPlayer" : "新晋铲屎官");
        int level = save.getInt("level", save.isFullTest() ? 30 : 1);
        int iconId = save.getInt("icon_id", 1);
        long masterUid = save.getLong("master_nekomm", save.isFullTest() ? 1001001L : 1014001L);
        int plotRoute = save.getInt("plot_route", save.isFullTest() ? 2 : 999);
        int lobbyId = save.getInt("lobby_id", 1);
        int days = save.getInt("days", save.isFullTest() ? 7 : 1);
        int tutorialSkip = save.getInt("tutorial_skip", save.isFullTest() ? 1 : 0);

        ProtoWire.Writer nekommData = ProtoWire.writer();
        for (int typeId : save.getUnlockedNekoTypeIds()) {
            nekommData.writeBytes(1, buildPlayerNekomm(save, typeId));
        }
        nekommData.writeInt(2, 0).writeInt(4, 1).writeInt(5, 0);

        byte[] backpackBytes = buildBackpack(save);

        int maxDailyTouch = 5;
        int touchUsed = 0;
        for (Long v : save.getCounterMapSnapshot("neko_touch_used").values()) {
            if (v != null && v > 0) touchUsed += v.intValue();
        }
        int maxDailyGifts = tables.commonInt("DAY_GIFT_GIVE_COUNTS", 10);
        int giftUsed = save.getCounterMap("daily_gift_used", "count", 0);
        int arLimit = tables.commonInt("ARPHOTO_REWARD_MAX", 3);
        int sendPhotoLimit = tables.commonInt("GIVE_TRAVEL_PHOTOS_LIMIT", 10);
        ProtoWire.Writer limitNums = ProtoWire.writer()
                .writeInt(1, save.isFullTest() ? 100 : 0)
                .writeInt(2, save.isFullTest() ? 100 : 0)
                .writeInt(3, 0)
                .writeInt(4, Math.max(0, maxDailyTouch - touchUsed))
                .writeInt(5, Math.max(0, maxDailyGifts - giftUsed))
                .writeInt(6, arLimit)
                .writeInt(7, arLimit)
                .writeInt(8, zeroTime)
                .writeInt(9, now)
                .writeInt(10, sendPhotoLimit);

        ProtoWire.Writer prayPower = ProtoWire.writer()
                .writeInt(1, save.getInt("pray_power_cur", save.isFullTest() ? 999 : 0))
                .writeInt(2, save.getInt("pray_power_total", save.isFullTest() ? 999 : 0))
                .writeInt(3, save.getInt("pray_power_chip", save.isFullTest() ? 99 : 0));

        ProtoWire.Writer tutorialData = ProtoWire.writer().writeInt(1, tutorialSkip);
        for (int tid : save.getIntList("tutorial_ids", List.of())) {
            tutorialData.writeInt(2, tid);
        }
        List<Integer> completedPlots = save.getIntList("completed_plots", List.of());
        int lastCompId = completedPlots.isEmpty() ? 0 : completedPlots.get(completedPlots.size() - 1);
        ProtoWire.Writer plotComp = ProtoWire.writer().writeInt(2, lastCompId);
        for (int pid : completedPlots) {
            plotComp.writeMsg(1, ProtoWire.writer().writeInt(1, pid).writeInt(2, now));
        }
        int manStartPlot = tables.commonInt("NOVICE_GUIDE_MAN_START_PLOTID", 10001);
        int womanStartPlot = tables.commonInt("NOVICE_GUIDE_WOMAN_START_PLOTID", 20004);
        ProtoWire.Writer preparePlotMan = ProtoWire.writer().writeInt(1, 0).writeInt(2, manStartPlot);
        ProtoWire.Writer preparePlotWoman = ProtoWire.writer().writeInt(1, 1).writeInt(2, womanStartPlot);
        ProtoWire.Writer preparePlotNone = ProtoWire.writer().writeInt(1, 2).writeInt(2, manStartPlot);

        byte[] entrustQuestsBytes = buildEntrustQuestData(save);

        ProtoWire.Writer dailyQuestsData = ProtoWire.writer();
        for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
            int prog = save.getCounterMap("daily_quest_progress", String.valueOf(dq.id()), 0);
            int rewarded = save.getCounterMap("daily_quest_rewarded", String.valueOf(dq.id()), 0);
            dailyQuestsData.writeMsg(1, ProtoWire.writer()
                    .writeInt(1, dq.id())
                    .writeInt(2, prog)
                    .writeSint(3, rewarded));
        }

        List<Integer> signedDays = save.getIntList("sign_in_days", List.of());
        ProtoWire.Writer signInData = ProtoWire.writer().writeBool(1, signedDays.size() >= 7);
        for (int d = 1; d <= 7; d++) {
            signInData.writeMsg(2, ProtoWire.writer().writeInt(1, d).writeBool(2, signedDays.contains(d)));
        }

        List<Integer> cumSignedDays = save.getIntList("cumulative_sign_in_days", List.of());
        ProtoWire.Writer cumulativeSignIn = ProtoWire.writer()
                .writeBool(1, cumSignedDays.size() >= 7)
                .writeInt(2, Math.max(days, 1));
        for (int d : cumSignedDays) cumulativeSignIn.writeInt(3, d);

        ProtoWire.Writer player = ProtoWire.writer()
                .writeInt(1, accountId)
                .writeString(2, playerName)
                .writeInt(3, level)
                .writeInt(4, iconId)
                .writeInt(5, masterUid)
                .writeInt(6, now - 86400L);

        for (Map.Entry<String, Long> e : save.getAssets().entrySet()) {
            player.writeMsg(7, ProtoWire.writer()
                    .writeInt(1, Integer.parseInt(e.getKey()))
                    .writeSint(2, e.getValue()));
        }

        for (int cid = 0; cid < 4; cid++) {
            String ck = String.valueOf(cid);
            int st = save.getCounterMap("cattery_state", ck, 0);
            int tid = st == 0 ? 0 : save.getCounterMap("cattery_type", ck, 1010);
            long endT = st == 0 ? 0L : save.getLongCounterMap("cattery_end_time", ck, 0L);
            int dur = st == 0 ? 0 : save.getCounterMap("cattery_duration", ck, 2250);
            if (st == 2 && endT > 0L && now >= endT) {
                st = 3; // CS_HATCHED
                save.setCounterMap("cattery_state", ck, 3);
            }
            player.writeBytes(8, buildCattery(cid, st, tid, endT, dur));
        }

        player.writeMsg(9, nekommData)
                .writeBytes(10, backpackBytes)
                .writeMsg(11, limitNums)
                .writeBytes(12, new byte[0])
                .writeMsg(14, plotComp)
                .writeMsg(16, dailyQuestsData)
                .writeBytes(20, buildWorkInfo(save))
                .writeInt(21, days)
                .writeMsg(22, prayPower)
                .writeMsg(23, tutorialData)
                .writeMsg(24, signInData)
                .writeInt(25, tutorialSkip)
                .writeInt(26, lobbyId)
                .writeBytes(27, entrustQuestsBytes)
                .writeMsg(30, preparePlotMan)
                .writeMsg(30, preparePlotWoman)
                .writeMsg(30, preparePlotNone)
                .writeInt(32, plotRoute)
                .writeMsg(36, cumulativeSignIn);

        List<Integer> unlockedBuilds = save.getIntList("unlocked_builds", List.of());
        Map<String, Long> buildSciences = save.getCounterMapSnapshot("build_sciences");
        LinkedHashSet<Integer> buildIds = new LinkedHashSet<>(unlockedBuilds);
        if (buildIds.isEmpty() && !buildSciences.isEmpty()) {
            buildIds.add(tables.allBuildIds.isEmpty() ? 1 : tables.allBuildIds.get(0));
        }
        boolean attachedSciences = false;
        for (int bid : buildIds) {
            ProtoWire.Writer bw = ProtoWire.writer().writeInt(1, bid);
            if (!attachedSciences && !buildSciences.isEmpty()) {
                for (Map.Entry<String, Long> se : buildSciences.entrySet()) {
                    try {
                        int sid = Integer.parseInt(se.getKey());
                        bw.writeMsg(2, ProtoWire.writer().writeInt(1, sid).writeInt(2, se.getValue().intValue()));
                    } catch (NumberFormatException ignored) {}
                }
                attachedSciences = true;
            }
            bw.writeBool(3, true);
            player.writeMsg(33, bw);
        }

        for (Map.Entry<String, Long> ge : save.getCounterMapSnapshot("gashapon_pulls").entrySet()) {
            try {
                int gid = Integer.parseInt(ge.getKey());
                player.writeMsg(38, ProtoWire.writer().writeInt(1, gid).writeInt(2, ge.getValue().intValue()));
            } catch (NumberFormatException ignored) {}
        }

        for (int tid : tables.allTreasureIds) {
            int active = save.getCounterMap("treasure_active", String.valueOf(tid), 0);
            int tlv = save.getCounterMap("treasure_level", String.valueOf(tid), active > 0 ? 1 : 0);
            if (active > 0 || tlv > 0) {
                player.writeMsg(40, ProtoWire.writer()
                        .writeSint(1, tid)
                        .writeSint(2, active)
                        .writeSint(3, Math.max(1, tlv)));
            }
        }

        for (int cgId : save.getUnlockedCgIds()) {
            player.writeMsg(46, ProtoWire.writer().writeInt(1, cgId).writeInt(2, 1));
        }

        // Sync Secret Garden cooldowns (field 41)
        ProtoWire.Writer gardenData = ProtoWire.writer().writeBool(1, true);
        for (int bid : tables.gardenBlocks.keySet()) {
            long readyAt = save.getLongCounterMap("garden_block_ready_at", String.valueOf(bid), 0L);
            gardenData.writeMsg(3, ProtoWire.writer().writeInt(1, bid).writeInt(2, readyAt > now ? readyAt : 0L));
        }
        player.writeMsg(41, gardenData);

        // Sync Food Workshop active slots (field 42, IDs from FoodWorkShopConfig.bytes)
        ProtoWire.Writer foodData = ProtoWire.writer();
        for (int wbId : tables.allFoodWorkshopIds) {
            ProtoWire.Writer wb = ProtoWire.writer().writeInt(1, wbId).writeInt(2, 0);
            for (int slotId = 1; slotId <= 2; slotId++) {
                String sk = wbId + "_" + slotId;
                long readyAt = save.getLongCounterMap("food_slot_ready_at", sk, 0L);
                int foodId = save.getCounterMap("food_slot_food_id", sk, 0);
                long startAt = save.getLongCounterMap("food_slot_start_at", sk, 0L);
                if (readyAt > 0L && foodId > 0) {
                    wb.writeMsg(3, ProtoWire.writer().writeInt(1, slotId).writeInt(2, foodId).writeInt(3, startAt));
                }
            }
            foodData.writeMsg(3, wb);
        }
        player.writeMsg(42, foodData);

        // Sync Alchemy / Refine timer (field 44)
        long alcReady = save.getLong("alchemy_ready_at", 0L);
        long alcStart = save.getLong("alchemy_start_at", 0L);
        ProtoWire.Writer refineData = ProtoWire.writer()
                .writeSint(2, alcReady > now ? alcStart : 0L)
                .writeSint(3, alcReady > now ? Math.max(0L, alcReady - alcStart) : 0L)
                .writeBool(9, true);
        player.writeMsg(44, refineData);

        return player.toByteArray();
    }

    public byte[] buildLobbyLoginRsp(long accountId, LocalSave save) {
        return ProtoWire.writer()
                .writeInt(1, 0)
                .writeBytes(2, buildPlayerInfo(accountId, save))
                .writeInt(3, 0)
                .writeBool(4, save.getBoolean("new_create", false))
                .toByteArray();
    }

    public byte[] buildCreateCharacterRsp(long accountId, LocalSave save) {
        return ProtoWire.writer()
                .writeInt(1, 0)
                .writeBytes(2, buildPlayerInfo(accountId, save))
                .toByteArray();
    }
}
