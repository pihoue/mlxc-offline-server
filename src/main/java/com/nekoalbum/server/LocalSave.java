package com.nekoalbum.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Thread-safe local JSON persistence for offline player state (per-account).
 * Supports "full_test" and "fresh_new" templates and automatic migration from legacy local_save.json.
 */
public final class LocalSave {
    public static final int STARTER_NEKO_TYPE_ID = 1014;
    private static final String FRESH_STARTER_ITEMS_KEY = "fresh_starter_items_version";
    private static final int FRESH_STARTER_ITEMS_VERSION = 4;

    private final Path savePath;
    private final GameTables tables;
    private final long accountId;
    private final String template;
    private final Map<String, Object> data;

    public LocalSave(Path savePath, Path legacySavePath, GameTables tables) {
        this(savePath, legacySavePath, tables, 100001L, "full_test");
    }

    public LocalSave(Path savePath, Path legacySavePath, GameTables tables, long accountId, String template) {
        this.savePath = savePath;
        this.tables = tables;
        this.accountId = accountId;
        this.template = "fresh_new".equalsIgnoreCase(template) ? "fresh_new" : "full_test";
        this.data = loadOrInit(legacySavePath);
    }

    public long getAccountId() {
        return accountId;
    }

    public String getTemplate() {
        return data == null ? template : getString("template", template);
    }

    public boolean isFullTest() {
        return "full_test".equalsIgnoreCase(getTemplate());
    }

    private Map<String, Object> defaultData() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("account_id", accountId);
        d.put("template", template);
        d.put("lobby_id", 1L);

