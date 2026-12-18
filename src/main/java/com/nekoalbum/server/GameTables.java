package com.nekoalbum.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 权威原表二进制加载器（strictly "读原表、不魔改"）。
 * <p>
 * 完整支持 {@code TABLE_FIELD_DEFINE.lua} 定义的多字稀疏位图
 * ({@code sk = nfields > 2 ? (nfields + 31) / 32 : 0})、
 * {@code lang_CN.lua} 1-based 字符串解析、IEEE-754 float 及 int/string 主键。
 */
public final class GameTables {
    public final Path projectRoot;
    public final Path tableDir;
    private final Path protoEnumsPath;
    private final Path langPath;
    public final List<String> langStrings;
    public final Map<Integer, String> idToName = new HashMap<>();
    public final Map<String, Integer> nameToId = new HashMap<>();

    // --- 通用与核心结构 ---
    public record CostItem(int type, int param, int count) {}
    public record WeightedId(int id, int weight) {}

    public record PropCfg(int id, String name, int propType, int stackLimit, int inventoryLimit,
                          int consumable, int worshipCoin, int effectId, int effectParam1,
                          int effectParam2, int bagPageType) {}
    public record PropEffectCfg(int propId, int propType, int effectType, int effectParam, int effectParam2) {
        public PropEffectCfg(int propId, int propType, int effectType, int effectParam) {
            this(propId, propType, effectType, effectParam, 0);
        }
    }

    public record FashionCfg(int id, int appearId, int nekoId, int suitId, int coinValue,
                             int basicLevel, int propId, int propNum) {}
    public record FashionSuitCfg(int suitId, String name, int nekoId, List<Integer> fashionIds,
                                 int level1Eff, int level2Eff, int level3Eff, int level4Eff, int level5Eff) {
        public FashionSuitCfg(int suitId, String name, int nekoId, List<Integer> fashionIds) {
            this(suitId, name, nekoId, fashionIds, 0, 0, 0, 0, 0);
        }
        public int effIdForStar(int minStar) {
            if (minStar >= 5 && level5Eff > 0) return level5Eff;
            if (minStar >= 4 && level4Eff > 0) return level4Eff;
            if (minStar >= 3 && level3Eff > 0) return level3Eff;
            if (minStar >= 2 && level2Eff > 0) return level2Eff;
            return level1Eff;
        }
    }
    public record FashionCollectionEffCfg(int id, int effId, int effEnum, int param1, int param2, int param3) {}
    public record PlayerFrameCfg(int id, int propId, int sortId, int unlockId, int progress) {}
    public record PlayerFrameCondCfg(int id, int unlockType, int param1, int param2, int param3) {}
    public record CgUnlockCfg(int id, int resource,
                              int c1, int c1p1, int c1p2, int c1p3,
                              int c2, int c2p1, int c2p2, int c2p3,
                              int c3, int c3p1, int c3p2, int c3p3,
                              int priority, float prob, int floor) {}
    public record WorldTourGroupCfg(int id, int groupType, int actGid, int standardScore, List<Integer> dropIds) {}
    public record TourAwardCfg(int id, int groupId, int activityGroupId, int minRank, int maxRank, List<CostItem> rewards) {}
    public record DanceSeasonLevelCfg(int id, int segmentId, String name, int zoneId, boolean isDefault, int minScore, int rankType) {}
    public record VideoUploadFormulaCfg(int id, int p1, int p2, int p3, int p4, int p5, int p6) {}

    public record NekoBasicCfg(int id, String name, int quality, int foodId, int pieceId,
                               int pieceCount, int pieceComCount, boolean isHide, boolean openFavor,
                               List<Integer> favorProps, List<Integer> bornWithActions) {}
    public record NekoLevelCfg(int nekoId, int level, int propNum, int hpUp,
                               int unlockSkill, int unlockSkill2, int awardSuitId) {}

    public record EntrustQuestCfg(int id, int groupId, List<Integer> subTaskIds,
                                  int rt1, int rp1, int rc1, int rt2, int rp2, int rc2,
                                  int rt3, int rp3, int rc3, int dropPkgId, int durationSec) {}
    public record SubEntrustQuestCfg(int id, int type, int param1, int param2, int supplyParam) {}
    public record FunctionUnlockRule(int funcId, int unlockType1, int unlock1Value1) {}
    public record CommodityCfg(int id, int shopId, int propId, int sellNum, int assetType,
                               int sellPrice, int vipCredits, int actCredits,
                               int buyLimit, int isDiscount, int discountPrice,
                               int nekoId, int needFavor) {
        public int effectivePrice() {
            return isDiscount > 0 ? discountPrice : sellPrice;
        }
    }
    public record DailyQuestCfg(int id, int type, int target, int targetValue,
                                int rt1, int rp1, int rc1, int rt2, int rp2, int rc2) {}

    public record WorkAbilityCfg(int id, int minExp, int maxExp, String desc) {}
    public record WorkAbilityEarnCfg(int abilityId, double expPerPeriod) {}
    public record WorkDropItemCfg(int propId, int probPermille, int maxCount) {}
    public record WorkFloatReqCfg(int abilityId, int needLevel, int floatId) {}
    public record WorkEarnFloatCfg(int floatId, int goldAddRatio, int goldDecRatio,
                                   int itemAddRatio, int itemDecRatio,
                                   int abilityImpactLevel, int floatLevel) {}
    public record WorkCfg(int id, int workTypeId, int durationSec, int energyPerTick, int energyPeriodSec,
                          int goldMin, int goldMax, int goldPeriodSec,
                          int dropPropId, int dropProb10000, int dropMaxCnt,
                          List<WorkAbilityEarnCfg> abilityEarns, int abilityPeriodSec,
                          List<WorkDropItemCfg> dropItems, List<WorkFloatReqCfg> floatReqs) {
        public WorkCfg(int id, int workTypeId, int durationSec, int energyPerTick, int energyPeriodSec,
                       int goldMin, int goldMax, int goldPeriodSec,
                       int dropPropId, int dropProb10000, int dropMaxCnt,
                       List<WorkAbilityEarnCfg> abilityEarns, int abilityPeriodSec) {
            this(id, workTypeId, durationSec, energyPerTick, energyPeriodSec,
                    goldMin, goldMax, goldPeriodSec, dropPropId, dropProb10000, dropMaxCnt,
                    abilityEarns, abilityPeriodSec, Compat.listOf(), Compat.listOf());
        }
        public int earnPerTick() {
            return goldMin > 0 ? (goldMin + Math.max(goldMin, goldMax)) / 2 : 0;
        }
        public int intervalSec() {
            return Math.max(60, goldPeriodSec > 0 ? goldPeriodSec : energyPeriodSec);
        }
    }
    public record ShopSlotCfg(int id, int shopType, String refreshTimesStr, int refreshNum) {}
    public record TravelAlbumPageCfg(int pageId, int groupId, int stage, List<Integer> photoIds, int dropPkgId) {}
    public record EmploySlotCfg(int id, boolean isBornOpen, CostItem unlockCost, List<WeightedId> workPool) {}

    public record SevenDayRewardCfg(int day, List<CostItem> rewards) {}

    public record DanceTeacherCfg(int id, int level, int teacherType, int periodSec, int hpCost,
                                  List<WeightedId> courses1, List<WeightedId> courses2, List<WeightedId> courses3,
                                  int assetType, int assetValue) {}
    public record DanceCourseCfg(int id, boolean isAct, int type, int actualType,
                                 int probMin, int probMax, int expMin, int expMax,
                                 List<WeightedId> actions, List<WeightedId> actWeights, int expBase,
                                 float strBase, float rhyBase, float perfBase, float harmBase,
                                 int star, int tag, float tagRatio) {}
    public record DanceStudyTimeCfg(int nekoId, int baseTimeSec, int favorBase, int moonBase) {}
    public record DanceSeatCfg(int seatNum, int unlockType, int assetType, int cost) {}

    public record GashaponMachineCfg(int id, int nekoId, int awardGroup1, int awardGroup10, int floorsGroup,
                                     int singleCostPropId, int singleCostPropCount,
                                     int singleNeCostType, int singleNeCostPropId, int singleNeCostPropCount,
                                     int tenCostPropId, int tenCostPropCount,
                                     int tenNeCostType, int tenNeCostPropId, int tenNeCostPropCount) {}
    public record GashaponLevelCfg(int id, int awardPoolId, int awardPoolLevel,
                                   int singleAwardGroup, int tenAwardGroup, int minAwardGroup,
                                   int bigFloorGroup, int bigFloorTenGroup) {}

    public record PveConditionCfg(int type, int param1, int param2) {}
    public record PveLevelCfg(int id, int groupId, int musicId, int stageId, int preId, int hpLimit,
                              int[] patchTimes, int[] patchScores, List<PveConditionCfg> conditions,
                              List<CostItem> firstRewards, List<CostItem> hangonRewards,
                              int sweepHp, int sweepDropId,
                              int danceAbilityType, int danceAbilityValue, int danceAbilityRate,
                              int danceFailRate, int strengthStandard) {}
    public record DanceStageCfg(int id, int tag1, int tag2) {}
    public record NekoAppearRateCfg(int formId, int qualityLevel, int star,
                                    int strRate, int perfRate, int rhyRate, int harmRate,
                                    int[] tagRates) {}
    public record DarragePropCfg(int propId, int group, int addScore, int costType, int costValue, int weight) {}

    public record DropPkgEntry(int genGroupId, int minCnt, int maxCnt, int rate) {}
    public record PropGenEntry(int rt, int rp, int minCnt, int maxCnt, int weight) {}

    public record HatchLotteryCfg(int id, int awardGroup, int tenAwardGroup,
                                  int tenBigFloorGroup, int firstTenBigFloorGroup,
                                  int singleAwardGroup, int singleFloorGroup,
                                  int singleBigFloorGroup, int firstSingleBigFloorGroup,
                                  int assetType10, int costDiamond,
                                  int tenCostPropId, int tenCostPropCount, int singleCostPropCount) {}
    public record CatBasicCfg(int id, int jackpotId, int quality, int hatchTimeSec,
                              List<CostItem> foods, int propId) {}
    public record JackpotEntry(int id, int jackpotId, int nekoId, int basicWeight,
                               int bigFloor, int bigFloorWeight,
                               String fashionsStr, String chipsStr,
                               int nkWeight, int fashionsWeight, int chipsWeight) {}
    public record FastHatchCfg(int id, int minSec, int maxSec, int assetType, int expend) {}

    public record ColorEggCfg(int id, int effectDuration, int triggerProb, int firstDropId, int repeatDropId,
                              int maxDailyCount, int unlockId) {}
    public record ShopEventOptionCfg(int id, int firstDropId, int normalDropId, int nekoId, int inShop, int weight) {}
    public record SpecialEventCfg(int id, int funcType, int nekoId, int weight, int count, int plotId) {}
    public record SpecialEventRewardCfg(int id, int eventId, int effectType, int param1, int weight) {}

    public record RefineProduceCfg(int id, int minVal, int maxVal, int dropPkgId) {}
    public record GardenBlockCfg(int id, int cooldownSec, int dropPackageId, int min, int max,
                                 int nekoDropPackageId, int nekoMin, int nekoMax, int nekoWeight) {}
    public record FoodProduceCfg(int id, int produceGroupId, int unlockLevel, List<CostItem> costs,
                                 int getExp, int durationSec, int outputPropId) {}
    public record EventRewardCfg(int id, int lineId, CostItem reward1, CostItem reward2, CostItem reward3,
                                 CostItem br1, CostItem br2, CostItem br3) {}
    public record AlchemyRecipeCfg(int id, int formulaId, int type, int maxCount, int exp, int alchemyNeko,
                                   int dropPkgId, List<CostItem> materials, int value, int hpReduce) {}
    public record CatGodRewardCfg(int id, int needStars, List<CostItem> rewards) {}
    public record AssetsConvertCfg(int sourceAsset, int sourceUnit, int targetAsset, int targetUnit) {}
    public record CreditRewardCfg(int id, int assetType, int cost, int dropPkgId, int count) {}

    public record CommFashionPieceCfg(int propId, int commPropId, int reduceCnt, int incrCnt, int itemType, int itemQuality) {}
    public record FetterTransferCfg(int id, int propId, int propCount, int transId, int transCount) {}
    public record NekoFashionStarRewardCfg(int id, int level, int nekoId, int needStar,
                                           int strength, int rhythm, int performance, int harmony) {}
    public record FashionHandbookCfg(int id, int nekoId, int condType, int awardLevel, int condParam,
                                     int rewardType, int rewardParam) {}
    public record TravelRouteUnlockCfg(int id, int groupId, int isDefault, int stage, int exploration1,
                                       int needPhotoCount, int dropId) {
        public TravelRouteUnlockCfg(int id, int groupId, int isDefault, int stage, int needPhotoCount, int dropId) {
            this(id, groupId, isDefault, stage, 0, needPhotoCount, dropId);
        }
    }
    public record TravelRouteGiftCfg(int id, int groupId, int medalType, int level, int medalCount,
                                     int photoCount, int goldReward, int dropId) {
        public TravelRouteGiftCfg(int id, int groupId, int medalType, int level, int goldReward, int dropId) {
            this(id, groupId, medalType, level, Math.max(1, level), Math.max(1, level), goldReward, dropId);
        }
    }
    public record TravelTutorialRewardCfg(int id, int startType, int startId, int endType, int endId,
                                          int nekoId, int routeId, int catId, int photoId,
                                          List<CostItem> props, List<Integer> specIds,
                                          int suitPropId, int suitId, int cgId, int favor) {}
    public record PhotoGroupCfg(int id, int photoId, int sceneId, int groupId, int stage,
                                int exploration, int rankExplorationMax, String name,
                                int firstWeight, int weight, int score, int distance) {}
    public record TravelRouteGroupCfg(int groupId, int isDefault, int weight, String showName, int showInInvite) {}
    public record TravelRouteNodeCfg(int id, int groupId, int routeId, int sceneId, int sequence, int stage,
                                     int distance, float itemsProb, String itemsStr,
                                     int highSpec, float highSpecProb, int midSpec, float midSpecProb,
                                     int lowSpec, float lowSpecProb, int highPhoto, float highPhotoProb,
                                     int midPhoto, float midPhotoProb, int lowPhoto, float lowPhotoProb) {}
    public record SpecGroupCfg(int id, int groupId, List<Integer> specIds, int combineValue, int jackpotId, int weightValue) {}
    public record SpecJackpotWeightCfg(int id, int jackpotId, int awardLevel, int packId, int basicWeight) {}
    public record NekoActionAppearCfg(int id, int roleId, int part, int triggerType,
                                      int minFavor, int maxFavor, int weight, int favorNum, int dropPkgId) {}

    // --- 补全的原表结构 ---
    public record DanceActionCfg(int id, String name, int level, int tag1, int nekoTagExp,
                                 int num, int bpm, int isBornAction, int baseScore, int hpCost) {}
    public record ActionLevelCfg(int level, int levelUpExp, int gradeAdditionRatio) {}
    public record DanceMusicCfg(int id, int slotId, String name, int star, int tag1, int score1,
                                int tag2, int score2, int bpm, int musicLength, int slots,
                                int isBornMusic, int coinValue, int equalItem) {}
    public record DanceAbilityLevelCfg(int level, int minExp, int maxExp) {}
    public record DanceGradeCfg(int id, String grade, int gradeScore, int dropId) {}
    public record ActionScoreLevelCfg(int id, int level, int p4) {}
    public record NekoBaseAttrCfg(int attrType, int attrLevel, int attrValue,
                                  float travel, float study, float garden, float kitchen, float smelt,
                                  int showPct1) {
        public NekoBaseAttrCfg(int attrType, int attrLevel, int attrValue,
                               float travel, float study, float garden, float kitchen, float smelt) {
            this(attrType, attrLevel, attrValue, travel, study, garden, kitchen, smelt, 0);
        }
    }
    public record NekoGameAttrCfg(int level, int nekoId, int strength, int performance, int rhythm, int harmony, int[] tags) {}
    public record NekoFormCfg(int id, int nekoId, int formId, int exFormId, int qualityLevel,
                              int fashionId, List<Integer> fashionPartIds) {}
    public record ArenaCfg(int arenaId, int groupId, int priceId, int maxPeople, int weight,
                           int unlockLevel, int tag1, int tag2) {}
    public record DailyArenaMusicCfg(int id, String date, int arenaId, int musicId) {}
    public record TimeWindowCfg(int id, int timeId, int nextTimeId, int minSecondsOfDay, int maxSecondsOfDay) {}
    public record TourCfg(int id, int groupId, int day, int lineId, int photoId, int placeId,
                          int score, int stageId, int musicId,
                          int nekoId1, int nekoAdd1, int nekoId2, int nekoAdd2, int nekoId3, int nekoAdd3,
                          int hurtRatio) {}
    public record PlotSectionMeta(int plotId, int nekoId, int chapter, int sortId) {}
    public record RandomPlotMeta(int plotId, int nekoId, int plotType) {}
    public record FormSignCfg(int formId, int nekoId, int requiredDays, int dropPackageId) {}
    public record VideoUploadAwardCfg(int id, int musicStar, int scoreLevel, int goldMin, int goldMax,
                                      List<CostItem> items, int itemsRatio) {}
    public record MonthCardCfg(int id, String name, int type, int days, int imDrop, int dailyDrop, int weekDrop) {}
    public record MallItemCfg(int id, int index, int mallType, int currencyType, int price, int vipCredits,
                              int limitRule, int itemType, int itemParam, int multiTimes,
                              int multiDropGift, int normalDropGift) {}
    public record MallLimitRuleCfg(int id, int limitType, int limitDays, int limitNum) {}
    public record ShopScheduleCfg(int shopType, int refreshIntervalSec, String refreshTimesStr) {}
    public record PreferentShopRule(int shopId, int specialShopType, int refreshNum, int offshelfHours, int refreshIntervalDays) {}
    public record HearSayCfg(int id, int textType, int likeDegreeId, int relationshipTypeId) {}
    public record WorkAbilityLevelCfg(int level, long minExp, long maxExp) {}
    public record PlotChapterNewCfg(int plotId, int prayPowerCost, int nekoId, int chapter, int routeId,
                                    int plotStartId, int plotEnd) {}
    public record RandomPlotPoolCfg(int id, int exclusiveNekoType, int supportTravel, int supportTouch,
                                    int supportGift, List<Integer> plotSectionGroup) {}
    public record SmeltNekoProdCfg(int nekoId, int dropId1, int min1, int max1, int dropId2, int min2, int max2) {}
    public record FeedPropCfg(int id, int itemTypeId, int max, int min, int compCount, int compAsset, int compPrice) {}
    public record PrayPowerCompCfg(int id, int historyMin, int historyMax, int chipCount, int chipConfigId, int itemConfigId) {}
    public record TravelTimesRewardCfg(int id, int groupId, int frequency, int travelTime, int routeId,
                                       int catId, int photoId, List<CostItem> props, List<Integer> specIds,
                                       int favor, int cgId) {}

    public record VipLevelCfg(int vipLevel, int credits, int treasureId, int rimeCnt, int pieceCnt) {
        public VipLevelCfg(int vipLevel, int credits, int treasureId) {
            this(vipLevel, credits, treasureId, 0, 0);
        }
    }
    public record TravelPhotoCollectCfg(int id, int groupId, int collectId, int needCount,
                                        List<int[]> photoForms, int singleDropPkgId, int dropPkgId) {}
    public record CompanyRelationCfg(int startLevel, int minFavor, int maxFavor, int maxGiveGiftCount) {}
    public record RelationshipLikeDegreeCfg(int id, String iconPath, int relMin, int relMax,
                                            int unrelMin, int unrelMax, int actionId) {}
    public record VisitGiftCfg(int id, int rewardType, int assetType, int rewardId, int rewardCount, int weight) {}
    public record VisitExtraGiftCfg(int id, int rewardType, int rewardId, int rewardCount, int weight) {}
    public record TravelWishCfg(int id, int talkGroupId, int travelGroupId, int travelItemId) {}
    public record GardenPropAdditionCfg(int propId, int propType, double timeAdd,
                                        int blockId, int blockAdd, int minAdd, int maxAdd) {}
    public record FoodSlotCfg(int id, int slotGroupId) {}
    public record FoodUpgradeCfg(int id, int upgradeGroupId, int level, int exp) {}
    public record CookHousePropAdditionCfg(int propId, int propType, double timeUp,
                                           int areaId, int upWeight, int countMin, int countMax) {}
    public record SmeltPropAdditionCfg(int propId, int propType, double timeUp,
                                       int costValue, int countMin, int countMax) {}
    public record DanceClassroomPropAdditionCfg(int propId, int propType, double timeUp,
                                                int actionProbMin, int actionProbMax, double expUp) {}
    public record TravelPropAdditionCfg(int propId, int propType, double basicValue, double speedAdd,
                                        double timeAdd, double stayAdd, double rewardPool) {
        public TravelPropAdditionCfg(int propId, int propType, double speedAdd,
                                     double timeAdd, double stayAdd, double rewardPool) {
            this(propId, propType, 0.0, speedAdd, timeAdd, stayAdd, rewardPool);
        }
    }
    public record TreasureEffectCfg(int id, int effectType, int param1, int param2, int param3, int param4) {}
    public record EventContentCfg(int lineId, int attr1, int count1, int weight1,
                                  int attr2, int count2, int weight2,
                                  int attr3, int count3, int weight3) {}
    public record TravelAmuletCfg(int itemId, int groupId, int weight) {}
    public record WorkMidStopCfg(int id, int minRatioPermille, int maxRatioPermille, int goldDecRatio, int itemDecRatio) {}

