package com.nekoalbum.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages multiple isolated offline accounts under server-java/saves/<account_id>.json
 * with template support ("full_test" vs "fresh_new") and runtime switching.
 */
public final class AccountManager {
    private final Path savesDir;
    private final Path indexPath;
    private final Path legacyJavaSave;
    private final Path legacyPySave;
    private final GameTables tables;
    private final Map<Long, LocalSave> saveCache = new ConcurrentHashMap<>();
    private final Map<Long, Map<String, Object>> registry = new LinkedHashMap<>();
    private long activeAccountId = 100001L;

    public AccountManager(Path projectRoot, GameTables tables) {
        this.savesDir = projectRoot.resolve("server-java").resolve("saves");
        this.indexPath = savesDir.resolve("accounts.json");
        this.legacyJavaSave = projectRoot.resolve("server-java").resolve("local_save.json");
        this.legacyPySave = projectRoot.resolve("server").resolve("local_save.json");
        this.tables = tables;
        loadOrInitIndex();
    }

    @SuppressWarnings("unchecked")
    private synchronized void loadOrInitIndex() {
        try {
            Files.createDirectories(savesDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        if (Files.exists(indexPath)) {
            try {
                Map<String, Object> root = JsonMini.parseObject(Files.readString(indexPath, StandardCharsets.UTF_8));
                if (root.get("active_account_id") instanceof Number n) {
                    this.activeAccountId = n.longValue();
                }
                if (root.get("accounts") instanceof Map<?, ?> accMap) {
                    for (Map.Entry<?, ?> e : accMap.entrySet()) {
                        long id = Long.parseLong(String.valueOf(e.getKey()));
                        if (e.getValue() instanceof Map<?, ?> meta) {
                            Map<String, Object> copy = new LinkedHashMap<>();
                            for (Map.Entry<?, ?> me : meta.entrySet()) {
                                copy.put(String.valueOf(me.getKey()), me.getValue());
                            }
                            registry.put(id, copy);
                        }
                    }
                }
            } catch (Exception ex) {
                System.err.println("[ACCOUNTS] Failed to read accounts.json: " + ex.getMessage());
            }
        }

        boolean dirty = false;
        if (!registry.containsKey(100001L)) {
            registry.put(100001L, makeMeta("full_test", "满图鉴测试号"));
            dirty = true;
        }
        if (!registry.containsKey(100002L)) {
            registry.put(100002L, makeMeta("fresh_new", "纯净新号"));
            dirty = true;
        }
        if (!registry.containsKey(activeAccountId)) {
            activeAccountId = 100001L;
            dirty = true;
        }
        if (dirty || !Files.exists(indexPath)) {
            persistIndex();
        }
        getSave(activeAccountId);
    }

    private static Map<String, Object> makeMeta(String template, String label) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("template", normalizeTemplate(template));
        m.put("label", (label == null || label.isBlank()) ? template : label);
        m.put("created_at", System.currentTimeMillis() / 1000L);
        return m;
    }

    public static String normalizeTemplate(String template) {
        return "fresh_new".equalsIgnoreCase(template) ? "fresh_new" : "full_test";
    }

    private synchronized void persistIndex() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("active_account_id", activeAccountId);
        Map<String, Object> accs = new LinkedHashMap<>();
        for (Map.Entry<Long, Map<String, Object>> e : registry.entrySet()) {
            accs.put(String.valueOf(e.getKey()), e.getValue());
        }
        root.put("accounts", accs);
        try {
            Path tmp = indexPath.resolveSibling("accounts.json.tmp");
            Files.writeString(tmp, JsonMini.stringify(root, true), StandardCharsets.UTF_8);
            Files.move(tmp, indexPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            try {
                Files.writeString(indexPath, JsonMini.stringify(root, true), StandardCharsets.UTF_8);
            } catch (IOException e2) {
                System.err.println("[ACCOUNTS] Failed to persist accounts.json: " + e2.getMessage());
            }
        }
    }

    public synchronized long getActiveAccountId() {
        return activeAccountId;
    }

    public LocalSave getActiveSave() {
        return getSave(getActiveAccountId());
    }

    public LocalSave getSave(long accountId) {
        return saveCache.computeIfAbsent(accountId, id -> {
            String tpl;
            synchronized (this) {
                Map<String, Object> meta = registry.get(id);
                if (meta == null) {
                    tpl = "fresh_new";
                    registry.put(id, makeMeta(tpl, "新号 " + id));
                    persistIndex();
                } else {
                    tpl = normalizeTemplate(String.valueOf(meta.getOrDefault("template", "full_test")));
                }
            }
            Path saveFile = savesDir.resolve(id + ".json");
            Path migrateFrom = null;
            if (id == 100001L && !Files.exists(saveFile)) {
                if (Files.exists(legacyJavaSave)) migrateFrom = legacyJavaSave;
                else if (Files.exists(legacyPySave)) migrateFrom = legacyPySave;
            }
            return new LocalSave(saveFile, migrateFrom, tables, id, tpl);
        });
    }

    public synchronized LocalSave switchAccount(long accountId, String templateIfMissing) {
        if (!registry.containsKey(accountId)) {
            String tpl = normalizeTemplate(templateIfMissing);
            registry.put(accountId, makeMeta(tpl, "fresh_new".equals(tpl) ? "新号 " + accountId : "测试号 " + accountId));
        }
        this.activeAccountId = accountId;
        persistIndex();
        LocalSave s = getSave(accountId);
        System.out.printf("[ACCOUNTS] Switched active account -> %d (template=%s, role_created=%s)%n",
                accountId, s.getTemplate(), s.getBoolean("role_created", false));
        return s;
    }

    public synchronized long createAccount(String template, String label, boolean activate) {
        String tpl = normalizeTemplate(template);
        long nextId = 100001L;
        for (long id : registry.keySet()) {
            if (id >= nextId) nextId = id + 1;
        }
        String finalLabel = (label == null || label.isBlank())
                ? ("fresh_new".equals(tpl) ? "新号 " + nextId : "测试号 " + nextId)
                : label;
        registry.put(nextId, makeMeta(tpl, finalLabel));
        if (activate) {
            this.activeAccountId = nextId;
        }
        persistIndex();
        getSave(nextId);
        System.out.printf("[ACCOUNTS] Created account %d (template=%s, label=%s, active=%s)%n",
                nextId, tpl, finalLabel, activate);
        return nextId;
    }

    public synchronized LocalSave resetAccount(long accountId) {
        LocalSave s = getSave(accountId);
        s.resetToTemplate();
        System.out.printf("[ACCOUNTS] Reset account %d to template=%s%n", accountId, s.getTemplate());
        return s;
    }

    public synchronized Map<String, Object> listAccountsSnapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active_account_id", activeAccountId);
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<Long, Map<String, Object>> e : registry.entrySet()) {
            long id = e.getKey();
            LocalSave s = getSave(id);
            Map<String, Object> row = new LinkedHashMap<>(e.getValue());
            row.put("account_id", id);
            row.put("active", id == activeAccountId);
            row.put("player_name", s.getString("player_name", ""));
            row.put("level", s.getInt("level", 1));
            row.put("role_created", s.getBoolean("role_created", false));
            row.put("neko_count", s.getUnlockedNekoTypeIds().size());
            row.put("func_count", s.getUnlockedFunctionIds().size());
            list.add(row);
        }
        out.put("accounts", list);
        return out;
    }
}
