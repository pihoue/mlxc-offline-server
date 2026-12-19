package com.nekoalbum.server;

import java.time.*;
import java.util.*;
import java.util.function.IntConsumer;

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

    /**
     * RT_CAT 奖励：option_field 携带猫窝槽位（0..3），槽位 0 也必须显式编码，
     * 否则客户端 CmdTravelReceiveReward 会用 nil 索引 catInfos 报错。
     */
    public byte[] buildCatRewardData(int catId, int count, int slot) {
        ProtoWire.Writer w = ProtoWire.writer()
                .writeSint(1, 4)
                .writeInt(3, catId)
                .writeInt(4, Math.max(1, count));
        if (slot >= 0) w.writeInt(5, slot);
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

        int rawSuitAdd = 0;
        for (int t = 0; t < 12; t++) {
            int tagId = t + 1;
            int mult = (tagId == stageT1 || tagId == stageT2 || tagId == musicT1 || tagId == musicT2) ? 2 : 1;
            rawSuitAdd += sumOwnedTreasureEffect(save, 41, -1, tagId) * mult; // TET_SUIT_ATTR = 41
        }
        long actionsScore = Math.round(rawActionSum * (1.0 + strAdd / 100.0));
        long evaluateScore = Math.round(rawEvalSum * (1.0 + rhyAdd / 100.0));
        long fashionsScore = Math.round((rawFashion + rawSuitAdd) * (1.0 + perfAdd / 100.0));

        long tagSum = 0L;
        for (int t = 0; t < 12; t++) {
            int tagId = t + 1;
            int mult = (tagId == stageT1 || tagId == stageT2 || tagId == musicT1 || tagId == musicT2) ? 2 : 1;
            int nekoTagBonus = save != null ? sumOwnedTreasureEffect(save, 43, nekoId, tagId) : 0; // TET_NEKO_TAG_ATTR = 43
            tagSum += (long) (nekoTags[t] + nekoTagBonus) * mult;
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

        long coreTotal = actionsScore + nekoScore + fashionsScore + evaluateScore + musicAddScore;
        if (pcfg != null && pcfg.danceAbilityType() >= 1 && pcfg.danceAbilityType() <= 4) {
            int abilityIdx = pcfg.danceAbilityType();
            int val = nekoAttrs[abilityIdx - 1]
                    + (save != null ? sumOwnedTreasureEffect(save, 42, nekoId, abilityIdx) : 0); // TET_NEKO_ABILITY_ATTR = 42
            if (val >= pcfg.danceAbilityValue()) {
                coreTotal = Math.round(coreTotal * (1.0 + pcfg.danceAbilityRate() / 100.0));
            } else if (pcfg.danceFailRate() > 0) {
                coreTotal = Math.round(coreTotal * Math.max(0.5, 1.0 - pcfg.danceFailRate() / 100.0));
            }
        }
        long treasureAdd = 0L;
        if (save != null) {
            long flatDanceBonus = Math.max(0L, sumOwnedTreasureEffect(save, 80, -1, nekoId)); // TET_DANCE_SCORE_ADD = 80
            int mulDancePermille = Math.max(0, sumOwnedTreasureEffect(save, 79, -1, nekoId)); // TET_DANCE_SCORE_MUL = 79
            long mulDanceBonus = mulDancePermille > 0 ? Math.round(coreTotal * (mulDancePermille / 1000.0)) : 0L;
            treasureAdd = flatDanceBonus + mulDanceBonus;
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
        int nekoState = travelEnd > now ? 1 : save.getCounterMap("neko_state", String.valueOf(uid), 0); // 1 = NS_TRAVEL, 0 = NS_IDLE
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
        int maxHp = computeNekoMaxHp(save, typeId, star);
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = computeNekoHpRecoverPerTick(save, typeId);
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
        Set<Integer> unlockedFashionsSet = new HashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
        for (GameTables.NekoFormCfg fc : formCfgs) {
            if (fc.fashionId() <= 0) continue;
            if (save.isFullTest() || (fc.formId() == 1 && fc.exFormId() == 0)
                    || unlockedForms.contains(fc.fashionId())
                    || unlockedFashionsSet.contains(fc.fashionId())) {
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
        int travelWishId = resolveNekoTravelWishId(save, typeId);
        if (travelWishId > 0) {
            w.writeInt(25, travelWishId); // travel_wish_id
        }
        List<Integer> visFashions = save.getIntList("visual_fashions_" + typeId, Compat.listOf());
        int visUseScene = save.getCounterMap("visual_use_scene", String.valueOf(typeId), 0);
        if (!visFashions.isEmpty() || visUseScene != 0) {
            ProtoWire.Writer vf = ProtoWire.writer();
            for (int fid : visFashions) {
                if (fid > 0) vf.writeInt(1, fid);
            }
            vf.writeInt(2, visUseScene).writeInt(3, 1);
            w.writeMsg(32, vf);
        }
        writeNekoLuggages(save, uid, w);
        return w.toByteArray();
    }

    /**
     * Serializes field 27 (luggages) for player_nekomm across all NEKO_LUGGAGE_TYPE values (1..5),
     * merging legacy "luggage_<uid>" entries into type 1 (NEKO_LUGGAGE_TYPE_TRAVEL).
     */
    private void writeNekoLuggages(LocalSave save, long uid, ProtoWire.Writer w) {
        String uk = String.valueOf(uid);
        for (int lType = 1; lType <= 5; lType++) {
            Map<Integer, Integer> merged = new LinkedHashMap<>();
            if (lType == 1) {
                for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("luggage_" + uk).entrySet()) {
                    addPositiveLuggageEntry(merged, e);
                }
            }
            for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("luggage_" + uk + "_" + lType).entrySet()) {
                addPositiveLuggageEntry(merged, e);
            }
            if (merged.isEmpty()) continue;
            ProtoWire.Writer bp = ProtoWire.writer();
            for (Map.Entry<Integer, Integer> e : merged.entrySet()) {
                int pid = e.getKey();
                bp.writeMsg(1, ProtoWire.writer().writeInt(1, pid).writeInt(2, pid).writeInt(3, e.getValue()));
            }
            w.writeMsg(27, ProtoWire.writer().writeInt(1, lType).writeMsg(3, bp));
        }
    }

    private static void addPositiveLuggageEntry(Map<Integer, Integer> target, Map.Entry<String, Long> e) {
        long val = e.getValue() != null ? e.getValue() : 0L;
        if (val <= 0L) return;
        try {
            int pid = Integer.parseInt(e.getKey());
            if (pid > 0) {
                target.merge(pid, (int) Math.min(Integer.MAX_VALUE, val), Integer::sum);
            }
        } catch (NumberFormatException ignored) {}
    }

    /**
     * Builds cmd=1999 (NK_PLAYER_DATA_SYNC) pushing unlocked nekomms so FashionDataMgr.ownfashions1/2
     * is populated via RefreshNekoFashion right after login or role creation.
     */
    public byte[] buildPlayerDataSyncNekomms(LocalSave save) {
        ProtoWire.Writer datas = ProtoWire.writer();
        for (int typeId : save.getUnlockedNekoTypeIds()) {
            datas.writeBytes(5, buildPlayerNekomm(save, typeId));
        }
        List<int[]> frameProgress = evaluateAndSyncFrames(save, System.currentTimeMillis() / 1000L);
        for (int[] fp : frameProgress) {
            datas.writeMsg(56, ProtoWire.writer().writeInt(1, fp[0]).writeInt(2, fp[1]));
        }
        for (int fid : save.getIntList("frame_red_dots", Compat.listOf())) {
            if (fid > 0) datas.writeInt(58, fid);
        }
        writeFetterInfoMsgs(save, datas, 59);
        writeVisitGiftInfoMsg(save, datas, 54);
        return ProtoWire.writer().writeMsg(1, datas).toByteArray();
    }

    public int resolveNekoTravelWishId(LocalSave save, int typeId) {
        int wish = save.getCounterMap("neko_travel_wish", String.valueOf(typeId), -1);
        if (wish < 0) {
            wish = tables.defaultTravelWishIdForNeko(typeId);
            if (wish > 0) {
                save.setCounterMap("neko_travel_wish", String.valueOf(typeId), wish);
            }
        }
        return Math.max(0, wish);
    }

    public void writeVisitGiftInfoMsg(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        int giftCnt = save.getInt("daily_visit_gift_count", 0);
        int returnGiftCnt = save.getInt("daily_visit_return_gift_count", 0);
        target.writeMsg(fieldNum, ProtoWire.writer()
                .writeInt(1, Math.max(0, giftCnt))
                .writeInt(2, Math.max(0, returnGiftCnt)));
    }

    private void writeFetterInfoMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        Map<Integer, Integer> fetterToNeko = new HashMap<>();
        for (int typeId : save.getUnlockedNekoTypeIds()) {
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
            target.writeMsg(fieldNum, ProtoWire.writer()
                    .writeSint(1, fid)
                    .writeSint(2, star)
                    .writeSint(3, lv)
                    .writeSint(4, isEquip)
                    .writeSint(5, nekoId)
                    .writeInt(6, 0));
        }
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
        for (int at : new int[]{6, 11, 12}) {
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

    public int computeVipLevel(LocalSave save) {
        long cash = Math.max(save.getAsset(6), save.getCounterMap("credits_acc", "6", 0));
        int lv = 0;
        for (GameTables.VipLevelCfg vc : tables.vipLevels) {
            if (cash >= vc.credits()) lv = Math.max(lv, vc.vipLevel());
        }
        return lv;
    }

    public void writeVipData(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        target.writeMsg(fieldNum, ProtoWire.writer().writeSint(1, computeVipLevel(save)));
    }

    public byte[] buildPlayerDataSyncTravelUpdate(LocalSave save, Map<Integer, Integer> changedProps, List<Integer> updatedPhotoIds) {
        return buildPlayerDataSync(save, changedProps, Compat.listOf(), updatedPhotoIds, false, false, true);
    }

    public int catDepotCapacity(LocalSave save, long now) {
        int cap = Math.max(1, tables.commonInt("CATTERY_REPO_DEFAULT_CAPACITY", 40));
        if (save.isMonthCardActive(1, now)) {
            cap += Math.max(0, tables.commonInt("CATTERY_REPO_MONTH_CARD", 10));
        }
        return cap;
    }

    public int countCatDepotCats(LocalSave save) {
        long total = 0L;
        for (long cnt : save.getCounterMapSnapshot("cat_repo").values()) {
            if (cnt > 0) total += cnt;
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    public ProtoWire.Writer buildCatRepoProto(LocalSave save) {
        long now = System.currentTimeMillis() / 1000L;
        ProtoWire.Writer cr = ProtoWire.writer().writeSint(2, catDepotCapacity(save, now));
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
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, includeAttrs, false, false, false, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs,
                                      boolean includeVisit,
                                      boolean includePhotoCollect,
                                      boolean includeFetters,
                                      boolean includeFrameRd) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, includeAttrs,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                false, false, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs,
                                      boolean includeVisit,
                                      boolean includePhotoCollect,
                                      boolean includeFetters,
                                      boolean includeFrameRd,
                                      boolean includeLimitNums,
                                      boolean includePhotosInfo,
                                      boolean includeAlchemy) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, includeAttrs,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                includeLimitNums, includePhotosInfo, includeAlchemy,
                false, false, false, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs,
                                      boolean includeVisit,
                                      boolean includePhotoCollect,
                                      boolean includeFetters,
                                      boolean includeFrameRd,
                                      boolean includeLimitNums,
                                      boolean includePhotosInfo,
                                      boolean includeAlchemy,
                                      boolean includeDays,
                                      boolean includeColorEgg,
                                      boolean includePanelEgg,
                                      boolean includeVisionScene) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, includeAttrs,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                includeLimitNums, includePhotosInfo, includeAlchemy,
                includeDays, includeColorEgg, includePanelEgg, includeVisionScene,
                false, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs,
                                      boolean includeVisit,
                                      boolean includePhotoCollect,
                                      boolean includeFetters,
                                      boolean includeFrameRd,
                                      boolean includeLimitNums,
                                      boolean includePhotosInfo,
                                      boolean includeAlchemy,
                                      boolean includeDays,
                                      boolean includeColorEgg,
                                      boolean includePanelEgg,
                                      boolean includeVisionScene,
                                      boolean includeDailyTour,
                                      boolean includeCgData) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, includeAttrs,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                includeLimitNums, includePhotosInfo, includeAlchemy,
                includeDays, includeColorEgg, includePanelEgg, includeVisionScene,
                includeDailyTour, includeCgData,
                false, false, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs,
                                      boolean includeVisit,
                                      boolean includePhotoCollect,
                                      boolean includeFetters,
                                      boolean includeFrameRd,
                                      boolean includeLimitNums,
                                      boolean includePhotosInfo,
                                      boolean includeAlchemy,
                                      boolean includeDays,
                                      boolean includeColorEgg,
                                      boolean includePanelEgg,
                                      boolean includeVisionScene,
                                      boolean includeDailyTour,
                                      boolean includeCgData,
                                      boolean includeFormSign,
                                      boolean includeOpBtns,
                                      boolean includePersonal) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, includeAttrs,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                includeLimitNums, includePhotosInfo, includeAlchemy,
                includeDays, includeColorEgg, includePanelEgg, includeVisionScene,
                includeDailyTour, includeCgData,
                includeFormSign, includeOpBtns, includePersonal, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs,
                                      boolean includeVisit,
                                      boolean includePhotoCollect,
                                      boolean includeFetters,
                                      boolean includeFrameRd,
                                      boolean includeLimitNums,
                                      boolean includePhotosInfo,
                                      boolean includeAlchemy,
                                      boolean includeDays,
                                      boolean includeColorEgg,
                                      boolean includePanelEgg,
                                      boolean includeVisionScene,
                                      boolean includeDailyTour,
                                      boolean includeCgData,
                                      boolean includeFormSign,
                                      boolean includeOpBtns,
                                      boolean includePersonal,
                                      boolean includeVisitGift) {
        return buildPlayerDataSync(save, changedProps, updatedNekoTypeIds, updatedPhotoIds,
                includePrayPower, includeCredits, includeEntrust, includeCatteryAndRepo,
                includeDailyQuests, includeTreasures, includeAttrs,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                includeLimitNums, includePhotosInfo, includeAlchemy,
                includeDays, includeColorEgg, includePanelEgg, includeVisionScene,
                includeDailyTour, includeCgData,
                includeFormSign, includeOpBtns, includePersonal, includeVisitGift,
                false, false);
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
                                      boolean includeTreasures,
                                      boolean includeAttrs,
                                      boolean includeVisit,
                                      boolean includePhotoCollect,
                                      boolean includeFetters,
                                      boolean includeFrameRd,
                                      boolean includeLimitNums,
                                      boolean includePhotosInfo,
                                      boolean includeAlchemy,
                                      boolean includeDays,
                                      boolean includeColorEgg,
                                      boolean includePanelEgg,
                                      boolean includeVisionScene,
                                      boolean includeDailyTour,
                                      boolean includeCgData,
                                      boolean includeFormSign,
                                      boolean includeOpBtns,
                                      boolean includePersonal,
                                      boolean includeVisitGift,
                                      boolean includeFoodWorkshop,
                                      boolean includeRefine) {
        long now = System.currentTimeMillis() / 1000L;
        long zeroTime = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond();
        ProtoWire.Writer datas = ProtoWire.writer();
        List<int[]> frameProgress = evaluateAndSyncFrames(save, now);
        Map<Integer, Integer> effectiveProps = new LinkedHashMap<>(changedProps);
        boolean anyNewFrame = false;
        for (int[] fp : frameProgress) {
            if (fp.length >= 3 && fp[2] > 0) {
                effectiveProps.put(fp[2], save.getPropCount(fp[2], 1));
                anyNewFrame = true;
            }
        }
        for (Map.Entry<String, Long> e : save.getAssets().entrySet()) {
            datas.writeMsg(1, ProtoWire.writer()
                    .writeInt(1, Integer.parseInt(e.getKey()))
                    .writeSint(2, e.getValue()));
        }
        effectiveProps.forEach((id, count) -> datas.writeMsg(2, buildPropItem(id, count)));
        if (includeAttrs) {
            writePlayerAttrMsgs(save, datas, 3);
        }
        if (updatedNekoTypeIds != null) {
            for (int typeId : updatedNekoTypeIds) {
                if (typeId > 0) datas.writeBytes(5, buildPlayerNekomm(save, typeId));
            }
        }
        // 猫窝与猫蛋仓库数据体积很小，每次同步都附带完整快照，避免部分领奖/购买入口漏带标志导致客户端状态过期
        for (int cid = 0; cid < 4; cid++) {
            datas.writeBytes(6, buildSavedCattery(save, cid, now));
        }
        datas.writeMsg(29, buildCatRepoProto(save));
        if (includeLimitNums) {
            datas.writeMsg(10, buildLimitNums(save, now, zeroTime));
        }
        if (includeDailyQuests) {
            writeDailyQuestMsgs(save, datas, 11);
        }
        if (includeDays) {
            datas.writeInt(15, save.getInt("days", save.isFullTest() ? 7 : 1));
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
        if (includeDailyTour || includeDays) {
            writeDailyTourData(save, datas, 25);
        }
        writeTreasureInfoMsgs(save, datas, 26);
        if (includeCredits) {
            writeCreditsExchangeData(save, datas, 32);
            writeVipData(save, datas, 34);
        }
        if (includeCgData) {
            writeCgDataMsgs(save, datas, 33);
        }
        if (includePhotosInfo) {
            writeNekoPhotosSummaryMsgs(save, datas, 35);
        }
        for (int pid : updatedPhotoIds) {
            int cnt = save.getCounterMap("travel_photos", String.valueOf(pid), 0);
            if (pid > 0 && cnt > 0) {
                int isRead = save.getCounterMap("travel_photos_read", String.valueOf(pid), 0) > 0 ? 1 : 0;
                datas.writeMsg(38, ProtoWire.writer().writeInt(1, pid).writeInt(2, cnt).writeInt(3, isRead));
            }
        }
        if (includePhotoCollect) {
            datas.writeMsg(43, buildPhotoCollectData(save));
        }
        if (includeColorEgg) {
            writeEggDaily(save, datas, 39, "color_egg_daily");
        }
        if (includePanelEgg) {
            writeEggDaily(save, datas, 40, "function_color_egg_daily");
        }
        if (includeVisionScene) {
            List<Integer> scenes = save.getIntList("use_vision_scene", Compat.listOf());
            if (scenes.isEmpty()) {
                datas.writeInt(46, 0);
            } else {
                for (int sid : scenes) {
                    if (sid > 0) datas.writeInt(46, sid);
                }
            }
        }
        if (includeVisit) {
            writeVisitInfoMsg(save, datas, 49);
        }
        if (includeAlchemy) {
            datas.writeMsg(53, buildAlchemyProto(save));
        }
        if (includeFrameRd || anyNewFrame) {
            for (int[] fp : frameProgress) {
                datas.writeMsg(56, ProtoWire.writer().writeInt(1, fp[0]).writeInt(2, fp[1]));
            }
            for (int fid : save.getIntList("frame_red_dots", Compat.listOf())) {
                if (fid > 0) datas.writeInt(58, fid);
            }
        }
        if (includeFetters) {
            writeFetterInfoMsgs(save, datas, 59);
        }
        if (includeFormSign) {
            datas.writeInt(47, save.getInt("form_daily_sign_count", 0));
        }
        if (includeOpBtns) {
            for (int oid : save.getIntList("operation_btn_list", Compat.listOf())) {
                if (oid > 0) datas.writeInt(48, oid);
            }
        }
        if (includePersonal) {
            datas.writeMsg(60, buildPersonalInfo(save, save.getAccountId()));
        }
        if (includeVisitGift) {
            writeVisitGiftInfoMsg(save, datas, 54);
        }
        if (includeFoodWorkshop) {
            datas.writeMsg(28, buildFoodWorkshopInfo(save, now));
        }
        if (includeRefine) {
            datas.writeMsg(31, buildRefineInfo(save, now));
        }
        return ProtoWire.writer().writeMsg(1, datas).toByteArray();
    }

    private void writeDailyTourData(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        int openHour = Math.max(0, Math.min(23, tables.worldTourInt("OPENTIME_TOUR", 6)));
        int closeHour = Math.max(openHour + 1, Math.min(24, tables.worldTourInt("CLOSETIME_TOUR", 22)));
        ZoneId zone = ZoneId.systemDefault();
        long dayStart = LocalDate.now().atStartOfDay(zone).toEpochSecond();
        long openTime = dayStart + openHour * 3600L;
        long closeTime = dayStart + closeHour * 3600L;
        int activityId = save.getInt("tour_activity_id", tables.defaultTourActivityId());
        int days = Math.max(1, save.getInt("days", save.isFullTest() ? 7 : 1));
        int activityDay = ((days - 1) % 7) + 1;
        target.writeMsg(fieldNum, ProtoWire.writer()
                .writeInt(1, openTime)
                .writeInt(2, closeTime)
                .writeInt(3, activityId)
                .writeInt(4, activityDay));
    }

    private void writeCgDataMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        int defVisited = save.isFullTest() ? 1 : 0;
        for (int cgId : save.getUnlockedCgIds()) {
            int visited = save.getCounterMap("visited_cgs", String.valueOf(cgId), defVisited) > 0 ? 1 : 0;
            target.writeMsg(fieldNum, ProtoWire.writer().writeInt(1, cgId).writeInt(2, visited));
        }
    }

    public ProtoWire.Writer buildPlotChapterSamsaraMsg(LocalSave save, int nekoId, int chapter, int ensurePid) {
        List<Integer> completed = save.getIntList("completed_plots", Compat.listOf());
        int samsara = save.getCounterMap("plot_chapter_samsara", nekoId + "_" + chapter, 0);
        List<Integer> chapterPlots = tables.plotChaptersByNeko
                .getOrDefault(nekoId, Compat.mapOf())
                .getOrDefault(chapter, Compat.listOf());
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, nekoId)
                .writeInt(2, chapter)
                .writeInt(3, samsara);
        List<Integer> samsaraDone = save.getIntList("plot_samsara_done_" + nekoId + "_" + chapter, Compat.listOf());
        boolean useAllForSamsara = (samsara == 0 && samsaraDone.isEmpty());
        for (int cp : chapterPlots) {
            if (completed.contains(cp)) {
                w.writeInt(4, cp);
                if (useAllForSamsara || samsaraDone.contains(cp)) {
                    w.writeInt(5, cp);
                }
            }
        }
        if (ensurePid > 0 && !chapterPlots.contains(ensurePid) && completed.contains(ensurePid)) {
            w.writeInt(4, ensurePid);
            if (useAllForSamsara || samsaraDone.contains(ensurePid)) {
                w.writeInt(5, ensurePid);
            }
        }
        return w;
    }

    public ProtoWire.Writer buildNkPlotDataMsg(LocalSave save, int plotId) {
        ProtoWire.Writer pw = ProtoWire.writer().writeInt(1, plotId);
        appendPlotHistoryInputs(save, pw, plotId, 2);
        return pw;
    }

    private static void appendPlotHistoryInputs(LocalSave save, ProtoWire.Writer target, int pid, int inputFieldNum) {
        Map<String, Long> hist = save.getCounterMapSnapshot("plot_history_" + pid);
        for (Map.Entry<String, Long> he : hist.entrySet()) {
            try {
                int nodeId = Integer.parseInt(he.getKey());
                int opt = he.getValue() != null ? he.getValue().intValue() : 0;
                if (nodeId > 0) {
                    ProtoWire.Writer op = ProtoWire.writer().writeInt(1, nodeId).writeInt(2, opt);
                    List<Integer> doneOpts = save.getIntList("plot_done_opts_" + pid + "_" + nodeId, Compat.listOf());
                    if (doneOpts.isEmpty() && opt > 0) {
                        op.writeInt(3, opt);
                    } else {
                        for (int dopt : doneOpts) op.writeInt(3, dopt);
                    }
                    target.writeMsg(inputFieldNum, op);
                }
            } catch (NumberFormatException ignored) {}
        }
    }

    private void writePlotNkDataMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        LinkedHashSet<Integer> plotIds = new LinkedHashSet<>(save.getIntList("completed_plots", Compat.listOf()));
        plotIds.addAll(save.getIntList("plot_oper_plots", Compat.listOf()));
        List<Integer> completed = save.getIntList("completed_plots", Compat.listOf());
        for (int pid : plotIds) {
            if (pid <= 0) continue;
            ProtoWire.Writer pw = ProtoWire.writer()
                    .writeInt(1, pid)
                    .writeBool(3, completed.contains(pid));
            appendPlotHistoryInputs(save, pw, pid, 4);
            target.writeMsg(fieldNum, pw);
        }
    }

    private void writePlotChapterSamsaraMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (int pid : save.getIntList("completed_plots", Compat.listOf())) {
            GameTables.PlotSectionMeta meta = tables.plotSectionMetas.get(pid);
            if (meta != null) keys.add(meta.nekoId() + "_" + meta.chapter());
        }
        keys.addAll(save.getCounterMapSnapshot("plot_chapter_samsara").keySet());
        for (String k : keys) {
            int sep = k.indexOf('_');
            if (sep <= 0) continue;
            try {
                int nekoId = Integer.parseInt(k.substring(0, sep));
                int chapter = Integer.parseInt(k.substring(sep + 1));
                target.writeMsg(fieldNum, buildPlotChapterSamsaraMsg(save, nekoId, chapter, 0));
            } catch (NumberFormatException ignored) {}
        }
    }

    public ProtoWire.Writer buildPersonalInfo(LocalSave save, long accountId) {
        String name = save.getString("player_name", save.isFullTest() ? "LocalPlayer" : "新晋铲屎官");
        long defaultReg = (System.currentTimeMillis() / 1000L) - 86400L;
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, accountId)
                .writeString(2, name)
                .writeString(3, save.getString("player_portrait", ""))
                .writeString(4, save.getString("player_signature", ""))
                .writeSint(5, save.getInt("player_sex", 0));
        for (int lbl : save.getIntList("player_labels", Compat.listOf())) {
            w.writeSint(6, lbl);
        }
        w.writeInt(9, save.getLong("register_ts", defaultReg))
         .writeInt(10, save.getInt("player_frame", 0));
        return w;
    }

    public ProtoWire.Writer buildRandomPlotData(LocalSave save, long now) {
        ProtoWire.Writer w = ProtoWire.writer();
        int maxSms = Math.max(1, tables.commonInt("MESSAGE_PLOT_TIME_MAX", 1));
        for (int nekoId : tables.smsPlotNekoIds) {
            int used = save.getCounterMap("daily_sms_plot_used", String.valueOf(nekoId), 0);
            int left = save.isFullTest() ? maxSms : Math.max(0, maxSms - used);
            int startPlot = save.getCounterMap("sms_plot_start", String.valueOf(nekoId), 0);
            long startTs = save.getLongCounterMap("sms_plot_start_ts", String.valueOf(nekoId), 0L);
            ProtoWire.Writer sms = ProtoWire.writer()
                    .writeInt(1, nekoId)
                    .writeInt(2, left)
                    .writeInt(3, startPlot)
                    .writeInt(4, startTs);
            for (int cpid : save.getIntList("sms_plot_comp_" + nekoId, Compat.listOf())) {
                if (cpid > 0) {
                    long ts = save.getLongCounterMap("plot_comp_ts", String.valueOf(cpid), now);
                    sms.writeMsg(5, ProtoWire.writer().writeInt(1, ts).writeInt(2, cpid));
                }
            }
            w.writeMsg(1, sms);
        }
        int maxScene = Math.max(1, tables.commonInt("RANDOM_PLOT_TIME_MAX", 1));
        for (int nekoId : tables.sceneRandomPlotNekoIds) {
            int used = save.getCounterMap("daily_scene_plot_used", String.valueOf(nekoId), 0);
            int left = save.isFullTest() ? maxScene : Math.max(0, maxScene - used);
            int startPlot = save.getCounterMap("scene_plot_start", String.valueOf(nekoId), 0);
            ProtoWire.Writer scn = ProtoWire.writer()
                    .writeInt(1, nekoId)
                    .writeInt(2, left)
                    .writeInt(3, startPlot);
            for (int cpid : save.getIntList("scene_plot_comp_" + nekoId, Compat.listOf())) {
                if (cpid > 0) scn.writeInt(4, cpid);
            }
            w.writeMsg(2, scn);
        }
        return w;
    }

    private void writePlayerPhotoEntries(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        Map<Integer, Map<Integer, Integer>> byNeko = collectOwnedNekoPhotoCounts(save, false);
        int emitted = 0;
        for (Map.Entry<Integer, Map<Integer, Integer>> e : byNeko.entrySet()) {
            if (e.getValue().isEmpty()) continue;
            long nkUid = (long) e.getKey() * 1000L + 1L;
            ProtoWire.Writer pi = ProtoWire.writer().writeInt(1, nkUid);
            for (int pid : e.getValue().keySet()) {
                if (pid > 0 && emitted < 1500) {
                    pi.writeMsg(2, ProtoWire.writer().writeInt(1, pid).writeString(2, ""));
                    emitted++;
                }
            }
            target.writeMsg(fieldNum, pi);
            if (emitted >= 1500) break;
        }
    }

    private static void writePlayerAttrMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        for (int attrType = 0; attrType <= 10; attrType++) {
            int val = save.getCounterMap("player_attrs", String.valueOf(attrType), 0);
            target.writeMsg(fieldNum, ProtoWire.writer().writeInt(1, attrType).writeSint(2, val));
        }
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
        LinkedHashSet<Integer> owned = new LinkedHashSet<>(save.getUnlockedTreasureIds());
        Map<String, Long> bag = save.getCounterMapSnapshot("backpack");
        for (int tid : tables.allTreasureIds) {
            int active = save.getCounterMap("treasure_active", String.valueOf(tid), 0);
            int tlv = save.getCounterMap("treasure_level", String.valueOf(tid), 0);
            long propCnt = bag.getOrDefault(String.valueOf(tid), 0L);
            if (!owned.contains(tid) && active <= 0 && propCnt <= 0L) continue;
            target.writeMsg(fieldNum, ProtoWire.writer()
                    .writeSint(1, tid)
                    .writeSint(2, active > 0 ? 1 : 0)
                    .writeSint(3, active > 0 ? Math.max(1, tlv) : tlv));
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

    public boolean isCatterySlotUnlocked(LocalSave save, int zeroBasedSlotId) {
        if (zeroBasedSlotId >= 0 && zeroBasedSlotId <= 2) return true;
        return save.isFullTest() || isCatterySlotUnlockedByTreasure(save, zeroBasedSlotId);
    }

    public byte[] buildSavedCattery(LocalSave save, int catteryId, long now) {
        synchronized (save) {
            String slot = String.valueOf(catteryId);
            int state = save.getCounterMap("cattery_state", slot, 0);
            if (state == 0 || state == 4) {
                if (!isCatterySlotUnlocked(save, catteryId)) return buildCattery(catteryId, 4, 0, 0, 0); // CS_LOCK
                return buildCattery(catteryId, 0, 0, 0, 0);
            }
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
            int tickEarn = computeEmployTickEarn(save, wcfg);
            int defUnlocked = (slot != null && slot.isBornOpen()) || i == 0 || isEmploySlotUnlockedByTreasure(save, employId) ? 1 : 0;
            int unlocked = save.getCounterMap("employ_unlocked", String.valueOf(employId), defUnlocked);
            if (defUnlocked == 1) unlocked = 1;
            target.writeMsg(fieldNum, ProtoWire.writer()
                    .writeInt(1, workId)
                    .writeInt(2, tickEarn)
                    .writeInt(3, employId)
                    .writeInt(4, unlocked > 0 ? 1 : 0));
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
        int tickEarn = computeEmployTickEarn(save, wcfg);
        int duration = wcfg != null ? Math.max(0, wcfg.durationSec()) : 0;
        int fullEarn = computeWorkFullEarn(save, wcfg);
        int remain = (int) Math.max(0L, endT - now);
        if (workState == 1 && remain == 0) {
            workState = 2; // finished, ready to claim
            save.put("work_state", 2L);
        }
        long elapsed = Math.max(0L, Math.min(duration, now - startT));
        int accrued = (workState == 2) ? fullEarn : Math.min(fullEarn, (int) (elapsed / interval) * tickEarn);
        return new int[]{workState, remain, accrued, fullEarn};
    }

    public byte[] buildWorkInfo(LocalSave save) {
        long now = System.currentTimeMillis() / 1000L;
        int[] rt = computeWorkRuntime(save, now);
        int workState = rt[0];
        int remain = rt[1];
        int accrued = rt[2];
        int refreshLeft = computeWorkRefreshLeft(save);
        int[] pHp = computePlayerWorkHpStatus(save, now);
        int curPlayerHp = pHp[0], maxPlayerHp = pHp[1], pCircle = pHp[2];
        long pTs = save.getLong("player_hp_ts", now);
        int remainRecover = 0;
        if (curPlayerHp < maxPlayerHp) {
            remainRecover = (int) Math.max(1L, pCircle - Math.max(0L, now - pTs));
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
            int tickEarn = computeEmployTickEarn(save, tables.workConfigs.get(wid));
            w.writeMsg(8, ProtoWire.writer()
                    .writeInt(1, wid).writeInt(2, tickEarn).writeInt(3, eid).writeInt(4, 1));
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

        ProtoWire.Writer limitNums = buildLimitNums(save, now, zeroTime);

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
        int manDefault = tables.plotDefaultReadyByNeko.getOrDefault(0, tables.commonInt("NOVICE_GUIDE_MAN_START_PLOTID", 10001));
        int womanDefault = tables.plotDefaultReadyByNeko.getOrDefault(1, tables.commonInt("NOVICE_GUIDE_WOMAN_START_PLOTID", 20004));
        int manReady = save.getInt("plot_ready_0", manDefault);
        int womanReady = save.getInt("plot_ready_1", womanDefault);
        int noneReady = save.getInt("plot_ready_2", manReady > 0 ? manReady : manDefault);
        ProtoWire.Writer preparePlotMan = ProtoWire.writer().writeInt(1, 0).writeInt(2, manReady);
        ProtoWire.Writer preparePlotWoman = ProtoWire.writer().writeInt(1, 1).writeInt(2, womanReady);
        ProtoWire.Writer preparePlotNone = ProtoWire.writer().writeInt(1, 2).writeInt(2, noneReady);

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

        ProtoWire.Writer attrsData = ProtoWire.writer();
        writePlayerAttrMsgs(save, attrsData, 1);

        player.writeMsg(9, nekommData)
                .writeBytes(10, backpackBytes)
                .writeMsg(11, limitNums)
                .writeMsg(12, attrsData)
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
        writePlotNkDataMsgs(save, player, 28);
        writePlotChapterSamsaraMsgs(save, player, 29);
        writePlayerPhotoEntries(save, player, 15);
        writeDailyTourData(save, player, 39);
        player.writeMsg(47, buildRandomPlotData(save, now));
        player.writeInt(61, save.getInt("form_daily_sign_count", 0));
        for (int oid : save.getIntList("operation_btn_list", Compat.listOf())) {
            if (oid > 0) player.writeInt(62, oid);
        }
        player.writeMsg(71, buildPersonalInfo(save, accountId));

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

        writeCgDataMsgs(save, player, 46);

        // Sync Secret Garden cooldowns (field 41; Client reads cool_down + collectduration * 3600)
        GardenBonus gardenBonus = computeGardenBonus(save);
        ProtoWire.Writer gardenData = ProtoWire.writer().writeBool(1, true);
        for (Map.Entry<Integer, GameTables.GardenBlockCfg> ge : tables.gardenBlocks.entrySet()) {
            int bid = ge.getKey();
            long startTs = save.getLongCounterMap("garden_block_start_ts", String.valueOf(bid), 0L);
            long cdSec = Math.max(60L, Math.round(ge.getValue().cooldownSec() / gardenBonus.timeFactor()));
            long cdVal = (startTs > 0 && startTs + cdSec > now) ? startTs : 0L;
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

        // Sync Food Workshop active slots & exp (field 42, IDs from FoodWorkShopConfig & FoodWorkShopSlot)
        player.writeMsg(42, buildFoodWorkshopInfo(save, now));

        // Sync Alchemy / Refine timer (field 44)
        player.writeMsg(44, buildRefineInfo(save, now));

        // Sync saved dance action groups (field 18) & visit info (field 63) & work abilities (field 37)
        for (int grpId = 1; grpId <= 3; grpId++) {
            List<Integer> acts = save.getIntList("action_group_" + grpId, Compat.listOf());
            if (!acts.isEmpty()) {
                ProtoWire.Writer gw = ProtoWire.writer().writeInt(1, grpId);
                for (int aid : acts) gw.writeInt(2, aid);
                player.writeMsg(18, gw);
            }
        }
        writeVisitInfoMsg(save, player, 63);
        writeWorshipRewardMsg(save, player, 35);
        List<Integer> unlockedPvs = save.getIntList("unlocked_pvs", Compat.listOf());
        if (!unlockedPvs.isEmpty()) {
            ProtoWire.Writer pvs = ProtoWire.writer();
            for (int pvId : unlockedPvs) {
                if (pvId > 0) pvs.writeMsg(1, ProtoWire.writer().writeInt(1, pvId));
            }
            player.writeMsg(19, pvs);
        }
        for (int sid : save.getIntList("use_vision_scene", Compat.listOf())) {
            if (sid > 0) player.writeInt(60, sid);
        }
        player.writeMsg(57, buildPhotoCollectData(save));
        player.writeInt(64, save.getInt("guide_suggest_state", 0));
        player.writeInt(65, save.getInt("player_suggest_stars", 0));
        List<int[]> loginFrames = evaluateAndSyncFrames(save, now);
        for (int fid : save.getIntList("frame_red_dots", Compat.listOf())) {
            if (fid > 0) player.writeInt(70, fid);
        }
        writeWorkAbilities(save, player, 37);
        player.writeMsg(43, buildCatRepoProto(save));
        writeCreditsExchangeData(save, player, 45);
        writeVipData(save, player, 48);

        return player.toByteArray();
    }

    private void writeVisitInfoMsg(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        int visitEnergy = save.getInt("visit_energy", tables.commonInt("VISIT_ENERGY_LIMIT", 3));
        int visitRecharges = save.getCounterMap("visit_recharge_daily", "count", 0);
        target.writeMsg(fieldNum, ProtoWire.writer().writeInt(1, visitEnergy).writeInt(3, visitRecharges));
    }

    public int countOwnedFashionStars(LocalSave save) {
        if (save.isFullTest()) {
            int total = 0;
            for (int fid : tables.allFashionIds) {
                total += Math.max(1, save.getCounterMap("fashion_level", String.valueOf(fid), 5));
            }
            return total;
        }
        LinkedHashSet<Integer> owned = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
        for (int nid : save.getUnlockedNekoTypeIds()) {
            List<Integer> nf = tables.nekoFashions.getOrDefault(nid, Compat.listOf());
            if (!nf.isEmpty()) owned.add(nf.get(0));
        }
        int total = 0;
        for (int fid : owned) {
            total += Math.max(1, save.getCounterMap("fashion_level", String.valueOf(fid), 1));
        }
        return total;
    }

    public int countNekoOwnedFashionStars(LocalSave save, int nekoId) {
        if (save.isFullTest()) {
            int total = 0;
            for (int fid : tables.nekoFashions.getOrDefault(nekoId, Compat.listOf())) {
                total += Math.max(1, save.getCounterMap("fashion_level", String.valueOf(fid), 5));
            }
            return total;
        }
        List<Integer> nekoAll = tables.nekoFashions.getOrDefault(nekoId, Compat.listOf());
        Set<Integer> unlockedSet = new HashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
        List<Integer> defaultWear = tables.defaultWearFashionIds(nekoId);
        LinkedHashSet<Integer> owned = new LinkedHashSet<>();
        for (int i = 0; i < nekoAll.size(); i++) {
            int fid = nekoAll.get(i);
            if (i == 0 || defaultWear.contains(fid) || unlockedSet.contains(fid)) {
                owned.add(fid);
            }
        }
        int total = 0;
        for (int fid : owned) {
            total += Math.max(1, save.getCounterMap("fashion_level", String.valueOf(fid), 1));
        }
        return total;
    }

    private void writeWorshipRewardMsg(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        ProtoWire.Writer wr = ProtoWire.writer().writeInt(2, countOwnedFashionStars(save));
        for (int rid : tables.catGodRewards.keySet()) {
            if (save.getCounterMap("one_shot_claimed", "3921_" + rid, 0) > 0) {
                wr.writeInt(1, rid);
            }
        }
        target.writeMsg(fieldNum, wr);
    }

    public ProtoWire.Writer buildPhotoCollectData(LocalSave save) {
        int groupId = save.getInt("photo_collect_group_id", 1001);
        int finalReward = save.getCounterMap("one_shot_claimed", "3571_" + groupId, 0) > 0 ? 1 : 0;
        ProtoWire.Writer w = ProtoWire.writer().writeInt(1, groupId).writeInt(2, finalReward);
        int leadNeko = save.getLeadNekoTypeId();
        List<Integer> wearing = save.getWearingFashions(leadNeko, 1);
        if (wearing.isEmpty()) wearing = tables.defaultWearFashionIds(leadNeko);
        for (int collectId = 1; collectId <= 3; collectId++) {
            GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(groupId, collectId);
            if (cfg == null) continue;
            int pageReward = (save.getCounterMap("one_shot_claimed", "3569_" + collectId, 0) > 0
                    || save.getCounterMap("one_shot_claimed", "3569_" + groupId + "_" + collectId, 0) > 0) ? 1 : 0;
            ProtoWire.Writer page = ProtoWire.writer().writeInt(1, collectId).writeInt(2, pageReward);
            for (int[] pf : cfg.photoForms()) {
                int pid = pf[0], fid = pf[1];
                long subUid = save.getLongCounterMap("photo_collect_submitted",
                        groupId + "_" + collectId + "_" + pid + "_" + fid, 0L);
                ProtoWire.Writer info = ProtoWire.writer().writeInt(1, pid).writeInt(2, fid)
                        .writeBool(3, subUid > 0L);
                if (subUid > 0L) {
                    ProtoWire.Writer pi = ProtoWire.writer()
                            .writeInt(1, subUid).writeInt(2, leadNeko).writeInt(3, pid).writeInt(4, 10101);
                    for (int fashionId : wearing) {
                        if (fashionId > 0) pi.writeInt(5, fashionId);
                    }
                    info.writeMsg(4, pi);
                }
                page.writeMsg(3, info);
            }
            w.writeMsg(3, page);
        }
        return w;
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

    /**
     * Counts total travel photos owned (summing photo counts, not just distinct IDs),
     * supporting both specific group IDs (gid > 0) and cross-group totals (gid <= 0, e.g. -2).
     */
    public int countTotalPhotosInGroup(LocalSave save, int gid) {
        long total = 0L;
        Map<String, Long> photos = save.getCounterMapSnapshot("travel_photos");
        if (gid > 0) {
            for (GameTables.PhotoGroupCfg pg : tables.photoGroupsByGroup.getOrDefault(gid, Compat.listOf())) {
                long c = photos.getOrDefault(String.valueOf(pg.photoId()), 0L);
                if (c > 0L) total += c;
            }
        } else {
            for (Map.Entry<String, Long> e : photos.entrySet()) {
                long c = e.getValue() != null ? e.getValue() : 0L;
                if (c <= 0L) continue;
                try {
                    int pid = Integer.parseInt(e.getKey());
                    if (pid > 0 && tables.photoGroupsByPhotoId.containsKey(pid)) {
                        total += c;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    public TravelRouteGiftSummary computeTravelRouteGiftSummary(LocalSave save, long now) {
        long intervalSec = Math.max(60L, tables.commonInt("TRAVEL_GIFT_INTERVAL_TIME", 30) * 60L);
        long maxAccumSec = Math.max(intervalSec, tables.commonInt("TRAVEL_GIFT_TIME_MAX", 24) * 3600L);
        boolean hasScene = false;
        long goldPerTick = 0L;
        int globalRouteHook = sumOwnedAndFetterTreasureEffect(save, 75); // TET_ROUTE_HOOK = 75
        for (int gid : tables.travelRouteGroups.keySet()) {
            List<GameTables.PhotoGroupCfg> owned = collectOwnedPhotosInGroup(save, gid);
            int stage = computeRouteUnlockedStage(save, gid, owned);
            if (stage > 0 && !owned.isEmpty()) {
                hasScene = true;
                int extraBronzeLv = sumOwnedAndFetterTreasureEffect(save, 76, gid, 1); // TET_EXTRA_CUP(76) coin cup
                goldPerTick += tables.resolveTravelRouteGiftGoldPerTick(gid, owned.size(), extraBronzeLv);
            }
        }
        if (hasScene && globalRouteHook > 0) {
            goldPerTick += globalRouteHook;
        }
        int usedSpeed = save.getCounterMap("daily_travel_gift_speedup_used", "count", 0);
        int baseSpeedLimit = tables.commonInt("TRAVEL_GIFT_SPEED_TIMES_LIMIT", 5);
        int bonusSpeedLimit = sumOwnedTreasureEffect(save, 78); // TET_SPEED_TIMES = 78
        int speedLimit = Math.max(baseSpeedLimit, baseSpeedLimit + bonusSpeedLimit);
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

    public ProtoWire.Writer buildLimitNums(LocalSave save, long now, long zeroTime) {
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
        int stepDefault = save.isFullTest() ? tables.commonInt("STEPS_CONVERT_LIMIT", 8000) : 0;
        int canUseStep = save.getInt("pedometer_can_use_step", stepDefault);
        int totalStep = save.getInt("pedometer_total_step", stepDefault);
        int todayStep = save.getInt("pedometer_today_step", 0);
        return ProtoWire.writer()
                .writeInt(1, canUseStep)
                .writeInt(2, totalStep)
                .writeInt(3, todayStep)
                .writeInt(4, Math.max(0, maxDailyTouch - touchUsed))
                .writeInt(5, Math.max(0, maxDailyProp - propDropUsed))
                .writeInt(6, Math.max(0, maxArLimit - arUsed))
                .writeInt(7, Math.max(0, maxArGoldLimit - arGoldUsed))
                .writeInt(8, zeroTime)
                .writeInt(9, now)
                .writeInt(10, sendPhotoLimit);
    }

    public Map<Integer, Map<Integer, Integer>> collectOwnedNekoPhotoCounts(LocalSave save) {
        return collectOwnedNekoPhotoCounts(save, true);
    }

    private Map<Integer, Map<Integer, Integer>> collectOwnedNekoPhotoCounts(LocalSave save, boolean includeFullTestAll) {
        Map<Integer, Map<Integer, Integer>> byNeko = new LinkedHashMap<>();
        Map<Integer, Integer> attributed = new LinkedHashMap<>();
        for (int nekoId : save.getUnlockedNekoTypeIds()) {
            Map<String, Long> perNeko = save.getCounterMapSnapshot("neko_travel_photos_" + nekoId);
            boolean expandAll = includeFullTestAll && save.isFullTest();
            if (perNeko.isEmpty() && !expandAll) continue;
            Map<Integer, Integer> map = byNeko.computeIfAbsent(nekoId, k -> new LinkedHashMap<>());
            for (Map.Entry<String, Long> e : perNeko.entrySet()) {
                try {
                    int pid = Integer.parseInt(e.getKey());
                    int cnt = e.getValue() != null ? e.getValue().intValue() : 0;
                    if (pid > 0 && cnt > 0) {
                        map.merge(pid, cnt, Integer::sum);
                        attributed.merge(pid, cnt, Integer::sum);
                    }
                } catch (NumberFormatException ignored) {}
            }
            if (expandAll) {
                for (int pid : tables.allPhotoIds) {
                    if (pid > 0) map.putIfAbsent(pid, 1);
                }
            }
        }
        int leadNeko = save.getLeadNekoTypeId();
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot("travel_photos").entrySet()) {
            try {
                int pid = Integer.parseInt(e.getKey());
                int total = e.getValue() != null ? e.getValue().intValue() : 0;
                int rem = total - attributed.getOrDefault(pid, 0);
                if (pid > 0 && rem > 0) {
                    int owner = leadNeko;
                    GameTables.PhotoGroupCfg pcfg = tables.photoGroupsByPhotoId.get(pid);
                    if (pcfg != null) {
                        List<Integer> routeNekos = save.getIntList("route_scene_nekos_" + pcfg.groupId() + "_" + pid, Compat.listOf());
                        if (!routeNekos.isEmpty()) owner = routeNekos.get(0);
                    }
                    byNeko.computeIfAbsent(owner, k -> new LinkedHashMap<>()).merge(pid, rem, Integer::sum);
                }
            } catch (NumberFormatException ignored) {}
        }
        return byNeko;
    }

    public void writeNekoPhotosSummaryMsgs(LocalSave save, ProtoWire.Writer target, int fieldNum) {
        Map<Integer, Map<Integer, Integer>> byNeko = collectOwnedNekoPhotoCounts(save);
        for (Map.Entry<Integer, Map<Integer, Integer>> e : byNeko.entrySet()) {
            if (!e.getValue().isEmpty()) {
                target.writeMsg(fieldNum, ProtoWire.writer()
                        .writeInt(1, e.getKey())
                        .writeInt(2, e.getValue().size()));
            }
        }
    }

    public ProtoWire.Writer buildPhotoInfoMsg(LocalSave save, int nekoId, int photoId, long photoUid) {
        int owner = nekoId > 0 ? nekoId : save.getLeadNekoTypeId();
        List<Integer> wearing = save.getWearingFashions(owner, 1);
        if (wearing.isEmpty()) wearing = tables.defaultWearFashionIds(owner);
        ProtoWire.Writer pi = ProtoWire.writer()
                .writeInt(1, photoUid)
                .writeInt(2, owner)
                .writeInt(3, photoId)
                .writeInt(4, 10101);
        for (int fid : wearing) {
            if (fid > 0) pi.writeInt(5, fid);
        }
        return pi;
    }

    public record GardenBonus(double timeFactor, int minAdd, int maxAdd, Map<Integer, Integer> blockWeightAdd) {}
    public record CookHouseBonus(double timeFactor, int minAdd, int maxAdd, Map<Integer, Integer> areaWeightAdd) {}
    public record SmeltBonus(double timeFactor, double costFactor, int minAdd, int maxAdd) {}
    public record DanceBonus(double timeFactor, double expFactor, int actionProbMinAdd, int actionProbMaxAdd, int attrGainPer5Min) {
        public DanceBonus(double timeFactor, double expFactor, int actionProbMinAdd, int actionProbMaxAdd) {
            this(timeFactor, expFactor, actionProbMinAdd, actionProbMaxAdd, 0);
        }
    }
    public record TravelBonus(double speedFactor, double timeFactor, double stayFactor, double rewardPoolFactor,
                              double basicValue, int extraDist) {
        public TravelBonus(double speedFactor, double timeFactor, double stayFactor, double rewardPoolFactor) {
            this(speedFactor, timeFactor, stayFactor, rewardPoolFactor, 15.0, 0);
        }
    }
    public record SuitBonus(int suitId, List<Integer> effCfgIds, int extraPhotoPct, int unknownPhotoPct, int catEggPct,
                            Map<Integer, Integer> foodRatePctByType, int extraDistance, int treasureDropPermille,
                            int restMotivationPerTick, int restIntervalSec, int speedPct, int restReduceCdSec,
                            List<GameTables.FashionCollectionEffCfg> dropEffs) {}

    private void forEachEquippedLuggage(LocalSave save, long nkUid, int luggageType, IntConsumer consumer) {
        String key = luggageType <= 1 ? ("luggage_" + nkUid) : ("luggage_" + nkUid + "_" + luggageType);
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot(key).entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0L) continue;
            try {
                int pid = Integer.parseInt(e.getKey());
                if (pid > 0) consumer.accept(pid);
            } catch (NumberFormatException ignored) {}
        }
    }

    private void forEachOwnedTreasureEffect(LocalSave save, java.util.function.Consumer<GameTables.TreasureEffectCfg> consumer) {
        for (int tid : tables.allTreasureIds) {
            int active = save.getCounterMap("treasure_active", String.valueOf(tid), 0);
            int tlv = save.getCounterMap("treasure_level", String.valueOf(tid), active > 0 ? 1 : 0);
            if (active <= 0 && tlv <= 0) continue;
            List<Integer> effIds = tables.treasureUpdateEffects.getOrDefault(tid + "_" + Math.max(1, tlv), Compat.listOf());
            for (int effId : effIds) {
                GameTables.TreasureEffectCfg eff = tables.treasureEffects.get(effId);
                if (eff != null) consumer.accept(eff);
            }
        }
    }

    public int sumOwnedTreasureEffect(LocalSave save, int effectType) {
        int[] sum = {0};
        forEachOwnedTreasureEffect(save, eff -> {
            if (eff.effectType() == effectType) sum[0] += eff.param3();
        });
        return sum[0];
    }

    public int sumOwnedTreasureEffect(LocalSave save, int effectType, int param1, int param2) {
        int[] sum = {0};
        forEachOwnedTreasureEffect(save, eff -> {
            if (eff.effectType() == effectType
                    && (eff.param1() == param1 || eff.param1() == -1)
                    && (eff.param2() <= 0 || eff.param2() == param2)) {
                sum[0] += eff.param3();
            }
        });
        return sum[0];
    }

    private void forEachEquippedFetterEffect(LocalSave save, java.util.function.Consumer<GameTables.TreasureEffectCfg> consumer) {
        Set<Integer> processed = new HashSet<>();
        for (int typeId : tables.allNekoTypeIds) {
            int equipFetter = save.getCounterMap("neko_equip_fetter", String.valueOf(typeId), 0);
            if (equipFetter <= 0 || !processed.add(equipFetter)) continue;
            int star = save.getCounterMap("fetter_star", String.valueOf(equipFetter), save.isFullTest() ? 5 : 1);
            List<Integer> effIds = tables.fetterStarEffects.getOrDefault(equipFetter + "_" + Math.max(1, star), Compat.listOf());
            for (int effId : effIds) {
                GameTables.TreasureEffectCfg eff = tables.treasureEffects.get(effId);
                if (eff != null) consumer.accept(eff);
            }
        }
    }

    public int sumOwnedAndFetterTreasureEffect(LocalSave save, int effectType) {
        int[] sum = {0};
        forEachOwnedTreasureEffect(save, eff -> {
            if (eff.effectType() == effectType) sum[0] += eff.param3();
        });
        forEachEquippedFetterEffect(save, eff -> {
            if (eff.effectType() == effectType) sum[0] += eff.param3();
        });
        return sum[0];
    }

    public int sumOwnedAndFetterTreasureEffect(LocalSave save, int effectType, int param1, int param2) {
        int[] sum = {0};
        java.util.function.Consumer<GameTables.TreasureEffectCfg> acc = eff -> {
            if (eff.effectType() == effectType
                    && (eff.param1() == param1 || eff.param1() == -1)
                    && (eff.param2() <= 0 || eff.param2() == param2)) {
                sum[0] += eff.param3();
            }
        };
        forEachOwnedTreasureEffect(save, acc);
        forEachEquippedFetterEffect(save, acc);
        return sum[0];
    }

    public boolean hasOwnedTreasureEffect(LocalSave save, int effectType, int param1) {
        boolean[] found = {false};
        forEachOwnedTreasureEffect(save, eff -> {
            if (eff.effectType() == effectType && (eff.param1() == param1 || eff.param1() == -1)) {
                found[0] = true;
            }
        });
        return found[0];
    }

    /** 计算猫灵体力上限：基础 + 升星成长 + TET_NEKO_MAX_HP(5) */
    public int computeNekoMaxHp(LocalSave save, int typeId, int star) {
        int base = tables.commonInt("NEKO_BORN_HP_LIMIT", 1000) + tables.nekoMaxHpBonus(typeId, star);
        return Math.max(1, base + sumOwnedTreasureEffect(save, 5, typeId, -1));
    }

    /** 计算猫灵每周期自然恢复体力：基础 + TET_NEKO_HP_RATE(18) (宝石+装备羁绊) */
    public int computeNekoHpRecoverPerTick(LocalSave save, int typeId) {
        int base = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_ADD", 5));
        return Math.max(1, base + sumOwnedAndFetterTreasureEffect(save, 18, typeId, -1));
    }

    /** 结算并持久化玩家打工体力、上限、回复周期与每次回复量（TET_PLAYER_MAX_HP=0, RECOVER=70, RECOVER_TIME=71） */
    public int[] computePlayerWorkHpStatus(LocalSave save, long now) {
        int maxHp = Math.max(1, tables.commonInt("PLAYER_BORN_HP_LIMIT", 2000) + sumOwnedTreasureEffect(save, 0));
        int pCircle = Math.max(1, tables.commonInt("PLAYER_HP_RECORER_UINT_CIRCLE_TIME", 200)
                - sumOwnedTreasureEffect(save, 71));
        int pAdd = Math.max(1, tables.commonInt("PLAYER_HP_RECORER_UINT_CIRCLE_COUNT", 5)
                + sumOwnedTreasureEffect(save, 70));
        int curHp = save.getInt("player_hp", maxHp);
        long pTs = save.getLong("player_hp_ts", 0L);
        if (curHp < maxHp && pTs > 0L && now > pTs) {
            long ticks = (now - pTs) / pCircle;
            if (ticks > 0L) {
                curHp = (int) Math.min(maxHp, curHp + ticks * pAdd);
                pTs += ticks * pCircle;
                save.put("player_hp", (long) curHp);
                save.put("player_hp_ts", pTs);
            }
        } else if (pTs <= 0L) {
            save.put("player_hp_ts", now);
        }
        return new int[]{curHp, maxHp, pCircle, pAdd};
    }

    /** 按 WorkConfig.abilitylevelandfloatratio + WorkEarnFloatConfig 计算工资浮动百分比 */
    public double computeWorkEarnFloatPct(LocalSave save, GameTables.WorkCfg wcfg) {
        if (wcfg == null || wcfg.floatReqs().isEmpty()) return 0.0;
        double totalPct = 0.0;
        for (GameTables.WorkFloatReqCfg req : wcfg.floatReqs()) {
            GameTables.WorkAbilityCfg ac = tables.workAbilityConfigs.get(req.abilityId());
            long minExp = ac != null ? ac.minExp() : 0L;
            long abExp = Math.max(minExp, save.getLongCounterMap("work_ability_exp", String.valueOf(req.abilityId()), minExp));
            int curLv = tables.workAbilityLevel(abExp);
            int diff = curLv - req.needLevel();
            if (diff == 0) continue;
            GameTables.WorkEarnFloatCfg flt = tables.workEarnFloats.get(req.floatId());
            if (flt == null) continue;
            int clamped = flt.abilityImpactLevel() > 0
                    ? Math.max(-flt.abilityImpactLevel(), Math.min(flt.abilityImpactLevel(), diff))
                    : diff;
            double ratioPct = (clamped > 0 ? flt.goldAddRatio() : flt.goldDecRatio()) / 10.0;
            totalPct += clamped * ratioPct;
        }
        return totalPct;
    }

    /** 计算打工每周期基础收益（供 WorkItem.work_time_earn 展示：单周期工资 * (1 + floatPct / 100)） */
    public int computeEmployTickEarn(LocalSave save, GameTables.WorkCfg wcfg) {
        if (wcfg == null || wcfg.earnPerTick() <= 0) return 0;
        double factor = Math.max(0.1, 1.0 + computeWorkEarnFloatPct(save, wcfg) / 100.0);
        return Math.max(1, (int) Math.round(wcfg.earnPerTick() * factor));
    }

    /** 计算打工满周期总金币（单周期浮动 * 周期数 + TET_PLAYER_WORK_INCOME=21） */
    public int computeWorkFullEarn(LocalSave save, GameTables.WorkCfg wcfg) {
        if (wcfg == null || wcfg.intervalSec() <= 0) return 0;
        int tickEarn = computeEmployTickEarn(save, wcfg);
        int ticks = Math.max(1, wcfg.durationSec() / wcfg.intervalSec());
        int bonus = Math.max(0, sumOwnedTreasureEffect(save, 21)); // TET_PLAYER_WORK_INCOME = 21
        return Math.max(tickEarn, ticks * tickEarn + bonus);
    }

    public int computeWorkRefreshLimit(LocalSave save) {
        return Math.max(1, tables.commonInt("WORK_REFRESH_COUNT_MAX", 3) + sumOwnedTreasureEffect(save, 61));
    }

    public int computeWorkRefreshLeft(LocalSave save) {
        int maxRefresh = computeWorkRefreshLimit(save);
        int used = save.getInt("work_refresh_used", -1);
        if (used < 0) {
            int baseMax = tables.commonInt("WORK_REFRESH_COUNT_MAX", 3);
            int legacyLeft = save.getInt("work_refresh_left", baseMax);
            used = Math.max(0, baseMax - legacyLeft);
        }
        return Math.max(0, maxRefresh - used);
    }

    public boolean isEmploySlotUnlockedByTreasure(LocalSave save, int employId) {
        return hasOwnedTreasureEffect(save, 27, employId); // TET_WORK_SLOT = 27
    }

    public boolean isDanceSeatUnlockedByTreasure(LocalSave save, int seatId) {
        return hasOwnedTreasureEffect(save, 28, seatId); // TET_CLASS_SLOT = 28
    }

    public boolean isCatterySlotUnlockedByTreasure(LocalSave save, int zeroBasedSlotId) {
        return hasOwnedTreasureEffect(save, 29, zeroBasedSlotId + 1); // TET_CATTERY_SLOT = 29 (param1=4 for slot 3)
    }

    /** 计算商店商品实际单价：CommodityConfig.effectivePrice + TET_SHOP_DISCOUNT(30) + TET_FASHION_PRICE(73) */
    public int computeEffectiveCommodityPrice(LocalSave save, GameTables.CommodityCfg c) {
        if (c == null) return 0;
        int price = c.effectivePrice();
        int[] bestDiscountPrice = {price};
        boolean[] hasDiscount = {false};
        forEachOwnedTreasureEffect(save, eff -> {
            if (eff.effectType() == 30 && eff.param1() == c.id() && eff.param2() > 0) {
                if (!hasDiscount[0] || eff.param2() < bestDiscountPrice[0]) {
                    bestDiscountPrice[0] = eff.param2();
                    hasDiscount[0] = true;
                }
            }
        });
        if (hasDiscount[0]) price = bestDiscountPrice[0];
        if (tables.resolveCommodityRewardType(c.propId()) == 18) {
            GameTables.FashionCfg fc = tables.fashionConfigs.get(c.propId());
            int nekoId = fc != null ? fc.nekoId() : -1;
            int off = Math.max(0, sumOwnedTreasureEffect(save, 73, nekoId, -1)); // TET_FASHION_PRICE = 73
            price = Math.max(0, price - off);
        }
        return Math.max(0, price);
    }

    /** 计算商店限购上限：CommodityConfig.buyLimit + TET_SHOP_ITEM_LIMIT(31) + VIPLevel(rimecnt/piececnt) */
    public int computeEffectiveCommodityLimit(LocalSave save, GameTables.CommodityCfg c) {
        if (c == null || c.buyLimit() <= 0) return c != null ? c.buyLimit() : 0;
        int limit = c.buyLimit() + Math.max(0, sumOwnedTreasureEffect(save, 31, c.id(), -1));
        GameTables.PropCfg pc = tables.propConfigs.get(c.propId());
        if (pc != null && pc.propType() == 17) { // IT_FASHION_FRAG = 17
            long vipCredits = Math.max(save.getAsset(6), save.getCounterMap("credits_acc", "6", 0));
            GameTables.VipLevelCfg vip = tables.resolveVipLevel(vipCredits);
            if (vip != null) {
                int add = (c.assetType() == 2) ? vip.rimeCnt() : vip.pieceCnt();
                if (add > 0) limit += add;
            }
        }
        return limit;
    }

    /** 计算服装升星碎片减免数量：TET_FASHION_UPDATE_CHIP(12) */
    public int computeFashionUpgradeFragReduce(LocalSave save, int nekoId) {
        return Math.max(0, sumOwnedTreasureEffect(save, 12, nekoId, -1));
    }

    /** 按 DataManagerAlchemy.lua CalculateAlchemyFormulaNeedHP 与 TET_ALCHEMY_HP(84) 计算炼金体力消耗 */
    public int computeAlchemyHpCost(LocalSave save, int formulaType, int nekoType, int baseHp, int times) {
        int hpReducePermille = Math.max(0, Math.min(10000, sumOwnedTreasureEffect(save, 84, formulaType, nekoType)));
        int perRun = Math.max(0, (int) Math.floor(baseHp * (10000L - hpReducePermille) / 10000.0));
        return perRun * Math.max(1, times);
    }

    /** 按 DataManagerAlchemy.lua CalculateAlchemyFormulaGetEXP 与 TET_ALCHEMY_EXP(85) 计算炼金经验获取 */
    public int computeAlchemyExpGain(LocalSave save, int formulaType, int nekoType, int baseExp, int times) {
        int expAddPermille = Math.max(0, sumOwnedTreasureEffect(save, 85, formulaType, nekoType));
        int perRun = (int) Math.ceil(baseExp * (10000L + expAddPermille) / 10000.0);
        return perRun * Math.max(1, times);
    }

    public ProtoWire.Writer buildFoodWorkshopInfo(LocalSave save, long now) {
        ProtoWire.Writer foodData = ProtoWire.writer();
        for (int wbId : tables.allFoodWorkshopIds) {
            long exp = Math.max(0L, save.getLongCounterMap("food_wb_exp", String.valueOf(wbId), 0L));
            ProtoWire.Writer wb = ProtoWire.writer().writeInt(1, wbId).writeInt(2, exp);
            List<Integer> slots = tables.foodWorkshopSlotsById.getOrDefault(wbId, Compat.listOf());
            for (int i = 0; i < slots.size(); i++) {
                int realSlotId = slots.get(i);
                String sk = wbId + "_" + realSlotId;
                long readyAt = save.getLongCounterMap("food_slot_ready_at", sk, 0L);
                int foodId = save.getCounterMap("food_slot_food_id", sk, 0);
                long startAt = save.getLongCounterMap("food_slot_start_at", sk, 0L);
                if (readyAt == 0L && foodId == 0) {
                    String legacySk = wbId + "_" + (i + 1);
                    readyAt = save.getLongCounterMap("food_slot_ready_at", legacySk, 0L);
                    foodId = save.getCounterMap("food_slot_food_id", legacySk, 0);
                    startAt = save.getLongCounterMap("food_slot_start_at", legacySk, 0L);
                }
                if (readyAt > 0L && foodId > 0) {
                    wb.writeMsg(3, ProtoWire.writer().writeInt(1, realSlotId).writeInt(2, foodId).writeInt(3, startAt));
                }
            }
            foodData.writeMsg(3, wb);
        }
        return foodData;
    }

    public ProtoWire.Writer buildRefineInfo(LocalSave save, long now) {
        long alcReady = save.getLong("alchemy_ready_at", 0L);
        long alcStart = save.getLong("alchemy_start_at", 0L);
        return ProtoWire.writer()
                .writeSint(2, alcReady > now ? alcStart : 0L)
                .writeSint(3, alcReady > now ? Math.max(0L, alcReady - alcStart) : 0L)
                .writeBool(9, true);
    }

    public GardenBonus computeGardenBonus(LocalSave save) {
        double[] timeFactor = {1.0};
        int[] minMax = {0, 0};
        Map<Integer, Integer> blockAdd = new LinkedHashMap<>();
        forEachEquippedLuggage(save, save.getMasterNekoUid(), 3, pid -> {
            GameTables.GardenPropAdditionCfg cfg = tables.gardenPropAdditions.get(pid);
            if (cfg == null) return;
            if (cfg.timeAdd() > 0.0) timeFactor[0] *= cfg.timeAdd();
            minMax[0] += Math.max(0, cfg.minAdd());
            minMax[1] += Math.max(0, cfg.maxAdd());
            if (cfg.blockId() > 0 && cfg.blockAdd() > 0) {
                blockAdd.merge(cfg.blockId(), cfg.blockAdd(), Integer::sum);
            }
        });
        return new GardenBonus(Math.max(1.0, timeFactor[0]), minMax[0], minMax[1], blockAdd);
    }

    public CookHouseBonus computeCookHouseBonus(LocalSave save) {
        double[] timeFactor = {1.0};
        int[] minMax = {0, 0};
        Map<Integer, Integer> areaAdd = new LinkedHashMap<>();
        forEachEquippedLuggage(save, save.getMasterNekoUid(), 4, pid -> {
            GameTables.CookHousePropAdditionCfg cfg = tables.cookHousePropAdditions.get(pid);
            if (cfg == null) return;
            if (cfg.timeUp() > 0.0) timeFactor[0] *= cfg.timeUp();
            minMax[0] += Math.max(0, cfg.countMin());
            minMax[1] += Math.max(0, cfg.countMax());
            if (cfg.areaId() > 0 && cfg.upWeight() > 0) {
                areaAdd.merge(cfg.areaId(), cfg.upWeight(), Integer::sum);
            }
        });
        return new CookHouseBonus(Math.max(1.0, timeFactor[0]), minMax[0], minMax[1], areaAdd);
    }

    public SmeltBonus computeSmeltBonus(LocalSave save) {
        double[] factors = {1.0, 1.0};
        int[] minMax = {0, 0};
        forEachEquippedLuggage(save, save.getMasterNekoUid(), 5, pid -> {
            GameTables.SmeltPropAdditionCfg cfg = tables.smeltPropAdditions.get(pid);
            if (cfg == null) return;
            if (cfg.timeUp() > 0.0) factors[0] *= cfg.timeUp();
            if (cfg.costValue() > 0 && cfg.costValue() <= 100) {
                factors[1] *= (cfg.costValue() / 100.0);
            }
            minMax[0] += Math.max(0, cfg.countMin());
            minMax[1] += Math.max(0, cfg.countMax());
        });
        return new SmeltBonus(Math.max(1.0, factors[0]), Math.max(0.1, Math.min(1.0, factors[1])), minMax[0], minMax[1]);
    }

    public DanceBonus computeDanceBonus(LocalSave save) {
        return computeDanceBonus(save, save.getLeadNekoTypeId());
    }

    public DanceBonus computeDanceBonus(LocalSave save, int nekoType) {
        double[] factors = {1.0, 1.0};
        int[] probMinMax = {0, 0};
        forEachEquippedLuggage(save, save.getMasterNekoUid(), 2, pid -> {
            GameTables.DanceClassroomPropAdditionCfg cfg = tables.dancePropAdditions.get(pid);
            if (cfg == null) return;
            if (cfg.timeUp() > 0.0) factors[0] *= cfg.timeUp();
            if (cfg.expUp() > 0.0) factors[1] *= cfg.expUp();
            probMinMax[0] += Math.max(0, cfg.actionProbMin());
            probMinMax[1] += Math.max(0, cfg.actionProbMax());
        });
        int fetterActProb = Math.max(0, sumOwnedAndFetterTreasureEffect(save, 59, nekoType, -1)); // TET_CLASS_ACTION = 59
        int attrPer5Min = Math.max(0, sumOwnedAndFetterTreasureEffect(save, 14, nekoType, -1));   // TET_DANCE_CLASS_NEKO_ATTR = 14
        return new DanceBonus(Math.max(1.0, factors[0]), Math.max(1.0, factors[1]),
                probMinMax[0] + fetterActProb, probMinMax[1] + fetterActProb, attrPer5Min);
    }

    public TravelBonus computeTravelBonus(LocalSave save, long nkUid) {
        return computeTravelBonus(save, nkUid, 0);
    }

    public TravelBonus computeTravelBonus(LocalSave save, long nkUid, int routeGid) {
        int nekoType = (int) (nkUid > 10000L ? nkUid / 1000L : nkUid);
        double[] factors = {1.0, 1.0, 1.0, 1.0};
        double[] basicVal = {Math.max(1.0, tables.commonInt("TRAVEL_LUGGAGE_BASIC_VALUE", 15))};
        forEachEquippedLuggage(save, nkUid, 1, pid -> {
            GameTables.TravelPropAdditionCfg cfg = tables.travelPropAdditions.get(pid);
            if (cfg == null) return;
            if (cfg.basicValue() > 0.0) basicVal[0] += cfg.basicValue();
            if (cfg.speedAdd() > 0.0) factors[0] *= cfg.speedAdd();
            if (cfg.timeAdd() > 0.0) factors[1] *= cfg.timeAdd();
            if (cfg.stayAdd() > 0.0) factors[2] *= cfg.stayAdd();
            if (cfg.rewardPool() > 0.0) factors[3] *= cfg.rewardPool();
        });
        SuitBonus suit = resolveWornSuitEffects(save, nekoType);
        if (suit.speedPct() > 0) factors[0] *= (1.0 + suit.speedPct() / 100.0);
        int gParam = routeGid > 0 ? routeGid : -1;
        basicVal[0] += Math.max(0, sumOwnedAndFetterTreasureEffect(save, 38, nekoType, gParam)); // TET_TRAVEL_BAG_VAL = 38
        int extraDist = suit.extraDistance()
                + Math.max(0, sumOwnedAndFetterTreasureEffect(save, 89, nekoType, gParam)); // TET_TRAVEL_NEKO_DIS = 89
        return new TravelBonus(Math.max(1.0, factors[0]), Math.max(1.0, factors[1]),
                Math.max(1.0, factors[2]), Math.max(1.0, factors[3]), basicVal[0], extraDist);
    }

    /** 按 DataTableManagerFashion + FashionCollectionConfig + FashionCollectionEffect 解析当前穿着套装效果 */
    public SuitBonus resolveWornSuitEffects(LocalSave save, int nekoType) {
        List<Integer> wearing = save.getWearingFashions(nekoType, 1);
        Set<Integer> normalWorn = new LinkedHashSet<>();
        for (int fid : wearing) {
            if (fid > 0 && !tables.nekoFormsByFashionId.containsKey(fid)) {
                normalWorn.add(fid);
            }
        }
        int matchedSuitId = 0;
        GameTables.FashionSuitCfg matchedSuit = null;
        for (int fid : normalWorn) {
            GameTables.FashionCfg fc = tables.fashionConfigs.get(fid);
            if (fc == null || fc.suitId() <= 0) continue;
            GameTables.FashionSuitCfg sc = tables.fashionCollections.get(fc.suitId());
            if (sc != null && !sc.fashionIds().isEmpty() && normalWorn.containsAll(sc.fashionIds())) {
                matchedSuitId = sc.suitId();
                matchedSuit = sc;
                break;
            }
        }
        if (matchedSuit == null) {
            return new SuitBonus(0, Compat.listOf(), 0, 0, 0, Compat.mapOf(), 0, 0, 0, 0, 0, 0, Compat.listOf());
        }
        int minStar = 5;
        for (int partFid : matchedSuit.fashionIds()) {
            int st = Math.max(1, save.getCounterMap("fashion_level", String.valueOf(partFid), save.isFullTest() ? 5 : 1));
            if (st < minStar) minStar = st;
        }
        int effId = matchedSuit.effIdForStar(minStar);
        List<GameTables.FashionCollectionEffCfg> list = tables.fashionCollectionEffects.getOrDefault(effId, Compat.listOf());
        List<Integer> effCfgIds = new ArrayList<>();
        int extraPhoto = 0, unknownPhoto = 0, catEgg = 0, extraDist = 0, treasPermille = 0, restMoti = 0, restSec = 0, speedPct = 0, restCd = 0;
        Map<Integer, Integer> foodRate = new LinkedHashMap<>();
        List<GameTables.FashionCollectionEffCfg> dropEffs = new ArrayList<>();
        for (GameTables.FashionCollectionEffCfg e : list) {
            if (e.id() > 0) effCfgIds.add(e.id());
            switch (e.effEnum()) {
                case 2 -> { if (e.param1() > 0) dropEffs.add(e); }
                case 3 -> extraPhoto += Math.max(0, e.param3());
                case 4 -> unknownPhoto += Math.max(0, e.param3());
                case 5 -> catEgg += Math.max(0, e.param3());
                case 6 -> foodRate.merge(e.param1(), Math.max(0, e.param3()), Integer::sum);
                case 7 -> extraDist += Math.max(0, e.param3() / 100);
                case 8 -> treasPermille += Math.max(0, e.param3() * 2);
                case 10 -> { restMoti += Math.max(0, e.param3()); if (e.param1() > 0) restSec = e.param1(); }
                case 25 -> speedPct += Math.max(0, e.param3());
                case 26 -> restCd += Math.max(0, e.param3());
                default -> {}
            }
        }
        return new SuitBonus(matchedSuitId, Compat.copyList(effCfgIds), extraPhoto, unknownPhoto, catEgg,
                foodRate, extraDist, treasPermille, restMoti, restSec, speedPct, restCd, Compat.copyList(dropEffs));
    }

    /** TET_TRAVEL_DIR_WEIGHT(88): 前往指定旅行方向权重加成百分比 */
    public int resolveTravelDirWeightBoostPct(LocalSave save, int nekoType, int groupId) {
        int raw = Math.max(0, sumOwnedAndFetterTreasureEffect(save, 88, nekoType, groupId));
        return raw / 15;
    }

    /** TET_TRAVEL_DIS_DROP(86): 收集旅行距离额外手信加成 {rate, dropPkgId} */
    public List<int[]> resolveTravelDisDropBonuses(LocalSave save, int nekoType, int groupId) {
        List<int[]> res = new ArrayList<>();
        java.util.function.Consumer<GameTables.TreasureEffectCfg> acc = eff -> {
            if (eff.effectType() == 86
                    && (eff.param1() == nekoType || eff.param1() == -1)
                    && (eff.param2() <= 0 || eff.param2() == groupId)
                    && eff.param3() > 0 && eff.param4() > 0) {
                res.add(new int[]{eff.param3(), eff.param4()});
            }
        };
        forEachOwnedTreasureEffect(save, acc);
        forEachEquippedFetterEffect(save, acc);
        return res;
    }

    /** UpGradeDetail.lua: CommonConfig.NEKO_ATHOME_LIMIT + TET_NEKO_ATHOME(82) */
    public int computeNekoAtHomeMaxLimit(LocalSave save) {
        return Math.max(1, tables.commonInt("NEKO_ATHOME_LIMIT", 2) + Math.max(0, sumOwnedTreasureEffect(save, 82)));
    }

    /** 按 AlbumsMgr.lua CheckCGCanUnlock 校验 CGUnlockConfig 1..8 号条件 */
    public boolean checkCgUnlockConditions(LocalSave save, GameTables.CgUnlockCfg cfg) {
        if (cfg == null) return true;
        int[][] conds = {
                {cfg.c1(), cfg.c1p1(), cfg.c1p2(), cfg.c1p3()},
                {cfg.c2(), cfg.c2p1(), cfg.c2p2(), cfg.c2p3()},
                {cfg.c3(), cfg.c3p1(), cfg.c3p2(), cfg.c3p3()}
        };
        for (int[] c : conds) {
            int type = c[0], p1 = c[1], p2 = c[2];
            if (type == 0) continue;
            switch (type) {
                case 1 -> { // CUC_PVE
                    List<Integer> passed = save.getIntList("pve_passed_ids", Compat.listOf());
                    int maxPassed = 0;
                    for (int id : passed) if (id > maxPassed) maxPassed = id;
                    if (maxPassed <= p1 && save.getInt("pve_passing_id", 1) <= p1) return false;
                }
                case 2 -> { // CUC_NEKO_FORM_LEVEL
                    GameTables.FashionCfg fc = tables.fashionConfigs.get(p1);
                    if (fc == null) return false;
                    boolean hasFash = save.getIntList("unlocked_fashions", Compat.listOf()).contains(p1)
                            || (save.getUnlockedNekoTypeIds().contains(fc.nekoId())
                            && tables.isDefaultOwnedFashion(fc.nekoId(), p1));
                    if (!hasFash) return false;
                    int star = save.getCounterMap("fashion_level", String.valueOf(p1), Math.max(1, fc.basicLevel()));
                    if (star < p2) return false;
                }
                case 3 -> { // CUC_NEKO_FRIENDLY
                    int favor = save.getCounterMap("neko_favor", (p1 * 1000L + 1L) + "", 0);
                    if (favor < p2) return false;
                }
                case 4 -> { // CUC_CG
                    if (!save.getUnlockedCgIds().contains(p1)) return false;
                }
                case 5 -> { // CUC_NEKO_FORM_QUALITY
                    int fq = save.getCounterMap("neko_form_quality", String.valueOf(p1), 1);
                    if (fq < p2) return false;
                }
                case 6 -> { // CUC_PLOT
                    if (!save.getIntList("completed_plots", Compat.listOf()).contains(p1)) return false;
                }
                case 8 -> { // CUC_NEKO
                    if (!save.getUnlockedNekoTypeIds().contains(p1)) return false;
                }
                case 7, 9 -> { return false; } // CUC_GROUP / CUC_DISTANCE: travel-only drop
                default -> {}
            }
        }
        return true;
    }

    /** 按 PlayerFrameConfig + PlayerFrameCondConfig(FUT_*) 自动结算进度并在达标时发放头像框道具与红点 */
    public List<int[]> evaluateAndSyncFrames(LocalSave save, long now) {
        List<int[]> result = new ArrayList<>();
        int defProp = save.isFullTest() ? 99 : 0;
        for (GameTables.PlayerFrameCfg fc : tables.playerFrameConfigs.values()) {
            GameTables.PlayerFrameCondCfg cond = tables.playerFrameCondConfigs.get(fc.unlockId());
            int curVal = 0;
            boolean unlocked = save.isFullTest() || fc.propId() <= 0 || save.getPropCount(fc.propId(), defProp) > 0;
            if (cond != null) {
                switch (cond.unlockType()) {
                    case 0 -> { curVal = 1; unlocked = true; } // FUT_NONE
                    case 1 -> { // FUT_NEKO_FAVOR
                        curVal = save.getCounterMap("neko_favor", (cond.param1() * 1000L + 1L) + "", 0);
                        if (curVal >= cond.param2()) unlocked = true;
                    }
                    case 2 -> { // FUT_CATTERY
                        curVal = save.getInt("cattery_hatch_count", 0);
                        if (curVal >= cond.param2()) unlocked = true;
                    }
                    case 3 -> { // FUT_TRAVEL_PHOTO
                        curVal = countTotalPhotosInGroup(save, cond.param1());
                        if (curVal >= cond.param2()) unlocked = true;
                    }
                    case 4 -> { // FUT_FASHION
                        curVal = save.getIntList("unlocked_fashions", Compat.listOf()).size();
                        if (curVal >= cond.param2()) unlocked = true;
                    }
                    case 5 -> { // FUT_NEKOMM
                        curVal = save.getUnlockedNekoTypeIds().size();
                        if (curVal >= cond.param2()) unlocked = true;
                    }
                    case 6 -> { // FUT_ENTRUST_QUEST
                        int qid = save.getEntrustQuestId();
                        boolean finished = save.getIntList("entrust_finished_quests", Compat.listOf()).contains(cond.param1());
                        curVal = finished ? cond.param1() : Math.max(0, qid - 1);
                        if (finished || qid > cond.param1() || qid == 0) unlocked = true;
                    }
                    case 9 -> { // FUT_TREASURE
                        curVal = save.getIntList("unlocked_treasures", Compat.listOf()).size();
                        if (curVal >= cond.param2()) unlocked = true;
                    }
                    case 10, 11 -> { // FUT_MONTH_CARD / FUT_PERMANENT
                        long expAt = save.getLongCounterMap("month_card_expire", String.valueOf(cond.param1()), 0L);
                        curVal = (expAt > now) ? 1 : 0;
                        if (curVal > 0) unlocked = true;
                    }
                    default -> { curVal = unlocked ? 1 : 0; }
                }
            }
            int newProp = 0;
            if (unlocked && fc.propId() > 0 && !save.isFullTest() && save.getPropCount(fc.propId(), 0) <= 0) {
                save.setCounterMap("backpack", String.valueOf(fc.propId()), 1);
                save.addUniqueInt("frame_red_dots", fc.id());
                newProp = fc.propId();
            }
            result.add(new int[]{fc.id(), curVal, newProp});
        }
        return result;
    }

    public int resolvePrimaryFormId(LocalSave save, int nekoId) {
        List<Integer> wearing = save.getWearingFashions(nekoId, 1);
        if (!wearing.isEmpty() && wearing.get(0) > 0) return wearing.get(0);
        List<Integer> defaults = tables.defaultWearFashionIds(nekoId);
        if (!defaults.isEmpty() && defaults.get(0) > 0) return defaults.get(0);
        List<Integer> all = tables.nekoFashions.getOrDefault(nekoId, Compat.listOf());
        return !all.isEmpty() ? all.get(0) : 10101;
    }

    public void writePlayerTravelSceneAlbumPhotos(LocalSave save, int nekoId, ProtoWire.Writer target, int fieldNum) {
        Map<Integer, Integer> owned = collectOwnedNekoPhotoCounts(save, save.isFullTest())
                .getOrDefault(nekoId, Compat.mapOf());
        Map<Integer, Map<Integer, Integer>> byForm = new LinkedHashMap<>();
        for (Map.Entry<String, Long> fe : save.getCounterMapSnapshot("neko_photo_forms_" + nekoId).entrySet()) {
            long cnt = fe.getValue() != null ? fe.getValue() : 0L;
            if (cnt <= 0L) continue;
            String[] parts = fe.getKey().split("_");
            if (parts.length == 2) {
                try {
                    int pid = Integer.parseInt(parts[0]);
                    int fid = Integer.parseInt(parts[1]);
                    if (pid > 0 && fid > 0) {
                        byForm.computeIfAbsent(pid, k -> new LinkedHashMap<>())
                                .merge(fid, (int) Math.min(Integer.MAX_VALUE, cnt), Integer::sum);
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        int fallbackForm = resolvePrimaryFormId(save, nekoId);
        LinkedHashSet<Integer> photoIds = new LinkedHashSet<>(owned.keySet());
        photoIds.addAll(byForm.keySet());
        for (int pid : photoIds) {
            int total = owned.getOrDefault(pid, 0);
            Map<Integer, Integer> forms = new LinkedHashMap<>(byForm.getOrDefault(pid, Compat.mapOf()));
            int attributed = 0;
            for (int c : forms.values()) attributed += c;
            if (total > attributed) {
                forms.merge(fallbackForm, total - attributed, Integer::sum);
            }
            if (forms.isEmpty()) continue;
            ProtoWire.Writer ppi = ProtoWire.writer().writeInt(1, pid);
            for (Map.Entry<Integer, Integer> fe : forms.entrySet()) {
                if (fe.getKey() > 0 && fe.getValue() > 0) {
                    ppi.writeMsg(2, ProtoWire.writer().writeInt(1, fe.getKey()).writeInt(2, fe.getValue()));
                }
            }
            target.writeMsg(fieldNum, ppi);
        }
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
        for (Map.Entry<String, Long> fe : save.getCounterMapSnapshot("alchemy_failed_tips").entrySet()) {
            String[] parts = fe.getKey().split("_");
            if (parts.length == 2 && fe.getValue() != null && fe.getValue() > 0) {
                try {
                    alc.writeMsg(3, ProtoWire.writer()
                            .writeInt(1, Integer.parseInt(parts[0]))
                            .writeInt(2, Integer.parseInt(parts[1])));
                } catch (NumberFormatException ignored) {}
            }
        }
        return alc;
    }
}