    // --- 公开只读表集合 ---
    public final List<Integer> allNekoTypeIds;
    public final List<Integer> playableNekoTypeIds;
    public final Map<Integer, NekoBasicCfg> nekoBasics;
    public final Map<String, NekoLevelCfg> nekoLevels;
    public final Map<Integer, FashionSuitCfg> fashionCollections;
    public final Map<Integer, FashionCfg> fashionConfigs;
    public final List<Integer> allCgIds;
    public final List<Integer> allMusicIds;
    public final List<Integer> allFunctionIds;
    public final List<Integer> starterFunctionIds;
    public final List<FunctionUnlockRule> functionUnlockRules;
    public final Map<Integer, EntrustQuestCfg> entrustQuests;
    public final Map<Integer, SubEntrustQuestCfg> subEntrustQuests;
    public final List<Integer> allPveLevelIds;
    public final List<Integer> allActionAppearIds;
    public final Map<Integer, NekoActionAppearCfg> actionAppears;
    public final List<Integer> allDanceActionIds;
    public final Map<Integer, List<Integer>> nekoFashions;
    public final List<Integer> allFashionIds;
    public final Map<Integer, List<Integer>> shopItemsByType;
    public final Map<Integer, CommodityCfg> commodities;
    public final Map<Integer, DailyQuestCfg> dailyQuests;
    public final List<Integer> allEmployIds;
    public final Map<Integer, EmploySlotCfg> employSlots;
    public final List<Integer> allWorkIds;
    public final Map<Integer, WorkCfg> workConfigs;
    public final Map<Integer, Integer> feedPropHatchSeconds;
    public final Map<Integer, SevenDayRewardCfg> sevenDayRewards;
    public final List<DanceTeacherCfg> danceTeachers;
    public final Map<Integer, DanceCourseCfg> baseDanceCourses;
    public final Map<Integer, DanceCourseCfg> actDanceCourses;
    public final List<Integer> allDanceCourseIds;
    public final Map<Integer, DanceStudyTimeCfg> danceStudyTimes;
    public final Map<Integer, DanceSeatCfg> danceSeats;
    public final Map<Integer, GashaponMachineCfg> gashaponMachines;
    public final Map<String, GashaponLevelCfg> gashaponLevelUps;
    public final Map<Integer, List<GashaponLevelCfg>> gashaponLevelByPool;
    public final Map<Integer, Integer> giftFavorValues;
    public final Map<String, List<CostItem>> fashionUpgradeCosts;
    public final Map<Integer, CostItem> employUnlockCosts;
    public final Map<Integer, List<CostItem>> treasureActiveCosts;
    public final Map<Integer, CostItem> treasureTransforms;
    public final Map<String, List<CostItem>> treasureUpdateCosts;
    public final Map<String, List<CostItem>> fetterLevelCosts;
    public final Map<String, List<CostItem>> fetterStarCosts;
    public final Map<String, List<Integer>> fetterStarEffects;
    public final Map<Integer, Integer> fetterNekoMap;
    public final Map<Integer, Integer> fetterLevelTypes;
    public final Map<Integer, CostItem> fetterTransforms;
    public final Map<Integer, FetterTransferCfg> fetterTransfers;
    public final Map<Integer, List<CostItem>> buildUnlockCosts;
    public final Map<Integer, List<CostItem>> buildScienceCosts;
    public final Map<Integer, PveLevelCfg> pveLevels;
    public final Map<Integer, DarragePropCfg> darrageProps;
    public final Map<Integer, HatchLotteryCfg> hatchLotteries;
    public final Map<Integer, CatBasicCfg> catBasics;
    public final Map<Integer, CatBasicCfg> catByPropId;
    public final int starterCatBreedId;
    public final Map<Integer, List<JackpotEntry>> jackpotsById;
    public final List<FastHatchCfg> fastHatchCosts;
    public final Map<Integer, ShopEventOptionCfg> shopEventOptions;
    public final Map<Integer, ColorEggCfg> colorEggs;
    public final Map<Integer, ColorEggCfg> functionColorEggs;
    public final Map<Integer, SpecialEventCfg> specialEvents;
    public final Map<Integer, List<SpecialEventRewardCfg>> specialEventRewards;
    public final Map<Integer, Integer> travelBaseRevenue;
    public final Map<Integer, List<DropPkgEntry>> dropPackages;
    public final Map<Integer, List<PropGenEntry>> propGenGroups;
    public final Map<Integer, Integer> entrustGroupDropPkg;
    public final Map<Integer, Integer> monthCardDailyDropPkg;
    public final Map<String, TravelRouteUnlockCfg> travelRouteUnlocks;
    public final Map<Integer, TravelRouteGiftCfg> travelRouteGifts;
    public final Map<Integer, CostItem> travelGiftSpeedPrices;
    public final Map<Integer, TravelTutorialRewardCfg> travelTutorialRewards;
    public final Map<Integer, PhotoGroupCfg> photoGroupsByPhotoId;
    public final List<Integer> allPhotoIds;
    public final Map<Integer, List<PhotoGroupCfg>> photoGroupsByGroup;
    public final Map<Integer, TravelRouteGroupCfg> travelRouteGroups;
    public final Map<Integer, List<TravelRouteNodeCfg>> travelRouteNodesByGroup;
    public final Map<Integer, Integer> worldTourDropPkg;
    public final List<RefineProduceCfg> refineProduces;
    public final Map<Integer, Integer> refinePropValues;
    public final Map<Integer, Integer> refinePropNekoIds;
    public final List<CompanyRelationCfg> companyRelations;
    public final List<RelationshipLikeDegreeCfg> relationshipLikeDegrees;
    public final Map<Integer, GardenBlockCfg> gardenBlocks;
    public final Map<Integer, FoodProduceCfg> foodProduces;
    public final Map<Integer, EventRewardCfg> eventRewards;
    public final Map<Integer, CostItem> danceRefreshCosts;
    public final Map<Integer, AlchemyRecipeCfg> alchemyRecipes;
    public final Map<Integer, AlchemyRecipeCfg> alchemyByFormulaId;
    public final Map<Integer, CreditRewardCfg> creditRewards;
    public final List<VipLevelCfg> vipLevels;
    public final Map<Integer, VipLevelCfg> vipLevelsByTreasureId;
    public final Map<String, List<CostItem>> formQualityCosts;
    public final Map<Integer, Integer> travelAlbumDropPkg;
    public final Map<Integer, Integer> photoCollectDropPkg;
    public final Map<Integer, Integer> photoCollectRateDropPkg;
    public final Map<String, TravelPhotoCollectCfg> travelPhotoCollectByGroupPage;
    public final Map<Integer, CostItem> visitEnergyRecharges;
    public final Map<Integer, CatGodRewardCfg> catGodRewards;
    public final Map<Integer, PropCfg> propConfigs;
    public final Map<Integer, PropEffectCfg> propEffects;
    public final Map<Integer, AssetsConvertCfg> assetsConvert;
    public final Map<Integer, Integer> danceSegmentCoins;
    public final Map<Integer, CommFashionPieceCfg> commFashionPieces;
    public final Map<String, NekoFashionStarRewardCfg> fashionStarRewards;
    public final Map<Integer, FashionHandbookCfg> fashionHandbooks;
    public final List<SpecGroupCfg> specGroups;
    public final Map<Integer, List<SpecJackpotWeightCfg>> specJackpots;
    public final List<SpecJackpotWeightCfg> chipWorshipAwards;
    public final Map<String, Integer> commonInts;
    public final Map<String, String> danceClassBaseConfig;
    public final List<Integer> allTreasureIds;
    public final List<Integer> allBuildIds;
    public final List<Integer> allFetterIds;
    public final List<Integer> allFoodWorkshopIds;
    public final List<Integer> starterPropIds;

    // --- 补全的只读原表映射 ---
    public final Map<String, String> danceBaseConfig;
    public final Map<String, String> worldTourCommonConfig;
    public final Map<Integer, DanceActionCfg> danceActions;
    public final Map<Integer, ActionLevelCfg> actionLevelUps;
    public final Map<Integer, DanceMusicCfg> danceMusics;
    public final List<Integer> bornMusicIds;
    public final List<DanceAbilityLevelCfg> danceAbilityLevels;
    public final List<DanceGradeCfg> danceGrades;
    public final List<ActionScoreLevelCfg> actionScoreLevels;
    public final Map<String, NekoBaseAttrCfg> nekoBaseAttrs;
    public final Map<String, NekoGameAttrCfg> nekoGameAttrs;
    public final Map<Integer, List<NekoFormCfg>> nekoFormsByNeko;
    public final Map<Integer, NekoFormCfg> nekoFormsByFashionId;
    public final Map<Integer, Integer> nekoDefaultBgIds;
    public final Map<Integer, List<Integer>> nekoAllBgIds;
    public final Map<Integer, Integer> favorUnlockMap;
    public final Map<Integer, ArenaCfg> arenaConfigs;
    public final Map<Integer, Integer> arenaPrices;
    public final Map<Integer, CostItem> arenaRefreshCosts;
    public final List<DailyArenaMusicCfg> dailyArenaMusics;
    public final List<TimeWindowCfg> employRefreshTimes;
    public final List<TimeWindowCfg> randomEventRefreshTimes;
    public final Map<Integer, TourCfg> tourConfigs;
    public final List<Integer> tourActivityIds;
    public final Map<Integer, List<TourCfg>> tourStagesByGroup;
    public final Map<Integer, Integer> tourItemAdds;
    public final Map<Integer, Integer> videoCountRefreshItems;
    public final List<VideoUploadAwardCfg> videoUploadAwards;
    public final List<CostItem> videoPublishCosts;
    public final Map<Integer, MonthCardCfg> monthCards;
    public final Map<Integer, MallItemCfg> mallItems;
    public final Map<Integer, MallLimitRuleCfg> mallLimitRules;
    public final Map<Integer, ShopScheduleCfg> preferentShopSchedules;
    public final Map<Integer, PreferentShopRule> preferentShopByShopId;
    public final Map<Integer, List<PreferentShopRule>> preferentShopsByType;
    public final Map<Integer, ShopScheduleCfg> normalShopSchedules;
    public final Map<Integer, List<ShopSlotCfg>> normalShopsByType;
    public final Map<Integer, WorkAbilityCfg> workAbilityConfigs;
    public final Map<Integer, TravelAlbumPageCfg> travelAlbumPages;
    public final List<Integer> allTravelAlbumPageIds;
    public final Map<Integer, Integer> photoToAlbumPage;
    public final List<HearSayCfg> hearsays;
    public final Map<Integer, Integer> playerFrameUnlockIds;
    public final List<WorkAbilityLevelCfg> workAbilityLevels;
    public final Map<Integer, PlotChapterNewCfg> plotChaptersNew;
    public final List<RandomPlotPoolCfg> randomPlotPools;
    public final Map<Integer, SmeltNekoProdCfg> smeltNekoProds;
    public final Map<Integer, DanceStageCfg> danceStages;
    public final Map<Integer, Integer> nekoStrengthPercents;
    public final Map<Integer, Integer> danceActionResultAddScores;
    public final Map<String, NekoAppearRateCfg> nekoAppearRates;
    public final Map<Integer, Integer> fashionRareLevels;
    public final Map<Integer, Map<Integer, Integer>> fashionTagScores;
    public final Map<Integer, FeedPropCfg> feedPropsByItemId;
    public final List<PrayPowerCompCfg> prayPowerComps;
    public final List<TravelTimesRewardCfg> travelTimesRewards;
    public final Map<Integer, List<CostItem>> generalRewards;
    public final Map<Integer, Integer> plotPrayPowerCosts;
    public final Map<Integer, Integer> plotFinishRewards;
    public final Map<Integer, Integer> plotNextIds;
    public final Map<Integer, PlotSectionMeta> plotSectionMetas;
    public final Map<Integer, Map<Integer, List<Integer>>> plotChaptersByNeko;
    public final Map<Integer, Integer> plotDefaultReadyByNeko;
    public final Map<Integer, RandomPlotMeta> randomPlotMetas;
    public final List<Integer> smsPlotNekoIds;
    public final List<Integer> sceneRandomPlotNekoIds;
    public final FormSignCfg formSignConfig;
    public final Map<Integer, List<Integer>> fashionToSuitIds;
    public final Map<Integer, Integer> fashionAutoDirects;
    public final Map<Integer, Integer> fashionAutoWeights;
    public final Map<String, Integer> fashionLevelTravels;
    public final Map<Integer, Integer> cgTypeIds;
    public final Map<Integer, VisitGiftCfg> visitGiftConfigs;
    public final List<VisitExtraGiftCfg> visitExtraGiftConfigs;
    public final Map<Integer, TravelWishCfg> travelWishConfigs;
    public final List<Integer> allTravelWishIds;
    public final Map<Integer, List<Integer>> travelWishRewardPkgsByGroup;
    public final Set<Integer> travelWishNekoIds;
    public final Map<Integer, GardenPropAdditionCfg> gardenPropAdditions;
    public final Map<Integer, Integer> foodWorkshopUpgradeGroupById;
    public final Map<Integer, List<Integer>> foodWorkshopSlotsById;
    public final Map<Integer, List<FoodUpgradeCfg>> foodUpgradesByGroup;
    public final Map<Integer, CookHousePropAdditionCfg> cookHousePropAdditions;
    public final Map<Integer, SmeltPropAdditionCfg> smeltPropAdditions;
    public final Map<Integer, DanceClassroomPropAdditionCfg> dancePropAdditions;
    public final Map<Integer, TravelPropAdditionCfg> travelPropAdditions;
    public final Map<Integer, TreasureEffectCfg> treasureEffects;
    public final Map<String, List<Integer>> treasureUpdateEffects;
    public final Map<Integer, EventContentCfg> eventContents;
    public final Map<Integer, TravelAmuletCfg> travelAmulets;
    public final List<WorkMidStopCfg> workMidStops;
    public final Map<Integer, WorkEarnFloatCfg> workEarnFloats;
    public final Map<Integer, List<FashionCollectionEffCfg>> fashionCollectionEffects;
    public final Map<Integer, PlayerFrameCfg> playerFrameConfigs;
    public final Map<Integer, PlayerFrameCondCfg> playerFrameCondConfigs;
    public final Map<Integer, CgUnlockCfg> cgUnlockConfigs;
    public final List<CgUnlockCfg> travelCgUnlockConfigs;
    public final Map<String, WorldTourGroupCfg> worldTourGroupsByActType;
    public final List<TourAwardCfg> tourAwardConfigs;
    public final List<DanceSeasonLevelCfg> danceSeasonLevels;
    public final VideoUploadFormulaCfg videoUploadFormula;
    public final Map<Integer, Integer> plotSectionTypes;
    public final Map<Integer, Integer> plotSectionNekos;

