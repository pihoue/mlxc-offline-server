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

    public record EntrustQuestCfg(int id, int groupId, List<Integer> subTaskIds,
                                  int rt1, int rp1, int rc1,
                                  int rt2, int rp2, int rc2,
                                  int rt3, int rp3, int rc3) {}

    public record SubEntrustQuestCfg(int id, int type, int param1, int param2) {}

    public record FunctionUnlockRule(int funcId, int unlockType1, int unlock1Value1) {}

    public record CommodityCfg(int id, int shopId, int propId, int sellNum, int assetType, int sellPrice, int buyLimit) {}

    public record DailyQuestCfg(int id, int type, int target, int targetValue,
                                int rt1, int rp1, int rc1,
                                int rt2, int rp2, int rc2) {}

    public record WorkCfg(int id, int durationSec, int energyPerTick, int earnPerTick, int intervalSec) {}

    public record SevenDayRewardCfg(int day,
                                    int rt1, int rp1, int rc1,
                                    int rt2, int rp2, int rc2,
                                    int rt3, int rp3, int rc3) {}

    public record DanceTeacherCfg(int id, int level, int assetType, int assetValue, int studyTimeSec, int teacherType) {}

    public record DanceSeatCfg(int seatNum, int unlockType, int assetType, int cost) {}

    public record GashaponMachineCfg(int id, int nekoId, int ticketPropId, int ticketCount) {}

    public record CostItem(int type, int param, int count) {}

    public record PveLevelCfg(int id, int firstRt1, int firstRp1, int firstRc1,
                              int firstRt2, int firstRp2, int firstRc2,
                              int clearCoin, int dropPropId, int dropPkgId) {}

    public record DropPkgEntry(int genGroupId, int rate) {}

    public record PropGenEntry(int rt, int rp, int minCnt, int maxCnt, int weight) {}

    public record HatchLotteryCfg(int id, int assetType, int assetCost, int ticketPropId) {}

    public record ColorEggCfg(int id, int coinReward, int propId, int propCount) {}

    public record RefineProduceCfg(int id, int minVal, int maxVal, int dropPkgId) {}

    public record GardenBlockCfg(int id, int rt, int rp, int rc, int cooldownSec) {}

    public record FoodProduceCfg(int id, int shopId, List<CostItem> costs, int durationSec, int dropPkgId) {}

    public record EventRewardCfg(int id, CostItem br1, CostItem br2, CostItem br3) {}

    public record AlchemyRecipeCfg(int recipeId, int type, int hpReduce, int dropPkgId, int outRt, int outRp, int outRc) {}

    public record CatGodRewardCfg(int id, int needStars, List<CostItem> rewards) {}

    public record PropEffectCfg(int propId, int propType, int effectType, int effectParam) {}

    public record AssetsConvertCfg(int sourceAsset, int targetAsset, int sourceUnit, int targetUnit) {}

    public record CreditRewardCfg(int id, int assetType, int cost, int dropPkgId, int buyLimit) {}

    public final List<Integer> allNekoTypeIds;
    public final List<Integer> allCgIds;
    public final List<Integer> allMusicIds;
    public final List<Integer> allFunctionIds;
    public final List<Integer> starterFunctionIds;
    public final List<FunctionUnlockRule> functionUnlockRules;
    public final Map<Integer, EntrustQuestCfg> entrustQuests;
    public final Map<Integer, SubEntrustQuestCfg> subEntrustQuests;
    public final List<Integer> allPveLevelIds;
    public final List<Integer> allActionAppearIds;
    public final List<Integer> allDanceActionIds;
    public final Map<Integer, List<Integer>> nekoFashions;
    public final List<Integer> allFashionIds;
    public final Map<Integer, List<Integer>> shopItemsByType;
    public final Map<Integer, CommodityCfg> commodities;
    public final Map<Integer, DailyQuestCfg> dailyQuests;
    public final List<Integer> allEmployIds;
    public final List<Integer> allWorkIds;
    public final Map<Integer, WorkCfg> workConfigs;
    public final Map<Integer, Integer> feedPropHatchSeconds;
    public final Map<Integer, SevenDayRewardCfg> sevenDayRewards;
    public final List<DanceTeacherCfg> danceTeachers;
    public final List<Integer> allDanceCourseIds;
    public final Map<Integer, DanceSeatCfg> danceSeats;
    public final Map<Integer, GashaponMachineCfg> gashaponMachines;
    public final Map<Integer, Integer> giftFavorValues;
    public final Map<String, Integer> nekoStarCoinCosts;
    public final Map<String, List<CostItem>> fashionUpgradeCosts;
    public final Map<Integer, CostItem> employUnlockCosts;
    public final Map<Integer, List<CostItem>> treasureActiveCosts;
    public final Map<String, List<CostItem>> treasureUpdateCosts;
    public final Map<String, List<CostItem>> fetterLevelCosts;
    public final Map<String, List<CostItem>> fetterStarCosts;
    public final Map<Integer, List<CostItem>> buildUnlockCosts;
    public final Map<Integer, List<CostItem>> buildScienceCosts;
    public final Map<Integer, PveLevelCfg> pveLevels;
    public final Map<Integer, HatchLotteryCfg> hatchLotteries;
    public final Map<Integer, CostItem> shopEventRewards;
    public final Map<Integer, ColorEggCfg> colorEggs;
    public final Map<Integer, Integer> travelBaseRevenue;
    public final Map<Integer, List<DropPkgEntry>> dropPackages;
    public final Map<Integer, List<PropGenEntry>> propGenGroups;
    public final Map<Integer, Integer> entrustGroupDropPkg;
    public final Map<Integer, Integer> monthCardDailyDropPkg;
    public final Map<Integer, Integer> travelTimesDropPkg;
    public final Map<Integer, Integer> worldTourDropPkg;
    public final List<RefineProduceCfg> refineProduces;
    public final Map<Integer, Integer> refinePropValues;
    public final Map<Integer, GardenBlockCfg> gardenBlocks;
    public final Map<Integer, FoodProduceCfg> foodProduces;
    public final Map<Integer, EventRewardCfg> eventRewards;
    public final Map<Integer, CostItem> danceRefreshCosts;
    public final Map<Integer, AlchemyRecipeCfg> alchemyRecipes;
    public final Map<Integer, Integer> creditRewardDropPkg;
    public final Map<Integer, CreditRewardCfg> creditRewards;
    public final Map<String, List<CostItem>> formQualityCosts;
    public final Map<Integer, Integer> travelAlbumDropPkg;
    public final Map<Integer, Integer> photoCollectDropPkg;
    public final Map<Integer, Integer> photoCollectRateDropPkg;
    public final Map<Integer, CatGodRewardCfg> catGodRewards;
    public final Map<Integer, PropEffectCfg> propEffects;
    public final Map<Integer, AssetsConvertCfg> assetsConvert;
    public final Map<Integer, Integer> danceSegmentCoins;
    public final Map<String, Integer> commonInts;
    public final List<Integer> allTreasureIds;
    public final List<Integer> allBuildIds;
    public final List<Integer> allFetterIds;
    public final List<Integer> allFoodWorkshopIds;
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
        this.functionUnlockRules = List.copyOf(loadFunctionUnlockRules());
        List<Integer> starterFuncs = new ArrayList<>();
        for (FunctionUnlockRule r : this.functionUnlockRules) {
            if (r.unlockType1() == 0) starterFuncs.add(r.funcId());
        }
        this.starterFunctionIds = List.copyOf(starterFuncs);
        this.entrustQuests = Collections.unmodifiableMap(loadEntrustQuests());
        this.subEntrustQuests = Collections.unmodifiableMap(loadSubEntrustQuests());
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
        Map<Integer, CommodityCfg> commMap = loadCommodities();
        this.commodities = Collections.unmodifiableMap(commMap);
        Map<Integer, List<Integer>> shopMap = new LinkedHashMap<>();
        for (CommodityCfg c : commMap.values()) {
            shopMap.computeIfAbsent(c.shopId(), k -> new ArrayList<>()).add(c.id());
        }
        this.shopItemsByType = Collections.unmodifiableMap(shopMap);
        this.dailyQuests = Collections.unmodifiableMap(loadDailyQuests());
        List<Integer> employs = loadTableIds("EmployConfig.bytes");
        this.allEmployIds = employs.isEmpty() ? List.of(1, 2, 3) : List.copyOf(employs);
        Map<Integer, WorkCfg> wMap = loadWorkConfigs();
        this.workConfigs = Collections.unmodifiableMap(wMap);
        List<Integer> works = new ArrayList<>(wMap.keySet());
        this.allWorkIds = works.isEmpty() ? List.of(110102) : List.copyOf(works);
        this.feedPropHatchSeconds = Collections.unmodifiableMap(loadFeedPropHatchSeconds());
        this.sevenDayRewards = Collections.unmodifiableMap(loadSevenDayRewards());
        this.danceTeachers = List.copyOf(loadDanceTeachers());
        this.allDanceCourseIds = List.copyOf(loadTableIds("DanceClassCourseConfig.bytes"));
        this.danceSeats = Collections.unmodifiableMap(loadDanceSeats());
        this.gashaponMachines = Collections.unmodifiableMap(loadGashaponMachines());
        this.giftFavorValues = Collections.unmodifiableMap(loadGiftFavorValues());
        this.nekoStarCoinCosts = Collections.unmodifiableMap(loadNekoStarCoinCosts());
        this.fashionUpgradeCosts = Collections.unmodifiableMap(loadFashionUpgradeCosts());
        this.employUnlockCosts = Collections.unmodifiableMap(loadEmployUnlockCosts());
        this.treasureActiveCosts = Collections.unmodifiableMap(loadTreasureActiveCosts());
        this.treasureUpdateCosts = Collections.unmodifiableMap(loadTreasureUpdateCosts());
        this.fetterLevelCosts = Collections.unmodifiableMap(loadFetterLevelCosts());
        this.fetterStarCosts = Collections.unmodifiableMap(loadFetterStarCosts());
        this.buildUnlockCosts = Collections.unmodifiableMap(loadBuildUnlockCosts());
        this.buildScienceCosts = Collections.unmodifiableMap(loadBuildScienceCosts());
        this.pveLevels = Collections.unmodifiableMap(loadPveLevels());
        this.hatchLotteries = Collections.unmodifiableMap(loadHatchLotteries());
        this.shopEventRewards = Collections.unmodifiableMap(loadShopEventRewards());
        this.colorEggs = Collections.unmodifiableMap(loadColorEggs());
        this.travelBaseRevenue = Collections.unmodifiableMap(loadTravelBaseRevenue());
        this.dropPackages = Collections.unmodifiableMap(loadDropPackages());
        this.propGenGroups = Collections.unmodifiableMap(loadPropGenGroups());
        this.entrustGroupDropPkg = Collections.unmodifiableMap(loadIdToIntCol("EntrustQuestGroupConfig.bytes", 2, 4));
        this.monthCardDailyDropPkg = Collections.unmodifiableMap(loadIdToIntCol("MonthCard.bytes", 6, 8));
        this.travelTimesDropPkg = Collections.unmodifiableMap(loadIdToIntCol("TravelTimesRewardsConfig.bytes", 15, 18));
        this.worldTourDropPkg = Collections.unmodifiableMap(loadIdToIntCol("WorldTourLocalConfig.bytes", 15, 18));
        this.refineProduces = List.copyOf(loadRefineProduces());
        this.refinePropValues = Collections.unmodifiableMap(loadIdToIntCol("RefinePropsValueConfig.bytes", 3, 8));
        this.gardenBlocks = Collections.unmodifiableMap(loadGardenBlocks());
        this.foodProduces = Collections.unmodifiableMap(loadFoodProduces());
        this.eventRewards = Collections.unmodifiableMap(loadEventRewards());
        this.danceRefreshCosts = Collections.unmodifiableMap(loadDanceRefreshCosts());
        this.alchemyRecipes = Collections.unmodifiableMap(loadAlchemyRecipes());
        this.creditRewardDropPkg = Collections.unmodifiableMap(loadIdToIntCol("CreditReward.bytes", 3, 6));
        this.creditRewards = Collections.unmodifiableMap(loadCreditRewards());
        this.formQualityCosts = Collections.unmodifiableMap(loadFormQualityCosts());
        this.travelAlbumDropPkg = Collections.unmodifiableMap(loadIdToIntCol("TravelAlbumConfig.bytes", 9, 12));
        this.photoCollectDropPkg = Collections.unmodifiableMap(loadIdToIntCol("TravelPhotoCollect.bytes", 23, 25));
        this.photoCollectRateDropPkg = Collections.unmodifiableMap(loadKeyToValCol("TravelPhotoCollectActivity.bytes", 1, 4, 6));
        this.catGodRewards = Collections.unmodifiableMap(loadCatGodRewards());
        this.propEffects = Collections.unmodifiableMap(loadPropEffects());
        this.assetsConvert = Collections.unmodifiableMap(loadAssetsConvert());
        this.danceSegmentCoins = Collections.unmodifiableMap(loadIdToIntCol("DanceSegmentConfig.bytes", 15, 18));
        this.commonInts = Collections.unmodifiableMap(loadCommonInts());
        this.allTreasureIds = List.copyOf(loadTableIds("TreasureConfig.bytes"));
        this.allBuildIds = List.copyOf(loadTableIds("BuildConfig.bytes"));
        this.allFetterIds = List.copyOf(loadTableIds("FetterConfig.bytes"));
        List<Integer> fwIds = loadTableIds("FoodWorkShopConfig.bytes");
        this.allFoodWorkshopIds = fwIds.isEmpty() ? List.of(101, 102, 103) : List.copyOf(fwIds);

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

    private Map<Integer, CommodityCfg> loadCommodities() {
        Path path = tableDir.resolve("CommodityConfig.bytes");
        Map<Integer, CommodityCfg> res = new LinkedHashMap<>();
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
                // 0=sortid,1=shopid,2=propid,3=sellnum,4=assettype,5=sellprice,...,8=islimit,9=buylimit,11=isdiscount,12=discountprice
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 13);
                int shopId = v[1];
                int propId = v[2];
                int sellNum = v[3] > 0 ? v[3] : 1;
                int assetType = v[4] > 0 ? v[4] : 1;
                int price = (v[11] != 0 && v[12] > 0) ? v[12] : Math.max(0, v[5]);
                int buyLimit = (v[8] != 0 && v[9] > 0) ? v[9] : 99;
                res.put(rid, new CommodityCfg(rid, shopId, propId, sellNum, assetType, price, buyLimit));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load CommodityConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, DailyQuestCfg> loadDailyQuests() {
        Path path = tableDir.resolve("DailyQuestConfig.bytes");
        Map<Integer, DailyQuestCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                // 0=id,1=name,2=desc,3=icon,4=type,5=target,6=targetvalue,7=operation,8=sortindex,9=unlockcond,
                // 10=rt1,11=rp1,12=rc1,13=rt2,14=rp2,15=rc2
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 16);
                res.put(rid, new DailyQuestCfg(rid, v[4], v[5], v[6] > 0 ? v[6] : 1,
                        v[10], v[11], v[12], v[13], v[14], v[15]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load DailyQuestConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private int[] decodeSparseIntRecord(ByteBuffer bb, int pos, int rlen, int numFields) {
        int[] vals = new int[numFields];
        if (rlen < 4) return vals;
        int mask = bb.getInt(pos);
        int off = pos + 4;
        int end = pos + rlen;
        for (int idx = 0; idx < numFields; idx++) {
            if (((mask >>> idx) & 1) == 0 && off + 4 <= end) {
                vals[idx] = bb.getInt(off);
                off += 4;
            }
        }
        return vals;
    }

    private List<FunctionUnlockRule> loadFunctionUnlockRules() {
        Path path = tableDir.resolve("NewFunctionConfig.bytes");
        List<FunctionUnlockRule> res = new ArrayList<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                // Fields: 0=id,1=functiontype,2=desc,3=unlockbuilding,4=conditionrequire,5=unlocktype1,6=unlock1value1
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 8);
                res.add(new FunctionUnlockRule(rid, v[5], v[6]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load NewFunctionConfig rules: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, EntrustQuestCfg> loadEntrustQuests() {
        Path path = tableDir.resolve("EntrustQuestConfig.bytes");
        Map<Integer, EntrustQuestCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                // 0=id,1=frontid,2=groupid,3=unlockcond,4=dropid,5=isplay,
                // 6=rt1,7=rp1,8=rc1,9=rt2,10=rp2,11=rc2,12=rt3,13=rp3,14=rc3,
                // 15=showreward,16=sub1,17=sub2,18=sub3,19=sub4,20=time
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 21);
                List<Integer> subs = new ArrayList<>(4);
                for (int s = 16; s <= 19; s++) {
                    if (v[s] > 0) subs.add(v[s]);
                }
                int grp = v[2] > 0 ? v[2] : 1;
                res.put(rid, new EntrustQuestCfg(rid, grp, List.copyOf(subs),
                        v[6], v[7], v[8], v[9], v[10], v[11], v[12], v[13], v[14]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load EntrustQuestConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, SubEntrustQuestCfg> loadSubEntrustQuests() {
        Path path = tableDir.resolve("SubEntrustQuestConfig.bytes");
        Map<Integer, SubEntrustQuestCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                // 0=id,1=desc,2=missiondesc,3=type,4=param1,5=param2
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 6);
                res.put(rid, new SubEntrustQuestCfg(rid, v[3], v[4], v[5]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load SubEntrustQuestConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    public int commonInt(String key, int def) {
        return commonInts.getOrDefault(key, def);
    }

    private Map<String, Integer> loadCommonInts() {
        Path path = tableDir.resolve("commonConfig.bytes");
        Map<String, Integer> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int klen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                String key = new String(d, pos, klen, StandardCharsets.UTF_8);
                pos += klen;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                if (rlen >= 8) {
                    res.put(key, bb.getInt(pos + 4));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load commonConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, WorkCfg> loadWorkConfigs() {
        Path path = tableDir.resolve("WorkConfig.bytes");
        Map<Integer, WorkCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 12);
                int duration = v[3] > 0 ? v[3] : 21600;
                int energy = v[4] > 0 ? v[4] : 20;
                int earn = v[5] > 0 ? v[5] : 300;
                int interval = v[11] > 0 ? v[11] : 1800;
                res.put(rid, new WorkCfg(rid, duration, energy, earn, interval));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load WorkConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, Integer> loadFeedPropHatchSeconds() {
        Path path = tableDir.resolve("FeedPropsConfig.bytes");
        Map<Integer, Integer> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 7);
                int propId = v[1] > 0 ? v[1] : rid;
                int sec = v[6] > 0 ? v[6] : 2250;
                res.put(rid, sec);
                res.put(propId, sec);
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load FeedPropsConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, SevenDayRewardCfg> loadSevenDayRewards() {
        Path path = tableDir.resolve("SevenDayReward.bytes");
        Map<Integer, SevenDayRewardCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 13);
                res.put(rid, new SevenDayRewardCfg(rid,
                        v[1], v[2], v[3],
                        v[5], v[6], v[7],
                        v[9], v[10], v[11]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load SevenDayReward.bytes: " + ex.getMessage());
        }
        return res;
    }

    private List<DanceTeacherCfg> loadDanceTeachers() {
        Path path = tableDir.resolve("DanceClassTeacherConfig.bytes");
        List<DanceTeacherCfg> res = new ArrayList<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 13);
                int lv = v[2] > 0 ? v[2] : 1;
                int assetType = v[3] > 0 ? v[3] : 1;
                int assetVal = v[4] > 0 ? v[4] : 300;
                int studySec = v[11] > 0 ? v[11] * 60 : 3600;
                int tType = v[12] > 0 ? v[12] : 1;
                res.add(new DanceTeacherCfg(rid, lv, assetType, assetVal, studySec, tType));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load DanceClassTeacherConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, DanceSeatCfg> loadDanceSeats() {
        Path path = tableDir.resolve("DanceClassSeatConfig.bytes");
        Map<Integer, DanceSeatCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 5);
                res.put(rid, new DanceSeatCfg(rid, v[1], v[2] > 0 ? v[2] : 1, Math.max(0, v[3])));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load DanceClassSeatConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, GashaponMachineCfg> loadGashaponMachines() {
        Path path = tableDir.resolve("GashaponMachinesConfig.bytes");
        Map<Integer, GashaponMachineCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 24);
                int nekoId = v[15] >= 1000 ? v[15] : 0;
                int ticketPropId = v[21] > 0 ? v[21] : 300007;
                int ticketCnt = v[22] > 0 ? v[22] : 1;
                res.put(rid, new GashaponMachineCfg(rid, nekoId, ticketPropId, ticketCnt));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load GashaponMachinesConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, Integer> loadGiftFavorValues() {
        Path path = tableDir.resolve("PropsConfig.bytes");
        Map<Integer, Integer> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 24);
                if (v[4] == 4 && v[19] > 0) {
                    res.put(rid, v[19]);
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load gift favor values from PropsConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<String, Integer> loadNekoStarCoinCosts() {
        Path path = tableDir.resolve("NekoLevelConfig.bytes");
        Map<String, Integer> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 8);
                if (v[1] > 0 && v[2] > 0 && v[4] > 0) {
                    res.put(v[1] + "_" + v[2], v[4]);
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load NekoLevelConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<String, List<CostItem>> loadFashionUpgradeCosts() {
        Path path = tableDir.resolve("FashionLevelConfig.bytes");
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 16);
                if (v[1] > 0 && v[2] > 0) {
                    List<CostItem> costs = new ArrayList<>(2);
                    if (v[4] > 0 && v[5] > 0) costs.add(new CostItem(3, v[4], v[5]));
                    if (v[12] > 0 && v[13] > 0) costs.add(new CostItem(v[12], v[12], v[13]));
                    res.put(v[1] + "_" + v[2], List.copyOf(costs));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load FashionLevelConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, CostItem> loadEmployUnlockCosts() {
        Path path = tableDir.resolve("EmployConfig.bytes");
        Map<Integer, CostItem> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 6);
                if (v[2] > 0 && v[3] > 0) {
                    res.put(rid, new CostItem(v[2], v[2], v[3]));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load EmployConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<String, List<CostItem>> loadTreasureUpdateCosts() {
        Path path = tableDir.resolve("TreasureUpdateConfig.bytes");
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 10);
                if (v[1] > 0 && v[2] > 0) {
                    List<CostItem> costs = new ArrayList<>(2);
                    if (v[3] > 0 && v[5] > 0) costs.add(new CostItem(v[3], v[4] > 0 ? v[4] : v[3], v[5]));
                    if (v[6] > 0 && v[8] > 0) costs.add(new CostItem(v[6], v[7] > 0 ? v[7] : v[6], v[8]));
                    res.put(v[1] + "_" + v[2], List.copyOf(costs));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load TreasureUpdateConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<String, List<CostItem>> loadFetterLevelCosts() {
        Path path = tableDir.resolve("FetterLevelConfig.bytes");
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 12);
                if (v[2] > 0 && v[3] > 0) {
                    String key = v[2] + "_" + v[3];
                    if (!res.containsKey(key)) {
                        List<CostItem> costs = new ArrayList<>(2);
                        if (v[5] > 0 && v[7] > 0) costs.add(new CostItem(v[5], v[6] > 0 ? v[6] : v[5], v[7]));
                        if (v[8] > 0 && v[9] > 0) costs.add(new CostItem(v[8], v[8], v[9]));
                        res.put(key, List.copyOf(costs));
                    }
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load FetterLevelConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<String, List<CostItem>> loadFetterStarCosts() {
        Path path = tableDir.resolve("FetterStarConfig.bytes");
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 18);
                if (v[1] > 0 && v[2] > 0) {
                    List<CostItem> costs = new ArrayList<>(3);
                    if (v[9] > 0 && v[11] > 0) costs.add(new CostItem(v[9], v[10] > 0 ? v[10] : v[9], v[11]));
                    if (v[12] > 0 && v[14] > 0) costs.add(new CostItem(v[12], v[13] > 0 ? v[13] : v[12], v[14]));
                    if (v[15] > 0 && v[16] > 0) costs.add(new CostItem(v[15], v[15], v[16]));
                    res.put(v[1] + "_" + v[2], List.copyOf(costs));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load FetterStarConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, List<CostItem>> loadBuildUnlockCosts() {
        Path path = tableDir.resolve("BuildConfig.bytes");
        Map<Integer, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 26);
                List<CostItem> costs = new ArrayList<>(3);
                if (v[16] > 0 && v[18] > 0) costs.add(new CostItem(v[16], v[17] > 0 ? v[17] : v[16], v[18]));
                if (v[19] > 0 && v[21] > 0) costs.add(new CostItem(v[19], v[20] > 0 ? v[20] : v[19], v[21]));
                if (v[22] > 0 && v[24] > 0) costs.add(new CostItem(v[22], v[23] > 0 ? v[23] : v[22], v[24]));
                res.put(rid, List.copyOf(costs));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load BuildConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, List<CostItem>> loadBuildScienceCosts() {
        Path path = tableDir.resolve("BuildScience.bytes");
        Map<Integer, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 24);
                List<CostItem> costs = new ArrayList<>(3);
                if (v[14] > 0 && v[16] > 0) costs.add(new CostItem(v[14], v[15] > 0 ? v[15] : v[14], v[16]));
                if (v[17] > 0 && v[19] > 0) costs.add(new CostItem(v[17], v[18] > 0 ? v[18] : v[17], v[19]));
                if (v[20] > 0 && v[22] > 0) costs.add(new CostItem(v[20], v[21] > 0 ? v[21] : v[20], v[22]));
                res.put(rid, List.copyOf(costs));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load BuildScience.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, PveLevelCfg> loadPveLevels() {
        Path path = tableDir.resolve("res_dance_pve_level_config.bytes");
        Map<Integer, PveLevelCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 62);
                int fRt1 = v[36] > 0 ? v[36] : 0;
                int fRp1 = fRt1;
                int fRc1 = v[37] > 0 ? v[37] : 0;
                int fRt2 = 0, fRp2 = 0, fRc2 = 0;
                if (v[38] == 3 && v[39] > 0 && v[40] > 0) {
                    fRt2 = 3; fRp2 = v[39]; fRc2 = v[40];
                } else if (v[39] > 0 && v[40] > 0) {
                    fRt2 = v[39]; fRp2 = v[39]; fRc2 = v[40];
                }
                int clearCoin = v[53] > 0 ? v[53] : 40;
                int dropPkgId = v[54] > 0 ? v[54] : 0;
                int dropProp = (v[58] == 3 && v[59] > 0) ? v[59] : 0;
                res.put(rid, new PveLevelCfg(rid, fRt1, fRp1, fRc1, fRt2, fRp2, fRc2, clearCoin, dropProp, dropPkgId));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load res_dance_pve_level_config.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, HatchLotteryCfg> loadHatchLotteries() {
        Path path = tableDir.resolve("HatchLotteryConfig.bytes");
        Map<Integer, HatchLotteryCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 24);
                int assetType = v[21] > 0 ? v[21] : 2;
                int assetCost = v[22] > 0 ? v[22] : 160;
                int ticketPropId = v[23] > 0 ? v[23] : 300008;
                res.put(rid, new HatchLotteryCfg(rid, assetType, assetCost, ticketPropId));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load HatchLotteryConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, CostItem> loadShopEventRewards() {
        Path path = tableDir.resolve("ShopEventOption.bytes");
        Map<Integer, CostItem> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 10);
                int at = v[4] > 0 ? v[4] : 1;
                int amt = v[5] > 0 ? v[5] : 500;
                res.put(rid, new CostItem(at, at, amt));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load ShopEventOption.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, ColorEggCfg> loadColorEggs() {
        Path path = tableDir.resolve("ColorEggConfig.bytes");
        Map<Integer, ColorEggCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 12);
                res.put(rid, new ColorEggCfg(rid, Math.max(0, v[4]), Math.max(0, v[9]), Math.max(0, v[8])));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load ColorEggConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, Integer> loadTravelBaseRevenue() {
        Path path = tableDir.resolve("TravelRevenueConfig.bytes");
        Map<Integer, Integer> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 18);
                if (v[4] > 0) res.put(rid, v[4]);
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load TravelRevenueConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    public CostItem rollPropGenGroup(int groupId) {
        List<PropGenEntry> group = propGenGroups.get(groupId);
        if (group == null || group.isEmpty()) return null;
        java.util.concurrent.ThreadLocalRandom rng = java.util.concurrent.ThreadLocalRandom.current();
        int totalW = 0;
        for (PropGenEntry g : group) totalW += Math.max(1, g.weight());
        int roll = rng.nextInt(Math.max(1, totalW));
        PropGenEntry picked = group.get(0);
        int acc = 0;
        for (PropGenEntry g : group) {
            acc += Math.max(1, g.weight());
            if (roll < acc) { picked = g; break; }
        }
        int cnt = picked.minCnt();
        if (picked.maxCnt() > picked.minCnt()) {
            cnt += rng.nextInt(picked.maxCnt() - picked.minCnt() + 1);
        }
        if (picked.rt() > 0 && cnt > 0) {
            return new CostItem(picked.rt(), picked.rp() > 0 ? picked.rp() : picked.rt(), cnt);
        }
        return null;
    }

    public List<CostItem> rollDropPackage(int packageId) {
        List<DropPkgEntry> entries = dropPackages.get(packageId);
        if (entries == null || entries.isEmpty()) return List.of();
        List<CostItem> out = new ArrayList<>();
        java.util.concurrent.ThreadLocalRandom rng = java.util.concurrent.ThreadLocalRandom.current();
        for (DropPkgEntry e : entries) {
            if (e.rate() < 10000 && rng.nextInt(10000) >= e.rate()) continue;
            CostItem rolled = rollPropGenGroup(e.genGroupId());
            if (rolled != null) out.add(rolled);
        }
        return out;
    }

    private Map<Integer, List<DropPkgEntry>> loadDropPackages() {
        Path path = tableDir.resolve("DropPackageConfig.bytes");
        Map<Integer, List<DropPkgEntry>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 8);
                if (v[1] > 0 && v[3] > 0) {
                    int rate = v[6] > 0 ? v[6] : 10000;
                    res.computeIfAbsent(v[1], k -> new ArrayList<>()).add(new DropPkgEntry(v[3], rate));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load DropPackageConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, List<PropGenEntry>> loadPropGenGroups() {
        Path path = tableDir.resolve("PropsPackageGen.bytes");
        Map<Integer, List<PropGenEntry>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 9);
                if (v[1] > 0 && v[3] > 0 && v[5] > 0) {
                    int maxC = v[6] >= v[5] ? v[6] : v[5];
                    int w = v[7] > 0 ? v[7] : 10000;
                    res.computeIfAbsent(v[1], k -> new ArrayList<>()).add(new PropGenEntry(v[3], v[4], v[5], maxC, w));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load PropsPackageGen.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, Integer> loadIdToIntCol(String filename, int colIdx, int numFields) {
        Path path = tableDir.resolve(filename);
        Map<Integer, Integer> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, numFields);
                if (v[colIdx] > 0) res.put(rid, v[colIdx]);
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load " + filename + ": " + ex.getMessage());
        }
        return res;
    }

    public int findRefineDropPkg(int totalVal) {
        if (refineProduces.isEmpty()) return 500001;
        int val = Math.max(1, totalVal);
        for (RefineProduceCfg cfg : refineProduces) {
            if (val >= cfg.minVal() && val <= cfg.maxVal()) return cfg.dropPkgId();
        }
        return refineProduces.get(refineProduces.size() - 1).dropPkgId();
    }

    private List<RefineProduceCfg> loadRefineProduces() {
        Path path = tableDir.resolve("RefineProduceConfig.bytes");
        List<RefineProduceCfg> res = new ArrayList<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 6);
                if (v[3] > 0) res.add(new RefineProduceCfg(rid, v[1], v[2], v[3]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load RefineProduceConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, GardenBlockCfg> loadGardenBlocks() {
        Path path = tableDir.resolve("SecretGardenConfig.bytes");
        Map<Integer, GardenBlockCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 10);
                int rt = v[2] > 0 ? v[2] : 3;
                int rp = v[3] > 0 ? v[3] : 300001;
                int rc = v[4] > 0 ? v[4] : 1;
                int cd = v[9] > 0 ? v[9] : 2700;
                res.put(rid, new GardenBlockCfg(rid, rt, rp, rc, cd));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load SecretGardenConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, FoodProduceCfg> loadFoodProduces() {
        Path path = tableDir.resolve("FoodWorkShopProduce.bytes");
        Map<Integer, FoodProduceCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 20);
                List<CostItem> costs = new ArrayList<>(4);
                for (int k : new int[]{5, 8, 11, 14}) {
                    if (v[k] > 0 && v[k + 2] > 0) {
                        costs.add(new CostItem(v[k], v[k + 1] > 0 ? v[k + 1] : v[k], v[k + 2]));
                    }
                }
                int dur = v[18] > 0 ? v[18] : 120;
                res.put(rid, new FoodProduceCfg(rid, v[1], List.copyOf(costs), dur, v[19]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load FoodWorkShopProduce.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, EventRewardCfg> loadEventRewards() {
        Path path = tableDir.resolve("EventAllocationConfig.bytes");
        Map<Integer, EventRewardCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 24);
                CostItem br1 = v[9] > 0 && v[11] > 0 ? new CostItem(v[9], v[10] > 0 ? v[10] : v[9], v[11]) : null;
                CostItem br2 = v[15] > 0 && v[17] > 0 ? new CostItem(v[15], v[16] > 0 ? v[16] : v[15], v[17]) : null;
                CostItem br3 = v[21] > 0 && v[23] > 0 ? new CostItem(v[21], v[22] > 0 ? v[22] : v[21], v[23]) : null;
                res.put(rid, new EventRewardCfg(rid, br1, br2, br3));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load EventAllocationConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, CostItem> loadDanceRefreshCosts() {
        Path path = tableDir.resolve("DanceClassRefreshConfig.bytes");
        Map<Integer, CostItem> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 4);
                int at = v[1] > 0 ? v[1] : 2;
                if (v[2] > 0) res.put(rid, new CostItem(at, at, v[2]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load DanceClassRefreshConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, AlchemyRecipeCfg> loadAlchemyRecipes() {
        Path path = tableDir.resolve("AlchemyConfig.bytes");
        Map<Integer, AlchemyRecipeCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 16);
                int recipeId = v[1] > 0 ? v[1] : rid;
                int hpReduce = Math.max(0, v[7]);
                res.put(recipeId, new AlchemyRecipeCfg(recipeId, v[3], hpReduce, v[9], v[11], v[12], v[13]));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load AlchemyConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<String, List<CostItem>> loadFormQualityCosts() {
        Path path = tableDir.resolve("NekoFormQualityConfig.bytes");
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 10);
                if (v[1] > 0 && v[3] > 0) {
                    List<CostItem> costs = new ArrayList<>(2);
                    if (v[5] > 0 && v[6] > 0) costs.add(new CostItem(3, v[5], v[6]));
                    if (v[7] > 0 && v[8] > 0) costs.add(new CostItem(v[7], v[7], v[8]));
                    if (!costs.isEmpty()) res.put(v[1] + "_" + v[3], List.copyOf(costs));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load NekoFormQualityConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, Integer> loadKeyToValCol(String filename, int keyCol, int valCol, int numFields) {
        Path path = tableDir.resolve(filename);
        Map<Integer, Integer> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, numFields);
                int k = v[keyCol] > 0 ? v[keyCol] : rid;
                if (v[valCol] > 0) res.put(k, v[valCol]);
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load " + filename + ": " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, CatGodRewardCfg> loadCatGodRewards() {
        Path path = tableDir.resolve("CatGodRewardconfig.bytes");
        Map<Integer, CatGodRewardCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 12);
                List<CostItem> rws = new ArrayList<>(3);
                for (int k : new int[]{2, 5, 8}) {
                    if (v[k] > 0 && v[k + 2] > 0) {
                        rws.add(new CostItem(v[k], v[k + 1] > 0 ? v[k + 1] : v[k], v[k + 2]));
                    }
                }
                res.put(rid, new CatGodRewardCfg(rid, v[1], List.copyOf(rws)));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load CatGodRewardconfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, PropEffectCfg> loadPropEffects() {
        Path path = tableDir.resolve("PropsConfig.bytes");
        Map<Integer, PropEffectCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 24);
                int propType = v[4];
                int effectType = v[20];
                int effectParam = v[21] > 0 ? v[21] : v[22];
                if (effectType > 0 && effectParam > 0) {
                    res.put(rid, new PropEffectCfg(rid, propType, effectType, effectParam));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load PropsConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, AssetsConvertCfg> loadAssetsConvert() {
        Path path = tableDir.resolve("AssetsConvert.bytes");
        Map<Integer, AssetsConvertCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 6);
                if (rid > 0 && v[1] > 0 && v[2] > 0 && v[3] > 0) {
                    res.put(rid, new AssetsConvertCfg(rid, v[1], v[2], v[3]));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load AssetsConvert.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, List<CostItem>> loadTreasureActiveCosts() {
        Path path = tableDir.resolve("TreasureConfig.bytes");
        Map<Integer, List<CostItem>> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 10);
                List<CostItem> costs = new ArrayList<>(2);
                if (v[5] > 0) costs.add(new CostItem(1, 1, v[5]));
                if (v[6] > 0 && v[7] > 0) costs.add(new CostItem(3, v[6], v[7]));
                if (!costs.isEmpty()) res.put(rid, List.copyOf(costs));
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load TreasureConfig.bytes: " + ex.getMessage());
        }
        return res;
    }

    private Map<Integer, CreditRewardCfg> loadCreditRewards() {
        Path path = tableDir.resolve("CreditReward.bytes");
        Map<Integer, CreditRewardCfg> res = new LinkedHashMap<>();
        if (!Files.exists(path)) return res;
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            pos += 4 + bb.getInt(pos);
            int count = bb.getInt(pos);
            pos += 4;
            for (int i = 0; i < count; i++) {
                int rid = bb.getInt(pos);
                pos += 4;
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int[] v = decodeSparseIntRecord(bb, pos, rlen, 6);
                if (rid > 0 && v[3] > 0) {
                    int assetType = v[1] > 0 ? v[1] : 11;
                    int cost = Math.max(0, v[2]);
                    int buyLimit = Math.max(1, v[4]);
                    res.put(rid, new CreditRewardCfg(rid, assetType, cost, v[3], buyLimit));
                }
                pos += rlen;
            }
        } catch (Exception ex) {
            System.err.println("[TABLES] Failed to load CreditReward.bytes: " + ex.getMessage());
        }
        return res;
    }
}
