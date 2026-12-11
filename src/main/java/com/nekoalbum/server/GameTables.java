package com.nekoalbum.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Loads game binary config tables from unpacked/table_data/*.bytes and protocol enum mappings from tools/proto_enums.json.
 */
public final class GameTables {
    public final Path projectRoot;
    public final Path tableDir;
    public final Map<Integer, String> idToName = new HashMap<>();
    public final Map<String, Integer> nameToId = new HashMap<>();

    public final List<Integer> allNekoTypeIds;
    public final List<Integer> allCgIds;
    public final List<Integer> allMusicIds;
    public final List<Integer> allFunctionIds;
    public final List<Integer> allPveLevelIds;
    public final List<Integer> allActionAppearIds;
    public final List<Integer> allDanceActionIds;
    public final Map<Integer, List<Integer>> nekoFashions;
    public final List<Integer> allFashionIds;
    public final Map<Integer, List<Integer>> shopItemsByType;
    public final List<Integer> starterPropIds;

    public GameTables(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.tableDir = this.projectRoot.resolve("unpacked").resolve("table_data");
        loadProtoEnums();

        List<Integer> rawNekos = loadTableIds("neko_basic_config.bytes");
        List<Integer> nekos = new ArrayList<>();
        for (int nid : rawNekos) {
            if (nid != 1999) nekos.add(nid);
        }
        this.allNekoTypeIds = nekos.isEmpty() ? List.of(1001) : List.copyOf(nekos);
        this.allCgIds = List.copyOf(loadTableIds("CGConfig.bytes"));
        this.allMusicIds = List.copyOf(loadTableIds("res_dance_music_config.bytes"));
        this.allFunctionIds = List.copyOf(loadTableIds("NewFunctionConfig.bytes"));
        List<Integer> pve = loadTableIds("res_dance_pve_level_config.bytes");
        this.allPveLevelIds = pve.isEmpty() ? List.of(10101) : List.copyOf(pve);
        List<Integer> appears = loadTableIds("nekoActionAppear.bytes");
        this.allActionAppearIds = appears.isEmpty() ? List.of(101001) : List.copyOf(appears);
        List<Integer> danceActs = loadTableIds("res_dance_action_config.bytes");
        this.allDanceActionIds = danceActs.isEmpty() ? List.of(10101, 10102, 10103, 10104) : List.copyOf(danceActs);
        this.nekoFashions = loadFashionMap();
        List<Integer> fids = new ArrayList<>();
        for (List<Integer> list : nekoFashions.values()) fids.addAll(list);
        this.allFashionIds = List.copyOf(fids);
        this.shopItemsByType = loadShopMap();

        LinkedHashSet<Integer> props = new LinkedHashSet<>();
        props.addAll(loadTableIds("FeedPropsConfig.bytes"));
        props.addAll(loadTableIds("WorldTourPropConfig.bytes"));
        List<Integer> baseProps = loadTableIds("PropsConfig.bytes");
        for (int i = 0; i < Math.min(500, baseProps.size()); i++) {
            props.add(baseProps.get(i));
        }
        this.starterPropIds = List.copyOf(props);
    }

    private void loadProtoEnums() {
        Path p = projectRoot.resolve("tools").resolve("proto_enums.json");
        if (!Files.exists(p)) return;
        try {
            String text = Files.readString(p, StandardCharsets.UTF_8);
            Map<String, Object> obj = JsonMini.parseObject(text);
            for (Map.Entry<String, Object> e : obj.entrySet()) {
                if (e.getValue() instanceof Number n) {
                    int id = n.intValue();
                    nameToId.put(e.getKey(), id);
                    idToName.put(id, e.getKey());
                }
            }
        } catch (IOException ex) {
            System.err.println("[TABLES] Failed to read proto_enums.json: " + ex.getMessage());
        }
    }

    private List<Integer> loadTableIds(String filename) {
        Path path = tableDir.resolve(filename);
        if (!Files.exists(path)) return List.of();
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            int nlen = bb.getInt(pos);
            pos += 4 + nlen;
            int count = bb.getInt(pos);
            pos += 4;
            List<Integer> ids = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                ids.add(rid);
                pos += rlen;
            }
            return ids;
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load " + filename + ": " + ex.getMessage());
            return List.of();
        }
    }

    private Map<Integer, List<Integer>> loadFashionMap() {
        Path path = tableDir.resolve("FashionConfig.bytes");
        Map<Integer, List<Integer>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            int nlen = bb.getInt(pos);
            pos += 4 + nlen;
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                if (rlen >= 12) {
                    int nekoId = bb.getInt(pos + 8);
                    res.computeIfAbsent(nekoId, k -> new ArrayList<>()).add(rid);
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load FashionConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, List<Integer>> loadShopMap() {
        Path path = tableDir.resolve("CommodityConfig.bytes");
        Map<Integer, List<Integer>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            int nlen = bb.getInt(pos);
            pos += 4 + nlen;
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                if (rlen >= 8) {
                    int shopType = bb.getInt(pos + 4);
                    res.computeIfAbsent(shopType, k -> new ArrayList<>()).add(rid);
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load CommodityConfig.bytes: " + ex.getMessage());
        }
        return res;
    }
}