    public GameTables(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.tableDir = resolveResource("unpacked/table_data", "server-data/table_data", "data/table_data");
        this.protoEnumsPath = resolveResource("tools/proto_enums.json", "server-data/proto_enums.json", "data/proto_enums.json");
        this.langPath = resolveResource("decompiled/lua/Define/languageTables/lang_CN.lua",
                "server-data/lang_CN.lua", "data/lang_CN.lua");
        loadProtoEnums();
        this.langStrings = loadLangStrings();

        this.commonInts = Collections.unmodifiableMap(loadCommonConfig());
        this.danceClassBaseConfig = Collections.unmodifiableMap(loadDanceClassBaseConfig());

        // 基础名录与道具/猫娘/时装
        Map<Integer, PropCfg> propMap = loadPropsConfigs();
        this.propConfigs = Collections.unmodifiableMap(propMap);
        Map<Integer, PropEffectCfg> effMap = new LinkedHashMap<>();
        Map<Integer, Integer> giftFavMap = new LinkedHashMap<>();
        for (PropCfg p : propMap.values()) {
            effMap.put(p.id(), new PropEffectCfg(p.id(), p.propType(), p.effectId(), p.effectParam1(), p.effectParam2()));
            if (p.propType() == 7 && p.effectId() == 1 && p.effectParam1() > 0) {
                giftFavMap.put(p.id(), p.effectParam1());
            }
        }
        this.propEffects = Collections.unmodifiableMap(effMap);
        this.giftFavorValues = Collections.unmodifiableMap(giftFavMap);
        LinkedHashSet<Integer> starterProps = new LinkedHashSet<>();
        for (TableRow row : readTable("FeedPropsConfig.bytes", 1, "iiiiiii")) {
            if (row.keyInt > 0) starterProps.add(row.keyInt);
        }
        for (TableRow row : readTable("WorldTourPropConfig.bytes", 1, "ii")) {
            if (row.i(0) > 0) starterProps.add(row.i(0));
        }
        int propCount = 0;
        for (int propId : propMap.keySet()) {
            if (propCount++ == 500) break;
            starterProps.add(propId);
        }
        this.starterPropIds = Compat.copyList(starterProps);

        Map<Integer, FashionCfg> fCfgMap = new LinkedHashMap<>();
        Map<Integer, List<Integer>> nekoFashMap = new LinkedHashMap<>();
        loadFashions(fCfgMap, nekoFashMap);
        this.fashionConfigs = Collections.unmodifiableMap(fCfgMap);
        this.nekoFashions = Collections.unmodifiableMap(nekoFashMap);
        this.allFashionIds = Compat.copyList(fCfgMap.keySet());
        this.fashionCollections = Collections.unmodifiableMap(loadFashionCollections());
        this.fashionUpgradeCosts = Collections.unmodifiableMap(loadFashionLevelCosts());

        Map<Integer, NekoBasicCfg> nBasics = loadNekoBasics();
        this.nekoBasics = Collections.unmodifiableMap(nBasics);
        List<Integer> nekoList = new ArrayList<>(nBasics.keySet());
        Collections.sort(nekoList);
        this.allNekoTypeIds = Compat.copyList(nekoList);
        List<Integer> playableNekos = new ArrayList<>();
        for (int nid : nekoList) {
            NekoBasicCfg ncfg = nBasics.get(nid);
            if (ncfg != null && !ncfg.isHide()) playableNekos.add(nid);
        }
        this.playableNekoTypeIds = Compat.copyList(playableNekos);
        this.nekoLevels = Collections.unmodifiableMap(loadNekoLevels());

        this.allCgIds = Compat.copyList(loadKeyIds("CGConfig.bytes", 1, "iiissisis", 1, 3));
        this.cgTypeIds = Collections.unmodifiableMap(loadSingleCol("CGConfig.bytes", 1, "iiissisis", 1));
        this.danceBaseConfig = Collections.unmodifiableMap(loadStringStringMap("DanceBaseConfig.bytes"));
        this.worldTourCommonConfig = Collections.unmodifiableMap(loadStringStringMap("WorldTourCommonConfig.bytes"));
        Map<Integer, DanceMusicCfg> musicMap = loadDanceMusics();
        this.danceMusics = Collections.unmodifiableMap(musicMap);
        this.allMusicIds = Compat.copyList(musicMap.keySet());
        List<Integer> bornMusics = new ArrayList<>();
        for (DanceMusicCfg m : musicMap.values()) {
            if (m.isBornMusic() != 0) bornMusics.add(m.id());
        }
        this.bornMusicIds = Compat.copyList(bornMusics);
        Map<Integer, DanceActionCfg> actionMap = loadDanceActions();
        this.danceActions = Collections.unmodifiableMap(actionMap);
        this.allDanceActionIds = Compat.copyList(actionMap.keySet());
        this.actionLevelUps = Collections.unmodifiableMap(loadActionLevelUps());
        this.danceAbilityLevels = Compat.copyList(loadDanceAbilityLevels());
        this.danceGrades = Compat.copyList(loadDanceGrades());
        this.actionScoreLevels = Compat.copyList(loadActionScoreLevels());
        this.nekoBaseAttrs = Collections.unmodifiableMap(loadNekoBaseAttrs());
        this.nekoGameAttrs = Collections.unmodifiableMap(loadNekoGameAttrs());
        Map<Integer, List<NekoFormCfg>> formsByN = new LinkedHashMap<>();
        Map<Integer, NekoFormCfg> formsByF = new LinkedHashMap<>();
        loadNekoForms(formsByN, formsByF);
        this.nekoFormsByNeko = Collections.unmodifiableMap(formsByN);
        this.nekoFormsByFashionId = Collections.unmodifiableMap(formsByF);
        Map<Integer, Integer> defBg = new LinkedHashMap<>();
        Map<Integer, List<Integer>> allBg = new LinkedHashMap<>();
        loadNekoRoomBackgrounds(defBg, allBg);
        this.nekoDefaultBgIds = Collections.unmodifiableMap(defBg);
        this.nekoAllBgIds = Collections.unmodifiableMap(allBg);
        this.favorUnlockMap = Collections.unmodifiableMap(loadSingleCol("FavorabilityUnlockConfig.bytes", 1, "iiii", 3));

        List<Integer> allFuncs = new ArrayList<>();
        List<Integer> startFuncs = new ArrayList<>();
        List<FunctionUnlockRule> funcRules = new ArrayList<>();
        loadFunctionRules(allFuncs, startFuncs, funcRules);
        this.allFunctionIds = Compat.copyList(allFuncs);
        this.starterFunctionIds = Compat.copyList(startFuncs);
        this.functionUnlockRules = Compat.copyList(funcRules);

        this.entrustQuests = Collections.unmodifiableMap(loadEntrustQuests());
        this.subEntrustQuests = Collections.unmodifiableMap(loadSubEntrustQuests());

        Map<Integer, PveLevelCfg> pveMap = loadPveLevels();
        this.pveLevels = Collections.unmodifiableMap(pveMap);
        this.allPveLevelIds = Compat.copyList(pveMap.keySet());
        this.darrageProps = Collections.unmodifiableMap(loadDarrageProps());
        this.danceStages = Collections.unmodifiableMap(loadDanceStages());
        this.nekoStrengthPercents = Collections.unmodifiableMap(loadNekoStrengthPercents());
        this.danceActionResultAddScores = Collections.unmodifiableMap(loadDanceActionResultAddScores());
        this.nekoAppearRates = Collections.unmodifiableMap(loadNekoAppearRates());
        Map<Integer, Integer> fRare = new LinkedHashMap<>();
        Map<Integer, Map<Integer, Integer>> fTags = new LinkedHashMap<>();
        loadFashionScoreData(fRare, fTags);
        this.fashionRareLevels = Collections.unmodifiableMap(fRare);
        this.fashionTagScores = Collections.unmodifiableMap(fTags);

        Map<Integer, NekoActionAppearCfg> appearMap = loadActionAppears();
        this.actionAppears = Collections.unmodifiableMap(appearMap);
        this.allActionAppearIds = Compat.copyList(appearMap.keySet());

        Map<Integer, List<Integer>> byShop = new LinkedHashMap<>();
        Map<Integer, CommodityCfg> commMap = new LinkedHashMap<>();
        loadCommodities(byShop, commMap);
        this.shopItemsByType = Collections.unmodifiableMap(byShop);
        this.commodities = Collections.unmodifiableMap(commMap);
        this.dailyQuests = Collections.unmodifiableMap(loadDailyQuests());

        Map<Integer, EmploySlotCfg> employMap = loadEmploySlots();
        this.employSlots = Collections.unmodifiableMap(employMap);
        this.allEmployIds = Compat.copyList(employMap.keySet());
        Map<Integer, CostItem> empCosts = new LinkedHashMap<>();
        for (EmploySlotCfg e : employMap.values()) {
            empCosts.put(e.id(), e.unlockCost());
        }
        this.employUnlockCosts = Collections.unmodifiableMap(empCosts);

        Map<Integer, WorkCfg> workMap = loadWorkConfigs();
        this.workConfigs = Collections.unmodifiableMap(workMap);
        this.allWorkIds = Compat.copyList(workMap.keySet());

        this.feedPropHatchSeconds = Collections.unmodifiableMap(loadFeedPropTimes());
        this.sevenDayRewards = Collections.unmodifiableMap(loadSevenDayRewards());

        this.danceStudyTimes = Collections.unmodifiableMap(loadDanceStudyTimes());
        this.danceTeachers = Compat.copyList(loadDanceTeachers());
        Map<Integer, DanceCourseCfg> bCourses = loadDanceCourses("DanceClassCourseConfig.bytes", false);
        Map<Integer, DanceCourseCfg> aCourses = loadDanceCourses("DanceClassActCourseConfig.bytes", true);
        this.baseDanceCourses = Collections.unmodifiableMap(bCourses);
        this.actDanceCourses = Collections.unmodifiableMap(aCourses);
        this.allDanceCourseIds = Compat.copyList(bCourses.keySet());
        this.danceSeats = Collections.unmodifiableMap(loadDanceSeats());
        this.danceRefreshCosts = Collections.unmodifiableMap(loadDanceRefreshCosts());
        this.danceSegmentCoins = Collections.unmodifiableMap(loadDanceSegmentCoins());

        this.gashaponMachines = Collections.unmodifiableMap(loadGashaponMachines());
        Map<String, GashaponLevelCfg> gLvMap = new LinkedHashMap<>();
        Map<Integer, List<GashaponLevelCfg>> gLvByPool = new LinkedHashMap<>();
        loadGashaponLevelUps(gLvMap, gLvByPool);
        this.gashaponLevelUps = Collections.unmodifiableMap(gLvMap);
        this.gashaponLevelByPool = Collections.unmodifiableMap(gLvByPool);

        this.hatchLotteries = Collections.unmodifiableMap(loadHatchLotteries());
        Map<Integer, CatBasicCfg> cBasics = new LinkedHashMap<>();
        Map<Integer, CatBasicCfg> cByProp = new LinkedHashMap<>();
        loadCatBasics(cBasics, cByProp);
        this.catBasics = Collections.unmodifiableMap(cBasics);
        this.catByPropId = Collections.unmodifiableMap(cByProp);
        this.travelTutorialRewards = Collections.unmodifiableMap(loadTravelTutorialRewards());
        this.jackpotsById = Collections.unmodifiableMap(loadJackpots());
        int tutorialNekoId = commonInt("FAKE_TRAVEL_NEKO_ID", 1010);
        this.starterCatBreedId = this.catBasics.values().stream()
                .filter(cat -> {
                    List<JackpotEntry> pool = this.jackpotsById.get(cat.jackpotId());
                    return pool != null && pool.stream().anyMatch(j -> j.nekoId() == tutorialNekoId && j.nkWeight() > 0);
                })
                .min(Comparator.comparingInt((CatBasicCfg c) -> c.hatchTimeSec() > 0 ? c.hatchTimeSec() : Integer.MAX_VALUE)
                        .thenComparing(Comparator.comparingInt(CatBasicCfg::id).reversed()))
                .map(CatBasicCfg::id)
                .orElse(0);
        this.fastHatchCosts = Compat.copyList(loadFastHatchCosts());

        Map<Integer, List<CostItem>> tActive = new LinkedHashMap<>();
        Map<Integer, CostItem> tTrans = new LinkedHashMap<>();
        loadTreasures(tActive, tTrans);
        this.treasureActiveCosts = Collections.unmodifiableMap(tActive);
        this.treasureTransforms = Collections.unmodifiableMap(tTrans);
        this.allTreasureIds = Compat.copyList(tActive.keySet());
        Map<String, List<CostItem>> tUpdateCosts = new LinkedHashMap<>();
        Map<String, List<Integer>> tUpdateEffects = new LinkedHashMap<>();
        loadTreasureUpdates(tUpdateCosts, tUpdateEffects);
        this.treasureUpdateCosts = Collections.unmodifiableMap(tUpdateCosts);
        this.treasureUpdateEffects = Collections.unmodifiableMap(tUpdateEffects);

        Map<Integer, Integer> fNeko = new LinkedHashMap<>();
        Map<Integer, Integer> fLvType = new LinkedHashMap<>();
        Map<Integer, CostItem> fTrans = new LinkedHashMap<>();
        loadFetters(fNeko, fLvType, fTrans);
        this.fetterNekoMap = Collections.unmodifiableMap(fNeko);
        this.fetterLevelTypes = Collections.unmodifiableMap(fLvType);
        this.fetterTransforms = Collections.unmodifiableMap(fTrans);
        this.allFetterIds = Compat.copyList(fNeko.keySet());
        this.fetterLevelCosts = Collections.unmodifiableMap(loadFetterLevelCosts());
        Map<String, List<CostItem>> fStarCosts = new LinkedHashMap<>();
        Map<String, List<Integer>> fStarEffects = new LinkedHashMap<>();
        loadFetterStars(fStarCosts, fStarEffects);
        this.fetterStarCosts = Collections.unmodifiableMap(fStarCosts);
        this.fetterStarEffects = Collections.unmodifiableMap(fStarEffects);
        this.fetterTransfers = Collections.unmodifiableMap(loadFetterTransfers());

        this.buildUnlockCosts = Collections.unmodifiableMap(loadBuildUnlockCosts());
        this.allBuildIds = Compat.copyList(this.buildUnlockCosts.keySet());
        this.buildScienceCosts = Collections.unmodifiableMap(loadBuildScienceCosts());

        this.shopEventOptions = Collections.unmodifiableMap(loadShopEventOptions());
        this.colorEggs = Collections.unmodifiableMap(loadColorEggs("ColorEggConfig.bytes", "iisiisiiii"));
        this.functionColorEggs = Collections.unmodifiableMap(loadColorEggs("FunctionColorEggConfig.bytes", "issiisiiii"));
        this.specialEvents = Collections.unmodifiableMap(loadSpecialEvents());
        this.specialEventRewards = Collections.unmodifiableMap(loadSpecialEventRewards());

        this.travelBaseRevenue = Collections.unmodifiableMap(loadTravelBaseRevenue());
        this.dropPackages = Collections.unmodifiableMap(loadDropPackages());
        this.propGenGroups = Collections.unmodifiableMap(loadPropGenGroups());

        this.entrustGroupDropPkg = Collections.unmodifiableMap(loadSingleCol("EntrustQuestGroupConfig.bytes", 1, "isiiissi", 2));
        this.monthCardDailyDropPkg = Collections.unmodifiableMap(loadSingleCol("MonthCard.bytes", 1, "issiiiiiss", 6));
        this.travelRouteUnlocks = Collections.unmodifiableMap(loadTravelRouteUnlocks());
        this.travelRouteGifts = Collections.unmodifiableMap(loadTravelRouteGifts());
        this.travelGiftSpeedPrices = Collections.unmodifiableMap(loadTravelGiftSpeedPrices());
        Map<Integer, PhotoGroupCfg> pgByPhoto = new LinkedHashMap<>();
        Map<Integer, List<PhotoGroupCfg>> pgByGrp = new LinkedHashMap<>();
        loadPhotoGroups(pgByPhoto, pgByGrp);
        this.photoGroupsByPhotoId = Collections.unmodifiableMap(pgByPhoto);
        List<Integer> pIdsSorted = new ArrayList<>(pgByPhoto.keySet());
        Collections.sort(pIdsSorted);
        this.allPhotoIds = Compat.copyList(pIdsSorted);
        Map<Integer, List<PhotoGroupCfg>> pgByGrpFrozen = new LinkedHashMap<>();
        pgByGrp.forEach((k, v) -> pgByGrpFrozen.put(k, Compat.copyList(v)));
        this.photoGroupsByGroup = Collections.unmodifiableMap(pgByGrpFrozen);
        this.travelRouteGroups = Collections.unmodifiableMap(loadTravelRouteGroups());
        Map<Integer, List<TravelRouteNodeCfg>> trNodes = loadTravelRouteNodesByGroup();
        Map<Integer, List<TravelRouteNodeCfg>> trNodesFrozen = new LinkedHashMap<>();
        trNodes.forEach((k, v) -> trNodesFrozen.put(k, Compat.copyList(v)));
        this.travelRouteNodesByGroup = Collections.unmodifiableMap(trNodesFrozen);
        this.worldTourDropPkg = Collections.unmodifiableMap(loadSingleCol("WorldTourLocalConfig.bytes", 1, "iiiiiiiiiiiiiiiiiiiiiii", 15));
        this.refineProduces = Compat.copyList(loadRefineProduces());
        this.refinePropValues = Collections.unmodifiableMap(loadSingleCol("RefinePropsValueConfig.bytes", 1, "isiiiii", 3));
        this.refinePropNekoIds = Collections.unmodifiableMap(loadRefinePropNekoIds());
        this.companyRelations = Compat.copyList(loadCompanyRelations());
        this.relationshipLikeDegrees = Compat.copyList(loadRelationshipLikeDegrees());
        this.gardenBlocks = Collections.unmodifiableMap(loadGardenBlocks());
        List<Integer> wbIds = new ArrayList<>();
        Map<Integer, Integer> wbUpgradeGrp = new LinkedHashMap<>();
        Map<Integer, Integer> wbSlotGrp = new LinkedHashMap<>();
        for (TableRow r : readTable("FoodWorkShopConfig.bytes", 1, "isiii")) {
            int wid = r.i(0);
            if (wid > 0) {
                wbIds.add(wid);
                wbUpgradeGrp.put(wid, r.i(2));
                wbSlotGrp.put(wid, r.i(4));
            }
        }
        this.allFoodWorkshopIds = Compat.copyList(wbIds);
        this.foodWorkshopUpgradeGroupById = Collections.unmodifiableMap(wbUpgradeGrp);
        this.foodWorkshopSlotsById = Collections.unmodifiableMap(loadFoodWorkshopSlotsById(wbSlotGrp));
        this.foodUpgradesByGroup = Collections.unmodifiableMap(loadFoodUpgradesByGroup());
        this.foodProduces = Collections.unmodifiableMap(loadFoodProduces());
        this.eventRewards = Collections.unmodifiableMap(loadEventRewards());
        this.eventContents = Collections.unmodifiableMap(loadEventContents());

        Map<Integer, AlchemyRecipeCfg> alcMap = new LinkedHashMap<>();
        Map<Integer, AlchemyRecipeCfg> alcFormulaMap = new LinkedHashMap<>();
        loadAlchemyRecipes(alcMap, alcFormulaMap);
        this.alchemyRecipes = Collections.unmodifiableMap(alcMap);
        this.alchemyByFormulaId = Collections.unmodifiableMap(alcFormulaMap);

        this.creditRewards = Collections.unmodifiableMap(loadCreditRewards());
        List<VipLevelCfg> vipList = loadVipLevels();
        this.vipLevels = Compat.copyList(vipList);
        Map<Integer, VipLevelCfg> vipByTid = new LinkedHashMap<>();
        for (VipLevelCfg vc : vipList) {
            if (vc.treasureId() > 0) vipByTid.put(vc.treasureId(), vc);
        }
        this.vipLevelsByTreasureId = Collections.unmodifiableMap(vipByTid);
        this.formQualityCosts = Collections.unmodifiableMap(loadFormQualityCosts());
        Map<Integer, TravelAlbumPageCfg> albumMap = loadTravelAlbumPages();
        this.travelAlbumPages = Collections.unmodifiableMap(albumMap);
        this.allTravelAlbumPageIds = Compat.copyList(albumMap.keySet());
        Map<Integer, Integer> pToPage = new LinkedHashMap<>();
        Map<Integer, Integer> albumDrops = new LinkedHashMap<>();
        for (TravelAlbumPageCfg ap : albumMap.values()) {
            if (ap.dropPkgId() > 0) albumDrops.put(ap.pageId(), ap.dropPkgId());
            for (int pid : ap.photoIds()) pToPage.putIfAbsent(pid, ap.pageId());
        }
        this.travelAlbumDropPkg = Collections.unmodifiableMap(albumDrops);
        this.photoToAlbumPage = Collections.unmodifiableMap(pToPage);
        this.travelPhotoCollectByGroupPage = Collections.unmodifiableMap(loadTravelPhotoCollectConfigs());
        Map<Integer, Integer> collectDrops = new LinkedHashMap<>();
        for (TravelPhotoCollectCfg cfg : this.travelPhotoCollectByGroupPage.values()) {
            collectDrops.putIfAbsent(cfg.collectId(), cfg.dropPkgId());
        }
        this.photoCollectDropPkg = Collections.unmodifiableMap(collectDrops);
        this.photoCollectRateDropPkg = Collections.unmodifiableMap(loadPhotoCollectRateDropPkgs());
        this.visitEnergyRecharges = Collections.unmodifiableMap(loadVisitEnergyRecharges());
        this.catGodRewards = Collections.unmodifiableMap(loadCatGodRewards());
        this.assetsConvert = Collections.unmodifiableMap(loadAssetsConvert());
        this.commFashionPieces = Collections.unmodifiableMap(loadCommFashionPieces());
        Map<String, NekoFashionStarRewardCfg> starRwMap = new LinkedHashMap<>();
        loadNekoFashionStarRewards(starRwMap);
        this.fashionStarRewards = Collections.unmodifiableMap(starRwMap);
        this.fashionHandbooks = Collections.unmodifiableMap(loadFashionHandbooks());
        this.specGroups = Compat.copyList(loadSpecGroups());
        this.specJackpots = Collections.unmodifiableMap(loadSpecJackpots());
        this.chipWorshipAwards = Compat.copyList(loadChipWorshipAwards());

        this.arenaConfigs = Collections.unmodifiableMap(loadArenaConfigs());
        this.arenaPrices = Collections.unmodifiableMap(loadArenaPrices());
        this.arenaRefreshCosts = Collections.unmodifiableMap(loadArenaRefreshCosts());
        this.dailyArenaMusics = Compat.copyList(loadDailyArenaMusics());
        this.employRefreshTimes = Compat.copyList(loadTimeWindows("EmployWorkRefreshTimeConfig.bytes"));
        this.randomEventRefreshTimes = Compat.copyList(loadTimeWindows("RandomEventRefreshTimeConfig.bytes"));
        this.tourConfigs = Collections.unmodifiableMap(loadTourConfigs());
        this.tourActivityIds = Compat.copyList(loadTourActivityIds());
        this.tourStagesByGroup = Collections.unmodifiableMap(groupTourStages(this.tourConfigs));
        this.tourItemAdds = Collections.unmodifiableMap(loadSingleCol("TourItemConfig.bytes", 1, "ii", 1));
        this.videoCountRefreshItems = Collections.unmodifiableMap(loadSingleCol("VedioUploadCountRefreshConfig.bytes", 1, "iii", 1));
        this.videoUploadAwards = Compat.copyList(loadVideoUploadAwards());
        this.videoPublishCosts = Compat.copyList(loadVideoPublishCosts());
        this.monthCards = Collections.unmodifiableMap(loadMonthCards());
        this.mallItems = Collections.unmodifiableMap(loadMallItems());
        this.mallLimitRules = Collections.unmodifiableMap(loadMallLimitRules());
        Map<Integer, PreferentShopRule> prefByShop = new LinkedHashMap<>();
        Map<Integer, List<PreferentShopRule>> prefByType = new LinkedHashMap<>();
        Map<Integer, ShopScheduleCfg> prefSched = new LinkedHashMap<>();
        loadPreferentShopRules(prefByShop, prefByType, prefSched);
        this.preferentShopByShopId = Collections.unmodifiableMap(prefByShop);
        this.preferentShopsByType = Collections.unmodifiableMap(prefByType);
        this.preferentShopSchedules = Collections.unmodifiableMap(prefSched);
        Map<Integer, List<ShopSlotCfg>> shopSlotsByType = new LinkedHashMap<>();
        this.normalShopSchedules = Collections.unmodifiableMap(loadNormalShopSchedules(shopSlotsByType));
        this.normalShopsByType = Collections.unmodifiableMap(shopSlotsByType);
        this.workAbilityConfigs = Collections.unmodifiableMap(loadWorkAbilityConfigs());
        this.hearsays = Compat.copyList(loadHearsays());
        this.playerFrameUnlockIds = Collections.unmodifiableMap(loadPlayerFrameUnlocks());
        this.workAbilityLevels = Compat.copyList(loadWorkAbilityLevels());
        this.plotChaptersNew = Collections.unmodifiableMap(loadPlotChaptersNew());
        this.randomPlotPools = Compat.copyList(loadRandomPlotPools());
        this.smeltNekoProds = Collections.unmodifiableMap(loadSmeltNekoProds());
        this.feedPropsByItemId = Collections.unmodifiableMap(loadFeedPropsByItemId());
        this.prayPowerComps = Compat.copyList(loadPrayPowerComps());
        this.travelTimesRewards = Compat.copyList(loadTravelTimesRewards());
        this.generalRewards = Collections.unmodifiableMap(loadGeneralRewards());
        Map<Integer, Integer> prayCostMap = new LinkedHashMap<>();
        Map<Integer, Integer> finishRewMap = new LinkedHashMap<>();
        Map<Integer, Integer> nextPlotMap = new LinkedHashMap<>();
        Map<Integer, PlotSectionMeta> sectionMetaMap = new LinkedHashMap<>();
        Map<Integer, Map<Integer, List<Integer>>> chaptersByNekoMap = new LinkedHashMap<>();
        Map<Integer, Integer> defaultReadyMap = new LinkedHashMap<>();
        Map<Integer, RandomPlotMeta> randomMetaMap = new LinkedHashMap<>();
        LinkedHashSet<Integer> smsNekos = new LinkedHashSet<>();
        LinkedHashSet<Integer> sceneRandomNekos = new LinkedHashSet<>();
        Map<Integer, Integer> plotTypeMap = new LinkedHashMap<>();
        Map<Integer, Integer> plotNekoMap = new LinkedHashMap<>();
        loadPlotSupplementaryMaps(prayCostMap, finishRewMap, nextPlotMap, sectionMetaMap, chaptersByNekoMap, defaultReadyMap,
                randomMetaMap, smsNekos, sceneRandomNekos, plotTypeMap, plotNekoMap);
        this.plotPrayPowerCosts = Collections.unmodifiableMap(prayCostMap);
        this.plotFinishRewards = Collections.unmodifiableMap(finishRewMap);
        this.plotNextIds = Collections.unmodifiableMap(nextPlotMap);
        this.plotSectionMetas = Collections.unmodifiableMap(sectionMetaMap);
        this.plotChaptersByNeko = Collections.unmodifiableMap(chaptersByNekoMap);
        this.plotDefaultReadyByNeko = Collections.unmodifiableMap(defaultReadyMap);
        this.randomPlotMetas = Collections.unmodifiableMap(randomMetaMap);
        this.smsPlotNekoIds = Compat.copyList(smsNekos);
        this.sceneRandomPlotNekoIds = Compat.copyList(sceneRandomNekos);
        this.plotSectionTypes = Collections.unmodifiableMap(plotTypeMap);
        this.plotSectionNekos = Collections.unmodifiableMap(plotNekoMap);
        this.visitGiftConfigs = Collections.unmodifiableMap(loadVisitGiftConfigs());
        this.visitExtraGiftConfigs = Compat.copyList(loadVisitExtraGiftConfigs());
        Map<Integer, TravelWishCfg> wishMap = loadTravelWishConfigs();
        this.travelWishConfigs = Collections.unmodifiableMap(wishMap);
        this.allTravelWishIds = Compat.copyList(wishMap.keySet());
        this.travelWishRewardPkgsByGroup = Collections.unmodifiableMap(loadTravelWishRewardPkgs());
        this.travelWishNekoIds = Collections.unmodifiableSet(loadTravelWishNekoIds());
        this.gardenPropAdditions = Collections.unmodifiableMap(loadGardenPropAdditions());
        this.cookHousePropAdditions = Collections.unmodifiableMap(loadCookHousePropAdditions());
        this.smeltPropAdditions = Collections.unmodifiableMap(loadSmeltPropAdditions());
        this.dancePropAdditions = Collections.unmodifiableMap(loadDancePropAdditions());
        this.travelPropAdditions = Collections.unmodifiableMap(loadTravelPropAdditions());
        this.treasureEffects = Collections.unmodifiableMap(loadTreasureEffects());
        this.travelAmulets = Collections.unmodifiableMap(loadTravelAmulets());
        this.workMidStops = Compat.copyList(loadWorkMidStops());
        this.workEarnFloats = Collections.unmodifiableMap(loadWorkEarnFloats());
        this.fashionCollectionEffects = Collections.unmodifiableMap(loadFashionCollectionEffects());
        this.playerFrameConfigs = Collections.unmodifiableMap(loadPlayerFrameConfigs());
        this.playerFrameCondConfigs = Collections.unmodifiableMap(loadPlayerFrameCondConfigs());
        List<CgUnlockCfg> travelCgList = new ArrayList<>();
        this.cgUnlockConfigs = Collections.unmodifiableMap(loadCgUnlockConfigs(travelCgList));
        this.travelCgUnlockConfigs = Compat.copyList(travelCgList);
        this.worldTourGroupsByActType = Collections.unmodifiableMap(loadWorldTourGroups());
        this.tourAwardConfigs = Compat.copyList(loadTourAwardConfigs());
        this.danceSeasonLevels = Compat.copyList(loadDanceSeasonLevels());
        this.videoUploadFormula = loadVideoUploadFormula();
        this.formSignConfig = loadFormSignConfig();
        Map<Integer, List<Integer>> fToS = new LinkedHashMap<>();
        for (FashionSuitCfg sc : this.fashionCollections.values()) {
            for (int fid : sc.fashionIds()) {
                fToS.computeIfAbsent(fid, k -> new ArrayList<>()).add(sc.suitId());
            }
        }
        for (FashionCfg fc : this.fashionConfigs.values()) {
            if (fc.suitId() > 0) {
                fToS.computeIfAbsent(fc.id(), k -> new ArrayList<>());
                if (!fToS.get(fc.id()).contains(fc.suitId())) fToS.get(fc.id()).add(fc.suitId());
            }
        }
        this.fashionToSuitIds = Collections.unmodifiableMap(fToS);
        Map<Integer, Integer> fDir = new LinkedHashMap<>();
        Map<Integer, Integer> fWgt = new LinkedHashMap<>();
        Map<String, Integer> fTrv = new LinkedHashMap<>();
        loadFashionTravelMeta(fDir, fWgt, fTrv);
        this.fashionAutoDirects = Collections.unmodifiableMap(fDir);
        this.fashionAutoWeights = Collections.unmodifiableMap(fWgt);
        this.fashionLevelTravels = Collections.unmodifiableMap(fTrv);
    }

    // ==================== 核心工具方法 ====================

    public int commonInt(String key, int def) {
        return commonInts.getOrDefault(key, def);
    }

