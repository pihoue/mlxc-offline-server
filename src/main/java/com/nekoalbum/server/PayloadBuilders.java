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
        return buildRewardData(type, typeId, count, 0);
    }

    public byte[] buildRewardData(int type, int typeId, int count, int optionField) {
        ProtoWire.Writer w = ProtoWire.writer()
                .writeSint(1, type)
                .writeInt(3, typeId)
                .writeInt(4, Math.max(1, count));
        if (optionField > 0) w.writeInt(5, optionField);
        return w.toByteArray();
    }

    public byte[] buildSingleNekoActions(int nekoId) {
        return buildSingleNekoActions(activeSave(), nekoId);
    }

    public byte[] buildSingleNekoActions(LocalSave save, int nekoId) {
        return buildSingleNekoActionsInternal(save, nekoId, null, null, null);
    }

    /**
     * Builds PVE/stage {@code single_neko_actions} using original stage, music, fashion, tag, and attr tables,
     * writing summary totals into {@code outSummary} ({@code [nekoAllScore, actions, neko, fashion, eval, musicAdd, treasureAdd]}).
     */
    public byte[] buildPveSingleNekoActions(LocalSave save, int nekoId, GameTables.PveLevelCfg pcfg,
                                            List<Integer> overrideFashions, long[] outSummary) {
        return buildSingleNekoActionsInternal(save, nekoId, pcfg, overrideFashions, outSummary);
    }

    private byte[] buildSingleNekoActionsInternal(LocalSave save, int nekoId, GameTables.PveLevelCfg pcfg,
                                                  List<Integer> overrideFashions, long[] outSummary) {
        ProtoWire.Writer acts = ProtoWire.writer();
        List<Integer> chosen = save != null ? save.getIntList("action_group_1", Compat.listOf()) : Compat.listOf();
        if (chosen.isEmpty()) {
            chosen = save != null ? save.getUnlockedDanceActions(nekoId) : tables.getDefaultBornActions(nekoId);
        }
        GameTables.DanceMusicCfg music = pcfg != null ? tables.danceMusics.get(pcfg.musicId()) : null;
        GameTables.DanceStageCfg stage = pcfg != null ? tables.danceStages.get(pcfg.stageId()) : null;
        int slotLimit = (music != null && music.slots() > 0) ? music.slots() : 20;
        int defExp = (save != null && save.isFullTest()) ? 100 : 0;
        int[] nekoAttrs = getNekoAbilities(save, nekoId);
        int[] nekoTags = getNekoTags(save, nekoId);

        int[] attrLvs = new int[4];
        int[] attrPcts = new int[4];
        for (int t = 1; t <= 4; t++) {
            attrLvs[t - 1] = tables.nekoAttrLevel(t, nekoAttrs[t - 1]);
            attrPcts[t - 1] = tables.nekoAttrAddPct(t, nekoAttrs[t - 1]);
        }
        int strAdd = attrPcts[0] + tables.strengthAddPercentForExp(nekoAttrs[0]);
        int rhyAdd = attrPcts[1];
        int perfAdd = attrPcts[2];
        int harmAdd = attrPcts[3];

        List<Integer> worn = (overrideFashions != null && !overrideFashions.isEmpty())
                ? overrideFashions
                : (save != null ? save.getWearingFashions(nekoId, 2) : tables.defaultWearFashionIds(nekoId));
        if (worn.isEmpty() && save != null) {
            worn = save.getWearingFashions(nekoId, 1);
        }

        double rawFashion = 0.0;
        Map<Integer, Integer> matchedClothTags = new LinkedHashMap<>();
        int stageT1 = stage != null ? stage.tag1() : 0;
        int stageT2 = stage != null ? stage.tag2() : 0;
        int musicT1 = music != null ? music.tag1() : 0;
        int musicT2 = music != null ? music.tag2() : 0;
        for (int fid : worn) {
            GameTables.FashionCfg fc = tables.fashionConfigs.get(fid);
            if (fc == null) continue;
            int flv = save != null ? save.getCounterMap("fashion_level", String.valueOf(fid), save.isFullTest() ? 5 : 1) : 1;
            int rare = tables.fashionRareLevels.getOrDefault(fid, 1);
            Map<Integer, Integer> ftags = tables.fashionTagScores.getOrDefault(fid, Compat.mapOf());
            int pieceBase = 5 + Math.max(1, rare);
            for (Map.Entry<Integer, Integer> te : ftags.entrySet()) {
                int tid = te.getKey();
                int tval = te.getValue();
                if (tid == stageT1 || tid == stageT2 || tid == musicT1 || tid == musicT2) {
                    matchedClothTags.merge(tid, tval, Integer::sum);
                    pieceBase += Math.min(16, Math.max(2, tval / 25));
                } else {
                    pieceBase += Math.min(6, Math.max(1, tval / 60));
                }
            }
            rawFashion += pieceBase * (1.0 + 0.15 * Math.max(0, flv - 1));
        }
        int clothBonusPct = Math.min(35, (int) Math.round(rawFashion / 8.0));

        int curHp = save != null ? save.getCounterMap("neko_hp", String.valueOf((long) nekoId * 1000L + 1L),
                tables.commonInt("NEKO_BORN_HP_LIMIT", 1000)) : tables.commonInt("NEKO_BORN_HP_LIMIT", 1000);
        int decayRatio = tables.danceBaseInt("action_base_score_use_decay_ratio", 90);
        double rawActionSum = 0.0;
        double rawEvalSum = 0.0;
        int gridIdx = 0;
        int slotSteps = 0;
        Map<Integer, Integer> useCounts = new LinkedHashMap<>();
        if (!chosen.isEmpty()) {
            for (int guard = 0; guard < slotLimit && slotSteps < 10 && !chosen.isEmpty(); guard++) {
                int actId = chosen.get(guard % chosen.size());
                GameTables.DanceActionCfg ac = tables.danceActions.get(actId);
                int actNum = ac != null && ac.num() > 0 ? ac.num() : 1;
                if (gridIdx + actNum > slotLimit) break;
                int exp = save != null ? save.getCounterMap("neko_action_exp", nekoId + "_" + actId, defExp) : 0;
                int baseScore = tables.computeActionScore(actId, exp, nekoAttrs);
                int prevUsed = useCounts.getOrDefault(actId, 0);
                useCounts.put(actId, prevUsed + 1);
                if (prevUsed > 0) {
                    baseScore = (int) Math.max(1L, Math.round(baseScore * Math.pow(decayRatio / 100.0, prevUsed)));
                }
                int evalGrade = (exp >= 80 || attrLvs[1] >= 10) ? 4
                        : (exp >= 30 || attrLvs[1] >= 5) ? 3
                        : (exp >= 10 || guard % 3 == 0) ? 2 : 1;
                int evalPts = switch (evalGrade) {
                    case 4 -> 32;
                    case 3 -> 26;
                    case 2 -> 23;
                    default -> 19;
                };
                int hpCost = ac != null ? Math.max(0, ac.hpCost()) : 0;
                curHp = Math.max(0, curHp - hpCost);
                rawActionSum += baseScore;
                rawEvalSum += evalPts;
                acts.writeMsg(1, ProtoWire.writer()
                        .writeInt(1, actId)
                        .writeInt(2, evalGrade)
                        .writeInt(3, 0)
                        .writeInt(4, baseScore)
                        .writeInt(5, gridIdx)
                        .writeInt(6, clothBonusPct)
                        .writeInt(7, curHp)
                        .writeInt(8, 0));
                gridIdx += actNum;
                slotSteps++;
            }
        }

        long actionsScore = Math.round(rawActionSum * (1.0 + strAdd / 100.0));
        long evaluateScore = Math.round(rawEvalSum * (1.0 + rhyAdd / 100.0));
        long fashionsScore = Math.round(rawFashion * (1.0 + perfAdd / 100.0));

        long tagSum = 0L;
        for (int t = 0; t < 12; t++) {
            int tagId = t + 1;
            int mult = (tagId == stageT1 || tagId == stageT2 || tagId == musicT1 || tagId == musicT2) ? 2 : 1;
            tagSum += (long) nekoTags[t] * mult;
        }
        int uidStar = save != null ? save.getCounterMap("neko_star", String.valueOf((long) nekoId * 1000L + 1L), save.isFullTest() ? 5 : 1) : 1;
        double nekoBase = tagSum * (0.85 + 0.1 * Math.max(0, uidStar - 1));
        long nekoScore = Math.round(nekoBase * (1.0 + harmAdd / 100.0));

        long musicAddScore = 0L;
        if (pcfg != null && !worn.isEmpty() && slotSteps > 0) {
            int mBonus1 = (music != null && music.score1() > 0) ? music.score1() : 0;
            int mBonus2 = (music != null && music.score2() > 0) ? music.score2() : 0;
            double matchFactor = 1.0 + Math.min(2, matchedClothTags.size()) * 0.16;
            musicAddScore = Math.round((1500 + Math.min(1200, mBonus1 + mBonus2)) * matchFactor * (Math.min(10, slotSteps) / 10.0));
            if (worn.size() <= 1 && !matchedClothTags.containsKey(musicT2) && !matchedClothTags.containsKey(stageT1)) {
                musicAddScore = Math.round(musicAddScore * 0.45);
            }
        }

        long treasureAdd = 0L;
        if (save != null) {
            for (Map.Entry<String, Long> te : save.getCounterMapSnapshot("treasure_active").entrySet()) {
                if (te.getValue() > 0) {
                    int tlv = save.getCounterMap("treasure_level", te.getKey(), 1);
                    treasureAdd += 50L * Math.max(1, tlv);
                }
            }
        }

        long coreTotal = actionsScore + nekoScore + fashionsScore + evaluateScore + musicAddScore;
        if (pcfg != null && pcfg.danceAbilityType() >= 1 && pcfg.danceAbilityType() <= 4) {
            int val = nekoAttrs[pcfg.danceAbilityType() - 1];
            if (val >= pcfg.danceAbilityValue()) {
                coreTotal = Math.round(coreTotal * (1.0 + pcfg.danceAbilityRate() / 100.0));
            } else if (pcfg.danceFailRate() > 0) {
                coreTotal = Math.round(coreTotal * Math.max(0.5, 1.0 - pcfg.danceFailRate() / 100.0));
            }
        }
        long nekoAllScore = coreTotal + treasureAdd;

        acts.writeInt(2, coreTotal)
                .writeInt(3, nekoId)
                .writeInt(4, actionsScore)
                .writeInt(5, nekoScore)
                .writeInt(6, fashionsScore)
                .writeInt(7, evaluateScore)
                .writeInt(8, musicAddScore)
                .writeInt(9, strAdd)
                .writeInt(10, rhyAdd)
                .writeInt(11, perfAdd)
                .writeInt(12, harmAdd)
                .writeInt(13, 0)
                .writeInt(14, 0)
                .writeInt(15, 0)
                .writeInt(16, 0)
                .writeInt(17, 0)
                .writeInt(18, treasureAdd);
        if (outSummary != null && outSummary.length >= 7) {
            outSummary[0] = nekoAllScore;
            outSummary[1] = actionsScore;
            outSummary[2] = nekoScore;
            outSummary[3] = fashionsScore;
            outSummary[4] = evaluateScore;
            outSummary[5] = musicAddScore;
            outSummary[6] = treasureAdd;
        }
        return acts.toByteArray();
    }

    public byte[] buildFashionListRsp(int nkId, int sceneId, boolean onlyWearing) {
        return buildFashionListRsp(activeSave(), nkId, sceneId, onlyWearing);
    }

    public byte[] buildFashionListRsp(LocalSave save, int nkId, int sceneId, boolean onlyWearing) {
        Set<Integer> wearing = new HashSet<>(save.getWearingFashions(nkId, sceneId));
        List<Integer> allFids = tables.nekoFashions.getOrDefault(nkId, Compat.listOf());
        Set<Integer> unlocked = save.isFullTest() ? null : new HashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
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
        List<Integer> allFashions = tables.nekoFashions.getOrDefault(typeId, Compat.listOf());
        if (save.isFullTest()) {
            for (int fid : allFashions) {
                int flv = save.getCounterMap("fashion_level", String.valueOf(fid), 5);
                w.writeMsg(10, ProtoWire.writer().writeInt(1, fid).writeInt(2, flv)); // own_fashion
            }
        } else {
            Set<Integer> unlockedFashions = new HashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
            Set<Integer> defaultWear = new HashSet<>(tables.defaultWearFashionIds(typeId));
            for (int i = 0; i < allFashions.size(); i++) {
                int fid = allFashions.get(i);
                if (i == 0 || defaultWear.contains(fid) || unlockedFashions.contains(fid)) {
                    int flv = save.getCounterMap("fashion_level", String.valueOf(fid), 1);
                    w.writeMsg(10, ProtoWire.writer().writeInt(1, fid).writeInt(2, flv)); // own_fashion
                }
            }
        }
        int maxHp = tables.commonInt("NEKO_BORN_HP_LIMIT", 1000) + tables.nekoMaxHpBonus(typeId, star);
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
        int curMot = save.getCounterMap("neko_motivation", String.valueOf(uid), save.defaultNekoMotivation());
        w.writeInt(11, maxHp)           // max_hp (NEKO_BORN_HP_LIMIT=1000)
                .writeInt(12, curHp)    // hp (real time-recovered)
                .writeInt(13, curMot)   // motivation (persisted, max NEKO_MOTIVATION_MAX_VALUE=200)
                .writeInt(14, 0);       // is_injuryed
        int[] baseTags = tables.nekoInitialTags(typeId, save.isFullTest());
        for (int t = 1; t <= 12; t++) {
            int baseVal = baseTags[t - 1];
            int curVal = save.getCounterMap("neko_tag_" + typeId, String.valueOf(t), baseVal);
            w.writeMsg(15, ProtoWire.writer().writeSint(1, t).writeSint(2, curVal));   // tags_info
            w.writeMsg(21, ProtoWire.writer().writeSint(1, t).writeSint(2, baseVal));  // base_tags_info
        }
        int[] nekoAbilities = getNekoAbilities(save, typeId);
        for (int abIdx = 1; abIdx <= 4; abIdx++) {
            w.writeMsg(16, ProtoWire.writer()
                    .writeSint(1, abIdx)
                    .writeSint(2, nekoAbilities[abIdx - 1]));
        }
        GameTables.NekoBasicCfg bcfg = tables.nekoBasics.get(typeId);
        LinkedHashSet<Integer> actionIds = new LinkedHashSet<>();
        if (bcfg != null && !bcfg.bornWithActions().isEmpty()) {
            actionIds.addAll(bcfg.bornWithActions());
        } else {
            actionIds.addAll(tables.getDefaultBornActions(typeId));
        }
        actionIds.addAll(save.getIntList("neko_actions_" + typeId, Compat.listOf()));
        int defActExp = save.isFullTest() ? 100 : 0;
        for (int actId : actionIds) {
            int exp = save.getCounterMap("neko_action_exp", typeId + "_" + actId, defActExp);
            int actExp = save.getCounterMap("neko_action_actexp", typeId + "_" + actId, defActExp);
            w.writeMsg(17, ProtoWire.writer()
                    .writeInt(1, actId)
                    .writeInt(2, exp)
                    .writeInt(3, actExp)); // dance_action_container
        }
        List<GameTables.NekoFormCfg> formCfgs = tables.nekoFormsByNeko.getOrDefault(typeId, Compat.listOf());
        Set<Integer> unlockedForms = new HashSet<>(save.getIntList("unlocked_forms_" + typeId, Compat.listOf()));
        for (GameTables.NekoFormCfg fc : formCfgs) {
            if (fc.fashionId() <= 0) continue;
            if (save.isFullTest() || (fc.formId() == 1 && fc.exFormId() == 0) || unlockedForms.contains(fc.fashionId())) {
                int formQuality = save.getCounterMap("neko_form_quality", String.valueOf(fc.fashionId()),
                        save.isFullTest() ? 3 : Math.max(1, fc.qualityLevel()));
                w.writeMsg(26, ProtoWire.writer().writeInt(1, fc.fashionId()).writeInt(2, formQuality)); // form_info
            }
        }
        String starPrefix = typeId + "_";
        for (String k : save.getCounterMapSnapshot("fashion_star_reward_claimed").keySet()) {
            if (k.startsWith(starPrefix)) {
                try { w.writeInt(24, Integer.parseInt(k.substring(starPrefix.length()))); } catch (NumberFormatException ignored) {}
            }
        }
        for (String k : save.getCounterMapSnapshot("fashion_handbook_claimed").keySet()) {
            try {
                int hbId = Integer.parseInt(k);
                GameTables.FashionHandbookCfg hcfg = tables.fashionHandbooks.get(hbId);
                if (hcfg != null && hcfg.nekoId() == typeId) {
                    w.writeInt(30, hbId);
                }
            } catch (NumberFormatException ignored) {}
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
        for (int fid : save.getIntList("unlocked_fetters", save.isFullTest() ? tables.allFetterIds : Compat.listOf())) {
            syncedFetters.add(fid);
        }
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
            int nekoId = fetterToNeko.getOrDefault(fid, tables.fetterNekoMap.getOrDefault(fid, 0));
            int isEquip = fetterToNeko.containsKey(fid) ? 1 : 0;
            datas.writeMsg(59, ProtoWire.writer()
                    .writeSint(1, fid)
                    .writeSint(2, star)
                    .writeSint(3, lv)
                    .writeSint(4, isEquip)
                    .writeSint(5, nekoId)
                    .writeInt(6, 0));
        }
        return ProtoWire.writer().writeMsg(1, datas).toByteArray();
    }

    public static int subQuestTarget(GameTables.SubEntrustQuestCfg sc) {
        if (sc == null) return 1;
        return switch (sc.type()) {
            // Types whose param2 is an ID, enum, or fixed sub-stage rather than a counter target
            case 10, 25, 29, 35, 51, 57, 61 -> 1;
            default -> sc.param2() > 0 ? sc.param2() : 1;
        };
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
            int target = subQuestTarget(sc);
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
        int curGrp = cfg.groupId();
        int isRewarded = save.getInt("entrust_quest_rewarded", 0) == qid ? 1 : 0;
        List<Integer> finishedAll = save.getIntList("entrust_finished_quests", Compat.listOf());
        boolean groupFinished = save.getInt("entrust_group_pending_claim", 0) == curGrp;
        if (!groupFinished) {
            groupFinished = true;
            boolean hasAny = false;
            for (GameTables.EntrustQuestCfg eq : tables.entrustQuests.values()) {
                if (eq.groupId() == curGrp) {
                    hasAny = true;
                    if (!finishedAll.contains(eq.id())) {
                        groupFinished = false;
                        break;
                    }
                }
            }
            if (!hasAny) groupFinished = false;
        }
        int isGroupRewarded = save.getCounterMap("quest_group_claimed", String.valueOf(curGrp), 0) > 0 ? 1 : 0;
        w.writeSint(2, allDone ? 1 : 0)
                .writeSint(3, isRewarded)
                .writeSint(5, curGrp);
        for (int fqid : finishedAll) {
            GameTables.EntrustQuestCfg fcfg = tables.entrustQuests.get(fqid);
            if (fcfg == null || fcfg.groupId() == curGrp) {
                w.writeSint(6, fqid);
            }
        }
        w.writeSint(7, isGroupRewarded).writeSint(8, groupFinished ? 1 : 0);
        return w.toByteArray();
    }

    /**
     * Builds cmd=1999 (NK_PLAYER_DATA_SYNC) with assets, entrust progress, and any changed props.
     */
    public byte[] buildPlayerDataSyncEntrust(LocalSave save) {
        return buildPlayerDataSyncEntrust(save, Compat.mapOf());
    }

    byte[] buildPlayerDataSyncEntrust(LocalSave save, Map<Integer, Integer> changedProps) {
        return buildPlayerDataSyncTravelUpdate(save, changedProps, Compat.listOf());
    }

    public void writeCreditsExchangeData(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        for (int at : new int[]{11, 12}) {
            long accVal = Math.max(save.getAsset(at), save.getCounterMap("credits_acc", String.valueOf(at), 0));
            int stage = save.getCounterMap("credits_exchange_stage", String.valueOf(at), 0);
            for (GameTables.CreditRewardCfg cr : tables.creditRewards.values()) {
                if (cr.assetType() == at && save.getCounterMap("credit_exchanged", "4209_" + cr.id(), 0) > 0) {
                    stage = Math.max(stage, cr.id());
                }
            }
            if (accVal > 0 || stage > 0) {
                target.writeMsg(fieldNum, ProtoWire.writer()
                        .writeInt(1, at)
                        .writeInt(2, accVal)
                        .writeInt(3, stage));
            }
        }
    }

    public byte[] buildPlayerDataSyncTravelUpdate(LocalSave save, Map<Integer, Integer> changedProps, List<Integer> updatedPhotoIds) {
        return buildPlayerDataSync(save, changedProps, Compat.listOf(), updatedPhotoIds, false, false, true);
    }

    public static ProtoWire.Writer buildCatRepoProto(LocalSave save) {
        ProtoWire.Writer cr = ProtoWire.writer().writeSint(2, 10);
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("cat_repo").entrySet()) {
            try {
                int tid = Integer.parseInt(e.getKey());
                int cnt = e.getValue().intValue();
                if (tid > 0 && cnt > 0) {
                    cr.writeMsg(1, ProtoWire.writer().writeSint(1, tid).writeSint(2, cnt));
                }
            } catch (NumberFormatException ignored) {}
        }
        return cr;
    }

    public byte[] buildPlayerDataSync(LocalSave save,
                                      Map<Integer, Integer> changedProps,
                                      Collection<Integer> updatedNekoTypeIds,
                                      List<Integer> updatedPhotoIds,
                                      boolean includePrayPower,
                                      boolean includeCredits,
                                      boolean includeEntrust) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, false);
    }

    public byte[] buildPlayerDataSync(LocalSave save,
                                      Map<Integer, Integer> changedProps,
                                      Collection<Integer> updatedNekoTypeIds,
                                      List<Integer> updatedPhotoIds,
                                      boolean includePrayPower,
                                      boolean includeCredits,
                                      boolean includeEntrust,
                                      boolean includeCatteryAndRepo) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo, false, false);
    }

    public byte[] buildPlayerDataSync(LocalSave save,
                                      Map<Integer, Integer> changedProps,
                                      Collection<Integer> updatedNekoTypeIds,
                                      List<Integer> updatedPhotoIds,
                                      boolean includePrayPower,
                                      boolean includeCredits,
                                      boolean includeEntrust,
                                      boolean includeCatteryAndRepo,
                                      boolean includeDailyQuests,
                                      boolean includeTreasures) {
        ProtoWire.Writer datas = ProtoWire.writer();
        for (Map.Entry<String, Long> e : save.getAssets().entrySet()) {
            datas.writeMsg(1, ProtoWire.writer()
                    .writeInt(1, Integer.parseInt(e.getKey()))
                    .writeSint(2, e.getValue()));
        }
        changedProps.forEach((id, count) -> datas.writeMsg(2, buildPropItem(id, count)));
        if (updatedNekoTypeIds != null) {
            for (int typeId : updatedNekoTypeIds) {
                if (typeId > 0) datas.writeBytes(5, buildPlayerNekomm(save, typeId));
            }
        }
        if (includeCatteryAndRepo) {
            long now = System.currentTimeMillis() / 1000L;
            for (int cid = 0; cid < 4; cid++) {
                datas.writeBytes(6, buildSavedCattery(save, cid, now));
            }
            datas.writeMsg(29, buildCatRepoProto(save));
        }
        if (includeDailyQuests) {
            writeDailyQuestMsgs(save, datas, 11);
        }
        if (includePrayPower) {
            datas.writeMsg(16, ProtoWire.writer()
                    .writeInt(1, save.getInt("pray_power_cur", save.isFullTest() ? 999 : 0))
                    .writeInt(2, save.getInt("pray_power_total", save.isFullTest() ? 999 : 0))
                    .writeInt(3, save.getInt("pray_power_chip", save.isFullTest() ? 99 : 0)));
        }
        if (includeEntrust) {
            datas.writeBytes(21, buildEntrustQuestData(save));
        }
        if (includeTreasures) {
            writeTreasureInfoMsgs(save, datas, 26);
        }
        if (includeCredits) {
            writeCreditsExchangeData(save, datas, 32);
        }
        for (int pid : updatedPhotoIds) {
            int cnt = save.getCounterMap("travel_photos", String.valueOf(pid), 0);
            if (pid > 0 && cnt > 0) {
                int isRead = save.getCounterMap("travel_photos_read", String.valueOf(pid), 0) > 0 ? 1 : 0;
                datas.writeMsg(38, ProtoWire.writer().writeInt(1, pid).writeInt(2, cnt).writeInt(3, isRead));
            }
        }
        return ProtoWire.writer().writeMsg(1, datas).toByteArray();
    }

    private void writeDailyQuestMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
            int prog = save.getCounterMap("daily_quest_progress", String.valueOf(dq.id()), 0);
            int rewarded = save.getCounterMap("daily_quest_rewarded", String.valueOf(dq.id()), 0);
            target.writeMsg(fieldNum, ProtoWire.writer()
                    .writeInt(1, dq.id())
                    .writeInt(2, prog)
                    .writeSint(3, rewarded));
        }
    }

    private void writeTreasureInfoMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        for (int tid : tables.allTreasureIds) {
            int active = save.getCounterMap("treasure_active", String.valueOf(tid), 0);
            int tlv = save.getCounterMap("treasure_level", String.valueOf(tid), active > 0 ? 1 : 0);
            if (active > 0 || tlv > 0) {
                target.writeMsg(fieldNum, ProtoWire.writer()
                        .writeSint(1, tid)
                        .writeSint(2, active)
                        .writeSint(3, Math.max(1, tlv)));
            }
        }
    }

    private static ProtoWire.Writer buildPropItem(int id, int count) {
        return ProtoWire.writer().writeInt(1, id).writeInt(2, id).writeInt(3, count);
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

    byte[] buildSavedCattery(LocalSave save, int catteryId, long now) {
        synchronized (save) {
            String slot = String.valueOf(catteryId);
            int state = save.getCounterMap("cattery_state", slot, 0);
            if (state == 0) return buildCattery(catteryId, state, 0, 0, 0);
            int breed = save.getCatteryBreed(slot);
            if (state == 1) return buildCattery(catteryId, state, breed, 0, 0);
            long endTime = save.getLongCounterMap("cattery_end_time", slot, 0L);
            GameTables.CatBasicCfg cat = tables.catBasics.get(breed);
            int defDuration = cat != null ? cat.hatchTimeSec() : 0;
            int duration = save.getCounterMap("cattery_duration", slot, defDuration);
            if (state == 2 && endTime > 0L && now >= endTime) {
                state = 3; // CS_HATCHED
                save.setCounterMap("cattery_state", slot, state);
            }
            return buildCattery(catteryId, state, breed, endTime, duration);
        }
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
                    backpack.writeMsg(1, buildPropItem(pid, cnt));
                }
            }
        } else {
            for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("backpack").entrySet()) {
                try {
                    int pid = Integer.parseInt(e.getKey());
                    int cnt = e.getValue().intValue();
                    if (pid > 0 && cnt > 0) {
                        backpack.writeMsg(1, buildPropItem(pid, cnt));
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
            GameTables.EmploySlotCfg slot = tables.employSlots.get(employId);
            int workId;
            if (slot != null && !slot.workPool().isEmpty()) {
                workId = slot.workPool().get((i + Math.abs(refreshSeed) * (i + 1)) % slot.workPool().size()).id();
            } else {
                int workIdx = (i + Math.abs(refreshSeed) * Math.max(1, tables.allEmployIds.size())) % tables.allWorkIds.size();
                workId = tables.allWorkIds.get(workIdx);
            }
            GameTables.WorkCfg wcfg = tables.workConfigs.get(workId);
            int fullEarn = (wcfg != null && wcfg.intervalSec() > 0)
                    ? (wcfg.durationSec() / wcfg.intervalSec()) * wcfg.earnPerTick()
                    : 0;
            int defUnlocked = (slot != null && slot.isBornOpen()) || i == 0 ? 1 : 0;
            int unlocked = save.getCounterMap("employ_unlocked", String.valueOf(employId), defUnlocked);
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
        int interval = wcfg != null ? Math.max(1, wcfg.intervalSec()) : 1;
        int earnPerTick = wcfg != null ? wcfg.earnPerTick() : 0;
        int duration = wcfg != null ? Math.max(0, wcfg.durationSec()) : 0;
        int fullEarn = wcfg != null ? Math.max(earnPerTick, (duration / interval) * earnPerTick) : 0;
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
        int remainRefresh = tables.secondsUntilNextPeriod(tables.employRefreshTimes);
        w.writeInt(9, remainRefresh).writeInt(10, refreshLeft);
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
        long masterUid = save.getMasterNekoUid();
        int plotRoute = save.getInt("plot_route", save.isFullTest() ? 2 : 999);
        int lobbyId = save.getInt("lobby_id", 1);
        int days = save.getInt("days", save.isFullTest() ? 7 : 1);
        int tutorialSkip = save.getInt("tutorial_skip", save.isFullTest() ? 1 : 0);

        ProtoWire.Writer nekommData = ProtoWire.writer();
        List<Integer> ownedNekos = save.getUnlockedNekoTypeIds();
        for (int typeId : ownedNekos) {
            nekommData.writeBytes(1, buildPlayerNekomm(save, typeId));
        }
        int defTravelGroup = save.getInt("default_travel_group", tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
        int arenaDanceTimes = save.getCounterMap("daily_arena", "count", 0);
        nekommData.writeInt(2, 0).writeInt(4, defTravelGroup).writeInt(5, arenaDanceTimes);
        for (int typeId : ownedNekos) {
            int bg = save.getCounterMap("neko_bg", String.valueOf(typeId),
                    tables.nekoDefaultBgIds.getOrDefault(typeId, 0));
            if (bg > 0) {
                nekommData.writeMsg(6, ProtoWire.writer().writeInt(1, typeId).writeInt(2, bg));
            }
        }

        byte[] backpackBytes = buildBackpack(save);

        int maxDailyTouch = tables.commonInt("FAVORABILITY_REWARD_NUM", 10);
        int touchUsed = 0;
        for (Long v : save.getCounterMapSnapshot("neko_touch_used").values()) {
            if (v != null && v > 0) touchUsed += v.intValue();
        }
        int maxDailyProp = tables.commonInt("PROP_REWARD_NUM", 5);
        int propDropUsed = save.getCounterMap("neko_prop_drop_used", "count", 0);
        int maxArLimit = tables.commonInt("ARPHOTO_REWARD_NUM", 5);
        int arUsed = save.getCounterMap("ar_photo_daily", "count", 0);
        int maxArGoldLimit = tables.commonInt("ARPHOTO_GOLDCOIN_NUM", 5);
        int arGoldUsed = save.getCounterMap("ar_gold_daily", "count", 0);
        int sendPhotoLimit = Math.max(0, tables.commonInt("GIVE_TRAVEL_PHOTOS_LIMIT", 10)
                - save.getCounterMap("give_photo_daily", "count", 0));
        ProtoWire.Writer limitNums = ProtoWire.writer()
                .writeInt(1, save.isFullTest() ? tables.commonInt("STEPS_CONVERT_LIMIT", 8000) : 0)
                .writeInt(2, save.isFullTest() ? tables.commonInt("STEPS_CONVERT_LIMIT", 8000) : 0)
                .writeInt(3, 0)
                .writeInt(4, Math.max(0, maxDailyTouch - touchUsed))
                .writeInt(5, Math.max(0, maxDailyProp - propDropUsed))
                .writeInt(6, Math.max(0, maxArLimit - arUsed))
                .writeInt(7, Math.max(0, maxArGoldLimit - arGoldUsed))
                .writeInt(8, zeroTime)
                .writeInt(9, now)
                .writeInt(10, sendPhotoLimit);

        ProtoWire.Writer prayPower = ProtoWire.writer()
                .writeInt(1, save.getInt("pray_power_cur", save.isFullTest() ? 999 : 0))
                .writeInt(2, save.getInt("pray_power_total", save.isFullTest() ? 999 : 0))
                .writeInt(3, save.getInt("pray_power_chip", save.isFullTest() ? 99 : 0));

        ProtoWire.Writer tutorialData = ProtoWire.writer().writeInt(1, tutorialSkip);
        for (int tid : save.getIntList("tutorial_ids", Compat.listOf())) {
            tutorialData.writeInt(2, tid);
        }
        List<Integer> completedPlots = save.getIntList("completed_plots", Compat.listOf());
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
        writeDailyQuestMsgs(save, dailyQuestsData, 1);

        List<Integer> signedDays = save.getIntList("sign_in_days", Compat.listOf());
        ProtoWire.Writer signInData = ProtoWire.writer().writeBool(1, signedDays.size() >= 7);
        for (int d = 1; d <= 7; d++) {
            signInData.writeMsg(2, ProtoWire.writer().writeInt(1, d).writeBool(2, signedDays.contains(d)));
        }

        List<Integer> cumSignedDays = save.getIntList("cumulative_sign_in_days", Compat.listOf());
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
            player.writeBytes(8, buildSavedCattery(save, cid, now));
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

        List<Integer> unlockedBuilds = save.getIntList("unlocked_builds", Compat.listOf());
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

        writeTreasureInfoMsgs(save, player, 40);

        for (int cgId : save.getUnlockedCgIds()) {
            player.writeMsg(46, ProtoWire.writer().writeInt(1, cgId).writeInt(2, 1));
        }

        // Sync Secret Garden cooldowns (field 41; Client reads cool_down + collectduration * 3600)
        ProtoWire.Writer gardenData = ProtoWire.writer().writeBool(1, true);
        for (Map.Entry<Integer, GameTables.GardenBlockCfg> ge : tables.gardenBlocks.entrySet()) {
            int bid = ge.getKey();
            long startTs = save.getLongCounterMap("garden_block_start_ts", String.valueOf(bid), 0L);
            long cdVal = (startTs > 0 && startTs + ge.getValue().cooldownSec() > now) ? startTs : 0L;
            gardenData.writeMsg(3, ProtoWire.writer().writeInt(1, bid).writeInt(2, cdVal));
        }
        player.writeMsg(41, gardenData);

        for (int optId : save.getIntList("shop_event_triggered", Compat.listOf())) {
            player.writeInt(50, optId);
        }
        Map<String, Long> seSnap = save.getCounterMapSnapshot("special_event_counts");
        if (!seSnap.isEmpty()) {
            ProtoWire.Writer seData = ProtoWire.writer();
            for (Map.Entry<String, Long> e : seSnap.entrySet()) {
                try {
                    seData.writeMsg(1, ProtoWire.writer()
                            .writeInt(1, Integer.parseInt(e.getKey()))
                            .writeInt(2, e.getValue().intValue()));
                } catch (NumberFormatException ignored) {}
            }
            player.writeMsg(51, seData);
        }
        player.writeMsg(52, buildTravelAlbumInfo(save));
        writeEggDaily(save, player, 53, "color_egg_daily");
        writeEggDaily(save, player, 54, "function_color_egg_daily");
        int normRoutine = Math.max(1, tables.commonInt("HATCH_LOTTERY_GENERAL_POOL_ROUTINE_NUM", 10));
        int upRoutine = Math.max(1, tables.commonInt("HATCH_LOTTERY_UP_POOL_ROUTINE_NUM", 10));
        player.writeMsg(55, ProtoWire.writer()
                .writeInt(1, Math.floorMod(save.getInt("hatch_lottery_normal_count", 0), normRoutine))
                .writeInt(2, Math.floorMod(save.getInt("hatch_lottery_up_count", 0), upRoutine)));
        player.writeMsg(68, buildAlchemyProto(save));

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

        // Sync saved dance action groups (field 18) & visit info (field 63) & work abilities (field 37)
        for (int grpId = 1; grpId <= 3; grpId++) {
            List<Integer> acts = save.getIntList("action_group_" + grpId, Compat.listOf());
            if (!acts.isEmpty()) {
                ProtoWire.Writer gw = ProtoWire.writer().writeInt(1, grpId);
                for (int aid : acts) gw.writeInt(2, aid);
                player.writeMsg(18, gw);
            }
        }
        int visitEnergy = save.getInt("visit_energy", tables.commonInt("VISIT_ENERGY_LIMIT", 3));
        int visitRecharges = save.getCounterMap("visit_recharge_daily", "count", 0);
        player.writeMsg(63, ProtoWire.writer().writeInt(1, visitEnergy).writeInt(3, visitRecharges));
        writeWorkAbilities(save, player, 37);
        player.writeMsg(43, buildCatRepoProto(save));
        writeCreditsExchangeData(save, player, 45);

        return player.toByteArray();
    }

    public int[] getNekoAbilities(LocalSave save, int nekoId) {
        int[] defs = tables.nekoInitialAbilities(nekoId, save != null && save.isFullTest());
        String nk = "neko_ability_" + nekoId;
        return new int[]{
                save != null ? save.getCounterMap(nk, "1", defs[0]) : defs[0],
                save != null ? save.getCounterMap(nk, "2", defs[1]) : defs[1],
                save != null ? save.getCounterMap(nk, "3", defs[2]) : defs[2],
                save != null ? save.getCounterMap(nk, "4", defs[3]) : defs[3]
        };
    }

    public int[] getNekoTags(LocalSave save, int nekoId) {
        int[] defs = tables.nekoInitialTags(nekoId, save != null && save.isFullTest());
        if (save == null) return defs;
        String tk = "neko_tag_" + nekoId;
        for (int t = 1; t <= 12; t++) {
            defs[t - 1] = save.getCounterMap(tk, String.valueOf(t), defs[t - 1]);
        }
        return defs;
    }

    public void writeWorkAbilities(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        if (!tables.workAbilityConfigs.isEmpty()) {
            for (GameTables.WorkAbilityCfg ac : tables.workAbilityConfigs.values()) {
                long stored = save.getLongCounterMap("work_ability_exp", String.valueOf(ac.id()), ac.minExp());
                long abExp = Math.max(ac.minExp(), stored);
                target.writeMsg(fieldNum, ProtoWire.writer().writeInt(1, ac.id()).writeInt(2, abExp));
            }
            return;
        }
        for (int abType = 1; abType <= 12; abType++) {
            long abExp = save.getLongCounterMap("work_ability_exp", String.valueOf(abType), 0L);
            target.writeMsg(fieldNum, ProtoWire.writer().writeInt(1, abType).writeInt(2, abExp));
        }
    }

    public ProtoWire.Writer buildTravelAlbumInfo(LocalSave save) {
        int unlockedPage = Math.max(1, save.getInt("travel_album_unlocked_page", 1));
        ProtoWire.Writer w = ProtoWire.writer().writeInt(1, unlockedPage);
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("travel_photos").entrySet()) {
            try {
                int pid = Integer.parseInt(e.getKey());
                int cnt = Math.max(0, e.getValue().intValue());
                if (pid > 0 && cnt > 0) {
                    int isRead = save.getCounterMap("travel_photos_read", e.getKey(), 0) > 0 ? 1 : 0;
                    w.writeMsg(2, ProtoWire.writer().writeInt(1, pid).writeInt(2, cnt).writeInt(3, isRead));
                }
            } catch (NumberFormatException ignored) {}
        }
        for (int pageId : tables.allTravelAlbumPageIds) {
            if (save.getCounterMap("one_shot_claimed", "3565_" + pageId, 0) > 0) {
                w.writeMsg(3, ProtoWire.writer().writeInt(1, pageId).writeInt(2, 1));
            }
        }
        return w;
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

    private static void writeEggDaily(LocalSave save, ProtoWire.Writer target, int fieldNum, String counterKey) {
        Map<String, Long> snap = save.getCounterMapSnapshot(counterKey);
        if (snap.isEmpty()) return;
        ProtoWire.Writer egg = ProtoWire.writer();
        for (Map.Entry<String, Long> e : snap.entrySet()) {
            try {
                egg.writeMsg(1, ProtoWire.writer()
                        .writeSint(1, Integer.parseInt(e.getKey()))
                        .writeSint(2, e.getValue().intValue()));
            } catch (NumberFormatException ignored) {}
        }
        target.writeMsg(fieldNum, egg);
    }

    public record TravelRouteGiftSummary(boolean hasScene, long startTs, long speedUpSec, long refreshGiftTs,
                                         int usedSpeedTimes, int speedLimit, long goldPerTick,
                                         long accruedGold, int ticks, Map<Integer, Integer> giftBag) {}

    public int computeRouteUnlockedStage(LocalSave save, int gid, List<GameTables.PhotoGroupCfg> ownedInGroup) {
        int stage = save.isFullTest() ? 5 : 0;
        GameTables.TravelRouteUnlockCfg s1 = tables.travelRouteUnlocks.get(gid + "_1");
        if (s1 != null && s1.isDefault() > 0) stage = Math.max(stage, 1);
        int savedStage = save.getCounterMap("route_stage", String.valueOf(gid), 0);
        stage = Math.max(stage, savedStage);
        if (stage == 0 && (!ownedInGroup.isEmpty() || save.getCounterMap("route_exploration", String.valueOf(gid), 0) > 0)) {
            stage = 1;
        }
        if (stage <= 0) return 0;
        int ownedCount = ownedInGroup.size();
        int exp = computeRouteExploration(save, gid, ownedInGroup);
        for (int s = 2; s <= 5; s++) {
            GameTables.TravelRouteUnlockCfg ucfg = tables.travelRouteUnlocks.get(gid + "_" + s);
            if (ucfg == null) continue;
            boolean okPhoto = ucfg.needPhotoCount() > 0 && ownedCount >= ucfg.needPhotoCount();
            boolean okExp = ucfg.exploration1() > 0 && exp >= ucfg.exploration1();
            if (okPhoto || okExp) stage = Math.max(stage, s);
        }
        return Math.min(5, stage);
    }

    public int computeRouteExploration(LocalSave save, int gid, List<GameTables.PhotoGroupCfg> ownedInGroup) {
        int fromPhotos = 0;
        for (GameTables.PhotoGroupCfg pg : ownedInGroup) {
            fromPhotos += Math.max(0, pg.exploration());
        }
        return Math.max(save.getCounterMap("route_exploration", String.valueOf(gid), 0), fromPhotos);
    }

    public List<GameTables.PhotoGroupCfg> collectOwnedPhotosInGroup(LocalSave save, int gid) {
        List<GameTables.PhotoGroupCfg> res = new ArrayList<>();
        Map<String, Long> photos = save.getCounterMapSnapshot("travel_photos");
        for (GameTables.PhotoGroupCfg pg : tables.photoGroupsByGroup.getOrDefault(gid, Compat.listOf())) {
            if (photos.getOrDefault(String.valueOf(pg.photoId()), 0L) > 0L) {
                res.add(pg);
            }
        }
        return res;
    }

    public TravelRouteGiftSummary computeTravelRouteGiftSummary(LocalSave save, long now) {
        long intervalSec = Math.max(60L, tables.commonInt("TRAVEL_GIFT_INTERVAL_TIME", 30) * 60L);
        long maxAccumSec = Math.max(intervalSec, tables.commonInt("TRAVEL_GIFT_TIME_MAX", 24) * 3600L);
        boolean hasScene = false;
        long goldPerTick = 0L;
        for (int gid : tables.travelRouteGroups.keySet()) {
            List<GameTables.PhotoGroupCfg> owned = collectOwnedPhotosInGroup(save, gid);
            int stage = computeRouteUnlockedStage(save, gid, owned);
            if (stage > 0 && !owned.isEmpty()) {
                hasScene = true;
                goldPerTick += tables.resolveTravelRouteGiftGoldPerTick(gid, owned.size());
            }
        }
        int usedSpeed = save.getCounterMap("daily_travel_gift_speedup_used", "count", 0);
        int speedLimit = Math.max(tables.commonInt("TRAVEL_GIFT_SPEED_TIMES_LIMIT", 5),
                tables.travelGiftSpeedPrices.isEmpty() ? 5 : Collections.max(tables.travelGiftSpeedPrices.keySet()));
        long pendingGold = Math.max(0L, save.getLong("travel_route_gift_gold_pending", 0L));
        Map<Integer, Integer> bag = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("travel_gift_bag").entrySet()) {
            try {
                int pid = Integer.parseInt(e.getKey());
                int cnt = e.getValue().intValue();
                if (pid > 0 && cnt > 0) bag.put(pid, cnt);
            } catch (NumberFormatException ignored) {}
        }
        if (!hasScene) {
            return new TravelRouteGiftSummary(false, 0L, 0L, now + intervalSec, usedSpeed, speedLimit, 0L, pendingGold, 0, bag);
        }
        long startTs = save.getLong("travel_route_gift_last_ts", 0L);
        if (startTs <= 0L) {
            startTs = now;
            save.put("travel_route_gift_last_ts", startTs);
        }
        long speedUpSec = Math.max(0L, save.getLong("travel_route_gift_speedup_sec", 0L));
        long elapsed = Math.min(maxAccumSec, Math.max(0L, (now - startTs) + speedUpSec));
        int ticks = (int) (elapsed / intervalSec);
        long accruedGold = pendingGold + (long) ticks * goldPerTick;
        long nextRefresh = startTs + (long) (ticks + 1) * intervalSec - speedUpSec;
        return new TravelRouteGiftSummary(true, startTs, speedUpSec, Math.max(now, nextRefresh),
                usedSpeed, speedLimit, goldPerTick, accruedGold, ticks, bag);
    }

    public byte[] buildTravelRouteDataRsp(LocalSave save, long now) {
        TravelRouteGiftSummary gift = computeTravelRouteGiftSummary(save, now);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (int gid : tables.travelRouteGroups.keySet()) {
            List<GameTables.PhotoGroupCfg> owned = collectOwnedPhotosInGroup(save, gid);
            int stage = computeRouteUnlockedStage(save, gid, owned);
            if (stage <= 0) continue;
            int exp = computeRouteExploration(save, gid, owned);
            ProtoWire.Writer ri = ProtoWire.writer()
                    .writeInt(1, gid)
                    .writeInt(2, exp)
                    .writeInt(3, stage);
            for (int s = 1; s <= stage; s++) {
                if (save.getCounterMap("one_shot_claimed", "3933_" + gid + "_" + s, 0) > 0) {
                    ri.writeInt(4, s);
                }
            }
            if (!owned.isEmpty()) {
                ri.writeMsg(5, ProtoWire.writer().writeInt(1, 1).writeInt(2, owned.size()));
            }
            for (GameTables.PhotoGroupCfg pg : owned) {
                ProtoWire.Writer si = ProtoWire.writer().writeInt(1, pg.photoId());
                List<Integer> nekos = save.getIntList("route_scene_nekos_" + gid + "_" + pg.photoId(), Compat.listOf());
                if (nekos.isEmpty()) {
                    si.writeInt(2, tables.commonInt("FAKE_TRAVEL_NEKO_ID", 1010));
                } else {
                    for (int nk : nekos) si.writeInt(2, nk);
                }
                si.writeMsg(3, ProtoWire.writer().writeInt(1, 1).writeInt(2, 1));
                ri.writeMsg(6, si);
            }
            rsp.writeMsg(2, ri);
        }
        rsp.writeInt(3, gift.refreshGiftTs());
        if (!gift.giftBag().isEmpty()) {
            ProtoWire.Writer bagW = ProtoWire.writer();
            gift.giftBag().forEach((pid, cnt) -> bagW.writeMsg(1, buildPropItem(pid, cnt)));
            rsp.writeMsg(4, bagW);
        }
        rsp.writeInt(5, gift.startTs());
        rsp.writeInt(6, gift.speedUpSec());
        rsp.writeInt(7, gift.usedSpeedTimes());
        rsp.writeInt(8, gift.accruedGold());
        return rsp.toByteArray();
    }

    public static ProtoWire.Writer buildAlchemyProto(LocalSave save) {
        ProtoWire.Writer alc = ProtoWire.writer();
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("alchemy_neko_exp").entrySet()) {
            try {
                alc.writeMsg(1, ProtoWire.writer()
                        .writeInt(1, Integer.parseInt(e.getKey()))
                        .writeInt(2, e.getValue().intValue()));
            } catch (NumberFormatException ignored) {}
        }
        for (int rid : save.getIntList("alchemy_unlocked_recipes", Compat.listOf())) {
            alc.writeInt(2, rid);
        }
        return alc;
    }
}
