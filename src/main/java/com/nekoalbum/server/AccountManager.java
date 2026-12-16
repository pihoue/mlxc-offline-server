package com.nekoalbum.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages multiple isolated offline accounts under saves/<account_id>.json
 * with template support ("full_test" vs "fresh_new") and runtime switching.
 * A fresh installation starts with zero accounts; accounts are created on demand
 * via the client login dialog (POST /local/login with CreateAccount=true) or the /admin panel.
 */
public final class AccountManager {
    private final Path savesDir;
    private final Path indexPath;
    private final Path legacyJavaSave;
    private final Path legacyPySave;
    private final GameTables tables;
    private final Map<Long, LocalSave> saveCache = new ConcurrentHashMap<>();
    private final Map<Long, Map<String, Object>> registry = new LinkedHashMap<>();
    private long activeAccountId = 0L;
    private volatile LocalSave transientSave;

    public AccountManager(Path projectRoot, GameTables tables) {
        Path javaDir = projectRoot.resolve("server-java");
        this.savesDir = Files.isDirectory(javaDir) ? javaDir.resolve("saves") : projectRoot.resolve("saves");
        this.indexPath = savesDir.resolve("accounts.json");
        this.legacyJavaSave = javaDir.resolve("local_save.json");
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
        if (!registry.containsKey(activeAccountId)) {
            activeAccountId = registry.isEmpty() ? 0L : registry.keySet().iterator().next();
            dirty = true;
        }
        if (dirty && (Files.exists(indexPath) || !registry.isEmpty())) {
            persistIndex();
        }
        if (activeAccountId > 0L) {
            getSave(activeAccountId);
        }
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
                throw new UncheckedIOException("Failed to persist accounts.json", e2);
            }
        }
    }

    public synchronized long getActiveAccountId() {
        return activeAccountId;
    }

    public LocalSave getActiveSave() {
        return getSave(getActiveAccountId());
    }

    private LocalSave getTransientSave() {
        LocalSave s = transientSave;
        if (s != null) return s;
        synchronized (this) {
            if (transientSave == null) {
                try {
                    Path tmp = Files.createTempFile("neko-guest-", ".json");
                    tmp.toFile().deleteOnExit();
                    transientSave = new LocalSave(tmp, null, tables, 0L, "fresh_new");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return transientSave;
        }
    }

    public LocalSave getSave(long accountId) {
        if (accountId <= 0L) return getTransientSave();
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
        if (accountId <= 0L) return getActiveSave();
        if (!registry.containsKey(accountId)) {
            String tpl = normalizeTemplate(templateIfMissing);
            registry.put(accountId, makeMeta(tpl, "fresh_new".equals(tpl) ? "新号 " + accountId : "满图鉴号 " + accountId));
        }
        this.activeAccountId = accountId;
        persistIndex();
        LocalSave s = getSave(accountId);
        System.out.printf("[ACCOUNTS] Switched active account -> %d (template=%s, role_created=%s)%n",
                accountId, s.getTemplate(), s.getBoolean("role_created", false));
        return s;
    }

    public synchronized long createAccount(String template, String label, boolean activate) {
        return createAccount(template, label, activate, null);
    }

    private long createAccount(String template, String label, boolean activate, String accountName) {
        String tpl = normalizeTemplate(template);
        long nextId = 100001L;
        for (long id : registry.keySet()) {
            if (id >= nextId) nextId = id + 1;
        }
        String finalLabel = (label == null || label.isBlank())
                ? ("fresh_new".equals(tpl) ? "新号 " + nextId : "满图鉴号 " + nextId)
                : label;
        Map<String, Object> meta = makeMeta(tpl, finalLabel);
        if (accountName != null) meta.put("account_name", accountName);
        registry.put(nextId, meta);
        if (activate) {
            this.activeAccountId = nextId;
        }
        persistIndex();
        getSave(nextId);
        System.out.printf("[ACCOUNTS] Created account %d (template=%s, label=%s, active=%s)%n",
                nextId, tpl, finalLabel, activate);
        return nextId;
    }

    public synchronized long resolveAccountId(String accountOrId) {
        if (accountOrId == null || accountOrId.isBlank()) {
            return activeAccountId;
        }
        String key = accountOrId.strip();
        for (Map.Entry<Long, Map<String, Object>> entry : registry.entrySet()) {
            String id = String.valueOf(entry.getKey());
            String existingName = String.valueOf(entry.getValue().getOrDefault("account_name", id));
            if (key.equals(id) || key.equals(existingName)) {
                return entry.getKey();
            }
        }
        try {
            return Long.parseLong(key);
        } catch (NumberFormatException ignored) {
            return activeAccountId;
        }
    }

    public synchronized LocalSave loginByName(String accountName, boolean create) {
        if (accountName == null) throw new IllegalArgumentException("请输入账号名");
        String name = accountName.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 32
                || !name.codePoints().allMatch(c -> Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.')) {
            throw new IllegalArgumentException("账号名需为 1–32 个字母、数字、中文、下划线、短横线或点");
        }
        for (Map.Entry<Long, Map<String, Object>> entry : registry.entrySet()) {
            String id = String.valueOf(entry.getKey());
            String existingName = String.valueOf(entry.getValue().getOrDefault("account_name", id));
            if (name.equals(existingName) || name.equals(id)) {
                if (create) throw new IllegalArgumentException("账号已存在，请点击登录");
                this.activeAccountId = entry.getKey();
                persistIndex();
                System.out.printf("[ACCOUNTS] Login by name '%s' -> account %d%n", name, entry.getKey());
                return getSave(entry.getKey());
            }
        }
        if (!create) throw new IllegalArgumentException("账号不存在，请先创建账号");
        long id = createAccount("fresh_new", name, true, name);
        return getSave(id);
    }

    public synchronized String getAccountName(long accountId) {
        Map<String, Object> meta = registry.get(accountId);
        return meta == null ? String.valueOf(accountId)
                : String.valueOf(meta.getOrDefault("account_name", String.valueOf(accountId)));
    }

    public synchronized LocalSave resetAccount(long accountId) {
        if (accountId <= 0L) return getTransientSave();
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
            row.put("account_name", getAccountName(id));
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