    public int danceClassInt(String key, int def) {
        String v = danceClassBaseConfig.get(key);
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return def; }
    }

    public int nekoMaxHpBonus(int nekoId, int star) {
        int bonus = 0;
        for (int s = 1; s <= star; s++) {
            NekoLevelCfg cfg = nekoLevels.get(nekoId + "_" + s);
            if (cfg != null) bonus += cfg.hpUp();
        }
        return bonus;
    }

    public int maxTreasureLevel(int propId) {
        int lv = 0;
        while (treasureUpdateCosts.containsKey(propId + "_" + (lv + 1))) lv++;
        return lv;
    }

    public int danceBaseInt(String key, int def) {
        String v = danceBaseConfig.get(key);
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return def; }
    }

    public double danceBaseDouble(String key, double def) {
        String v = danceBaseConfig.get(key);
        if (v == null || v.isEmpty()) return def;
        try { return Double.parseDouble(v.trim()); } catch (NumberFormatException e) { return def; }
    }

    public int worldTourInt(String key, int def) {
        String v = worldTourCommonConfig.get(key);
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return def; }
    }

    /** Returns the first configured World Tour activity group ID (e.g. 101 from TourActivityConfig). */
    public int defaultTourActivityId() {
        return tourActivityIds.isEmpty() ? 101 : tourActivityIds.get(0);
    }

    public int nekoAttrLevel(int attrType, long exp) {
        int bestLv = 1;
        for (int lv = 1; lv <= 200; lv++) {
            NekoBaseAttrCfg cfg = nekoBaseAttrs.get(attrType + "_" + lv);
            if (cfg == null) break;
            if (exp >= cfg.attrValue()) bestLv = lv;
            else break;
        }
        return bestLv;
    }

    public NekoBaseAttrCfg nekoAttrConfig(int attrType, long exp) {
        int lv = nekoAttrLevel(attrType, exp);
        return nekoBaseAttrs.get(attrType + "_" + lv);
    }

    public int nekoAttrAddPct(int attrType, long exp) {
        NekoBaseAttrCfg cfg = nekoAttrConfig(attrType, exp);
        return cfg != null ? cfg.showPct1() : 0;
    }

    public int danceAbilityLevel(long exp) {
        for (DanceAbilityLevelCfg c : danceAbilityLevels) {
            if (exp >= c.minExp() && (c.maxExp() < 0 || exp <= c.maxExp())) return c.level();
        }
        return danceAbilityLevels.isEmpty() ? 1 : danceAbilityLevels.get(danceAbilityLevels.size() - 1).level();
    }

    public int workAbilityLevel(long exp) {
        for (WorkAbilityLevelCfg c : workAbilityLevels) {
            if (exp >= c.minExp() && (c.maxExp() < 0 || exp <= c.maxExp())) return c.level();
        }
        return workAbilityLevels.isEmpty() ? 1 : workAbilityLevels.get(workAbilityLevels.size() - 1).level();
    }

    public int actionLevelForExp(int exp) {
        int rem = Math.max(0, exp);
        int lv = 1;
        while (true) {
            ActionLevelCfg cfg = actionLevelUps.get(lv);
            if (cfg == null || cfg.levelUpExp() <= 0 || rem < cfg.levelUpExp()) break;
            rem -= cfg.levelUpExp();
            lv++;
        }
        return lv;
    }

    /** 根据 WorkMidStopConfig.bytes 查找打工中途结算金币发放千分比 (500..900) */
    public int resolveWorkMidStopGoldRatio(int timeRatioPermille) {
        int clamped = Math.max(0, Math.min(1000, timeRatioPermille));
        for (WorkMidStopCfg cfg : workMidStops) {
            if (clamped >= cfg.minRatioPermille() && clamped <= cfg.maxRatioPermille()) {
                return Math.max(0, cfg.goldDecRatio());
            }
        }
        return 1000;
    }

    public int computeActionScore(int actionId, int actionExp, int[] nekoAttrs) {
        DanceActionCfg ac = danceActions.get(actionId);
        int base = ac != null && ac.baseScore() > 0 ? ac.baseScore() : 20;
        int lv = actionLevelForExp(actionExp);
        ActionLevelCfg lc = actionLevelUps.get(lv);
        int ratio = lc != null ? lc.gradeAdditionRatio() : 100;
        double avgCoef = 1.0;
        if (nekoAttrs != null && nekoAttrs.length >= 4) {
            double mul = 0;
            for (int t = 1; t <= 4; t++) {
                NekoBaseAttrCfg cfg = nekoAttrConfig(t, nekoAttrs[t - 1]);
                mul += (cfg != null ? Math.max(1.0f, cfg.study()) : 1.0);
            }
            avgCoef = mul / 4.0;
        }
        return (int) Math.max(1L, Math.round(base * (ratio / 100.0) * avgCoef));
    }

    public int evaluateLevelForScore(long score) {
        int res = 1;
        for (DanceGradeCfg g : danceGrades) {
            if (score >= g.gradeScore()) res = g.id();
        }
        return res;
    }

    public int dropPkgForDanceScore(long score) {
        int drop = 0;
        for (DanceGradeCfg g : danceGrades) {
            if (score >= g.gradeScore()) drop = g.dropId();
        }
        return drop;
    }

    public int secondsUntilNextPeriod(List<TimeWindowCfg> windows) {
        if (windows == null || windows.isEmpty()) return 0;
        LocalTime now = LocalTime.now();
        int curSec = now.toSecondOfDay();
        for (TimeWindowCfg w : windows) {
            if (curSec >= w.minSecondsOfDay() && curSec < w.maxSecondsOfDay()) {
                return Math.max(1, w.maxSecondsOfDay() - curSec);
            }
        }
        return 86400 - curSec;
    }

    public DailyArenaMusicCfg todayArenaMusic() {
        if (dailyArenaMusics.isEmpty()) return null;
        String today = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        for (DailyArenaMusicCfg c : dailyArenaMusics) {
            if (today.equals(c.date())) return c;
        }
        int idx = Math.floorMod(LocalDate.now().getDayOfYear(), dailyArenaMusics.size());
        return dailyArenaMusics.get(idx);
    }

    public List<Integer> getDefaultBornActions(int nekoId) {
        NekoBasicCfg cfg = nekoBasics.get(nekoId);
        if (cfg != null && !cfg.bornWithActions().isEmpty()) {
            return cfg.bornWithActions();
        }
        return allDanceActionIds.subList(0, Math.min(8, allDanceActionIds.size()));
    }

    public List<CostItem> rollDropPackage(int packageId) {
        List<CostItem> out = new ArrayList<>();
        if (packageId <= 0) return out;
        List<DropPkgEntry> entries = dropPackages.get(packageId);
        if (entries == null || entries.isEmpty()) {
            // 部分表（如供奉 SpecJackpotWeightConfig / ChipWorshipAwardWeightConfig）直接引用 PropsPackageGen packid
            CostItem direct = rollPropGenGroup(packageId);
            if (direct != null) out.add(direct);
            return out;
        }
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (DropPkgEntry entry : entries) {
            if (entry.rate() <= 0 || entry.maxCnt() <= 0) continue;
            if (entry.rate() < 10000 && rng.nextInt(10000) >= entry.rate()) continue;
            int minC = Math.max(1, entry.minCnt());
            int maxC = Math.max(minC, entry.maxCnt());
            int rolls = (minC == maxC) ? minC : rng.nextInt(minC, maxC + 1);
            for (int r = 0; r < rolls; r++) {
                CostItem rolled = resolvePackOrDirectItem(entry.genGroupId(), 1);
                if (rolled != null) out.add(rolled);
            }
        }
        return out;
    }

    /** 秘境花园采集：DropPackageConfig 300001..300005 行自带 min/max=0（基础倍率），真实产出次数由 SecretGardenConfig.min..max 决定。 */
    public List<CostItem> rollGardenDrop(GardenBlockCfg bcfg) {
        return rollGardenDrop(bcfg, 0, 0);
    }

    public List<CostItem> rollGardenDrop(GardenBlockCfg bcfg, int extraMinRolls, int extraMaxRolls) {
        List<CostItem> out = new ArrayList<>();
        if (bcfg == null) return out;
        List<DropPkgEntry> entries = dropPackages.get(bcfg.dropPackageId());
        if (entries == null || entries.isEmpty()) return rollDropPackage(bcfg.dropPackageId());
        List<DropPkgEntry> active = new ArrayList<>();
        for (DropPkgEntry e : entries) {
            if (e.rate() > 0) active.add(e);
        }
        if (active.isEmpty()) return out;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        int minC = Math.max(1, bcfg.min() + Math.max(0, extraMinRolls));
        int maxC = Math.max(minC, bcfg.max() + Math.max(0, extraMaxRolls));
        int rolls = (minC == maxC) ? minC : rng.nextInt(minC, maxC + 1);
        for (int i = 0; i < rolls; i++) {
            DropPkgEntry picked = active.get(rng.nextInt(active.size()));
            CostItem item = resolvePackOrDirectItemNonEmpty(picked.genGroupId());
            if (item != null) out.add(item);
        }
        return out;
    }

    public int nextTravelWishId(int currentWishId) {
        if (allTravelWishIds.isEmpty()) return 0;
        int idx = allTravelWishIds.indexOf(currentWishId);
        return idx >= 0 ? allTravelWishIds.get((idx + 1) % allTravelWishIds.size()) : allTravelWishIds.get(0);
    }

    public int defaultTravelWishIdForNeko(int nekoTypeId) {
        if (allTravelWishIds.isEmpty() || !travelWishNekoIds.contains(nekoTypeId)) return 0;
        return allTravelWishIds.get(Math.floorMod(nekoTypeId, allTravelWishIds.size()));
    }

    public CostItem resolvePackOrDirectItem(int id, int defaultCount) {
        if (propGenGroups.containsKey(id)) {
            return rollPropGenGroup(id);
        }
        if (propConfigs.containsKey(id)) {
            return new CostItem(3, id, Math.max(1, defaultCount));
        }
        if (fashionConfigs.containsKey(id)) {
            return new CostItem(18, id, Math.max(1, defaultCount));
        }
        return null;
    }

    private CostItem resolvePackOrDirectItemNonEmpty(int id) {
        List<PropGenEntry> list = propGenGroups.get(id);
        if (list != null && !list.isEmpty()) {
            long sum = 0;
            for (PropGenEntry e : list) {
                if (e.weight() > 0 && e.maxCnt() > 0) sum += e.weight();
            }
            if (sum > 0) {
                long pick = ThreadLocalRandom.current().nextLong(sum);
                long cur = 0;
                for (PropGenEntry e : list) {
                    if (e.weight() <= 0 || e.maxCnt() <= 0) continue;
                    cur += e.weight();
                    if (pick < cur) {
                        int min = Math.max(1, e.minCnt());
                        int max = Math.max(min, e.maxCnt());
                        int c = min == max ? min : ThreadLocalRandom.current().nextInt(min, max + 1);
                        return new CostItem(e.rt(), e.rp(), c);
                    }
                }
            }
        }
        return resolvePackOrDirectItem(id, 1);
    }

    public CostItem rollPropGenGroup(int groupId) {
        List<PropGenEntry> list = propGenGroups.get(groupId);
        if (list == null || list.isEmpty()) return null;
        long total = 0;
        for (PropGenEntry e : list) {
            if (e.weight() > 0) total += e.weight();
        }
        if (total <= 0) return null;
        long pick = ThreadLocalRandom.current().nextLong(total);
        long cur = 0;
        PropGenEntry chosen = null;
        for (PropGenEntry e : list) {
            if (e.weight() <= 0) continue;
            cur += e.weight();
            if (pick < cur) { chosen = e; break; }
        }
        if (chosen == null || chosen.maxCnt() <= 0) return null;
        int min = Math.max(1, chosen.minCnt());
        int max = Math.max(min, chosen.maxCnt());
        int cnt = (min == max) ? min : ThreadLocalRandom.current().nextInt(min, max + 1);
        return new CostItem(chosen.rt(), chosen.rp(), cnt);
    }

    public int findRefineTier(int totalVal) {
        for (int i = 0; i < refineProduces.size(); i++) {
            RefineProduceCfg r = refineProduces.get(i);
            if (totalVal >= r.minVal() && totalVal <= r.maxVal()) return Math.max(1, r.id());
        }
        return refineProduces.isEmpty() ? 1 : refineProduces.get(refineProduces.size() - 1).id();
    }

    public int findRefineDropPkg(int totalVal) {
        for (RefineProduceCfg r : refineProduces) {
            if (totalVal >= r.minVal() && totalVal <= r.maxVal()) return r.dropPkgId();
        }
        return refineProduces.isEmpty() ? 0 : refineProduces.get(refineProduces.size() - 1).dropPkgId();
    }

    // ==================== 通用二进制多字稀疏解码器 ====================

    private static final class TableRow {
        final int keyInt;
        final String keyStr;
        final int[] ints;
        final float[] floats;
        final String[] strs;

        TableRow(int keyInt, String keyStr, int nfields) {
            this.keyInt = keyInt;
            this.keyStr = keyStr;
            this.ints = new int[nfields];
            this.floats = new float[nfields];
            this.strs = new String[nfields];
            Arrays.fill(this.strs, "");
        }

        int i(int col) { return ints[col]; }
        float f(int col) { return floats[col]; }
        String s(int col) { return strs[col]; }
    }

    private List<TableRow> readTable(String fileName, int keyCol1Based, String colTypes) {
        Path path = tableDir.resolve(fileName);
        if (!Files.exists(path)) return Collections.emptyList();
        try {
            byte[] d = Files.readAllBytes(path);
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int pos = 8;
            int nlen = bb.getInt(pos);
            pos += 4 + nlen;
            int count = bb.getInt(pos);
            pos += 4;
            int nfields = colTypes.length();
            boolean keyIsStr = colTypes.charAt(keyCol1Based - 1) == 's';
            int sk = (nfields > 2) ? ((nfields + 31) / 32) : 0;
            List<TableRow> rows = new ArrayList<>(Math.max(0, count));
            for (int rowIdx = 0; rowIdx < count; rowIdx++) {
                int keyInt = 0;
                String keyStr = "";
                if (keyIsStr) {
                    int klen = bb.getShort(pos) & 0xFFFF;
                    pos += 2;
                    keyStr = new String(d, pos, klen, StandardCharsets.UTF_8);
                    pos += klen;
                } else {
                    keyInt = bb.getInt(pos);
                    pos += 4;
                }
                int rlen = bb.getShort(pos) & 0xFFFF;
                pos += 2;
                int end = pos + rlen;
                int[] masks = new int[sk];
                for (int k = 0; k < sk; k++) {
                    if (pos + 4 <= end) {
                        masks[k] = bb.getInt(pos);
                        pos += 4;
                    }
                }
                TableRow row = new TableRow(keyInt, keyStr, nfields);
                int curOff = pos;
                for (int fidx = 0; fidx < nfields; fidx++) {
                    char tp = colTypes.charAt(fidx);
                    boolean present = (sk == 0)
                            ? (curOff + 4 <= end)
                            : (((masks[fidx >>> 5] >>> (fidx & 31)) & 1) == 0);
                    if (present && curOff + 4 <= end) {
                        int raw = bb.getInt(curOff);
                        curOff += 4;
                        if (tp == 'f') {
                            row.floats[fidx] = Float.intBitsToFloat(raw);
                        } else if (tp == 's') {
                            row.strs[fidx] = (raw > 0 && raw < langStrings.size()) ? langStrings.get(raw) : "";
                        } else {
                            row.ints[fidx] = raw;
                        }
                    } else if (fidx + 1 == keyCol1Based) {
                        if (tp == 's') row.strs[fidx] = keyStr;
                        else row.ints[fidx] = keyInt;
                    }
                }
                rows.add(row);
                pos = end;
            }
            return rows;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to read table " + fileName, ex);
        }
    }

    private List<Integer> loadKeyIds(String fileName, int keyCol, String colTypes, int nameMode, int nameCol) {
        List<Integer> ids = new ArrayList<>();
        for (TableRow r : readTable(fileName, keyCol, colTypes)) {
            int id = r.keyInt;
            ids.add(id);
            if (nameCol >= 0) {
                String nm = r.s(nameCol);
                if (!nm.isEmpty()) {
                    idToName.putIfAbsent(id, nm);
                    nameToId.putIfAbsent(nm, id);
                }
            }
        }
        return ids;
    }

    private Map<Integer, Integer> loadSingleCol(String fileName, int keyCol, String colTypes, int valueCol) {
        Map<Integer, Integer> map = new LinkedHashMap<>();
        for (TableRow r : readTable(fileName, keyCol, colTypes)) {
            int v = r.i(valueCol);
            if (v > 0) map.put(r.keyInt, v);
        }
        return map;
    }

    // ==================== 语言表与原型枚举 ====================

    private Path resolveResource(String devRelative, String packagedRelative, String fallbackRelative) {
        for (String rel : new String[]{devRelative, packagedRelative, fallbackRelative}) {
            Path p = projectRoot.resolve(rel);
            if (Files.exists(p)) return p;
        }
        return projectRoot.resolve(packagedRelative);
    }

    private List<String> loadLangStrings() {
        List<String> list = new ArrayList<>(100000);
        list.add(""); // 1-based indexing
        Path p = langPath;
        if (!Files.exists(p)) return list;
        try {
            List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
            for (String line : lines) {
                String s = line.trim();
                if (s.endsWith(",")) s = s.substring(0, s.length() - 1).trim();
                if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
                    list.add(unescapeLuaString(s.substring(1, s.length() - 1)));
                }
            }
        } catch (IOException ignored) {}
        return list;
    }

    private static String unescapeLuaString(String raw) {
        if (raw.indexOf('\\') < 0) return raw;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char n = raw.charAt(++i);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '\\' -> sb.append('\\');
                    case '"' -> sb.append('"');
                    case '\'' -> sb.append('\'');
                    default -> sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private void loadProtoEnums() {
        Path p = protoEnumsPath;
        if (!Files.exists(p)) return;
        try {
            String json = Compat.readString(p);
            int idx = 0;
            while ((idx = json.indexOf('"', idx)) >= 0) {
                int end = json.indexOf('"', idx + 1);
                if (end < 0) break;
                String key = json.substring(idx + 1, end);
                int colon = json.indexOf(':', end + 1);
                if (colon > 0 && colon < json.length() - 1) {
                    int vs = colon + 1;
                    while (vs < json.length() && Character.isWhitespace(json.charAt(vs))) vs++;
                    if (vs < json.length() && Character.isDigit(json.charAt(vs))) {
                        int ve = vs;
                        while (ve < json.length() && Character.isDigit(json.charAt(ve))) ve++;
                        try {
                            int id = Integer.parseInt(json.substring(vs, ve));
                            nameToId.putIfAbsent(key, id);
                            idToName.putIfAbsent(id, key);
                        } catch (NumberFormatException ignored) {}
                    }
                }
                idx = end + 1;
            }
        } catch (IOException ignored) {}
    }

    // ==================== 各原表解析实现 ====================

    private Map<String, Integer> loadCommonConfig() {
        Map<String, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("commonConfig.bytes", 1, "si")) {
            if (!r.keyStr.isEmpty()) res.put(r.keyStr, r.i(1));
        }
        return res;
    }

    private Map<String, String> loadDanceClassBaseConfig() {
        Map<String, String> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DanceClassBaseConfig.bytes", 1, "ss")) {
            if (!r.keyStr.isEmpty()) res.put(r.keyStr, r.s(1));
        }
        return res;
    }

    private Map<Integer, PropCfg> loadPropsConfigs() {
        Map<Integer, PropCfg> res = new LinkedHashMap<>();
        String types = "issisiiiiiiiisssiiiiiiississiisiisiisii"; // 39 fields
        for (TableRow r : readTable("PropsConfig.bytes", 1, types)) {
            int id = r.i(0);
            String nm = r.s(1);
            res.put(id, new PropCfg(id, nm, r.i(3), r.i(6), r.i(7), r.i(8),
                    r.i(18), r.i(19), r.i(20), r.i(21), r.i(22)));
            if (!nm.isEmpty()) {
                idToName.putIfAbsent(id, nm);
                nameToId.putIfAbsent(nm, id);
            }
        }
        return res;
    }

    private void loadFashions(Map<Integer, FashionCfg> cfgOut, Map<Integer, List<Integer>> nekoMapOut) {
        String types = "iiisisissiiiiisisiiiii"; // 22 fields
        for (TableRow r : readTable("FashionConfig.bytes", 1, types)) {
            int fid = r.i(0);
            int nekoId = r.i(2);
            String nm = r.s(3);
            FashionCfg cfg = new FashionCfg(fid, r.i(1), nekoId, r.i(4), r.i(13), r.i(17), r.i(18), r.i(19));
            cfgOut.put(fid, cfg);
            nekoMapOut.computeIfAbsent(nekoId, k -> new ArrayList<>()).add(fid);
            if (!nm.isEmpty()) {
                idToName.putIfAbsent(fid, nm);
                nameToId.putIfAbsent(nm, fid);
            }
        }
    }

    private Map<Integer, FashionSuitCfg> loadFashionCollections() {
        Map<Integer, FashionSuitCfg> res = new LinkedHashMap<>();
        String types = "isiiiiiiissssisssiissiiiiiii"; // 28 fields
        for (TableRow r : readTable("FashionCollectionConfig.bytes", 1, types)) {
            int suitId = r.i(0);
            List<Integer> fids = parseIntList(r.s(10), ";");
            res.put(suitId, new FashionSuitCfg(suitId, r.s(1), r.i(2), fids,
                    r.i(23), r.i(24), r.i(25), r.i(26), r.i(27)));
        }
        return res;
    }

    private Map<String, List<CostItem>> loadFashionLevelCosts() {
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        String types = "iiisiisiisiiiisi"; // 16 fields
        for (TableRow r : readTable("FashionLevelConfig.bytes", 1, types)) {
            List<CostItem> list = new ArrayList<>();
            if (r.i(4) > 0 && r.i(5) > 0) list.add(new CostItem(3, r.i(4), r.i(5)));
            if (r.i(7) > 0 && r.i(8) > 0) list.add(new CostItem(3, r.i(7), r.i(8)));
            if (r.i(10) > 0 && r.i(11) > 0) list.add(new CostItem(3, r.i(10), r.i(11)));
            if (r.i(12) > 0 && r.i(13) > 0) list.add(new CostItem(r.i(12), 0, r.i(13)));
            if (!list.isEmpty()) {
                res.put(r.i(1) + "_" + r.i(2), Compat.copyList(list));
            }
        }
        return res;
    }

    private Map<Integer, NekoBasicCfg> loadNekoBasics() {
        Map<Integer, NekoBasicCfg> res = new LinkedHashMap<>();
        String types = "isissiiiiiiiisiissssssssssssssssssssssssiiiiiiiiiiiiissssssiiississsiss"; // 71 fields
        for (TableRow r : readTable("neko_basic_config.bytes", 1, types)) {
            int id = r.i(0);
            String nm = r.s(1);
            List<Integer> favs = new ArrayList<>(5);
            for (int c = 40; c <= 44; c++) {
                if (r.i(c) > 0) favs.add(r.i(c));
            }
            List<Integer> bornActions = parseIntList(r.s(58), ",");
            res.put(id, new NekoBasicCfg(id, nm, r.i(2), r.i(11), r.i(12), r.i(14), r.i(15),
                    r.i(45) != 0, r.i(51) != 0, Compat.copyList(favs), Compat.copyList(bornActions)));
            if (!nm.isEmpty()) {
                idToName.putIfAbsent(id, nm);
                nameToId.putIfAbsent(nm, id);
            }
        }
        return res;
    }

    private Map<String, NekoLevelCfg> loadNekoLevels() {
        Map<String, NekoLevelCfg> res = new LinkedHashMap<>();
        String types = "iiiiiisississsss"; // 16 fields
        for (TableRow r : readTable("NekoLevelConfig.bytes", 1, types)) {
            NekoLevelCfg cfg = new NekoLevelCfg(r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(7), r.i(10));
            res.put(cfg.nekoId() + "_" + cfg.level(), cfg);
        }
        return res;
    }

    private void loadFunctionRules(List<Integer> all, List<Integer> starter, List<FunctionUnlockRule> rules) {
        String types = "iis" + Compat.repeat("i", 11) + "s" + Compat.repeat("i", 10) + "s";
        for (TableRow r : readTable("NewFunctionConfig.bytes", 1, types)) {
            int id = r.i(0);
            all.add(id);
            int uType1 = r.i(5);
            int uVal1 = r.i(6);
            rules.add(new FunctionUnlockRule(id, uType1, uVal1));
            if (uType1 == 0 && r.i(8) == 0 && r.i(11) == 0) {
                starter.add(id);
            }
        }
    }

    private Map<Integer, EntrustQuestCfg> loadEntrustQuests() {
        Map<Integer, EntrustQuestCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("EntrustQuestConfig.bytes", 1, Compat.repeat("i", 21))) {
            List<Integer> subs = new ArrayList<>();
            for (int c = 16; c <= 19; c++) {
                if (r.i(c) > 0) subs.add(r.i(c));
            }
            res.put(r.i(0), new EntrustQuestCfg(r.i(0), r.i(2), Compat.copyList(subs),
                    r.i(6), r.i(7), r.i(8), r.i(9), r.i(10), r.i(11),
                    r.i(12), r.i(13), r.i(14), r.i(4), r.i(20)));
        }
        return res;
    }

    private Map<Integer, SubEntrustQuestCfg> loadSubEntrustQuests() {
        Map<Integer, SubEntrustQuestCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SubEntrustQuestConfig.bytes", 1, "issiiiisii")) {
            res.put(r.i(0), new SubEntrustQuestCfg(r.i(0), r.i(3), r.i(4), r.i(5), r.i(8)));
        }
        return res;
    }

    private Map<Integer, PveLevelCfg> loadPveLevels() {
        Map<Integer, PveLevelCfg> res = new LinkedHashMap<>();
        String types = "iiiiiisiiiissiiiiiiiiisiiisiiisiiiiiiiiiiiiiiiiiiiiiiiiisiisiisisiiii"; // 69 fields
        for (TableRow r : readTable("res_dance_pve_level_config.bytes", 1, types)) {
            List<CostItem> firsts = new ArrayList<>();
            addIfPositive(firsts, r.i(31), r.i(32), r.i(33));
            addIfPositive(firsts, r.i(34), r.i(35), r.i(36));
            addIfPositive(firsts, r.i(37), r.i(38), r.i(39));
            List<CostItem> hangs = new ArrayList<>();
            addIfPositive(hangs, r.i(40), r.i(41), r.i(42));
            addIfPositive(hangs, r.i(44), r.i(45), r.i(46));
            addIfPositive(hangs, r.i(48), r.i(49), r.i(50));
            List<PveConditionCfg> conds = Compat.listOf(
                    new PveConditionCfg(r.i(19), r.i(20), r.i(21)),
                    new PveConditionCfg(r.i(23), r.i(24), r.i(25)),
                    new PveConditionCfg(r.i(27), r.i(28), r.i(29))
            );
            int[] pTimes = new int[]{r.i(13), r.i(15), r.i(17)};
            int[] pScores = new int[]{r.i(14), r.i(16), r.i(18)};
            res.put(r.i(0), new PveLevelCfg(r.i(0), r.i(1), r.i(4), r.i(5), r.i(7), r.i(8),
                    pTimes, pScores, conds, Compat.copyList(firsts), Compat.copyList(hangs),
                    r.i(52), r.i(53), r.i(63), r.i(65), r.i(66), r.i(67), r.i(68)));
        }
        return res;
    }

    private Map<Integer, DarragePropCfg> loadDarrageProps() {
        Map<Integer, DarragePropCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("PropsDarrageConfig.bytes", 1, "iiiiiis")) {
            res.put(r.i(0), new DarragePropCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5)));
        }
        return res;
    }

    private Map<Integer, NekoActionAppearCfg> loadActionAppears() {
        Map<Integer, NekoActionAppearCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("nekoActionAppear.bytes", 1, "iiiiisiiiiiii")) {
            res.put(r.i(0), new NekoActionAppearCfg(r.i(0), r.i(1), r.i(2), r.i(3),
                    r.i(8), r.i(9), r.i(10), r.i(11), r.i(12)));
        }
        return res;
    }

    private void loadCommodities(Map<Integer, List<Integer>> byShop, Map<Integer, CommodityCfg> commMap) {
        for (TableRow r : readTable("CommodityConfig.bytes", 1, "iiiiiiiiiiiiissiiiiii")) {
            int id = r.i(0), shopId = r.i(1), propId = r.i(2);
            int sellNum = Math.max(1, r.i(3)), assetType = r.i(4), sellPrice = r.i(5);
            int vipCredits = Math.max(0, r.i(6)), actCredits = Math.max(0, r.i(7));
            int limitNum = r.i(8) > 0 ? r.i(9) : 0;
            int isDiscount = r.i(11), discountPrice = r.i(12);
            int nekoId = r.i(18), needFavor = r.i(19);
            commMap.put(id, new CommodityCfg(id, shopId, propId, sellNum, assetType, sellPrice,
                    vipCredits, actCredits, limitNum, isDiscount, discountPrice, nekoId, needFavor));
            byShop.computeIfAbsent(shopId, k -> new ArrayList<>()).add(id);
        }
    }

    private Map<Integer, DailyQuestCfg> loadDailyQuests() {
        Map<Integer, DailyQuestCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DailyQuestConfig.bytes", 1, "isssiiisiiiiiiiiiii")) {
            res.put(r.i(0), new DailyQuestCfg(r.i(0), r.i(4), r.i(5), r.i(6),
                    r.i(10), r.i(11), r.i(12), r.i(13), r.i(14), r.i(15)));
        }
        return res;
    }

    private Map<Integer, EmploySlotCfg> loadEmploySlots() {
        Map<Integer, EmploySlotCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("EmployConfig.bytes", 1, "iiiis")) {
            CostItem cost = (r.i(2) > 0 && r.i(3) > 0) ? new CostItem(r.i(2), 0, r.i(3)) : null;
            List<WeightedId> pool = parseWeightedIds(r.s(4));
            res.put(r.i(0), new EmploySlotCfg(r.i(0), r.i(1) != 0, cost, pool));
        }
        return res;
    }

    private Map<Integer, WorkCfg> loadWorkConfigs() {
        Map<Integer, WorkCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("WorkConfig.bytes", 1, "isiiiisisssiiiiiiiss")) {
            int[] gold = parseTwoInts(r.s(6), ",");
            int[] drop = parseThreeInts(r.s(8), ",");
            int dur = r.i(3);
            List<WorkAbilityEarnCfg> abEarns = parseWorkAbilityEarns(r.s(10));
            List<WorkDropItemCfg> dropItems = parseWorkDropItems(r.s(8));
            List<WorkFloatReqCfg> floatReqs = parseWorkFloatReqs(r.s(9));
            res.put(r.i(0), new WorkCfg(r.i(0), r.i(2), dur, r.i(4),
                    r.i(5), gold[0], Math.max(gold[0], gold[1]),
                    r.i(7), drop[0], drop[1], drop[2],
                    Compat.copyList(abEarns), r.i(11),
                    Compat.copyList(dropItems), Compat.copyList(floatReqs)));
        }
        return res;
    }

    private Map<Integer, Integer> loadFeedPropTimes() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        // FastHatchConfig 不提供 feed time，此处记录 FeedPropsConfig itemtypeid -> compprice / 时长则由 catBasicConfig.hatchtime 决定
        for (TableRow r : readTable("FeedPropsConfig.bytes", 1, "iiiiiii")) {
            int propId = r.i(1);
            if (propId > 0) res.put(propId, r.i(6));
        }
        return res;
    }

    private Map<Integer, SevenDayRewardCfg> loadSevenDayRewards() {
        Map<Integer, SevenDayRewardCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SevenDayReward.bytes", 1, "iiiisiiisiiisiiis")) {
            List<CostItem> list = new ArrayList<>();
            addIfPositive(list, r.i(1), r.i(2), r.i(3));
            addIfPositive(list, r.i(5), r.i(6), r.i(7));
            addIfPositive(list, r.i(9), r.i(10), r.i(11));
            addIfPositive(list, r.i(13), r.i(14), r.i(15));
            res.put(r.i(0), new SevenDayRewardCfg(r.i(0), Compat.copyList(list)));
        }
        return res;
    }

    private Map<Integer, DanceStudyTimeCfg> loadDanceStudyTimes() {
        Map<Integer, DanceStudyTimeCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DanceClassStudyTimeConfig.bytes", 1, "iiii")) {
            res.put(r.i(0), new DanceStudyTimeCfg(r.i(0), r.i(1), r.i(2), r.i(3)));
        }
        return res;
    }

    private List<DanceTeacherCfg> loadDanceTeachers() {
        List<DanceTeacherCfg> res = new ArrayList<>();
        for (TableRow r : readTable("DanceClassTeacherConfig.bytes", 1, "isiiiisssiiii")) {
            res.add(new DanceTeacherCfg(r.i(0), r.i(2), r.i(3), r.i(4), r.i(5),
                    parseWeightedIds(r.s(6)), parseWeightedIds(r.s(7)), parseWeightedIds(r.s(8)),
                    r.i(9), r.i(10)));
        }
        return res;
    }

    private Map<Integer, DanceCourseCfg> loadDanceCourses(String fileName, boolean isAct) {
        Map<Integer, DanceCourseCfg> res = new LinkedHashMap<>();
        String types = isAct ? "issiiiiissiif" : "issiiiiiisffffiif";
        for (TableRow r : readTable(fileName, 1, types)) {
            int id = r.i(0);
            if (isAct) {
                res.put(id, new DanceCourseCfg(id, true, r.i(3), r.i(3), r.i(4), r.i(5), r.i(6), r.i(7),
                        parseWeightedIds(r.s(8)), parseWeightedIds(r.s(9)), r.i(10),
                        0f, 0f, 0f, 0f, 1, r.i(11), r.f(12)));
            } else {
                res.put(id, new DanceCourseCfg(id, false, r.i(3), r.i(4), r.i(5), r.i(6), r.i(7), r.i(8),
                        parseWeightedIds(r.s(9)), Compat.listOf(), 0,
                        r.f(10), r.f(11), r.f(12), r.f(13), r.i(14), r.i(15), r.f(16)));
            }
        }
        return res;
    }

    private Map<Integer, DanceSeatCfg> loadDanceSeats() {
        Map<Integer, DanceSeatCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DanceClassSeatConfig.bytes", 1, "iiii")) {
            res.put(r.i(0), new DanceSeatCfg(r.i(0), r.i(1), r.i(2), r.i(3)));
        }
        return res;
    }

    private Map<Integer, CostItem> loadDanceRefreshCosts() {
        Map<Integer, CostItem> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DanceClassRefreshConfig.bytes", 1, "iii")) {
            res.put(r.i(0), new CostItem(r.i(1), 0, r.i(2)));
        }
        return res;
    }

    private Map<Integer, Integer> loadDanceSegmentCoins() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DanceSegmentConfig.bytes", 1, "iiiiiiiissiiiiiiiiiiiiss")) {
            int coins = r.i(12); // col 12 = rewardnum1 (coins)
            if (coins > 0) res.putIfAbsent(r.i(1), coins);
        }
        return res;
    }

    private Map<Integer, GashaponMachineCfg> loadGashaponMachines() {
        Map<Integer, GashaponMachineCfg> res = new LinkedHashMap<>();
        String types = "iisiiiiiiiisssissssiiiiiisiiiiiiiisiissssssssssss"; // 49 fields
        for (TableRow r : readTable("GashaponMachinesConfig.bytes", 1, types)) {
            res.put(r.i(0), new GashaponMachineCfg(
                    r.i(0), r.i(7), r.i(3), r.i(4), r.i(5),
                    r.i(20), Math.max(1, r.i(21)), r.i(22), r.i(23), r.i(24),
                    r.i(29), Math.max(10, r.i(30)), r.i(31), r.i(32), r.i(33)));
        }
        return res;
    }

    private void loadGashaponLevelUps(Map<String, GashaponLevelCfg> byKey, Map<Integer, List<GashaponLevelCfg>> byPool) {
        String types = "iiiissiiiiiiiiiiiisiissssssssi"; // 30 fields
        for (TableRow r : readTable("GashaponLevelUpConfig.bytes", 1, types)) {
            GashaponLevelCfg cfg = new GashaponLevelCfg(r.i(0), r.i(1), r.i(2),
                    r.i(10), r.i(11), r.i(12), r.i(15), r.i(16));
            byKey.put(cfg.awardPoolId() + "_" + cfg.awardPoolLevel(), cfg);
            byPool.computeIfAbsent(cfg.awardPoolId(), k -> new ArrayList<>()).add(cfg);
        }
    }

    private Map<Integer, HatchLotteryCfg> loadHatchLotteries() {
        Map<Integer, HatchLotteryCfg> res = new LinkedHashMap<>();
        String types = "iiiiiiiiiiiiiiiiiissiiiiisssssssssss"; // 36 fields
        for (TableRow r : readTable("HatchLotteryConfig.bytes", 1, types)) {
            res.put(r.i(0), new HatchLotteryCfg(
                    r.i(0), r.i(2), r.i(3), r.i(4), r.i(5),
                    r.i(6), r.i(7), r.i(8), r.i(9),
                    r.i(20), r.i(21), r.i(22), Math.max(1, r.i(23)), Math.max(1, r.i(24))));
        }
        return res;
    }

    private void loadCatBasics(Map<Integer, CatBasicCfg> byId, Map<Integer, CatBasicCfg> byProp) {
        for (TableRow r : readTable("catBasicConfig.bytes", 1, "isssssisiiiiiiiiiiiiii")) {
            List<CostItem> foods = new ArrayList<>();
            for (int f = 0; f < 4; f++) {
                int fid = r.i(10 + f * 2);
                int fcnt = r.i(11 + f * 2);
                if (fid > 0 && fcnt > 0) foods.add(new CostItem(3, fid, fcnt));
            }
            int jpId = 0;
            try { if (!r.s(3).isEmpty()) jpId = Integer.parseInt(r.s(3).trim()); } catch (NumberFormatException ignored) {}
            CatBasicCfg cfg = new CatBasicCfg(r.i(0), jpId, r.i(9),
                    r.i(8), Compat.copyList(foods), r.i(21));
            byId.put(cfg.id(), cfg);
            if (cfg.propId() > 0) byProp.put(cfg.propId(), cfg);
        }
    }

    private Map<Integer, List<JackpotEntry>> loadJackpots() {
        Map<Integer, List<JackpotEntry>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("jackpotConfig.bytes", 1, "iisiiiiiiissiii")) {
            JackpotEntry e = new JackpotEntry(r.i(0), r.i(1), r.i(3), r.i(4), r.i(5), r.i(6),
                    r.s(10), r.s(11), r.i(12), r.i(13), r.i(14));
            res.computeIfAbsent(e.jackpotId(), k -> new ArrayList<>()).add(e);
        }
        return res;
    }

    private List<FastHatchCfg> loadFastHatchCosts() {
        List<FastHatchCfg> res = new ArrayList<>();
        for (TableRow r : readTable("FastHatchConfig.bytes", 1, "iiiii")) {
            res.add(new FastHatchCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4)));
        }
        return res;
    }

    private void loadTreasures(Map<Integer, List<CostItem>> activeOut, Map<Integer, CostItem> transOut) {
        for (TableRow r : readTable("TreasureConfig.bytes", 1, "iiiiiiiii")) {
            int propId = r.i(0);
            List<CostItem> active = new ArrayList<>();
            // 激活消耗只读 activeproptype/activepropparam/activepropcount (cols 3..5)
            addIfPositive(active, r.i(3), r.i(4), r.i(5));
            activeOut.put(propId, Compat.copyList(active));
            if (r.i(6) > 0 && r.i(7) > 0) {
                transOut.put(propId, new CostItem(3, r.i(6), r.i(7)));
            }
        }
    }

    private void loadTreasureUpdates(Map<String, List<CostItem>> costsOut, Map<String, List<Integer>> effectsOut) {
        for (TableRow r : readTable("TreasureUpdateConfig.bytes", 1, "iiiiiiiiiiiiiiiiiisss")) {
            String key = r.i(1) + "_" + r.i(2);
            List<CostItem> list = new ArrayList<>();
            addIfPositive(list, r.i(3), r.i(4), r.i(5));
            addIfPositive(list, r.i(6), r.i(7), r.i(8));
            addIfPositive(list, r.i(9), r.i(10), r.i(11));
            addIfPositive(list, r.i(12), r.i(13), r.i(14));
            costsOut.put(key, Compat.copyList(list));
            List<Integer> effs = new ArrayList<>();
            for (int col = 15; col <= 17; col++) {
                if (r.i(col) > 0) effs.add(r.i(col));
            }
            effectsOut.put(key, Compat.copyList(effs));
        }
    }

    private void loadFetters(Map<Integer, Integer> nekoMapOut, Map<Integer, Integer> levelTypeOut, Map<Integer, CostItem> transOut) {
        for (TableRow r : readTable("FetterConfig.bytes", 1, "isssissiii")) {
            int id = r.i(0);
            nekoMapOut.put(id, r.i(4));
            levelTypeOut.put(id, r.i(7));
            if (!r.s(1).isEmpty()) {
                idToName.putIfAbsent(id, r.s(1));
                nameToId.putIfAbsent(r.s(1), id);
            }
            if (r.i(8) > 0 && r.i(9) > 0) {
                transOut.put(id, new CostItem(3, r.i(8), r.i(9)));
            }
        }
    }

    private Map<String, List<CostItem>> loadFetterLevelCosts() {
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("FetterLevelConfig.bytes", 1, Compat.repeat("i", 33))) {
            List<CostItem> list = new ArrayList<>();
            addIfPositive(list, r.i(4), r.i(5), r.i(6));
            if (r.i(7) > 0 && r.i(8) > 0) list.add(new CostItem(r.i(7), 0, r.i(8)));
            res.put(r.i(1) + "_" + r.i(2), Compat.copyList(list));
        }
        return res;
    }

    private void loadFetterStars(Map<String, List<CostItem>> costsOut, Map<String, List<Integer>> effectsOut) {
        for (TableRow r : readTable("FetterStarConfig.bytes", 1, "iiiisisisiiiiiiii")) {
            String key = r.i(1) + "_" + r.i(2);
            List<CostItem> list = new ArrayList<>();
            addIfPositive(list, r.i(9), r.i(10), r.i(11));
            addIfPositive(list, r.i(12), r.i(13), r.i(14));
            if (r.i(15) > 0 && r.i(16) > 0) list.add(new CostItem(r.i(15), 0, r.i(16)));
            costsOut.put(key, Compat.copyList(list));
            List<Integer> effs = new ArrayList<>(3);
            for (int col : new int[]{3, 5, 7}) {
                if (r.i(col) > 0) effs.add(r.i(col));
            }
            effectsOut.put(key, Compat.copyList(effs));
        }
    }

    private Map<Integer, FetterTransferCfg> loadFetterTransfers() {
        Map<Integer, FetterTransferCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("FetterTransferConfig.bytes", 1, "iiiii")) {
            FetterTransferCfg cfg = new FetterTransferCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4));
            res.put(cfg.propId(), cfg);
        }
        return res;
    }

    private Map<Integer, List<CostItem>> loadBuildUnlockCosts() {
        Map<Integer, List<CostItem>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("BuildConfig.bytes", 1, "issss" + Compat.repeat("i", 20))) {
            int id = r.i(0);
            if (!r.s(1).isEmpty()) {
                idToName.putIfAbsent(id, r.s(1));
                nameToId.putIfAbsent(r.s(1), id);
            }
            List<CostItem> list = new ArrayList<>();
            addIfPositive(list, r.i(16), r.i(17), r.i(18));
            addIfPositive(list, r.i(19), r.i(20), r.i(21));
            addIfPositive(list, r.i(22), r.i(23), r.i(24));
            res.put(id, Compat.copyList(list));
        }
        return res;
    }

    private Map<Integer, List<CostItem>> loadBuildScienceCosts() {
        Map<Integer, List<CostItem>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("BuildScience.bytes", 1, "iiiisiiiiiisssiiiiiiiii")) {
            List<CostItem> list = new ArrayList<>();
            addIfPositive(list, r.i(14), r.i(15), r.i(16));
            addIfPositive(list, r.i(17), r.i(18), r.i(19));
            addIfPositive(list, r.i(20), r.i(21), r.i(22));
            res.put(r.i(0), Compat.copyList(list));
        }
        return res;
    }

    private Map<Integer, ShopEventOptionCfg> loadShopEventOptions() {
        Map<Integer, ShopEventOptionCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("ShopEventOption.bytes", 1, "iiiiiisss")) {
            res.put(r.i(0), new ShopEventOptionCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5)));
        }
        return res;
    }

    private Map<Integer, ColorEggCfg> loadColorEggs(String fileName, String colTypes) {
        Map<Integer, ColorEggCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable(fileName, 1, colTypes)) {
            res.put(r.i(0), new ColorEggCfg(r.i(0), r.i(3), r.i(4), r.i(6), r.i(7), r.i(8), r.i(9)));
        }
        return res;
    }

    private Map<Integer, SpecialEventCfg> loadSpecialEvents() {
        Map<Integer, SpecialEventCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SpecialEventConfig.bytes", 1, "iiiiiis")) {
            res.put(r.i(0), new SpecialEventCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5)));
        }
        return res;
    }

    private Map<Integer, List<SpecialEventRewardCfg>> loadSpecialEventRewards() {
        Map<Integer, List<SpecialEventRewardCfg>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SpecialEventReward.bytes", 1, "iiiisi")) {
            SpecialEventRewardCfg cfg = new SpecialEventRewardCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(5));
            res.computeIfAbsent(cfg.eventId(), k -> new ArrayList<>()).add(cfg);
        }
        return res;
    }

    private Map<Integer, Integer> loadTravelBaseRevenue() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelRevenueConfig.bytes", 1, "iifiiifiiifiiifii" + "fifffifff")) {
            int fav = r.i(0);
            int base = r.i(4);
            if (base > 0) res.put(fav, base);
        }
        return res;
    }

    private Map<Integer, List<DropPkgEntry>> loadDropPackages() {
        Map<Integer, List<DropPkgEntry>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DropPackageConfig.bytes", 1, "iisiiii")) {
            int pkgId = r.i(1);
            int genId = r.i(3);
            if (pkgId > 0 && genId > 0) {
                res.computeIfAbsent(pkgId, k -> new ArrayList<>())
                        .add(new DropPkgEntry(genId, r.i(4), r.i(5), r.i(6)));
            }
        }
        return res;
    }

    private Map<Integer, List<PropGenEntry>> loadPropGenGroups() {
        Map<Integer, List<PropGenEntry>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("PropsPackageGen.bytes", 1, "iisiiiiis")) {
            int gid = r.i(1);
            int rt = r.i(3);
            if (gid > 0 && rt > 0) {
                res.computeIfAbsent(gid, k -> new ArrayList<>())
                        .add(new PropGenEntry(rt, r.i(4), r.i(5), r.i(6), r.i(7)));
            }
        }
        return res;
    }

    private Map<String, TravelRouteUnlockCfg> loadTravelRouteUnlocks() {
        Map<String, TravelRouteUnlockCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelRouteUnlockConfig.bytes", 1, "iiiisiiisiiiiiiiisi")) {
            TravelRouteUnlockCfg cfg = new TravelRouteUnlockCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(9), r.i(16), r.i(18));
            res.put(cfg.groupId() + "_" + cfg.stage(), cfg);
        }
        return res;
    }

    private Map<Integer, TravelRouteGiftCfg> loadTravelRouteGifts() {
        Map<Integer, TravelRouteGiftCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelRouteGiftConfig.bytes", 1, "iiiiiiiis")) {
            TravelRouteGiftCfg cfg = new TravelRouteGiftCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6), r.i(7));
            res.put(cfg.id(), cfg);
        }
        return res;
    }

    private Map<Integer, CostItem> loadTravelGiftSpeedPrices() {
        Map<Integer, CostItem> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelGiftSpeedTimes.bytes", 1, "iii")) {
            res.put(r.i(0), new CostItem(r.i(1), 0, r.i(2)));
        }
        return res;
    }

    /** Resolves floor-matched TravelGiftSpeedTimes cost for 1-based daily usage count. */
    public CostItem resolveTravelGiftSpeedCost(int nextUseIndex) {
        CostItem chosen = null;
        for (Map.Entry<Integer, CostItem> e : travelGiftSpeedPrices.entrySet()) {
            if (chosen == null || e.getKey() <= nextUseIndex) {
                chosen = e.getValue();
            }
        }
        if (chosen != null) return chosen;
        return new CostItem(2, 0, commonInt("TRAVEL_GIFT_SPEEDUP_COST", 50));
    }

    /** Resolves gold reward per 30-min interval for a travel route group & bronze medal count (medaltype=1). */
    public int resolveTravelRouteGiftGoldPerTick(int groupId, int medalCount) {
        return resolveTravelRouteGiftGoldPerTick(groupId, medalCount, 0);
    }

    /** Resolves gold reward per 30-min interval for a travel route group with TET_EXTRA_CUP(76) level boost. */
    public int resolveTravelRouteGiftGoldPerTick(int groupId, int medalCount, int extraLv) {
        int baseLv = 0;
        int maxLv = 0;
        Map<Integer, Integer> goldByLevel = new LinkedHashMap<>();
        for (TravelRouteGiftCfg g : travelRouteGifts.values()) {
            if (g.groupId() == groupId && g.medalType() == 1) {
                goldByLevel.put(g.level(), g.goldReward());
                if (g.level() > maxLv) maxLv = g.level();
                if (medalCount >= g.medalCount() && g.level() > baseLv) {
                    baseLv = g.level();
                }
            }
        }
        if (baseLv <= 0) return 0;
        int targetLv = Math.min(maxLv, baseLv + Math.max(0, extraLv));
        return goldByLevel.getOrDefault(targetLv, goldByLevel.getOrDefault(baseLv, 0));
    }

    /** Resolves dropId reward tier for medaltype=2/3 at the current medal count, if any. */
    public int resolveTravelRouteGiftDropId(int groupId, int medalType, int medalCount) {
        return resolveTravelRouteGiftDropId(groupId, medalType, medalCount, 0);
    }

    /** Resolves dropId reward tier for medaltype=2/3 with TET_EXTRA_CUP(76) level boost. */
    public int resolveTravelRouteGiftDropId(int groupId, int medalType, int medalCount, int extraLv) {
        int baseLv = 0;
        int maxLv = 0;
        Map<Integer, Integer> dropByLevel = new LinkedHashMap<>();
        for (TravelRouteGiftCfg g : travelRouteGifts.values()) {
            if (g.groupId() == groupId && g.medalType() == medalType) {
                if (g.dropId() > 0) dropByLevel.put(g.level(), g.dropId());
                if (g.level() > maxLv) maxLv = g.level();
                if (medalCount >= g.medalCount() && g.dropId() > 0 && g.level() > baseLv) {
                    baseLv = g.level();
                }
            }
        }
        if (baseLv <= 0) return 0;
        int targetLv = Math.min(maxLv, baseLv + Math.max(0, extraLv));
        return dropByLevel.getOrDefault(targetLv, dropByLevel.getOrDefault(baseLv, 0));
    }

    private Map<Integer, TravelTutorialRewardCfg> loadTravelTutorialRewards() {
        Map<Integer, TravelTutorialRewardCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelTutorialRewardsConfig.bytes", 1, Compat.repeat("i", 26))) {
            List<CostItem> props = new ArrayList<>();
            for (int k = 0; k < 4; k++) {
                int pid = r.i(9 + k * 2), cnt = r.i(10 + k * 2);
                if (pid > 0 && cnt > 0) props.add(new CostItem(3, pid, cnt));
            }
            List<Integer> specs = new ArrayList<>();
            for (int k = 17; k <= 21; k++) {
                if (r.i(k) > 0) specs.add(r.i(k));
            }
            res.put(r.i(0), new TravelTutorialRewardCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4),
                    r.i(5), r.i(6), r.i(7), r.i(8), Compat.copyList(props), Compat.copyList(specs),
                    r.i(22), r.i(23), r.i(24), r.i(25)));
        }
        return res;
    }

    private void loadPhotoGroups(Map<Integer, PhotoGroupCfg> byPhotoId, Map<Integer, List<PhotoGroupCfg>> byGroup) {
        for (TableRow r : readTable("PhotoGroupConfig.bytes", 1, "iiiiiiiisssssssiisssssii")) {
            PhotoGroupCfg cfg = new PhotoGroupCfg(r.i(1), r.i(2), r.i(3), r.i(4), r.i(5),
                    r.i(6), r.i(7), r.s(8), r.i(15), r.i(16), r.i(22), r.i(23));
            if (cfg.photoId() > 0) {
                byPhotoId.putIfAbsent(cfg.photoId(), cfg);
                byGroup.computeIfAbsent(cfg.groupId(), k -> new ArrayList<>()).add(cfg);
            }
        }
    }

    private Map<Integer, TravelRouteGroupCfg> loadTravelRouteGroups() {
        Map<Integer, TravelRouteGroupCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelRouteGroupConfig.bytes", 1, "isiisi")) {
            res.put(r.i(0), new TravelRouteGroupCfg(r.i(0), r.i(2), r.i(3), r.s(4), r.i(5)));
        }
        return res;
    }

    private Map<Integer, List<TravelRouteNodeCfg>> loadTravelRouteNodesByGroup() {
        Map<Integer, List<TravelRouteNodeCfg>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelRouteConfig.bytes", 1, "iiiiiiiffsififififififsi")) {
            TravelRouteNodeCfg node = new TravelRouteNodeCfg(
                    r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6),
                    r.f(8), r.s(9), r.i(10), r.f(11), r.i(12), r.f(13),
                    r.i(14), r.f(15), r.i(16), r.f(17), r.i(18), r.f(19), r.i(20), r.f(21));
            res.computeIfAbsent(node.groupId(), k -> new ArrayList<>()).add(node);
        }
        return res;
    }

    private List<RefineProduceCfg> loadRefineProduces() {
        List<RefineProduceCfg> res = new ArrayList<>();
        for (TableRow r : readTable("RefineProduceConfig.bytes", 1, "iiiiss")) {
            res.add(new RefineProduceCfg(r.i(0), r.i(1), r.i(2), r.i(3)));
        }
        res.sort(Comparator.comparingInt(RefineProduceCfg::minVal));
        return res;
    }

    private Map<Integer, GardenBlockCfg> loadGardenBlocks() {
        Map<Integer, GardenBlockCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SecretGardenConfig.bytes", 1, "isiiiiiiii")) {
            int id = r.i(0);
            int hours = r.i(2);
            int cdSec = hours > 0 ? hours * 3600 : commonInt("GARDEN_NEKO_WORK_TIME", 3600);
            res.put(id, new GardenBlockCfg(id, cdSec, r.i(3), r.i(4), r.i(5),
                    r.i(6), r.i(7), r.i(8), r.i(9)));
        }
        return res;
    }

    private Map<Integer, FoodProduceCfg> loadFoodProduces() {
        Map<Integer, FoodProduceCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("FoodWorkShopProduce.bytes", 1, "iisisi" + Compat.repeat("i", 14))) {
            List<CostItem> costs = new ArrayList<>();
            for (int k = 0; k < 4; k++) {
                int c = 5 + k * 3;
                addIfPositive(costs, r.i(c), r.i(c + 1), r.i(c + 2));
            }
            int dur = r.i(18) > 0 ? r.i(18) : commonInt("COOKHOUSE_NEKO_WORK_TIME", 3600);
            res.put(r.i(0), new FoodProduceCfg(r.i(0), r.i(1), Math.max(1, r.i(3)),
                    Compat.copyList(costs), Math.max(0, r.i(17)), dur, r.i(19)));
        }
        return res;
    }

    private Map<Integer, List<Integer>> loadFoodWorkshopSlotsById(Map<Integer, Integer> wbSlotGrp) {
        Map<Integer, List<Integer>> byGrp = new LinkedHashMap<>();
        for (TableRow r : readTable("FoodWorkShopSlot.bytes", 1, "iis")) {
            if (r.i(0) > 0 && r.i(1) > 0) {
                byGrp.computeIfAbsent(r.i(1), k -> new ArrayList<>()).add(r.i(0));
            }
        }
        Map<Integer, List<Integer>> res = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> e : wbSlotGrp.entrySet()) {
            List<Integer> slots = byGrp.getOrDefault(e.getValue(), Compat.listOf());
            res.put(e.getKey(), Compat.copyList(slots));
        }
        return res;
    }

    private Map<Integer, List<FoodUpgradeCfg>> loadFoodUpgradesByGroup() {
        Map<Integer, List<FoodUpgradeCfg>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("FoodWorkShopUpgrade.bytes", 1, "iiii")) {
            if (r.i(1) > 0 && r.i(2) > 0) {
                res.computeIfAbsent(r.i(1), k -> new ArrayList<>())
                        .add(new FoodUpgradeCfg(r.i(0), r.i(1), r.i(2), Math.max(0, r.i(3))));
            }
        }
        for (List<FoodUpgradeCfg> list : res.values()) {
            list.sort(Comparator.comparingInt(FoodUpgradeCfg::level));
        }
        res.replaceAll((k, v) -> Compat.copyList(v));
        return res;
    }

    public int resolveFoodWorkshopSlotId(int wbId, int rawSlotId) {
        List<Integer> slots = foodWorkshopSlotsById.get(wbId);
        if (slots == null || slots.isEmpty()) return rawSlotId;
        if (slots.contains(rawSlotId)) return rawSlotId;
        if (rawSlotId >= 1 && rawSlotId <= slots.size()) return slots.get(rawSlotId - 1);
        return 0;
    }

    public int resolveFoodWorkshopLevel(int wbId, long exp) {
        int ugId = foodWorkshopUpgradeGroupById.getOrDefault(wbId, wbId);
        List<FoodUpgradeCfg> upgrades = foodUpgradesByGroup.getOrDefault(ugId, Compat.listOf());
        int lv = 1;
        for (FoodUpgradeCfg u : upgrades) {
            if (exp >= u.exp() && u.level() > lv) {
                lv = u.level();
            }
        }
        return lv;
    }

    private Map<Integer, EventRewardCfg> loadEventRewards() {
        Map<Integer, EventRewardCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("EventAllocationConfig.bytes", 1, "iiiss" + Compat.repeat("i", 28))) {
            CostItem rw1 = optCost(r.i(9), r.i(10), r.i(11));
            CostItem br1 = optCost(r.i(12), r.i(13), r.i(14));
            CostItem rw2 = optCost(r.i(15), r.i(16), r.i(17));
            CostItem br2 = optCost(r.i(18), r.i(19), r.i(20));
            CostItem rw3 = optCost(r.i(21), r.i(22), r.i(23));
            CostItem br3 = optCost(r.i(24), r.i(25), r.i(26));
            res.put(r.i(0), new EventRewardCfg(r.i(0), r.i(1), rw1, rw2, rw3, br1, br2, br3));
        }
        return res;
    }

    private Map<Integer, EventContentCfg> loadEventContents() {
        Map<Integer, EventContentCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("EventContentConfig.bytes", 1, "isssiiiiisiiiiisiiiii")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new EventContentCfg(r.i(0),
                        r.i(4), r.i(5), r.i(6),
                        r.i(10), r.i(11), r.i(12),
                        r.i(16), r.i(17), r.i(18)));
            }
        }
        return res;
    }

    private void loadAlchemyRecipes(Map<Integer, AlchemyRecipeCfg> byId, Map<Integer, AlchemyRecipeCfg> byFormulaId) {
        for (TableRow r : readTable("AlchemyConfig.bytes", 1, "iisiss" + Compat.repeat("i", 22))) {
            List<CostItem> mats = new ArrayList<>();
            for (int k = 0; k < 5; k++) {
                int c = 11 + k * 3;
                if (r.i(c + 1) > 0 && r.i(c + 2) > 0) {
                    mats.add(new CostItem(3, r.i(c + 1), r.i(c + 2)));
                }
            }
            AlchemyRecipeCfg cfg = new AlchemyRecipeCfg(r.i(0), r.i(1), r.i(3), r.i(6), r.i(7),
                    r.i(8), r.i(9), Compat.copyList(mats), r.i(26), r.i(27));
            byId.put(cfg.id(), cfg);
            if (cfg.formulaId() > 0) byFormulaId.put(cfg.formulaId(), cfg);
        }
    }

    private Map<Integer, CreditRewardCfg> loadCreditRewards() {
        Map<Integer, CreditRewardCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("CreditReward.bytes", 1, "iiiiis")) {
            res.put(r.i(0), new CreditRewardCfg(r.i(0), r.i(1), r.i(2), r.i(3), Math.max(1, r.i(4))));
        }
        return res;
    }

    private Map<String, List<CostItem>> loadFormQualityCosts() {
        Map<String, List<CostItem>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("NekoFormQualityConfig.bytes", 1, "iisisiiii")) {
            List<CostItem> list = new ArrayList<>();
            if (r.i(5) > 0 && r.i(6) > 0) list.add(new CostItem(3, r.i(5), r.i(6)));
            if (r.i(7) > 0 && r.i(8) > 0) list.add(new CostItem(r.i(7), 0, r.i(8)));
            res.put(r.i(1) + "_" + r.i(3), Compat.copyList(list));
        }
        return res;
    }

    private Map<Integer, CatGodRewardCfg> loadCatGodRewards() {
        Map<Integer, CatGodRewardCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("CatGodRewardconfig.bytes", 1, Compat.repeat("i", 11))) {
            List<CostItem> list = new ArrayList<>();
            addIfPositive(list, r.i(2), r.i(3), r.i(4));
            addIfPositive(list, r.i(5), r.i(6), r.i(7));
            addIfPositive(list, r.i(8), r.i(9), r.i(10));
            res.put(r.i(0), new CatGodRewardCfg(r.i(0), r.i(1), Compat.copyList(list)));
        }
        return res;
    }

    private Map<Integer, AssetsConvertCfg> loadAssetsConvert() {
        Map<Integer, AssetsConvertCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("AssetsConvert.bytes", 1, "iiii")) {
            res.put(r.i(0), new AssetsConvertCfg(r.i(0), Math.max(1, r.i(1)), r.i(2), Math.max(1, r.i(3))));
        }
        return res;
    }

    private Map<Integer, CommFashionPieceCfg> loadCommFashionPieces() {
        Map<Integer, CommFashionPieceCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("CommFashionPieceConfig.bytes", 1, "isiiiii")) {
            CommFashionPieceCfg cfg = new CommFashionPieceCfg(r.i(0), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6));
            res.put(cfg.propId(), cfg);
        }
        return res;
    }

    private void loadNekoFashionStarRewards(Map<String, NekoFashionStarRewardCfg> out) {
        for (TableRow r : readTable("NekoFashionStarRewardConfig.bytes", 1, "iiiiiiii")) {
            NekoFashionStarRewardCfg cfg = new NekoFashionStarRewardCfg(
                    r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6), r.i(7));
            out.put(cfg.nekoId() + "_" + cfg.level(), cfg);
        }
    }

    private Map<Integer, FashionHandbookCfg> loadFashionHandbooks() {
        Map<Integer, FashionHandbookCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("FashionHandbookConfig.bytes", 1, "iiiiiii")) {
            FashionHandbookCfg cfg = new FashionHandbookCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6));
            res.put(cfg.id(), cfg);
        }
        return res;
    }

    private List<SpecGroupCfg> loadSpecGroups() {
        List<SpecGroupCfg> res = new ArrayList<>();
        for (TableRow r : readTable("SpecGroupConfig.bytes", 1, "iisiiiiiiiis")) {
            List<Integer> sids = new ArrayList<>(5);
            for (int c = 3; c <= 7; c++) {
                if (r.i(c) > 0) sids.add(r.i(c));
            }
            res.add(new SpecGroupCfg(r.i(0), r.i(1), Compat.copyList(sids), r.i(8), r.i(9), r.i(10)));
        }
        return res;
    }

    private Map<Integer, List<SpecJackpotWeightCfg>> loadSpecJackpots() {
        Map<Integer, List<SpecJackpotWeightCfg>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SpecJackpotWeightConfig.bytes", 1, "iiiiiss")) {
            SpecJackpotWeightCfg cfg = new SpecJackpotWeightCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4));
            res.computeIfAbsent(cfg.jackpotId(), k -> new ArrayList<>()).add(cfg);
        }
        return res;
    }

    private List<SpecJackpotWeightCfg> loadChipWorshipAwards() {
        List<SpecJackpotWeightCfg> res = new ArrayList<>();
        for (TableRow r : readTable("ChipWorshipAwardWeightConfig.bytes", 1, "iiiiss")) {
            res.add(new SpecJackpotWeightCfg(r.i(0), r.i(1), 0, r.i(2), r.i(3)));
        }
        return res;
    }

    // ==================== 字符串解析小工具 ====================

    private static void addIfPositive(List<CostItem> out, int rt, int rp, int rc) {
        if (rt > 0 && rc > 0) out.add(new CostItem(rt, rp, rc));
    }

    private static CostItem optCost(int rt, int rp, int rc) {
        return (rt > 0 && rc > 0) ? new CostItem(rt, rp, rc) : null;
    }

    private static List<Integer> parseIntList(String str, String regexSep) {
        if (str == null || str.isEmpty()) return Compat.listOf();
        List<Integer> list = new ArrayList<>();
        for (String part : str.split(regexSep)) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            try { list.add(Integer.parseInt(t)); } catch (NumberFormatException ignored) {}
        }
        return list;
    }

    private static List<WeightedId> parseWeightedIds(String str) {
        if (str == null || str.isEmpty()) return Compat.listOf();
        List<WeightedId> list = new ArrayList<>();
        for (String seg : str.split(";")) {
            String t = seg.trim();
            if (t.isEmpty()) continue;
            String[] p = t.split(",");
            try {
                int id = Integer.parseInt(p[0].trim());
                int w = p.length > 1 ? Integer.parseInt(p[1].trim()) : 1;
                if (id > 0 && w > 0) list.add(new WeightedId(id, w));
            } catch (NumberFormatException ignored) {}
        }
        return list;
    }

    private static int[] parseTwoInts(String str, String sep) {
        int[] res = new int[2];
        if (str == null || str.isEmpty()) return res;
        String[] p = str.split(sep);
        try {
            if (p.length >= 1 && !Compat.isBlank(p[0])) res[0] = Integer.parseInt(p[0].trim());
            if (p.length >= 2 && !Compat.isBlank(p[1])) res[1] = Integer.parseInt(p[1].trim());
        } catch (NumberFormatException ignored) {}
        return res;
    }

    private static int[] parseThreeInts(String str, String sep) {
        int[] res = new int[3];
        if (str == null || str.isEmpty()) return res;
        String[] p = str.split(sep);
        try {
            if (p.length >= 1 && !Compat.isBlank(p[0])) res[0] = Integer.parseInt(p[0].trim());
            if (p.length >= 2 && !Compat.isBlank(p[1])) res[1] = Integer.parseInt(p[1].trim());
            if (p.length >= 3 && !Compat.isBlank(p[2])) res[2] = Integer.parseInt(p[2].trim());
        } catch (NumberFormatException ignored) {}
        return res;
    }

    // ==================== 补全的原表加载实现 ====================

    public int[] nekoInitialAbilities(int nekoId, boolean fullTest) {
        NekoGameAttrCfg gattr = nekoGameAttrs.get((fullTest ? "1_" : "0_") + nekoId);
        if (gattr == null) return new int[]{20, 20, 20, 20};
        return new int[]{gattr.strength(), gattr.rhythm(), gattr.performance(), gattr.harmony()};
    }

    public int[] nekoInitialTags(int nekoId, boolean fullTest) {
        NekoGameAttrCfg gattr = nekoGameAttrs.get((fullTest ? "1_" : "0_") + nekoId);
        if (gattr != null && gattr.tags() != null && gattr.tags().length == 12) {
            return gattr.tags().clone();
        }
        int defVal = fullTest ? 150 : 10;
        int[] out = new int[12];
        Arrays.fill(out, defVal);
        return out;
    }

    public NekoFormCfg primaryFormOf(int nekoId) {
        List<NekoFormCfg> forms = nekoFormsByNeko.getOrDefault(nekoId, Compat.listOf());
        for (NekoFormCfg fc : forms) {
            if (fc.formId() == 1 && fc.exFormId() == 0) return fc;
        }
        return forms.isEmpty() ? null : forms.get(0);
    }

    public List<Integer> defaultWearFashionIds(int nekoId) {
        LinkedHashSet<Integer> ids = new LinkedHashSet<>();
        NekoFormCfg fc = primaryFormOf(nekoId);
        if (fc != null) {
            if (fc.fashionId() > 0) ids.add(fc.fashionId());
            for (int pid : fc.fashionPartIds()) {
                if (pid > 0) ids.add(pid);
            }
        }
        if (ids.isEmpty()) {
            List<Integer> allF = nekoFashions.getOrDefault(nekoId, Compat.listOf());
            if (!allF.isEmpty() && allF.get(0) > 0) ids.add(allF.get(0));
        }
        return Compat.copyList(ids);
    }

    public int strengthAddPercentForExp(int totalStrength) {
        int bestLv = 1;
        for (NekoBaseAttrCfg cfg : nekoBaseAttrs.values()) {
            if (cfg.attrType() == 1 && totalStrength >= cfg.attrValue() && cfg.attrLevel() > bestLv) {
                bestLv = cfg.attrLevel();
            }
        }
        return nekoStrengthPercents.getOrDefault(bestLv, 0);
    }

    private Map<Integer, DanceStageCfg> loadDanceStages() {
        Map<Integer, DanceStageCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("res_dance_stage_config.bytes", 1, "isiissssissssii")) {
            res.put(r.i(0), new DanceStageCfg(r.i(0), parseFirstInt(r.s(9)), parseFirstInt(r.s(10))));
        }
        return res;
    }

    private static int parseFirstInt(String s) {
        if (s == null || s.isEmpty()) return 0;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return 0; }
    }

    private Map<Integer, Integer> loadNekoStrengthPercents() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("NekoStrengthLevelConfig.bytes", 1, "ii")) {
            res.put(r.i(0), r.i(1));
        }
        return res;
    }

    private Map<Integer, Integer> loadDanceActionResultAddScores() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("res_dance_action_result_config.bytes", 1, "iii")) {
            res.put(r.i(0), r.i(2));
        }
        return res;
    }

    private Map<String, NekoAppearRateCfg> loadNekoAppearRates() {
        Map<String, NekoAppearRateCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("NekoAppearRateConfig.bytes", 1, Compat.repeat("i", 34))) {
            int[] tr = new int[12];
            for (int k = 0; k < 12; k++) tr[k] = r.i(20 + k);
            res.put(r.i(1) + "_" + r.i(2) + "_" + r.i(3), new NekoAppearRateCfg(
                    r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6), r.i(7), tr));
        }
        return res;
    }

    private void loadFashionTravelMeta(Map<Integer, Integer> dirOut, Map<Integer, Integer> weightOut, Map<String, Integer> travelOut) {
        for (TableRow r : readTable("FashionConfig.bytes", 1, "iiisisissiiiiisisiiiii")) {
            int fid = r.i(0);
            if (fid > 0) {
                dirOut.put(fid, r.i(20));
                weightOut.put(fid, r.i(21));
            }
        }
        for (TableRow r : readTable("FashionLevelConfig.bytes", 1, "iiisiisiisiiiisi")) {
            if (r.i(1) > 0 && r.i(2) > 0 && r.i(15) > 0) {
                travelOut.put(r.i(1) + "_" + r.i(2), r.i(15));
            }
        }
    }

    private void loadFashionScoreData(Map<Integer, Integer> rareOut, Map<Integer, Map<Integer, Integer>> tagOut) {
        for (TableRow r : readTable("FashionConfig.bytes", 1, "iiisisissiiiiisisiiiii")) {
            int fid = r.i(0);
            rareOut.put(fid, r.i(6));
            Map<Integer, Integer> tmap = new LinkedHashMap<>();
            if (r.i(9) > 0 && r.i(10) != 0) tmap.put(r.i(9), r.i(10));
            if (r.i(11) > 0 && r.i(12) != 0) tmap.put(r.i(11), r.i(12));
            for (String seg : r.s(14).split(";")) {
                int[] kv = parseTwoInts(seg, ",");
                if (kv[0] > 0 && kv[1] != 0) tmap.merge(kv[0], kv[1], Integer::sum);
            }
            if (!tmap.isEmpty()) tagOut.put(fid, Collections.unmodifiableMap(tmap));
        }
    }

    private Map<String, String> loadStringStringMap(String fileName) {
        Map<String, String> res = new LinkedHashMap<>();
        for (TableRow r : readTable(fileName, 1, "ss")) {
            if (!r.keyStr.isEmpty()) res.put(r.keyStr, r.s(1));
        }
        return res;
    }

    private Map<Integer, DanceActionCfg> loadDanceActions() {
        Map<Integer, DanceActionCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("res_dance_action_config.bytes", 1, "issssissiiiiiiiiii")) {
            int id = r.i(0);
            String nm = r.s(1);
            res.put(id, new DanceActionCfg(id, nm, r.i(5), r.i(8), r.i(9), r.i(10),
                    r.i(11), r.i(13), r.i(16), r.i(17)));
            if (!nm.isEmpty()) {
                idToName.putIfAbsent(id, nm);
                nameToId.putIfAbsent(nm, id);
            }
        }
        return res;
    }

    private Map<Integer, ActionLevelCfg> loadActionLevelUps() {
        Map<Integer, ActionLevelCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("ActionLevelUpConfig.bytes", 1, "iii")) {
            res.put(r.i(0), new ActionLevelCfg(r.i(0), r.i(1), r.i(2)));
        }
        return res;
    }

    private Map<Integer, DanceMusicCfg> loadDanceMusics() {
        Map<Integer, DanceMusicCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("res_dance_music_config.bytes", 1, "iissssiiiiisiiissiii")) {
            int id = r.i(0);
            String nm = r.s(2);
            res.put(id, new DanceMusicCfg(id, r.i(1), nm, r.i(6), r.i(7), r.i(8),
                    r.i(9), r.i(10), r.i(12), r.i(13), r.i(14), r.i(17), r.i(18), r.i(19)));
            if (!nm.isEmpty()) {
                idToName.putIfAbsent(id, nm);
                nameToId.putIfAbsent(nm, id);
            }
        }
        return res;
    }

    private List<DanceAbilityLevelCfg> loadDanceAbilityLevels() {
        List<DanceAbilityLevelCfg> res = new ArrayList<>();
        for (TableRow r : readTable("DanceAbilityLevelConfig.bytes", 1, "iii")) {
            res.add(new DanceAbilityLevelCfg(r.i(0), r.i(1), r.i(2)));
        }
        res.sort(Comparator.comparingInt(DanceAbilityLevelCfg::level));
        return res;
    }

    private List<DanceGradeCfg> loadDanceGrades() {
        List<DanceGradeCfg> res = new ArrayList<>();
        for (TableRow r : readTable("DanceGradeConfig.bytes", 1, "isii")) {
            res.add(new DanceGradeCfg(r.i(0), r.s(1), r.i(2), r.i(3)));
        }
        res.sort(Comparator.comparingInt(DanceGradeCfg::gradeScore));
        return res;
    }

    private List<ActionScoreLevelCfg> loadActionScoreLevels() {
        List<ActionScoreLevelCfg> res = new ArrayList<>();
        for (TableRow r : readTable("ActionScoreLevelConfig.bytes", 1, "iiifiii")) {
            res.add(new ActionScoreLevelCfg(r.i(0), r.i(1), r.i(5)));
        }
        res.sort(Comparator.comparingInt(ActionScoreLevelCfg::level));
        return res;
    }

    private Map<String, NekoBaseAttrCfg> loadNekoBaseAttrs() {
        Map<String, NekoBaseAttrCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("NekoBaseAttr.bytes", 1, "iiiifffffssssss")) {
            res.put(r.i(1) + "_" + r.i(2), new NekoBaseAttrCfg(r.i(1), r.i(2), r.i(3),
                    r.f(4), r.f(5), r.f(6), r.f(7), r.f(8), parsePercentInt(r.s(12))));
        }
        return res;
    }

    private static int parsePercentInt(String s) {
        if (s == null || s.isEmpty()) return 0;
        String t = s.replace("+", "").replace("%", "").trim();
        try { return Integer.parseInt(t); } catch (NumberFormatException e) { return 0; }
    }

    private Map<String, NekoGameAttrCfg> loadNekoGameAttrs() {
        Map<String, NekoGameAttrCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("NekoGameLevelExp.bytes", 1, Compat.repeat("i", 19))) {
            int[] tags = new int[12];
            for (int t = 0; t < 12; t++) tags[t] = r.i(3 + t);
            res.put(r.i(1) + "_" + r.i(2), new NekoGameAttrCfg(r.i(1), r.i(2),
                    r.i(15), r.i(16), r.i(17), r.i(18), tags));
        }
        return res;
    }

    private void loadNekoForms(Map<Integer, List<NekoFormCfg>> byNeko, Map<Integer, NekoFormCfg> byFashion) {
        for (TableRow r : readTable("NekoFormFashionConfig.bytes", 1, "iiiisiisiisssss")) {
            List<Integer> parts = parseIntList(r.s(7), ",");
            NekoFormCfg cfg = new NekoFormCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(5), r.i(6), Compat.copyList(parts));
            byNeko.computeIfAbsent(cfg.nekoId(), k -> new ArrayList<>()).add(cfg);
            if (cfg.fashionId() > 0) byFashion.put(cfg.fashionId(), cfg);
        }
    }

    private void loadNekoRoomBackgrounds(Map<Integer, Integer> defBg, Map<Integer, List<Integer>> allBg) {
        for (TableRow r : readTable("NekoRoomBackgroundConfig.bytes", 1, "iiiisssiissssss")) {
            int bgId = r.i(0), propId = r.i(1), nekoId = r.i(2);
            allBg.computeIfAbsent(nekoId, k -> new ArrayList<>()).add(bgId);
            if (propId == 0) defBg.putIfAbsent(nekoId, bgId);
        }
    }

    private Map<Integer, ArenaCfg> loadArenaConfigs() {
        Map<Integer, ArenaCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("ArenaConfig.bytes", 1, "isiiisiiii")) {
            res.put(r.i(0), new ArenaCfg(r.i(0), r.i(2), r.i(3), r.i(4), r.i(6), r.i(7), r.i(8), r.i(9)));
        }
        return res;
    }

    private Map<Integer, Integer> loadArenaPrices() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("ArenaPriceConfig.bytes", 1, "is")) {
            int price = 0;
            List<Integer> nums = parseIntList(r.s(1), "[,;]");
            if (!nums.isEmpty()) price = nums.get(0);
            res.put(r.i(0), price);
        }
        return res;
    }

    private Map<Integer, CostItem> loadArenaRefreshCosts() {
        Map<Integer, CostItem> res = new LinkedHashMap<>();
        for (TableRow r : readTable("ArenaRefreshConfig.bytes", 1, "iii")) {
            res.put(r.i(0), new CostItem(r.i(1), 0, r.i(2)));
        }
        return res;
    }

    private List<DailyArenaMusicCfg> loadDailyArenaMusics() {
        List<DailyArenaMusicCfg> res = new ArrayList<>();
        for (TableRow r : readTable("DailyArenaAndMusicConfig.bytes", 1, "isii")) {
            res.add(new DailyArenaMusicCfg(r.i(0), r.s(1), r.i(2), r.i(3)));
        }
        return res;
    }

    private List<TimeWindowCfg> loadTimeWindows(String fileName) {
        List<TimeWindowCfg> res = new ArrayList<>();
        for (TableRow r : readTable(fileName, 1, "iiiss")) {
            int minS = parseClockSec(r.s(3), 0);
            int maxS = parseClockSec(r.s(4), 86400);
            res.add(new TimeWindowCfg(r.i(0), r.i(1), r.i(2), minS, maxS));
        }
        return res;
    }

    private static int parseClockSec(String hhmm, int def) {
        if (hhmm == null || Compat.isBlank(hhmm)) return def;
        String[] p = hhmm.trim().split(":");
        try {
            int h = Integer.parseInt(p[0].trim());
            int m = p.length > 1 ? Integer.parseInt(p[1].trim()) : 0;
            return h * 3600 + m * 60;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private Map<Integer, TourCfg> loadTourConfigs() {
        Map<Integer, TourCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TourConfig.bytes", 1, "iiissiiiiiiiiiiiii")) {
            res.put(r.i(0), new TourCfg(r.i(0), r.i(1), r.i(2), r.i(5), r.i(6), r.i(7),
                    r.i(8), r.i(9), r.i(10), r.i(11), r.i(12), r.i(13), r.i(14), r.i(15), r.i(16), r.i(17)));
        }
        return res;
    }

    private List<Integer> loadTourActivityIds() {
        List<Integer> res = new ArrayList<>();
        for (TableRow r : readTable("TourActivityConfig.bytes", 1, "isss")) {
            if (r.i(0) > 0) res.add(r.i(0));
        }
        return res;
    }

    private Map<Integer, List<TourCfg>> groupTourStages(Map<Integer, TourCfg> cfgs) {
        Map<Integer, List<TourCfg>> grouped = new LinkedHashMap<>();
        for (TourCfg c : cfgs.values()) {
            grouped.computeIfAbsent(c.groupId(), k -> new ArrayList<>()).add(c);
        }
        for (Map.Entry<Integer, List<TourCfg>> e : grouped.entrySet()) {
            e.getValue().sort(Comparator.comparingInt(TourCfg::day).thenComparingInt(TourCfg::id));
            e.setValue(Compat.copyList(e.getValue()));
        }
        return grouped;
    }

    private List<VideoUploadAwardCfg> loadVideoUploadAwards() {
        List<VideoUploadAwardCfg> res = new ArrayList<>();
        for (TableRow r : readTable("VedioUploadItemAwardConfig.bytes", 1, "iiissi")) {
            int[] gr = parseTwoInts(r.s(3), "[,;-]");
            List<CostItem> items = new ArrayList<>();
            for (String seg : r.s(4).split(";")) {
                int[] kv = parseTwoInts(seg, ",");
                if (kv[0] > 0 && kv[1] > 0) items.add(new CostItem(3, kv[0], kv[1]));
            }
            res.add(new VideoUploadAwardCfg(r.i(0), r.i(1), r.i(2), gr[0], Math.max(gr[0], gr[1]),
                    Compat.copyList(items), r.i(5)));
        }
        return res;
    }

    private List<CostItem> loadVideoPublishCosts() {
        List<CostItem> res = new ArrayList<>();
        for (TableRow r : readTable("res_dance_video_publish_config.bytes", 1, "iii")) {
            res.add(new CostItem(3, r.i(1), r.i(2)));
        }
        return res;
    }

    private Map<Integer, MonthCardCfg> loadMonthCards() {
        Map<Integer, MonthCardCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("MonthCard.bytes", 1, "issiiiiiss")) {
            res.put(r.i(0), new MonthCardCfg(r.i(0), r.s(1), r.i(3), r.i(4), r.i(5), r.i(6), r.i(7)));
        }
        return res;
    }

    private Map<Integer, MallItemCfg> loadMallItems() {
        Map<Integer, MallItemCfg> res = new LinkedHashMap<>();
        String types = "iiiisiissssiiissiisisiissisii"; // 29 fields
        for (TableRow r : readTable("mallItem.bytes", 1, types)) {
            res.put(r.i(0), new MallItemCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(5), r.i(6),
                    r.i(12), r.i(16), r.i(17), r.i(21), r.i(22), r.i(25)));
        }
        return res;
    }

    private Map<Integer, MallLimitRuleCfg> loadMallLimitRules() {
        Map<Integer, MallLimitRuleCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("MallLimitRule.bytes", 1, "iiii")) {
            res.put(r.i(0), new MallLimitRuleCfg(r.i(0), r.i(1), r.i(2), r.i(3)));
        }
        return res;
    }

    private void loadPreferentShopRules(Map<Integer, PreferentShopRule> byShopId,
                                        Map<Integer, List<PreferentShopRule>> byType,
                                        Map<Integer, ShopScheduleCfg> schedByType) {
        for (TableRow r : readTable("PreferentShopConfig.bytes", 1, "iiiiiiiiiisiisi")) {
            PreferentShopRule rule = new PreferentShopRule(r.i(0), r.i(1), r.i(3), r.i(5), r.i(6));
            byShopId.put(rule.shopId(), rule);
            byType.computeIfAbsent(rule.specialShopType(), k -> new ArrayList<>()).add(rule);
            int sec = rule.offshelfHours() > 0 ? rule.offshelfHours() * 3600 : 86400;
            schedByType.putIfAbsent(rule.specialShopType(), new ShopScheduleCfg(rule.specialShopType(), sec, ""));
        }
    }

    private Map<Integer, ShopScheduleCfg> loadNormalShopSchedules(Map<Integer, List<ShopSlotCfg>> slotsByType) {
        Map<Integer, ShopScheduleCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("ShopConfig.bytes", 1, "iisiiiiisiiisi")) {
            ShopSlotCfg slot = new ShopSlotCfg(r.i(0), r.i(1), r.s(2), r.i(3));
            res.put(slot.shopType(), new ShopScheduleCfg(slot.shopType(), 0, slot.refreshTimesStr()));
            slotsByType.computeIfAbsent(slot.shopType(), k -> new ArrayList<>()).add(slot);
        }
        return res;
    }

    private Map<Integer, WorkAbilityCfg> loadWorkAbilityConfigs() {
        Map<Integer, WorkAbilityCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("WorkAbilityConfig.bytes", 1, "iiis")) {
            res.put(r.i(0), new WorkAbilityCfg(r.i(0), r.i(1), r.i(2), r.s(3)));
        }
        return res;
    }

    private Map<Integer, TravelAlbumPageCfg> loadTravelAlbumPages() {
        Map<Integer, TravelAlbumPageCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelAlbumConfig.bytes", 1, "iiiiiiiiiiiiiiiiiii")) {
            List<Integer> photoIds = new ArrayList<>(6);
            for (int c = 3; c <= 8; c++) {
                if (r.i(c) > 0) photoIds.add(r.i(c));
            }
            res.put(r.i(0), new TravelAlbumPageCfg(r.i(0), r.i(1), r.i(2), Compat.copyList(photoIds), r.i(9)));
        }
        return res;
    }

    private static List<WorkAbilityEarnCfg> parseWorkAbilityEarns(String raw) {
        List<WorkAbilityEarnCfg> list = new ArrayList<>();
        if (raw == null || Compat.isBlank(raw)) return list;
        for (String seg : raw.split(";")) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            String[] parts = s.split(",");
            if (parts.length < 2) continue;
            try {
                int abId = Integer.parseInt(parts[0].trim());
                double exp = Double.parseDouble(parts[1].trim());
                if (abId > 0 && exp > 0) list.add(new WorkAbilityEarnCfg(abId, exp));
            } catch (NumberFormatException ignored) {}
        }
        return list;
    }

    private static List<WorkDropItemCfg> parseWorkDropItems(String raw) {
        List<WorkDropItemCfg> list = new ArrayList<>();
        if (raw == null || Compat.isBlank(raw)) return list;
        for (String seg : raw.split(";")) {
            int[] t = parseThreeInts(seg.trim(), ",");
            if (t[0] > 0 && t[1] > 0 && t[2] > 0) {
                list.add(new WorkDropItemCfg(t[0], t[1], t[2]));
            }
        }
        return list;
    }

    private static List<WorkFloatReqCfg> parseWorkFloatReqs(String raw) {
        List<WorkFloatReqCfg> list = new ArrayList<>();
        if (raw == null || Compat.isBlank(raw)) return list;
        for (String seg : raw.split(";")) {
            int[] t = parseThreeInts(seg.trim(), ",");
            if (t[0] > 0 && t[2] > 0) {
                list.add(new WorkFloatReqCfg(t[0], t[1], t[2]));
            }
        }
        return list;
    }

    /**
     * Resolves commodity IDs (CommodityConfig.sortid) belonging to a client shopType
     * via ShopConfig.bytes (shoptype -> ShopConfig.id, preferring slots with refreshnum > 0).
     */
    public List<Integer> resolveShopItemIds(int shopType) {
        List<ShopSlotCfg> slots = normalShopsByType.get(shopType);
        if (slots != null && !slots.isEmpty()) {
            LinkedHashSet<Integer> ids = new LinkedHashSet<>();
            for (ShopSlotCfg slot : slots) {
                if (slot.refreshNum() > 0) {
                    ids.addAll(shopItemsByType.getOrDefault(slot.id(), Compat.listOf()));
                }
            }
            if (ids.isEmpty()) {
                for (ShopSlotCfg slot : slots) {
                    ids.addAll(shopItemsByType.getOrDefault(slot.id(), Compat.listOf()));
                }
            }
            if (!ids.isEmpty()) return Compat.copyList(ids);
        }
        return shopItemsByType.getOrDefault(shopType, Compat.listOf());
    }

    /** Resolves reward_data reward_type for a CommodityConfig.propid. */
    public int resolveCommodityRewardType(int propId) {
        if (danceActions.containsKey(propId)) return 16; // RT_ARENA_ACTION
        if (danceMusics.containsKey(propId)) return 17;  // RT_MUSIC
        if (fashionConfigs.containsKey(propId)) return 18;// RT_FASHION
        if (propConfigs.containsKey(propId)) return 3;   // RT_PROP
        return 3;
    }

    private List<HearSayCfg> loadHearsays() {
        List<HearSayCfg> res = new ArrayList<>();
        for (TableRow r : readTable("HearSayConfig.bytes", 1, "iisii")) {
            res.add(new HearSayCfg(r.i(0), r.i(1), r.i(3), r.i(4)));
        }
        return res;
    }

    private Map<Integer, Integer> loadPlayerFrameUnlocks() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("PlayerFrameConfig.bytes", 1, "iiissii")) {
            res.put(r.i(0), r.i(5));
        }
        return res;
    }

    private List<WorkAbilityLevelCfg> loadWorkAbilityLevels() {
        List<WorkAbilityLevelCfg> res = new ArrayList<>();
        for (TableRow r : readTable("WorkAbilityExpLevelConfig.bytes", 1, "iiis")) {
            res.add(new WorkAbilityLevelCfg(r.i(0), r.i(1), r.i(2)));
        }
        res.sort(Comparator.comparingInt(WorkAbilityLevelCfg::level));
        return res;
    }

    public int resolvePrayPowerCompChipCount(int totalPrayPower, int itemConfigId) {
        for (PrayPowerCompCfg c : prayPowerComps) {
            if ((itemConfigId <= 0 || c.itemConfigId() == itemConfigId)
                    && totalPrayPower >= c.historyMin()
                    && (c.historyMax() <= 0 || totalPrayPower <= c.historyMax())) {
                return Math.max(1, c.chipCount());
            }
        }
        return 10;
    }

    private Map<Integer, FeedPropCfg> loadFeedPropsByItemId() {
        Map<Integer, FeedPropCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("FeedPropsConfig.bytes", 1, "iiiiiii")) {
            FeedPropCfg cfg = new FeedPropCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6));
            if (cfg.itemTypeId() > 0) res.put(cfg.itemTypeId(), cfg);
        }
        return res;
    }

    private List<PrayPowerCompCfg> loadPrayPowerComps() {
        List<PrayPowerCompCfg> res = new ArrayList<>();
        for (TableRow r : readTable("PrayPowerComposition.bytes", 1, "iiiiii")) {
            res.add(new PrayPowerCompCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5)));
        }
        return res;
    }

    private List<TravelTimesRewardCfg> loadTravelTimesRewards() {
        List<TravelTimesRewardCfg> res = new ArrayList<>();
        for (TableRow r : readTable("TravelTimesRewardsConfig.bytes", 1, Compat.repeat("i", 22))) {
            List<CostItem> props = new ArrayList<>();
            for (int k = 0; k < 4; k++) {
                int pid = r.i(7 + k * 2), cnt = r.i(8 + k * 2);
                if (pid > 0 && cnt > 0) props.add(new CostItem(3, pid, cnt));
            }
            List<Integer> specs = new ArrayList<>();
            for (int k = 15; k <= 19; k++) {
                if (r.i(k) > 0) specs.add(r.i(k));
            }
            res.add(new TravelTimesRewardCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4),
                    r.i(5), r.i(6), Compat.copyList(props), Compat.copyList(specs), r.i(20), r.i(21)));
        }
        return res;
    }

    private Map<Integer, List<CostItem>> loadGeneralRewards() {
        Map<Integer, List<CostItem>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("GeneralRewards.bytes", 1, Compat.repeat("i", 16))) {
            List<CostItem> list = new ArrayList<>();
            for (int k = 0; k < 5; k++) {
                addIfPositive(list, r.i(1 + k * 3), r.i(2 + k * 3), r.i(3 + k * 3));
            }
            res.put(r.i(0), Compat.copyList(list));
        }
        return res;
    }

    private FormSignCfg loadFormSignConfig() {
        Map<Integer, int[]> effParams = new LinkedHashMap<>();
        for (TableRow r : readTable("FormEffect.bytes", 1, "iiiii")) {
            if (r.i(0) > 0 && r.i(1) == 5 && r.i(2) > 0 && r.i(3) > 0) {
                effParams.put(r.i(0), new int[]{r.i(2), r.i(3)});
            }
        }
        for (TableRow r : readTable("FormEffectConfig.bytes", 1, "iiiissis")) {
            int formId = r.i(1), effectId = r.i(3);
            int[] ep = effParams.get(effectId);
            if (formId > 0 && ep != null) {
                FashionCfg fc = this.fashionConfigs.get(formId);
                NekoFormCfg fm = this.nekoFormsByFashionId.get(formId);
                int nekoId = fm != null ? fm.nekoId() : (fc != null ? fc.nekoId() : 0);
                return new FormSignCfg(formId, nekoId, ep[0], ep[1]);
            }
        }
        return null;
    }

    private void loadPlotSupplementaryMaps(Map<Integer, Integer> prayCostOut,
                                           Map<Integer, Integer> finishRewOut,
                                           Map<Integer, Integer> nextPlotOut,
                                           Map<Integer, PlotSectionMeta> metaOut,
                                           Map<Integer, Map<Integer, List<Integer>>> chaptersByNekoOut,
                                           Map<Integer, Integer> defaultReadyOut,
                                           Map<Integer, RandomPlotMeta> randomMetaOut,
                                           Set<Integer> smsNekoOut,
                                           Set<Integer> sceneRandomNekoOut,
                                           Map<Integer, Integer> plotTypeOut,
                                           Map<Integer, Integer> plotNekoOut) {
        for (TableRow r : readTable("PlotChapter.bytes", 1, "iii")) {
            if (r.i(0) > 0 && r.i(2) > 0) prayCostOut.put(r.i(0), r.i(2));
        }
        Map<Integer, Integer> secToNeko = new LinkedHashMap<>();
        for (TableRow r : readTable("ScecePlotSection.bytes", 1, "iiiisiisisisisisiiii")) {
            int pid = r.i(0);
            if (pid > 0) {
                plotTypeOut.put(pid, r.i(1));
                plotNekoOut.put(pid, r.i(3));
                if (r.i(17) > 0) finishRewOut.put(pid, r.i(17));
            }
        }
        for (TableRow r : readTable("CommonPlotSection.bytes", 1, "iissiiiiiiiiisssisssisssisssissssiisiisiisiisiisiiiii")) {
            int pid = r.i(0);
            if (pid > 0) {
                plotTypeOut.putIfAbsent(pid, r.i(1));
                if (r.i(51) > 0) finishRewOut.put(pid, r.i(51));
            }
        }
        for (TableRow r : readTable("MessagePlotSection.bytes", 1, "iiisiiisssisssisssisssisssi")) {
            int pid = r.i(0), neko = r.i(1), rew = r.i(26);
            if (pid > 0) {
                plotTypeOut.put(pid, 1);
                plotNekoOut.put(pid, neko);
                if (rew > 0) finishRewOut.put(pid, rew);
                if (neko > 0) {
                    randomMetaOut.put(pid, new RandomPlotMeta(pid, neko, 1));
                    smsNekoOut.add(neko);
                }
            }
        }
        for (TableRow r : readTable("NewScenePlotSection.bytes", 1, "iiiisiiiisssisssisssisssissssiisiisiisiisiisiiiisss")) {
            int pid = r.i(0);
            if (pid > 0) {
                int neko = r.i(3);
                secToNeko.putIfAbsent(pid, neko);
                plotTypeOut.put(pid, r.i(1));
                plotNekoOut.put(pid, neko);
                if (r.i(47) > 0) finishRewOut.put(pid, r.i(47));
                if (r.i(1) == 0 && r.i(2) == 1 && neko > 0) {
                    randomMetaOut.putIfAbsent(pid, new RandomPlotMeta(pid, neko, 0));
                    sceneRandomNekoOut.add(neko);
                }
            }
        }
        for (TableRow r : readTable("ScenePlotSectionNew.bytes", 1, "iiiiisissiiiiisssisssisssisssissssiisiisiisiisiisiiii")) {
            int pid = r.i(0);
            if (pid > 0) {
                secToNeko.put(pid, r.i(3));
                plotTypeOut.put(pid, r.i(1));
                plotNekoOut.put(pid, r.i(3));
                if (r.i(52) > 0) finishRewOut.put(pid, r.i(52));
            }
        }
        Map<Integer, List<PlotSectionMeta>> byNeko = new LinkedHashMap<>();
        for (TableRow r : readTable("PlotChapterNew.bytes", 1, "iiiiiiiii")) {
            int pid = r.i(0), cost = r.i(1), neko = secToNeko.getOrDefault(pid, r.i(2));
            int chapter = r.i(3), sortId = r.i(5);
            if (cost > 0) prayCostOut.put(pid, cost);
            PlotSectionMeta meta = new PlotSectionMeta(pid, neko, chapter, sortId);
            metaOut.put(pid, meta);
            byNeko.computeIfAbsent(neko, k -> new ArrayList<>()).add(meta);
        }
        for (Map.Entry<Integer, List<PlotSectionMeta>> entry : byNeko.entrySet()) {
            int neko = entry.getKey();
            List<PlotSectionMeta> seq = entry.getValue();
            seq.sort(Comparator.comparingInt(PlotSectionMeta::chapter).thenComparingInt(PlotSectionMeta::sortId).thenComparingInt(PlotSectionMeta::plotId));
            Map<Integer, List<Integer>> chMap = new LinkedHashMap<>();
            for (int i = 0; i < seq.size(); i++) {
                PlotSectionMeta cur = seq.get(i);
                chMap.computeIfAbsent(cur.chapter(), k -> new ArrayList<>()).add(cur.plotId());
                if (i + 1 < seq.size()) {
                    nextPlotOut.put(cur.plotId(), seq.get(i + 1).plotId());
                }
            }
            for (Map.Entry<Integer, List<Integer>> ce : chMap.entrySet()) {
                ce.setValue(Compat.copyList(ce.getValue()));
            }
            chaptersByNekoOut.put(neko, Collections.unmodifiableMap(chMap));
            if (!seq.isEmpty()) defaultReadyOut.putIfAbsent(neko, seq.get(0).plotId());
        }
        int manStart = commonInt("NOVICE_GUIDE_MAN_START_PLOTID", 10001);
        int womanStart = commonInt("NOVICE_GUIDE_WOMAN_START_PLOTID", 20004);
        defaultReadyOut.put(0, manStart);
        defaultReadyOut.put(1, womanStart);
        defaultReadyOut.put(2, manStart);
    }

    private Map<Integer, PlotChapterNewCfg> loadPlotChaptersNew() {
        Map<Integer, PlotChapterNewCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("PlotChapterNew.bytes", 1, "iiiiiiiii")) {
            res.put(r.i(0), new PlotChapterNewCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(7), r.i(8)));
        }
        return res;
    }

    private List<RandomPlotPoolCfg> loadRandomPlotPools() {
        List<RandomPlotPoolCfg> res = new ArrayList<>();
        for (TableRow r : readTable("RandomPlotSectionPool.bytes", 1, "iiiiisss")) {
            res.add(new RandomPlotPoolCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4),
                    Compat.copyList(parseIntList(r.s(5), "[,;]"))));
        }
        return res;
    }

    private List<VipLevelCfg> loadVipLevels() {
        List<VipLevelCfg> res = new ArrayList<>();
        for (TableRow r : readTable("VIPLevel.bytes", 1, "iiisssii")) {
            res.add(new VipLevelCfg(r.i(0), r.i(1), r.i(2), r.i(6), r.i(7)));
        }
        res.sort(Comparator.comparingInt(VipLevelCfg::vipLevel));
        return res;
    }

    /** 根据累计充值积分(AT_CASH=6 / AT_VIP_CREDITS=11)解析当前 VIP 等级配置 */
    public VipLevelCfg resolveVipLevel(long credits) {
        VipLevelCfg matched = null;
        for (VipLevelCfg v : vipLevels) {
            if (credits >= v.credits()) {
                matched = v;
            }
        }
        return matched;
    }

    private Map<Integer, SmeltNekoProdCfg> loadSmeltNekoProds() {
        Map<Integer, SmeltNekoProdCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SmeltNekoProductionConfig.bytes", 1, "iiiiiiiiiii")) {
            res.put(r.i(0), new SmeltNekoProdCfg(r.i(0), r.i(5), r.i(6), r.i(7), r.i(8), r.i(9), r.i(10)));
        }
        return res;
    }

    private Map<Integer, CostItem> loadVisitEnergyRecharges() {
        Map<Integer, CostItem> res = new LinkedHashMap<>();
        for (TableRow r : readTable("VisitEnergyRecharge.bytes", 1, "iii")) {
            if (r.i(0) > 0 && r.i(1) > 0 && r.i(2) > 0) {
                res.put(r.i(0), new CostItem(r.i(1), 0, r.i(2)));
            }
        }
        return res;
    }

    private Map<String, TravelPhotoCollectCfg> loadTravelPhotoCollectConfigs() {
        Map<String, TravelPhotoCollectCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelPhotoCollect.bytes", 1, Compat.repeat("i", 24))) {
            int id = r.i(0), gid = r.i(1), cid = r.i(2), cnt = r.i(3);
            List<int[]> forms = new ArrayList<>();
            for (int k = 0; k < 9; k++) {
                int pid = r.i(4 + k * 2), fid = r.i(5 + k * 2);
                if (pid > 0) forms.add(new int[]{pid, fid});
            }
            if (gid > 0 && cid > 0) {
                res.put(gid + "_" + cid, new TravelPhotoCollectCfg(id, gid, cid, cnt,
                        Compat.copyList(forms), r.i(22), r.i(23)));
            }
        }
        return res;
    }

    private Map<Integer, Integer> loadPhotoCollectRateDropPkgs() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelPhotoCollectActivity.bytes", 1, "iissi")) {
            if (r.i(1) > 0 && r.i(4) > 0) {
                res.putIfAbsent(r.i(1), r.i(4));
            }
        }
        return res;
    }

    public TravelPhotoCollectCfg findTravelPhotoCollect(int groupId, int collectId) {
        TravelPhotoCollectCfg exact = travelPhotoCollectByGroupPage.get(groupId + "_" + collectId);
        if (exact != null) return exact;
        TravelPhotoCollectCfg fallback = travelPhotoCollectByGroupPage.get("1001_" + collectId);
        if (fallback != null) return fallback;
        for (TravelPhotoCollectCfg cfg : travelPhotoCollectByGroupPage.values()) {
            if (cfg.collectId() == collectId) return cfg;
        }
        return null;
    }

    private Map<Integer, Integer> loadRefinePropNekoIds() {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        for (TableRow r : readTable("RefinePropsValueConfig.bytes", 1, "isiiiii")) {
            if (r.i(0) > 0 && r.i(5) > 0) res.put(r.i(0), r.i(5));
        }
        return res;
    }

    private List<CompanyRelationCfg> loadCompanyRelations() {
        List<CompanyRelationCfg> res = new ArrayList<>();
        for (TableRow r : readTable("CompanyRelationStartConfig.bytes", 1, "iiii")) {
            res.add(new CompanyRelationCfg(r.i(0), r.i(1), r.i(2), r.i(3)));
        }
        res.sort(Comparator.comparingInt(CompanyRelationCfg::startLevel));
        return res;
    }

    public CompanyRelationCfg resolveCompanyRelation(int favorVal) {
        CompanyRelationCfg last = null;
        for (CompanyRelationCfg cfg : companyRelations) {
            last = cfg;
            if (favorVal >= cfg.minFavor() && favorVal <= cfg.maxFavor()) return cfg;
        }
        return last;
    }

    private List<RelationshipLikeDegreeCfg> loadRelationshipLikeDegrees() {
        List<RelationshipLikeDegreeCfg> res = new ArrayList<>();
        for (TableRow r : readTable("RelationshipLikeDegreeConfig.bytes", 1, "isiiiiiii")) {
            res.add(new RelationshipLikeDegreeCfg(r.i(0), r.s(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(8)));
        }
        res.sort(Comparator.comparingInt(RelationshipLikeDegreeCfg::id));
        return res;
    }

    public int resolveCompanyLikeDegreeId(int favorGain) {
        if (relationshipLikeDegrees.isEmpty()) return 1;
        // Prefer concrete attitude bands (1..4) before catch-all row (5)
        for (RelationshipLikeDegreeCfg cfg : relationshipLikeDegrees) {
            if (cfg.id() < 5 && favorGain >= cfg.relMin() && favorGain <= cfg.relMax()) {
                return cfg.id();
            }
        }
        for (RelationshipLikeDegreeCfg cfg : relationshipLikeDegrees) {
            if (favorGain >= cfg.relMin() && favorGain <= cfg.relMax()) {
                return cfg.id();
            }
        }
        RelationshipLikeDegreeCfg best = relationshipLikeDegrees.get(0);
        int bestDist = Integer.MAX_VALUE;
        for (RelationshipLikeDegreeCfg cfg : relationshipLikeDegrees) {
            int mid = (cfg.relMin() + cfg.relMax()) / 2;
            int dist = Math.abs(favorGain - mid);
            if (dist < bestDist) {
                bestDist = dist;
                best = cfg;
            }
        }
        return best.id();
    }

    private Map<Integer, VisitGiftCfg> loadVisitGiftConfigs() {
        Map<Integer, VisitGiftCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("VisitGiftConfig.bytes", 1, "iiiiii")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new VisitGiftCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5)));
            }
        }
        return res;
    }

    private List<VisitExtraGiftCfg> loadVisitExtraGiftConfigs() {
        List<VisitExtraGiftCfg> res = new ArrayList<>();
        for (TableRow r : readTable("VisitExtraGiftConfig.bytes", 1, "iiiii")) {
            if (r.i(0) > 0) {
                res.add(new VisitExtraGiftCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4)));
            }
        }
        return res;
    }

    private Map<Integer, TravelWishCfg> loadTravelWishConfigs() {
        Map<Integer, TravelWishCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelWishConfig.bytes", 1, "iiii")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new TravelWishCfg(r.i(0), r.i(1), r.i(2), r.i(3)));
            }
        }
        return res;
    }

    private Map<Integer, List<Integer>> loadTravelWishRewardPkgs() {
        Map<Integer, List<Integer>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelWishReward.bytes", 1, "iiiiiiii")) {
            int pkgId = r.i(2), groupId = r.i(3);
            if (pkgId > 0 && groupId > 0) {
                res.computeIfAbsent(groupId, k -> new ArrayList<>()).add(pkgId);
            }
        }
        return res;
    }

    private Set<Integer> loadTravelWishNekoIds() {
        LinkedHashSet<Integer> res = new LinkedHashSet<>();
        for (TableRow r : readTable("TravelWishWeight.bytes", 1, "ii")) {
            if (r.i(0) > 0) res.add(r.i(0));
        }
        for (TableRow r : readTable("TravelWishTalkGroup.bytes", 1, "iiii")) {
            if (r.i(2) > 0) res.add(r.i(2));
        }
        return res;
    }

    private Map<Integer, GardenPropAdditionCfg> loadGardenPropAdditions() {
        Map<Integer, GardenPropAdditionCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("GardenPropAdditionConfig.bytes", 1, "iiiffiiii")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new GardenPropAdditionCfg(r.i(0), r.i(1),
                        r.f(4) > 0.0 ? r.f(4) : 1.0, r.i(5), r.i(6), r.i(7), r.i(8)));
            }
        }
        return res;
    }

    private Map<Integer, CookHousePropAdditionCfg> loadCookHousePropAdditions() {
        Map<Integer, CookHousePropAdditionCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("CookHousePropAdditionConfig.bytes", 1, "iiiffiiii")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new CookHousePropAdditionCfg(r.i(0), r.i(1),
                        r.f(4) > 0.0 ? r.f(4) : 1.0, r.i(5), r.i(6), r.i(7), r.i(8)));
            }
        }
        return res;
    }

    private Map<Integer, SmeltPropAdditionCfg> loadSmeltPropAdditions() {
        Map<Integer, SmeltPropAdditionCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("SmeltPropAdditionConfig.bytes", 1, "iiiffiii")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new SmeltPropAdditionCfg(r.i(0), r.i(1),
                        r.f(4) > 0.0 ? r.f(4) : 1.0, r.i(5), r.i(6), r.i(7)));
            }
        }
        return res;
    }

    private Map<Integer, DanceClassroomPropAdditionCfg> loadDancePropAdditions() {
        Map<Integer, DanceClassroomPropAdditionCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("DanceClassroomPropAdditionConfig.bytes", 1, "iiiffiif")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new DanceClassroomPropAdditionCfg(r.i(0), r.i(1),
                        r.f(4) > 0.0 ? r.f(4) : 1.0, r.i(5), r.i(6), r.f(7) > 0.0 ? r.f(7) : 1.0));
            }
        }
        return res;
    }

    private Map<Integer, TravelPropAdditionCfg> loadTravelPropAdditions() {
        Map<Integer, TravelPropAdditionCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelPropAdditionConfig.bytes", 1, "iiifffffiiiiifff")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new TravelPropAdditionCfg(r.i(0), r.i(1),
                        Math.max(0.0, r.f(3)),
                        r.f(4) > 0.0 ? r.f(4) : 1.0, r.f(5) > 0.0 ? r.f(5) : 1.0,
                        r.f(6) > 0.0 ? r.f(6) : 1.0, r.f(7) > 0.0 ? r.f(7) : 1.0));
            }
        }
        return res;
    }

    private Map<Integer, TreasureEffectCfg> loadTreasureEffects() {
        Map<Integer, TreasureEffectCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TreasureEffect.bytes", 1, "iiiiiis")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new TreasureEffectCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5)));
            }
        }
        return res;
    }

    private Map<Integer, TravelAmuletCfg> loadTravelAmulets() {
        Map<Integer, TravelAmuletCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("TravelAmuletItemConfig.bytes", 1, "iii")) {
            if (r.i(0) > 0 && r.i(1) > 0) {
                res.put(r.i(0), new TravelAmuletCfg(r.i(0), r.i(1), Math.max(1, r.i(2))));
            }
        }
        return res;
    }

    private List<WorkMidStopCfg> loadWorkMidStops() {
        List<WorkMidStopCfg> res = new ArrayList<>();
        for (TableRow r : readTable("WorkMidStopConfig.bytes", 1, "iiiii")) {
            if (r.i(0) > 0) {
                res.add(new WorkMidStopCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4)));
            }
        }
        res.sort(Comparator.comparingInt(WorkMidStopCfg::minRatioPermille));
        return res;
    }

    private Map<Integer, WorkEarnFloatCfg> loadWorkEarnFloats() {
        Map<Integer, WorkEarnFloatCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("WorkEarnFloatConfig.bytes", 1, "iiiiiii")) {
            if (r.i(0) > 0) {
                res.put(r.i(0), new WorkEarnFloatCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6)));
            }
        }
        return res;
    }

    private Map<Integer, List<FashionCollectionEffCfg>> loadFashionCollectionEffects() {
        Map<Integer, List<FashionCollectionEffCfg>> res = new LinkedHashMap<>();
        for (TableRow r : readTable("FashionCollectionEffect.bytes", 1, "iiiiiiss")) {
            int eid = r.i(1);
            if (eid > 0) {
                res.computeIfAbsent(eid, k -> new ArrayList<>())
                        .add(new FashionCollectionEffCfg(r.i(0), eid, r.i(2), r.i(3), r.i(4), r.i(5)));
            }
        }
        return res;
    }

    private Map<Integer, PlayerFrameCfg> loadPlayerFrameConfigs() {
        Map<Integer, PlayerFrameCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("PlayerFrameConfig.bytes", 1, "iiissii")) {
            res.put(r.i(0), new PlayerFrameCfg(r.i(0), r.i(1), r.i(2), r.i(5), r.i(6)));
        }
        return res;
    }

    private Map<Integer, PlayerFrameCondCfg> loadPlayerFrameCondConfigs() {
        Map<Integer, PlayerFrameCondCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("PlayerFrameCondConfig.bytes", 1, "iiiiis")) {
            res.put(r.i(0), new PlayerFrameCondCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4)));
        }
        return res;
    }

    private Map<Integer, CgUnlockCfg> loadCgUnlockConfigs(List<CgUnlockCfg> travelOut) {
        Map<Integer, CgUnlockCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("CGUnlockConfig.bytes", 1, "isiisiiiisiiiisiiiifi")) {
            int id = r.i(0);
            if (id <= 0) continue;
            CgUnlockCfg cfg = new CgUnlockCfg(id, r.i(2),
                    r.i(3), r.i(5), r.i(6), r.i(7),
                    r.i(8), r.i(10), r.i(11), r.i(12),
                    r.i(13), r.i(15), r.i(16), r.i(17),
                    r.i(18), r.f(19), r.i(20));
            res.put(id, cfg);
            if (cfg.c3() == 9 || cfg.c2() == 7) {
                travelOut.add(cfg);
            }
        }
        travelOut.sort(Comparator.comparingInt(CgUnlockCfg::priority).thenComparingInt(CgUnlockCfg::id));
        return res;
    }

    private Map<String, WorldTourGroupCfg> loadWorldTourGroups() {
        Map<String, WorldTourGroupCfg> res = new LinkedHashMap<>();
        for (TableRow r : readTable("WorldTourGroupConfig.bytes", 1, "iiiiiiiii")) {
            List<Integer> drops = new ArrayList<>();
            for (int col = 4; col <= 8; col++) {
                if (r.i(col) > 0) drops.add(r.i(col));
            }
            WorldTourGroupCfg cfg = new WorldTourGroupCfg(r.i(0), r.i(1), r.i(2), r.i(3), Compat.copyList(drops));
            res.put(cfg.actGid() + "_" + cfg.groupType(), cfg);
        }
        return res;
    }

    private List<TourAwardCfg> loadTourAwardConfigs() {
        List<TourAwardCfg> res = new ArrayList<>();
        for (TableRow r : readTable("TourAwardConfig.bytes", 1, "iiisiiiiiiiiiii")) {
            List<CostItem> rews = new ArrayList<>();
            for (int idx = 0; idx < 3; idx++) {
                int base = 6 + idx * 3;
                if (r.i(base) > 0 && r.i(base + 2) > 0) {
                    rews.add(new CostItem(r.i(base), r.i(base + 1), r.i(base + 2)));
                }
            }
            res.add(new TourAwardCfg(r.i(0), r.i(1), r.i(2), r.i(4), r.i(5), Compat.copyList(rews)));
        }
        return res;
    }

    private List<DanceSeasonLevelCfg> loadDanceSeasonLevels() {
        List<DanceSeasonLevelCfg> res = new ArrayList<>();
        for (TableRow r : readTable("DancePVPSeasonLevelConfig.bytes", 1, "iisiiiiiiiiisssiiiiiiiiiiii")) {
            res.add(new DanceSeasonLevelCfg(r.i(0), r.i(1), r.s(2), r.i(3), r.i(4) != 0, r.i(10), r.i(11)));
        }
        return res;
    }

    private VideoUploadFormulaCfg loadVideoUploadFormula() {
        for (TableRow r : readTable("VedioUploadAwardFormulaParamConfig.bytes", 1, "iiiiiii")) {
            return new VideoUploadFormulaCfg(r.i(0), r.i(1), r.i(2), r.i(3), r.i(4), r.i(5), r.i(6));
        }
        return new VideoUploadFormulaCfg(1, 1, 2, 5, 5, 50, 50);
    }

    public VideoUploadAwardCfg resolveVideoUploadAward(int musicStar, int scoreLevel) {
        VideoUploadAwardCfg best = videoUploadAwards.isEmpty() ? null : videoUploadAwards.get(0);
        int star = Math.max(1, Math.min(5, musicStar));
        int lv = Math.max(10, Math.min(80, scoreLevel));
        for (VideoUploadAwardCfg cfg : videoUploadAwards) {
            if (cfg.musicStar() == star && cfg.scoreLevel() <= lv) {
                if (best == null || best.musicStar() != star || cfg.scoreLevel() >= best.scoreLevel()) {
                    best = cfg;
                }
            }
        }
        return best;
    }

    public int worldTourStandardScore(int actGid, int groupLevel, int fallback) {
        WorldTourGroupCfg cfg = worldTourGroupsByActType.get(actGid + "_" + groupLevel);
        if (cfg != null && cfg.standardScore() > 0) return cfg.standardScore();
        return fallback;
    }

    public List<Integer> worldTourGroupDrops(int actGid, int groupLevel) {
        WorldTourGroupCfg cfg = worldTourGroupsByActType.get(actGid + "_" + groupLevel);
        return cfg != null ? cfg.dropIds() : Compat.listOf();
    }

    public DanceSeasonLevelCfg resolveSeasonSegment(int zoneId, long score) {
        DanceSeasonLevelCfg chosen = null;
        int targetZone = Math.max(1, zoneId);
        for (DanceSeasonLevelCfg c : danceSeasonLevels) {
            if (c.zoneId() != targetZone) continue;
            if (c.isDefault() && chosen == null) chosen = c;
            if (c.minScore() > 0 && score >= c.minScore()) {
                if (chosen == null || c.segmentId() < chosen.segmentId()) chosen = c;
            }
        }
        return chosen != null ? chosen : new DanceSeasonLevelCfg(15, 15, "", targetZone, true, 1, 23);
    }

    /** 判定服装是否为指定猫灵的初始自带服装/部位 */
    public boolean isDefaultOwnedFashion(int nk, int fid) {
        if (nk <= 0 || fid <= 0) return false;
        for (NekoFormCfg fc : nekoFormsByNeko.getOrDefault(nk, Compat.listOf())) {
            if (fc.formId() == 1 && fc.exFormId() == 0 && (fc.fashionId() == fid || fc.fashionPartIds().contains(fid))) {
                return true;
            }
        }
        List<Integer> nf = nekoFashions.getOrDefault(nk, Compat.listOf());
        return !nf.isEmpty() && nf.get(0) == fid;
    }
}
