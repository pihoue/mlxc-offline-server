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
        return getString("template", template);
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
            d.put("master_nekomm", 1014001L);
            d.put("plot_route", 999L); // PLOT_UNKONWN -> triggers LobbyReadyForNewAccount + Tutorial1_1_StartAnimation
            d.put("tutorial_skip", 0L);
            d.put("tutorial_ids", new ArrayList<>());
            d.put("entrust_quest_id", 1L);
            d.put("entrust_group_id", 1L);
            d.put("entrust_finished_quests", new ArrayList<>());
            d.put("unlocked_nekos", new ArrayList<>(List.of(1014L))); // starter catgirl: 琉璃 (1014)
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
            Map<String, Object> starterBag = new LinkedHashMap<>();
            starterBag.put("4001", 3L);   // starter cat food for hatch tutorial
            starterBag.put("100040", 3L); // starter cat food prop
            d.put("backpack", starterBag);
        } else {
            d.put("player_name", "LocalPlayer");
            d.put("icon_id", 1L);
            d.put("role_created", true);
            d.put("new_create", false);
            d.put("level", 30L);
            d.put("days", 7L);
            d.put("master_nekomm", 1001001L);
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

    public synchronized void resetToTemplate() {
        data.clear();
        data.putAll(defaultData());
        save();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadOrInit(Path legacyPath) {
        Map<String, Object> base = defaultData();
        Path source = Files.exists(savePath) ? savePath : (legacyPath != null && Files.exists(legacyPath) ? legacyPath : null);
        if (source != null) {
            try {
                Map<String, Object> loaded = JsonMini.parseObject(Files.readString(source, StandardCharsets.UTF_8));
                Map<String, Object> mergedAssets = new LinkedHashMap<>((Map<String, Object>) base.get("assets"));
                if (loaded.get("assets") instanceof Map<?, ?> loadedAssets) {
                    for (Map.Entry<?, ?> e : loadedAssets.entrySet()) {
                        mergedAssets.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                base.putAll(loaded);
                base.put("assets", mergedAssets);
                if (!Files.exists(savePath)) {
                    persist(base);
                }
            } catch (Exception ex) {
                System.err.println("[SAVE] Failed to load " + source + ": " + ex.getMessage());
            }
        } else {
            persist(base);
        }
        return base;
    }

    private void persist(Map<String, Object> snapshot) {
        try {
            if (savePath.getParent() != null) Files.createDirectories(savePath.getParent());
            Path tmp = savePath.resolveSibling(savePath.getFileName() + ".tmp");
            Files.writeString(tmp, JsonMini.stringify(snapshot, true), StandardCharsets.UTF_8);
            Files.move(tmp, savePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            try {
                Files.writeString(savePath, JsonMini.stringify(snapshot, true), StandardCharsets.UTF_8);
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
        if (isFullTest()) return tables.allNekoTypeIds;
        return getIntList("unlocked_nekos", List.of());
    }

    public synchronized List<Integer> getUnlockedFunctionIds() {
        if (isFullTest()) return tables.allFunctionIds;
        LinkedHashSet<Integer> merged = new LinkedHashSet<>(tables.starterFunctionIds);
        merged.addAll(getIntList("unlocked_functions", List.of()));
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

        if (nextGrp != prevGrp) {
            data.put("entrust_finished_quests", new ArrayList<>());
        } else {
            addUniqueInt("entrust_finished_quests", completedQid);
        }
        data.put("entrust_quest_id", (long) (nextCfg != null ? nextQid : 0));
        data.put("entrust_group_id", (long) nextGrp);
        data.put("entrust_sub_progress", new LinkedHashMap<>());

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
        return getIntList("unlocked_cgs", List.of());
    }

    public synchronized void put(String key, Object val) {
        data.put(key, val);
        save();
    }

    @SuppressWarnings("unchecked")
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

    @SuppressWarnings("unchecked")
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

    public synchronized int getPropCount(int propId, int defaultCount) {
        return getCounterMap("backpack", String.valueOf(propId), defaultCount);
    }

    public synchronized int consumeProp(int propId, int delta, int defaultCount) {
        int cur = getCounterMap("backpack", String.valueOf(propId), defaultCount);
        int next = Math.max(0, cur - Math.max(1, delta));
        setCounterMap("backpack", String.valueOf(propId), next);
        return next;
    }

    @SuppressWarnings("unchecked")
    public synchronized List<Integer> getWearingFashions(int nkId, int sceneId) {
        Map<String, Object> wf = getOrCreateMap("wearing_fashions");
        Object nkObj = wf.get(String.valueOf(nkId));
        if (nkObj instanceof Map<?, ?> nkMap) {
            Object scObj = nkMap.get(String.valueOf(sceneId));
            if (scObj instanceof List<?> list && !list.isEmpty()) {
                List<Integer> res = new ArrayList<>(list.size());
                for (Object o : list) {
                    if (o instanceof Number n && n.intValue() > 0) res.add(n.intValue());
                }
                if (!res.isEmpty()) return res;
            }
        }
        List<Integer> fids = tables.nekoFashions.getOrDefault(nkId, List.of());
        return fids.isEmpty() ? List.of() : List.of(fids.get(0));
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

    @SuppressWarnings("unchecked")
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

    public synchronized void putActionGroup(int groupId, List<Integer> actions) {
        Map<String, Object> ag = getOrCreateMap("action_groups");
        List<Long> longs = new ArrayList<>(actions.size());
        for (int a : actions) longs.add((long) a);
        ag.put(String.valueOf(groupId), longs);
        save();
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

    @SuppressWarnings("unchecked")
    public synchronized List<Map<String, Object>> getOrInitMails() {
        Object raw = data.get("mails");
        if (raw instanceof List<?> l) {
            return (List<Map<String, Object>>) l;
        }
        List<Map<String, Object>> mails = new ArrayList<>();
        Map<String, Object> welcome = new LinkedHashMap<>();
        welcome.put("mail_id", 1001L);
        welcome.put("mail_type", 1L);
        welcome.put("read", 0L);
        welcome.put("is_award_get", 0L);
        welcome.put("subject", "欢迎回到猫灵相册");
        welcome.put("content", "本地离线存档已就绪，祝你在猫灵小镇玩得开心！");
        welcome.put("reward_type", 1L);
        welcome.put("reward_param", 1L);
        welcome.put("reward_count", 500L);
        welcome.put("timestamp", System.currentTimeMillis() / 1000L);
        mails.add(welcome);
        data.put("mails", mails);
        save();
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
