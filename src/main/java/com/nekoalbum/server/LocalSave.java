package com.nekoalbum.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Thread-safe local JSON persistence for offline player state.
 * Automatically migrates from legacy server/local_save.json if present on first run.
 */
public final class LocalSave {
    private final Path savePath;
    private final GameTables tables;
    private final Map<String, Object> data;

    public LocalSave(Path savePath, Path legacySavePath, GameTables tables) {
        this.savePath = savePath;
        this.tables = tables;
        this.data = loadOrInit(legacySavePath);
    }

    private Map<String, Object> defaultData() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("account_id", 100001L);
        d.put("player_name", "LocalPlayer");
        d.put("level", 30L);
        d.put("master_nekomm", 1001001L);
        d.put("plot_route", 1001L);
        d.put("lobby_id", 1L);

        Map<String, Object> assets = new LinkedHashMap<>();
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
        d.put("assets", assets);
        return d;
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
}