        Map<String, Object> assets = new LinkedHashMap<>();
        if ("fresh_new".equalsIgnoreCase(template)) {
            d.put("player_name", "新晋铲屎官");
            d.put("icon_id", 1L);
            d.put("role_created", false);
            d.put("new_create", true);
            d.put("level", 1L);
            d.put("days", 1L);
            d.put("master_nekomm", STARTER_NEKO_TYPE_ID * 1000L + 1);
            d.put("player_hp", (long) tables.commonInt("PLAYER_BORN_HP_LIMIT", 2000));
            Map<String, Object> motMap = new LinkedHashMap<>();
            motMap.put(String.valueOf(STARTER_NEKO_TYPE_ID * 1000L + 1), (long) defaultNekoMotivation());
            d.put("neko_motivation", motMap);
            d.put("pray_power_cur", 0L);
            d.put("pray_power_total", 0L);
            d.put("pray_power_chip", 0L);
            d.put("plot_route", 999L); // PLOT_UNKONWN -> triggers LobbyReadyForNewAccount + Tutorial1_1_StartAnimation
            d.put("tutorial_skip", 0L);
            d.put("tutorial_ids", new ArrayList<>());
            d.put("entrust_quest_id", 1L);
            d.put("entrust_group_id", 1L);
            d.put("entrust_finished_quests", new ArrayList<>());
            d.put("unlocked_nekos", new ArrayList<>(Compat.listOf((long) STARTER_NEKO_TYPE_ID))); // starter catgirl: 琉璃 (1014)
            int starterBg = tables.nekoDefaultBgIds.getOrDefault(STARTER_NEKO_TYPE_ID, 0);
            if (starterBg > 0) {
                Map<String, Object> bgMap = new LinkedHashMap<>();
                bgMap.put(String.valueOf(STARTER_NEKO_TYPE_ID), (long) starterBg);
                d.put("neko_bg", bgMap);
            }
            List<Long> bornMusics = new ArrayList<>();
            for (int mid : tables.bornMusicIds) bornMusics.add((long) mid);
            d.put("unlocked_musics", bornMusics);
            List<Long> starterFuncs = new ArrayList<>();
            for (int fid : tables.starterFunctionIds) starterFuncs.add((long) fid);
            d.put("unlocked_functions", starterFuncs);
            d.put("unlocked_cgs", new ArrayList<>());
            assets.put("1", 1000L);   // AT_COIN
            assets.put("2", 100L);    // AT_DIAMOND
            assets.put("4", 0L);      // AT_STEP (fresh start = 0)
            assets.put("11", 10L);    // AT_CREDITS_GASHPON
            assets.put("12", 10L);    // AT_CREDITS_BELL
            assets.put("15", 10L);    // AT_GIFT
            assets.put("16", 0L);     // AT_CRYSTAL
            assets.put("19", 5L);     // AT_TICKET
            assets.put("20", 0L);     // AT_FRIEND
            assets.put("21", 100L);   // AT_ENERGY
            assets.put("22", 100L);   // AT_SPIRIT
            assets.put("23", 0L);     // AT_SOUL
        } else {
            d.put("player_name", "LocalPlayer");
            d.put("icon_id", 1L);
            d.put("role_created", true);
            d.put("new_create", false);
            d.put("level", 30L);
            d.put("days", 7L);
            d.put("master_nekomm", 1001001L);
            d.put("player_hp", (long) tables.commonInt("PLAYER_HP_MAX_LIMIT", 5000));
            d.put("plot_route", 2L); // PLOT_NONE (already past initial onboarding)
            d.put("tutorial_skip", 1L);
            assets.put("1", 999999L);   // AT_COIN
            assets.put("2", 99999L);    // AT_DIAMOND
            assets.put("4", 9999L);     // AT_STEP
            assets.put("11", 999L);     // AT_CREDITS_GASHPON
            assets.put("12", 999L);     // AT_CREDITS_BELL
            assets.put("15", 999L);     // AT_GIFT
            assets.put("16", 999L);     // AT_CRYSTAL
            assets.put("19", 999L);     // AT_TICKET
            assets.put("20", 999L);     // AT_FRIEND
            assets.put("21", 999L);     // AT_ENERGY
            assets.put("22", 999L);     // AT_SPIRIT
            assets.put("23", 999L);     // AT_SOUL
        }
        d.put("assets", assets);
        return d;
    }

    private boolean ensureFreshStarterItems(Map<String, Object> target) {
        if (!"fresh_new".equalsIgnoreCase(String.valueOf(target.get("template")))) return false;
        int version = intValue(target.get(FRESH_STARTER_ITEMS_KEY), 0);
        if (version >= FRESH_STARTER_ITEMS_VERSION) return false;

        Map<String, Object> backpack = copyMap(target.get("backpack"));
        boolean giftTutorialFinished = target.get("tutorial_ids") instanceof List<?> ids
                && ids.stream().anyMatch(id -> intValue(id, 0) == 202);
        if (version < 1 && !giftTutorialFinished && intValue(target.get("tutorial_skip"), 0) == 0) {
            GameTables.NekoBasicCfg starterNeko = tables.nekoBasics.get(STARTER_NEKO_TYPE_ID);
            if (starterNeko == null || starterNeko.favorProps().isEmpty()) {
                throw new IllegalStateException("Missing tutorial gifts in neko_basic_config for " + STARTER_NEKO_TYPE_ID);
            }
            for (int propId : starterNeko.favorProps()) {
                if (!tables.giftFavorValues.containsKey(propId)) {
                    throw new IllegalStateException("Invalid tutorial gift in PropsConfig: " + propId);
                }
                addMinimumPropCount(backpack, propId, 1);
            }
        }

        boolean otherSlotHasCat = false;
        if (target.get("cat_repo") instanceof Map<?, ?> repo) {
            for (Object v : repo.values()) {
                if (v instanceof Number n && n.intValue() > 0) {
                    otherSlotHasCat = true;
                    break;
                }
            }
        }
        if (!otherSlotHasCat && target.get("cattery_state") instanceof Map<?, ?> st) {
            for (int i = 1; i < 4; i++) {
                if (intValue(st.get(String.valueOf(i)), 0) != 0) {
                    otherSlotHasCat = true;
                    break;
                }
            }
        }
        if (!otherSlotHasCat && needsFirstHatch(target)) {
            Map<String, Object> states = copyMap(target.get("cattery_state"));
            int state = intValue(states.get("0"), 0);
            if (state == 0 || state == 1) {
                Map<String, Object> breeds = copyMap(target.get("cattery_breed"));
                // Repair unhatched Q1 slot still holding pre-fix 502 (Snow) when tutorial hasn't finished G1 yet.
                int curBreed = intValue(breeds.get("0"), 0);
                boolean needsQ1BreedReset = version < 4 && (state == 0 || (state == 1 && curBreed != tables.starterCatBreedId
                        && target.get("entrust_finished_quests") instanceof List<?> fq
                        && fq.stream().noneMatch(x -> intValue(x, 0) == 1)));
                int breed = (state == 0 || needsQ1BreedReset) ? tables.starterCatBreedId
                        : curBreed;
                GameTables.CatBasicCfg cat = tables.catBasics.get(breed);
                if (cat == null || cat.foods().size() != 4) {
                    throw new IllegalStateException("Missing tutorial cat or food recipe in catBasicConfig: " + breed);
                }
                for (GameTables.CostItem food : cat.foods()) {
                    if (!tables.propConfigs.containsKey(food.param())) {
                        throw new IllegalStateException("Invalid tutorial food in PropsConfig: " + food.param());
                    }
                    addMinimumPropCount(backpack, food.param(), food.count());
                }
                if (state == 0) {
                    states.put("0", 1L); // CS_UNHATCHED
                    target.put("cattery_state", states);
                }
                breeds.put("0", (long) breed);
                target.put("cattery_breed", breeds);
            }
        }
        // v4 migration: if an existing pre-fix save (like Q5 save 100003) already completed Q1 under the old
        // 502 starter bug and therefore lacks neko 1010 needed by Q7/Q19, repair unlocked_nekos/bg/motivation.
        int tutorialNekoId = tables.commonInt("FAKE_TRAVEL_NEKO_ID", 1010);
        if (version < 4 && tutorialNekoId > 0
                && target.get("entrust_finished_quests") instanceof List<?> finishedList
                && finishedList.stream().anyMatch(x -> intValue(x, 0) == 1)) {
            List<Long> nekos = new ArrayList<>();
            boolean hasTutNeko = false;
            if (target.get("unlocked_nekos") instanceof List<?> rawNekos) {
                for (Object o : rawNekos) {
                    long nid = intValue(o, 0);
                    if (nid > 0L) {
                        nekos.add(nid);
                        if (nid == tutorialNekoId) hasTutNeko = true;
                    }
                }
            }
            if (!hasTutNeko) {
                nekos.add((long) tutorialNekoId);
                target.put("unlocked_nekos", nekos);
                String uidKey = String.valueOf(tutorialNekoId * 1000L + 1);
                Map<String, Object> bgMap = copyMap(target.get("neko_bg"));
                int bgId = tables.nekoDefaultBgIds.getOrDefault(tutorialNekoId, 0);
                if (bgId > 0 && !bgMap.containsKey(uidKey)) {
                    bgMap.put(uidKey, (long) bgId);
                    target.put("neko_bg", bgMap);
                }
                Map<String, Object> motPre = copyMap(target.get("neko_motivation"));
                if (!motPre.containsKey(uidKey)) {
                    motPre.put(uidKey, (long) Math.min(tables.commonInt("NEKO_MOTIVATION_MAX_VALUE", 200), 100));
                    target.put("neko_motivation", motPre);
                }
            }
        }
        // v3 migration: seed calm motivation (100/200) if missing so Q5 (10122) lollipop isn't blocked as "already full",
        // and auto-convert any wrongly banked IT_AUTOUSE pray items (300005/300006) or asset 26 into pray_power.
        Map<String, Object> motMap = copyMap(target.get("neko_motivation"));
        String starterUidKey = String.valueOf(STARTER_NEKO_TYPE_ID * 1000L + 1);
        if (!motMap.containsKey(starterUidKey)) {
            motMap.put(starterUidKey, (long) Math.min(tables.commonInt("NEKO_MOTIVATION_MAX_VALUE", 200), 100));
            target.put("neko_motivation", motMap);
        }
        int curPray = intValue(target.get("pray_power_cur"), 0);
        int totPray = intValue(target.get("pray_power_total"), 0);
        int chipPray = intValue(target.get("pray_power_chip"), 0);
        int starCnt = intValue(backpack.remove("300006"), 0);
        int chipCnt = intValue(backpack.remove("300005"), 0);
        Map<String, Object> assets = copyMap(target.get("assets"));
        int bankedRt26 = intValue(assets.remove("26"), 0);
        if (bankedRt26 > 0) {
            assets.remove("26");
            target.put("assets", assets);
        }
        int addPow = starCnt + bankedRt26;
        if (addPow > 0) {
            curPray += addPow;
            totPray += addPow;
        }
        if (chipCnt > 0) {
            chipPray += chipCnt;
        }
        while (true) {
            int need = tables.resolvePrayPowerCompChipCount(totPray, 300006);
            if (chipPray < need) break;
            chipPray -= need;
            curPray += 1;
            totPray += 1;
        }
        target.put("pray_power_cur", (long) curPray);
        target.put("pray_power_total", (long) totPray);
        target.put("pray_power_chip", (long) chipPray);

        target.put("backpack", backpack);
        target.put(FRESH_STARTER_ITEMS_KEY, (long) FRESH_STARTER_ITEMS_VERSION);
        return true;
    }

    private boolean needsFirstHatch(Map<String, Object> target) {
        if (intValue(target.get("entrust_quest_id"), 1) != 1) return false;
        if (target.get("entrust_finished_quests") instanceof List<?> ids
                && ids.stream().anyMatch(id -> intValue(id, 0) == 1)) return false;
        GameTables.EntrustQuestCfg firstQuest = tables.entrustQuests.get(1);
        if (firstQuest == null) throw new IllegalStateException("Missing first entrust quest in EntrustQuestConfig");
        Map<String, Object> progress = copyMap(target.get("entrust_sub_progress"));
        for (int id : firstQuest.subTaskIds()) {
            GameTables.SubEntrustQuestCfg task = tables.subEntrustQuests.get(id);
            if (task == null) throw new IllegalStateException("Missing subtask in SubEntrustQuestConfig: " + id);
            if (task.type() == 47 // EQT_CATTERY_REWARD
                    && intValue(progress.get(String.valueOf(id)), 0) < Math.max(1, task.param2())) return true;
        }
        return false;
    }

    private static void addMinimumPropCount(Map<String, Object> backpack, int propId, int minimumCount) {
        String key = String.valueOf(propId);
        if (!(backpack.get(key) instanceof Number n) || n.longValue() < minimumCount) {
            backpack.put(key, (long) minimumCount);
        }
    }

    private static int intValue(Object value, int defaultValue) {
        return value instanceof Number n ? n.intValue() : defaultValue;
    }

    private static Map<String, Object> copyMap(Object value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                copy.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        return copy;
    }

    public synchronized void resetToTemplate() {
        Map<String, Object> base = defaultData();
        ensureFreshStarterItems(base);
        data.clear();
        data.putAll(base);
        save();
    }

    private Map<String, Object> loadOrInit(Path legacyPath) {
        Map<String, Object> base = defaultData();
        Path source = Files.exists(savePath) ? savePath : (legacyPath != null && Files.exists(legacyPath) ? legacyPath : null);
        if (source == null) {
            ensureFreshStarterItems(base);
            persist(base);
            return base;
        }
        Map<String, Object> loaded;
        try {
            loaded = JsonMini.parseObject(Compat.readString(source));
        } catch (IOException | RuntimeException ex) {
            System.err.println("[SAVE] Failed to load " + source + ": " + ex.getMessage());
            ensureFreshStarterItems(base);
            return base;
        }
        Map<String, Object> assets = copyMap(base.get("assets"));
        assets.putAll(copyMap(loaded.get("assets")));
        base.putAll(loaded);
        base.put("assets", assets);
        boolean starterItemsChanged = ensureFreshStarterItems(base);
        if (!savePath.equals(source) || starterItemsChanged) {
            persist(base);
        }
        return base;
    }

    private void persist(Map<String, Object> snapshot) {
        try {
            if (savePath.getParent() != null) Files.createDirectories(savePath.getParent());
            Path tmp = savePath.resolveSibling(savePath.getFileName() + ".tmp");
            Compat.writeString(tmp, JsonMini.stringify(snapshot, true));
            Files.move(tmp, savePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            try {
                Compat.writeString(savePath, JsonMini.stringify(snapshot, true));
            } catch (IOException e2) {
                System.err.println("[SAVE] Failed to persist " + savePath + ": " + e2.getMessage());
            }
        }
    }

    public synchronized void save() {
        persist(data);
    }

    public synchronized String getString(String key, String def) {
        Object v = data.get(key);
        return v != null ? String.valueOf(v) : def;
    }

    public synchronized long getLong(String key, long def) {
        Object v = data.get(key);
        return (v instanceof Number n) ? n.longValue() : def;
    }

    public synchronized int getInt(String key, int def) {
        return (int) getLong(key, def);
    }

    public synchronized boolean getBoolean(String key, boolean def) {
        Object v = data.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return def;
    }

    public synchronized List<Integer> getUnlockedNekoTypeIds() {
        if (isFullTest()) return tables.playableNekoTypeIds;
        List<Integer> raw = getIntList("unlocked_nekos", Compat.listOf());
        List<Integer> filtered = new ArrayList<>(raw.size());
        for (int nid : raw) {
            GameTables.NekoBasicCfg cfg = tables.nekoBasics.get(nid);
            if (cfg == null || !cfg.isHide()) filtered.add(nid);
        }
        return filtered;
    }

    public synchronized long getMasterNekoUid() {
        long defUid = (long) getLeadNekoTypeId() * 1000L + 1L;
        return getLong("master_nekomm", defUid);
    }

    public synchronized int getLeadNekoTypeId() {
        List<Integer> owned = getUnlockedNekoTypeIds();
        if (!owned.isEmpty()) return owned.get(0);
        return isFullTest() ? 1001 : STARTER_NEKO_TYPE_ID;
    }

    public synchronized List<Integer> getUnlockedMusicIds() {
        if (isFullTest()) return tables.allMusicIds;
        LinkedHashSet<Integer> merged = new LinkedHashSet<>(tables.bornMusicIds);
        merged.addAll(getIntList("unlocked_musics", Compat.listOf()));
        return new ArrayList<>(merged);
    }

    public synchronized List<Integer> getUnlockedDanceActions(int nekoTypeId) {
        if (isFullTest()) return tables.allDanceActionIds;
        LinkedHashSet<Integer> merged = new LinkedHashSet<>(tables.getDefaultBornActions(nekoTypeId));
        merged.addAll(getIntList("unlocked_dance_actions", Compat.listOf()));
        return new ArrayList<>(merged);
    }

    public synchronized List<Integer> getUnlockedFunctionIds() {
        if (isFullTest()) return tables.allFunctionIds;
        LinkedHashSet<Integer> merged = new LinkedHashSet<>(tables.starterFunctionIds);
        merged.addAll(getIntList("unlocked_functions", Compat.listOf()));
        int curQid = getEntrustQuestId();
        int curGrp = getEntrustGroupId();
        for (GameTables.FunctionUnlockRule rule : tables.functionUnlockRules) {
            if (rule.unlockType1() == 0) {
                merged.add(rule.funcId());
            } else if (rule.unlockType1() == 2 && curQid > rule.unlock1Value1()) {
                merged.add(rule.funcId());
            } else if (rule.unlockType1() == 3 && curGrp > rule.unlock1Value1()) {
                merged.add(rule.funcId());
            }
        }
        return new ArrayList<>(merged);
    }

    public synchronized int getEntrustQuestId() {
        return getInt("entrust_quest_id", isFullTest() ? 0 : 1);
    }

    public synchronized int getEntrustGroupId() {
        int qid = getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (cfg != null) return cfg.groupId();
        return getInt("entrust_group_id", 1);
    }

    public synchronized int getEntrustSubProgress(int subId) {
        return getCounterMap("entrust_sub_progress", String.valueOf(subId), 0);
    }

    public synchronized void setEntrustSubProgress(int subId, int progress) {
        setCounterMap("entrust_sub_progress", String.valueOf(subId), progress);
    }

    public synchronized List<Integer> advanceEntrustQuest(int completedQid) {
        Set<Integer> before = new LinkedHashSet<>(getUnlockedFunctionIds());
        int nextQid = completedQid + 1;
        GameTables.EntrustQuestCfg prevCfg = tables.entrustQuests.get(completedQid);
        GameTables.EntrustQuestCfg nextCfg = tables.entrustQuests.get(nextQid);
        int prevGrp = prevCfg != null ? prevCfg.groupId() : getEntrustGroupId();
        int nextGrp = nextCfg != null ? nextCfg.groupId() : prevGrp;

        addUniqueInt("entrust_finished_quests", completedQid);
        if (nextCfg != null && nextGrp != prevGrp) {
            // Stay at completed last quest of prevGrp until 4217 claims the group chest
            data.put("entrust_quest_id", (long) completedQid);
            data.put("entrust_group_id", (long) prevGrp);
            data.put("entrust_quest_rewarded", (long) completedQid);
            data.put("entrust_group_pending_claim", (long) prevGrp);
        } else {
            data.put("entrust_quest_rewarded", 0L);
            data.put("entrust_group_pending_claim", 0L);
            data.put("entrust_quest_id", (long) (nextCfg != null ? nextQid : 0));
            data.put("entrust_group_id", (long) nextGrp);
            data.put("entrust_sub_progress", new LinkedHashMap<>());
        }
        return collectNewlyUnlockedFunctions(before);
    }

    public synchronized List<Integer> advanceAfterGroupClaim(int claimedGid) {
        Set<Integer> before = new LinkedHashSet<>(getUnlockedFunctionIds());
        int curQid = getEntrustQuestId();
        int pendingGrp = getInt("entrust_group_pending_claim", 0);
        if (pendingGrp == claimedGid || (curQid > 0 && getEntrustGroupId() == claimedGid)) {
            int maxQidInGrp = curQid;
            for (GameTables.EntrustQuestCfg eq : tables.entrustQuests.values()) {
                if (eq.groupId() == claimedGid && eq.id() > maxQidInGrp) {
                    maxQidInGrp = eq.id();
                }
            }
            int nextQid = maxQidInGrp + 1;
            GameTables.EntrustQuestCfg nextCfg = tables.entrustQuests.get(nextQid);
            int nextGrp = nextCfg != null ? nextCfg.groupId() : claimedGid;
            data.put("entrust_quest_rewarded", 0L);
            data.put("entrust_group_pending_claim", 0L);
            data.put("entrust_quest_id", (long) (nextCfg != null ? nextQid : 0));
            data.put("entrust_group_id", (long) nextGrp);
            data.put("entrust_sub_progress", new LinkedHashMap<>());
        }
        return collectNewlyUnlockedFunctions(before);
    }

    private List<Integer> collectNewlyUnlockedFunctions(Set<Integer> before) {
        Set<Integer> after = new LinkedHashSet<>(getUnlockedFunctionIds());
        List<Integer> newlyUnlocked = new ArrayList<>();
        for (int fid : after) {
            if (!before.contains(fid)) {
                newlyUnlocked.add(fid);
                addUniqueInt("unlocked_functions", fid);
            }
        }
        save();
        return newlyUnlocked;
    }

    public synchronized List<Integer> getUnlockedCgIds() {
        if (isFullTest()) return tables.allCgIds;
        return getIntList("unlocked_cgs", Compat.listOf());
    }

    public synchronized List<Integer> getUnlockedTreasureIds() {
        if (isFullTest()) return tables.allTreasureIds;
        return getIntList("unlocked_treasures", Compat.listOf());
    }

    public synchronized boolean isMonthCardActive(int cardId, long now) {
        if (getLongCounterMap("month_card_expire", String.valueOf(cardId), 0L) > now) return true;
        return isFullTest();
    }

    public synchronized void put(String key, Object val) {
        data.put(key, val);
        save();
    }

    public synchronized Map<String, Long> getAssets() {
        Map<String, Long> out = new LinkedHashMap<>();
        Object raw = data.get("assets");
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getValue() instanceof Number n) {
                    out.put(String.valueOf(e.getKey()), n.longValue());
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getOrCreateMap(String key) {
        Object v = data.get(key);
        if (v instanceof Map<?, ?> m) return (Map<String, Object>) m;
        Map<String, Object> fresh = new LinkedHashMap<>();
        data.put(key, fresh);
        return fresh;
    }

    public synchronized List<Integer> getIntList(String key, List<Integer> def) {
        Object v = data.get(key);
        if (!(v instanceof List<?> list) || list.isEmpty()) return new ArrayList<>(def);
        List<Integer> res = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o instanceof Number n) res.add(n.intValue());
        }
        return res;
    }

    @SuppressWarnings("unchecked")
    public synchronized void addUniqueInt(String key, int val) {
        Object v = data.get(key);
        List<Object> list = (v instanceof List<?> l) ? (List<Object>) l : new ArrayList<>();
        data.put(key, list);
        for (Object o : list) {
            if (o instanceof Number n && n.intValue() == val) return;
        }
        list.add((long) val);
        save();
    }

    @SuppressWarnings("unchecked")
    public synchronized void removeInt(String key, int val) {
        Object v = data.get(key);
        if (!(v instanceof List<?> l) || l.isEmpty()) return;
        List<Object> list = (List<Object>) l;
        if (list.removeIf(o -> o instanceof Number n && n.intValue() == val)) {
            save();
        }
    }

    public synchronized int getPropCount(int propId, int defaultCount) {
        return getCounterMap("backpack", String.valueOf(propId), defaultCount);
    }

    public synchronized int consumeProp(int propId, int delta, int defaultCount) {
        int cur = getCounterMap("backpack", String.valueOf(propId), defaultCount);
        int next = Math.max(0, cur - Math.max(1, delta));
        setCounterMap("backpack", String.valueOf(propId), next);
        return next;
    }

    public synchronized List<Integer> getWearingFashions(int nkId, int sceneId) {
        Map<String, Object> wf = getOrCreateMap("wearing_fashions");
        Object nkObj = wf.get(String.valueOf(nkId));
        if (nkObj instanceof Map<?, ?> nkMap && nkMap.containsKey(String.valueOf(sceneId))) {
            Object scObj = nkMap.get(String.valueOf(sceneId));
            if (scObj instanceof List<?> list) {
                List<Integer> res = new ArrayList<>(list.size());
                for (Object o : list) {
                    if (o instanceof Number n && n.intValue() > 0) res.add(n.intValue());
                }
                return res;
            }
        }
        return tables.defaultWearFashionIds(nkId);
    }

    @SuppressWarnings("unchecked")
    public synchronized void setWearingFashions(int nkId, int sceneId, List<Integer> fids) {
        Map<String, Object> wf = getOrCreateMap("wearing_fashions");
        Object nkObj = wf.get(String.valueOf(nkId));
        Map<String, Object> nkMap = (nkObj instanceof Map<?, ?> m) ? (Map<String, Object>) m : new LinkedHashMap<>();
        wf.put(String.valueOf(nkId), nkMap);
        LinkedHashSet<Long> dedup = new LinkedHashSet<>();
        for (int fid : fids) {
            if (fid > 0) dedup.add((long) fid);
        }
        nkMap.put(String.valueOf(sceneId), new ArrayList<>(dedup));
        save();
    }

    public synchronized List<Integer> getKv(int kvKey) {
        Map<String, Object> kv = getOrCreateMap("kv");
        Object raw = kv.get(String.valueOf(kvKey));
        List<Integer> res = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) res.add(n.intValue());
            }
        }
        return res;
    }

    public synchronized List<Integer> addKv(int kvKey, List<Integer> added) {
        Map<String, Object> kv = getOrCreateMap("kv");
        LinkedHashSet<Long> set = new LinkedHashSet<>();
        for (int x : getKv(kvKey)) set.add((long) x);
        for (int x : added) {
            if (x > 0) set.add((long) x);
        }
        kv.put(String.valueOf(kvKey), new ArrayList<>(set));
        save();
        List<Integer> res = new ArrayList<>(set.size());
        for (Long l : set) res.add(l.intValue());
        return res;
    }

    public synchronized int incrementCounterMap(String mapKey, String subKey, int delta, int initial) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        int cur = (m.get(subKey) instanceof Number n) ? n.intValue() : initial;
        int next = cur + delta;
        m.put(subKey, (long) next);
        save();
        return next;
    }

    public synchronized int getCounterMap(String mapKey, String subKey, int def) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        Object v = m.get(subKey);
        return (v instanceof Number n) ? n.intValue() : def;
    }

    public synchronized int getCatteryBreed(String slot) {
        return getCounterMap("cattery_breed", slot, getCounterMap("cattery_type", slot, tables.starterCatBreedId));
    }

    public synchronized Map<Integer, Integer> startCatteryHatch(String slot, Map<Integer, Integer> foods, int defaultCount,
                                                        int breed, int duration, long endTime, GameTables.CostItem reward, int pity) {
        Map<Integer, Integer> remaining = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> food : foods.entrySet()) {
            int count = getPropCount(food.getKey(), defaultCount);
            if (count < food.getValue()) return Compat.mapOf();
            remaining.put(food.getKey(), count - food.getValue());
        }
        Map<String, Object> backpack = getOrCreateMap("backpack");
        remaining.forEach((id, count) -> backpack.put(String.valueOf(id), count.longValue()));
        getOrCreateMap("cattery_type").put(slot, (long) (reward.type() == 14 ? reward.param() : STARTER_NEKO_TYPE_ID));
        getOrCreateMap("cattery_breed").put(slot, (long) breed);
        getOrCreateMap("cattery_rw_type").put(slot, (long) reward.type());
        getOrCreateMap("cattery_rw_id").put(slot, (long) reward.param());
        getOrCreateMap("cattery_rw_cnt").put(slot, (long) reward.count());
        getOrCreateMap("cattery_end_time").put(slot, endTime);
        getOrCreateMap("cattery_duration").put(slot, (long) duration);
        getOrCreateMap("cattery_feed_pity").put("global", (long) pity);
        getOrCreateMap("cattery_state").put(slot, 2L); // CS_HATCHING
        save();
        return remaining;
    }

    public synchronized void setCounterMap(String mapKey, String subKey, int val) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        m.put(subKey, (long) val);
        save();
    }

    public synchronized long getLongCounterMap(String mapKey, String subKey, long def) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        Object v = m.get(subKey);
        return (v instanceof Number n) ? n.longValue() : def;
    }

    public synchronized void setLongCounterMap(String mapKey, String subKey, long val) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        m.put(subKey, val);
        save();
    }

    public synchronized String getStringMapVal(String mapKey, String subKey, String def) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        Object v = m.get(subKey);
        return v != null ? String.valueOf(v) : def;
    }

    public synchronized void setStringMapVal(String mapKey, String subKey, String val) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        if (val == null) m.remove(subKey);
        else m.put(subKey, val);
        save();
    }

    public synchronized void removeCounterMapKey(String mapKey, String subKey) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        if (m.remove(subKey) != null) {
            save();
        }
    }

    public synchronized void clearCounterMap(String mapKey) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        if (!m.isEmpty()) {
            m.clear();
            save();
        }
    }

    public synchronized Map<String, Long> getCounterMapSnapshot(String mapKey) {
        Map<String, Object> m = getOrCreateMap(mapKey);
        Map<String, Long> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (e.getValue() instanceof Number n) {
                out.put(e.getKey(), n.longValue());
            }
        }
        return out;
    }

    public synchronized long getAsset(int assetType) {
        Map<String, Object> assets = getOrCreateMap("assets");
        Object v = assets.get(String.valueOf(assetType));
        return (v instanceof Number n) ? n.longValue() : 0L;
    }

    public synchronized long addAssetDelta(int assetType, long delta) {
        Map<String, Object> assets = getOrCreateMap("assets");
        String k = String.valueOf(assetType);
        long cur = (assets.get(k) instanceof Number n) ? n.longValue() : 0L;
        long next = Math.max(0L, cur + delta);
        assets.put(k, next);
        save();
        return next;
    }

    public int defaultNekoMotivation() {
        int maxMot = tables.commonInt("NEKO_MOTIVATION_MAX_VALUE", 200);
        return isFullTest() ? maxMot : Math.min(maxMot, 100);
    }

    public synchronized int[] addPrayPower(int deltaPower) {
        int cur = Math.max(0, getInt("pray_power_cur", 0) + deltaPower);
        int tot = getInt("pray_power_total", 0);
        if (deltaPower > 0) tot += deltaPower;
        int chip = getInt("pray_power_chip", 0);
        data.put("pray_power_cur", (long) cur);
        data.put("pray_power_total", (long) tot);
        save();
        return new int[]{cur, tot, chip};
    }

    public synchronized int[] addPrayPowerChips(int addChips) {
        int cur = getInt("pray_power_cur", 0);
        int tot = getInt("pray_power_total", 0);
        int chip = getInt("pray_power_chip", 0) + Math.max(0, addChips);
        while (true) {
            int need = tables.resolvePrayPowerCompChipCount(tot, 300006);
            if (chip < need) break;
            chip -= need;
            cur += 1;
            tot += 1;
        }
        data.put("pray_power_cur", (long) cur);
        data.put("pray_power_total", (long) tot);
        data.put("pray_power_chip", (long) chip);
        save();
        return new int[]{cur, tot, chip};
    }

    public synchronized void putActionGroup(int groupId, List<Integer> actions) {
        Map<String, Object> ag = getOrCreateMap("action_groups");
        List<Long> longs = new ArrayList<>(actions.size());
        for (int a : actions) longs.add((long) a);
        ag.put(String.valueOf(groupId), longs);
        save();
    }

    public synchronized Map<Integer, List<Integer>> getActionGroupsSnapshot() {
        Map<String, Object> ag = getOrCreateMap("action_groups");
        Map<Integer, List<Integer>> res = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : ag.entrySet()) {
            try {
                int gid = Integer.parseInt(e.getKey());
                List<Integer> acts = new ArrayList<>();
                if (e.getValue() instanceof List<?> raw) {
                    for (Object o : raw) {
                        if (o instanceof Number n) acts.add(n.intValue());
                    }
                }
                res.put(gid, acts);
            } catch (NumberFormatException ignored) {}
        }
        return res;
    }

    @SuppressWarnings("unchecked")
    public synchronized void addCustomPostcard(int nekoId, String msg) {
        Object raw = data.get("custom_postcards");
        List<Object> list = (raw instanceof List<?> l) ? (List<Object>) l : new ArrayList<>();
        data.put("custom_postcards", list);
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("neko_id", (long) nekoId);
        card.put("msg", msg == null ? "" : msg);
        card.put("ts", System.currentTimeMillis() / 1000L);
        list.add(card);
        save();
    }

    public synchronized List<Map<String, Object>> getCustomPostcardsSnapshot() {
        Object raw = data.get("custom_postcards");
        List<Map<String, Object>> res = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : m.entrySet()) {
                        copy.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    res.add(copy);
                }
            }
        }
        return res;
    }

    @SuppressWarnings("unchecked")
    public synchronized List<Map<String, Object>> getOrInitMails() {
        Object raw = data.get("mails");
        if (raw instanceof List<?> l) {
            return (List<Map<String, Object>>) l;
        }
        List<Map<String, Object>> mails = new ArrayList<>();
        data.put("mails", mails);
        return mails;
    }

    public synchronized void markMailRead(long mailId) {
        for (Map<String, Object> m : getOrInitMails()) {
            if (m.get("mail_id") instanceof Number n && n.longValue() == mailId) {
                m.put("read", 1L);
                save();
                return;
            }
        }
    }

    public synchronized Map<String, Object> claimMailAttachment(long mailId) {
        for (Map<String, Object> m : getOrInitMails()) {
            if (m.get("mail_id") instanceof Number n && n.longValue() == mailId) {
                long claimed = (m.get("is_award_get") instanceof Number c) ? c.longValue() : 0L;
                if (claimed != 0L) return null;
                m.put("read", 1L);
                m.put("is_award_get", 1L);
                save();
                return m;
            }
        }
        return null;
    }

    public synchronized void deleteMail(long mailId) {
        List<Map<String, Object>> mails = getOrInitMails();
        if (mails.removeIf(m -> m.get("mail_id") instanceof Number n && n.longValue() == mailId)) {
            save();
        }
    }

    public synchronized void deleteReadMails(long mailType) {
        List<Map<String, Object>> mails = getOrInitMails();
        boolean removed = mails.removeIf(m -> {
            long mt = (m.get("mail_type") instanceof Number t) ? t.longValue() : 1L;
            long rd = (m.get("read") instanceof Number r) ? r.longValue() : 0L;
            long cl = (m.get("is_award_get") instanceof Number c) ? c.longValue() : 0L;
            return (mailType <= 0 || mt == mailType) && rd == 1L && cl == 1L;
        });
        if (removed) save();
    }
}
