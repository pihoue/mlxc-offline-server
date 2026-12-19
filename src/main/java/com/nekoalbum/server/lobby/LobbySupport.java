package com.nekoalbum.server.lobby;

import com.nekoalbum.server.AccountManager;
import com.nekoalbum.server.Compat;
import com.nekoalbum.server.GameTables;
import com.nekoalbum.server.LocalSave;
import com.nekoalbum.server.PayloadBuilders;
import com.nekoalbum.server.ProtoWire;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * 大厅服务端模块共享基类：持有核心依赖（表、账号、载荷构建器），
 * 并提供跨领域模块复用的奖励、同步、任务推进等辅助方法。
 */
public abstract class LobbySupport {
    protected final GameTables tables;
    protected final AccountManager accounts;
    protected final PayloadBuilders builders;

    protected LobbySupport(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        this.tables = tables;
        this.accounts = accounts;
        this.builders = builders;
    }

    public static void sendPacket(OutputStream out, int cmdId, byte[] body, int seqId) throws IOException {
        byte[] payload = (body == null || body.length == 0) ? new byte[]{0x08, 0x00} : body;
        ByteBuffer hdr = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
        hdr.putShort((short) payload.length);
        hdr.putShort((short) cmdId);
        hdr.putInt(seqId);
        hdr.putInt((int) (System.currentTimeMillis() / 1000L));
        out.write(hdr.array());
        out.write(payload);
        out.flush();
    }


    protected int defaultPropCount(LocalSave save) {
        return save.isFullTest() ? 99 : 0;
    }

    protected boolean isNekoOwned(LocalSave save, int typeId) {
        if (typeId <= 0) return false;
        if (save.isFullTest()) return true;
        return save.getUnlockedNekoTypeIds().contains(typeId);
    }

    protected boolean isFashionOwned(LocalSave save, int nk, int fid) {
        if (fid <= 0) return false;
        if (save.isFullTest()) return true;
        if (save.getIntList("unlocked_fashions", Compat.listOf()).contains(fid)) return true;
        return isNekoOwned(save, nk) && tables.isDefaultOwnedFashion(nk, fid);
    }

    protected boolean consumeCosts(LocalSave save, List<GameTables.CostItem> costs) {
        if (costs == null || costs.isEmpty()) return true;
        int defaultCnt = defaultPropCount(save);
        for (GameTables.CostItem c : costs) {
            if (c.count() <= 0) continue;
            if (c.type() == 3) {
                if (save.getPropCount(c.param(), defaultCnt) < c.count()) return false;
            } else {
                if (save.getAsset(c.type()) < c.count()) return false;
            }
        }
        for (GameTables.CostItem c : costs) {
            if (c.count() <= 0) continue;
            if (c.type() == 3) {
                save.consumeProp(c.param(), c.count(), defaultCnt);
            } else {
                save.addAssetDelta(c.type(), -c.count());
            }
        }
        return true;
    }

    protected static void clearCatterySlot(LocalSave save, String slot, int state, int breed) {
        save.setCounterMap("cattery_state", slot, state);
        save.removeCounterMapKey("cattery_type", slot);
        save.removeCounterMapKey("cattery_breed", slot);
        save.removeCounterMapKey("cattery_end_time", slot);
        save.removeCounterMapKey("cattery_duration", slot);
        save.removeCounterMapKey("cattery_rw_type", slot);
        save.removeCounterMapKey("cattery_rw_id", slot);
        save.removeCounterMapKey("cattery_rw_cnt", slot);
        if (state != 0) {
            save.setCounterMap("cattery_breed", slot, breed);
            save.setLongCounterMap("cattery_end_time", slot, 0L);
        }
    }

    protected int findIdleCatterySlot(LocalSave save) {
        for (int i = 0; i < 4; i++) {
            if (builders.isCatterySlotUnlocked(save, i)
                    && save.getCounterMap("cattery_state", String.valueOf(i), 0) == 0) {
                return i;
            }
        }
        return -1;
    }

    protected int resolveCatBasicId(int id) {
        if (id <= 0) return 0;
        if (tables.catBasics.containsKey(id)) return id;
        GameTables.CatBasicCfg byProp = tables.catByPropId.get(id);
        return byProp != null ? byProp.id() : 0;
    }

    /** 猫蛋奖励优先放入空闲已解锁猫窝，满则存入猫蛋仓库；返回放入的猫窝槽位（-1 表示进入仓库）。 */
    protected int placeCatReward(LocalSave save, int catId, int count) {
        int firstSlot = -1;
        for (int n = 0; n < Math.max(1, count); n++) {
            int slot = findIdleCatterySlot(save);
            if (slot >= 0) {
                clearCatterySlot(save, String.valueOf(slot), 1, catId);
                if (firstSlot < 0) firstSlot = slot;
            } else {
                save.incrementCounterMap("cat_repo", String.valueOf(catId), 1, 0);
            }
        }
        return firstSlot;
    }


    /** 重复猫灵按 neko_basic_config 的 pieceid/piececount 转为化形碎片奖励。 */
    protected int[] resolveNekoReward(LocalSave save, int rt, int rp, int rc) {
        if (rt != 14 || rp <= 0 || rc <= 0) return new int[]{rt, rp, rc};
        if (!save.getUnlockedNekoTypeIds().contains(rp)) return new int[]{rt, rp, rc};
        GameTables.NekoBasicCfg neko = tables.nekoBasics.get(rp);
        int pieceId = neko != null && neko.pieceId() > 0 ? neko.pieceId() : 0;
        int pieces = neko != null && neko.pieceCount() > 0 ? neko.pieceCount() : 0;
        if (pieceId <= 0 || pieces <= 0) return new int[]{rt, rp, rc};
        return new int[]{25, pieceId, pieces * Math.max(1, rc)};
    }

    protected void grantReward(LocalSave save, ProtoWire.Writer rsp, int fieldNum, int rt, int rp, int rc) {
        if (rt <= 0 || rc <= 0) return;
        if (rt == 14 && rp > 0) {
            int[] rw = resolveNekoReward(save, rt, rp, rc);
            rt = rw[0];
            rp = rw[1];
            rc = rw[2];
        }
        if (rt == 4 && rp > 0) { // RT_CAT: 猫蛋放入猫窝/猫蛋仓库（不再塞进背包）
            int catId = resolveCatBasicId(rp);
            if (catId > 0) {
                int slot = placeCatReward(save, catId, rc);
                rsp.writeBytes(fieldNum, slot >= 0
                        ? builders.buildCatRewardData(catId, rc, slot)
                        : builders.buildRewardData(rt, catId, rc));
            } else {
                rsp.writeBytes(fieldNum, builders.buildRewardData(rt, rp, rc));
            }
            return;
        }
        rsp.writeBytes(fieldNum, builders.buildRewardData(rt, rp, rc));
        if (rt == 1) { // RT_COIN -> AT_COIN(1)
            save.addAssetDelta(1, rc);
        } else if (rt == 2) { // RT_DIAMOND -> AT_DIAMOND(2)
            save.addAssetDelta(2, rc);
        } else if (rt == 3 && rp > 0) { // RT_PROP
            GameTables.PropCfg pc = tables.propConfigs.get(rp);
            if (pc != null && pc.propType() == 8) { // IT_AUTOUSE (祈愿之星/碎片)
                if (rp == 300005) {
                    save.addPrayPowerChips(rc);
                } else {
                    save.addPrayPower(rc);
                }
                return;
            }
            int defaultPropCount = defaultPropCount(save);
            int cur = save.getPropCount(rp, defaultPropCount);
            save.setCounterMap("backpack", String.valueOf(rp), cur + rc);
            if (pc != null) {
                if (pc.propType() == 9) {
                    boolean isNew = !save.getIntList("unlocked_fashions", Compat.listOf()).contains(rp);
                    save.addUniqueInt("unlocked_fashions", rp);
                    if (tables.nekoFormsByFashionId.containsKey(rp)) {
                        GameTables.NekoFormCfg fm = tables.nekoFormsByFashionId.get(rp);
                        if (fm != null && fm.nekoId() > 0) save.addUniqueInt("unlocked_forms_" + fm.nekoId(), rp);
                    }
                    if (isNew) syncFashionCollectionProgress(save, rp);
                } else if (pc.propType() == 30) {
                    save.addUniqueInt("unlocked_treasures", rp);
                } else if (pc.propType() == 33) {
                    save.addUniqueInt("unlocked_fetters", rp);
                }
            }
            if (cur <= 0 && rc > 0) {
                for (GameTables.PlayerFrameCfg fc : tables.playerFrameConfigs.values()) {
                    if (fc.propId() == rp) {
                        save.addUniqueInt("frame_red_dots", fc.id());
                    }
                }
            }
        } else if (rt == 5 && rp > 0) { // RT_PHOTO
            recordTravelPhoto(save, save.getLeadNekoTypeId(), rp, rc);
        } else if (rt == 6) { // RT_UPVOTE -> AT_UPVOTE(3)
            save.addAssetDelta(3, rc);
        } else if (rt == 7) { // RT_FAVOR
            int targetNeko = rp >= 1000 ? rp : save.getLeadNekoTypeId();
            save.incrementCounterMap("neko_favor", (targetNeko * 1000L + 1L) + "", rc, 0);
        } else if (rt >= 8 && rt <= 13) { // RT_PLAYER_SOCIALITY..MORALITY -> PLAYER_ATTR 0..5
            save.incrementCounterMap("player_attrs", String.valueOf(rt - 8), rc, 0);
        } else if (rt == 14 && rp > 0) { // RT_NEKOMM
            save.addUniqueInt("unlocked_nekos", rp);
            long nUid = (long) rp * 1000L + 1L;
            if (save.getCounterMap("neko_motivation", String.valueOf(nUid), -1) < 0) {
                save.setCounterMap("neko_motivation", String.valueOf(nUid), save.defaultNekoMotivation());
            }
        } else if (rt == 15) { // RT_STEP -> AT_STEP(4)
            save.addAssetDelta(4, rc);
        } else if (rt == 16 && rp > 0) { // RT_ARENA_ACTION
            save.addUniqueInt("unlocked_dance_actions", rp);
        } else if (rt == 17 && rp > 0) { // RT_MUSIC
            save.addUniqueInt("unlocked_musics", rp);
        } else if (rt == 18 && rp > 0) { // RT_FASHION (including form fashion -> convert duplicate to FashionConfig.propId x propNum)
            unlockSingleFashion(save, rp, rc);
        } else if (rt == 25 && rp > 0) { // RT_NEKO_TRANSFORM_PIECES
            int def = defaultPropCount(save);
            save.setCounterMap("backpack", String.valueOf(rp), save.getPropCount(rp, def) + rc);
        } else if (rt == 26) { // RT_PRAY_POWER
            save.addPrayPower(rc);
        } else if (rt == 27) { // RT_PRAY_POWER_CHIP
            save.addPrayPowerChips(rc);
        } else if (rt == 28) { // RT_WORSHIP -> AT_WORSHIP(5)
            save.addAssetDelta(5, rc);
        } else if (rt == 30) { // RT_CASH -> AT_CASH(6)
            save.addAssetDelta(6, rc);
        } else if (rt == 31) { // RT_WARM -> AT_WARM(7)
            save.addAssetDelta(7, rc);
        } else if (rt == 32) { // RT_CHEER -> AT_CHEER(10)
            save.addAssetDelta(10, rc);
        } else if (rt == 33 && rp > 0) { // RT_TREASURE
            save.addUniqueInt("unlocked_treasures", rp);
            save.setCounterMap("treasure_active", String.valueOf(rp), 1);
            if (save.getCounterMap("treasure_level", String.valueOf(rp), 0) == 0) {
                save.setCounterMap("treasure_level", String.valueOf(rp), 1);
            }
        } else if (rt == 34) { // RT_NEKOLIGHT -> AT_NEKOLIGHT(13)
            save.addAssetDelta(13, rc);
        } else if (rt == 35) { // RT_ACTIVITY -> AT_ACTIVITY(14)
            save.addAssetDelta(14, rc);
        } else if (rt >= 36 && rt <= 40) { // RT_PLAYER_VIRTUE..LABOUR -> PLAYER_ATTR 6..10
            save.incrementCounterMap("player_attrs", String.valueOf(rt - 30), rc, 0);
        } else if (rt == 41) { // RT_GIFT -> AT_GIFT(15)
            save.addAssetDelta(15, rc);
        } else if (rt == 42 && rp > 0) { // RT_SUIT
            GameTables.FashionSuitCfg scfg = tables.fashionCollections.get(rp);
            if (scfg != null) {
                for (int fid : scfg.fashionIds()) {
                    unlockSingleFashion(save, fid, 1);
                }
            }
        } else if (rt == 45) { // RT_TICKET -> AT_TICKET(19)
            save.addAssetDelta(19, rc);
        } else if (rt == 46) { // RT_FRIEND -> AT_FRIEND(20)
            save.addAssetDelta(20, rc);
        } else if (rt == 47) { // RT_ENERGY -> AT_ENERGY(21)
            save.addAssetDelta(21, rc);
        } else if (rt == 48) { // RT_SPIRIT -> AT_SPIRIT(22)
            save.addAssetDelta(22, rc);
        } else if (rt == 49) { // RT_SOUL -> AT_SOUL(23)
            save.addAssetDelta(23, rc);
        } else if (rt == 50 && rp > 0) { // RT_FETTER
            save.addUniqueInt("unlocked_fetters", rp);
        }
    }

    protected void unlockSingleFashion(LocalSave save, int fid, int rc) {
        if (fid <= 0 || rc <= 0) return;
        GameTables.FashionCfg fcfg = tables.fashionConfigs.get(fid);
        int ownerNeko = fcfg != null ? fcfg.nekoId() : save.getLeadNekoTypeId();
        if (isFashionOwned(save, ownerNeko, fid) && fcfg != null && fcfg.propId() > 0 && fcfg.propNum() > 0) {
            int def = defaultPropCount(save);
            int pieceId = fcfg.propId();
            save.setCounterMap("backpack", String.valueOf(pieceId), save.getPropCount(pieceId, def) + fcfg.propNum() * rc);
            return;
        }
        save.addUniqueInt("unlocked_fashions", fid);
        if (tables.nekoFormsByFashionId.containsKey(fid) && ownerNeko > 0) {
            save.addUniqueInt("unlocked_forms_" + ownerNeko, fid);
        }
        syncFashionCollectionProgress(save, fid);
        if (rc > 1 && fcfg != null && fcfg.propId() > 0 && fcfg.propNum() > 0) {
            int def = defaultPropCount(save);
            save.setCounterMap("backpack", String.valueOf(fcfg.propId()),
                    save.getPropCount(fcfg.propId(), def) + fcfg.propNum() * (rc - 1));
        }
    }

    protected boolean consumeNekoHp(LocalSave save, long uid, int cost, long now) {
        if (cost <= 0) return true;
        int nekoType = (int) (uid > 10000 ? uid / 1000 : uid);
        String uk = String.valueOf(uid);
        int star = save.getCounterMap("neko_star", uk, save.isFullTest() ? 5 : 1);
        int maxHp = builders.computeNekoMaxHp(save, nekoType, star);
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = builders.computeNekoHpRecoverPerTick(save, nekoType);
        int curHp = save.getCounterMap("neko_hp", uk, maxHp);
        long hpTs = save.getLongCounterMap("neko_hp_ts", uk, 0L);
        if (curHp < maxHp && hpTs > 0L && now > hpTs) {
            long ticks = (now - hpTs) / hpCircle;
            if (ticks > 0L) {
                curHp = (int) Math.min(maxHp, curHp + ticks * hpAdd);
                hpTs += ticks * hpCircle;
            }
        }
        if (curHp < cost) return false;
        int nextHp = curHp - cost;
        save.setCounterMap("neko_hp", uk, nextHp);
        if (curHp >= maxHp || hpTs <= 0L) {
            save.setLongCounterMap("neko_hp_ts", uk, now);
        } else {
            save.setLongCounterMap("neko_hp_ts", uk, hpTs);
        }
        return true;
    }

    protected void restoreNekoHp(LocalSave save, long uid, int add, long now) {
        if (add <= 0) return;
        int nekoType = (int) (uid > 10000 ? uid / 1000 : uid);
        String uk = String.valueOf(uid);
        int star = save.getCounterMap("neko_star", uk, save.isFullTest() ? 5 : 1);
        int bornLimit = builders.computeNekoMaxHp(save, nekoType, star);
        int hardMax = Math.max(bornLimit, tables.commonInt("NEKO_HP_MAX_LIMIT", 5000));
        int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
        int hpAdd = builders.computeNekoHpRecoverPerTick(save, nekoType);
        int curHp = save.getCounterMap("neko_hp", uk, bornLimit);
        long hpTs = save.getLongCounterMap("neko_hp_ts", uk, 0L);
        if (curHp < bornLimit && hpTs > 0L && now > hpTs) {
            long ticks = (now - hpTs) / hpCircle;
            if (ticks > 0L) {
                curHp = (int) Math.min(bornLimit, curHp + ticks * hpAdd);
                hpTs += ticks * hpCircle;
            }
        }
        int nextHp = Math.min(hardMax, curHp + add);
        save.setCounterMap("neko_hp", uk, nextHp);
        save.setLongCounterMap("neko_hp_ts", uk, nextHp >= bornLimit ? now : (hpTs > 0L ? hpTs : now));
    }


    protected boolean ensureDailyReset(LocalSave save) {
        String today = java.time.LocalDate.now().toString();
        String last = save.getString("last_daily_reset_date", "");
        if (today.equals(last)) return false;
        save.put("last_daily_reset_date", today);
        if (!Compat.isBlank(last)) {
            int curDays = save.getInt("days", save.isFullTest() ? 7 : 1);
            save.put("days", (long) (curDays + 1));
            save.put("pedometer_today_step", 0L);
            save.put("alchemy_daily_times", 0L);
            save.put("neko_touch_used", new LinkedHashMap<>());
            save.put("neko_prop_drop_used", new LinkedHashMap<>());
            save.put("ar_photo_daily", new LinkedHashMap<>());
            save.put("ar_gold_daily", new LinkedHashMap<>());
            save.put("give_photo_daily", new LinkedHashMap<>());
            save.put("visit_recharge_daily", new LinkedHashMap<>());
            save.put("company_gift_daily", new LinkedHashMap<>());
            save.put("video_upload_used", new LinkedHashMap<>());
            save.put("video_item_add_daily", new LinkedHashMap<>());
            save.put("arena_refresh_daily", new LinkedHashMap<>());
            save.put("daily_arena", new LinkedHashMap<>());
            save.put("color_egg_daily", new LinkedHashMap<>());
            save.put("function_color_egg_daily", new LinkedHashMap<>());
            save.put("daily_quest_progress", new LinkedHashMap<>());
            save.put("daily_quest_rewarded", new LinkedHashMap<>());
            save.put("daily_random_event_used", new LinkedHashMap<>());
            save.put("daily_shop_event_used", new LinkedHashMap<>());
            save.put("daily_random_plot_used", new LinkedHashMap<>());
            save.put("daily_sms_plot_used", new LinkedHashMap<>());
            save.put("daily_scene_plot_used", new LinkedHashMap<>());
            save.put("daily_gift_used", new LinkedHashMap<>());
            save.put("daily_visit_gift_count", 0L);
            save.put("daily_visit_return_gift_count", 0L);
            save.put("daily_arena_dance_used", new LinkedHashMap<>());
            save.put("daily_snow_dance_used", new LinkedHashMap<>());
            save.put("daily_travel_gift_speedup_used", new LinkedHashMap<>());
            save.put("shop_bought", new LinkedHashMap<>());
            save.put("dance_class_refresh_count", 0L);
            save.put("work_refresh_left", (long) tables.commonInt("WORK_REFRESH_COUNT_MAX", 3));
            System.out.printf("[DAILY-RESET] Reset daily counters for date=%s (prev=%s)%n", today, last);
            return true;
        }
        return false;
    }

    protected boolean isFormSignOwned(LocalSave save, GameTables.FormSignCfg fsc) {
        if (fsc == null) return false;
        if (save.isFullTest()) return true;
        return save.getIntList("unlocked_fashions", Compat.listOf()).contains(fsc.formId())
                || (fsc.nekoId() > 0 && save.getIntList("unlocked_forms_" + fsc.nekoId(), Compat.listOf()).contains(fsc.formId()));
    }

    protected void incrementFormDailySignIfOwned(LocalSave save) {
        GameTables.FormSignCfg fsc = tables.formSignConfig;
        if (!isFormSignOwned(save, fsc)) return;
        int cur = save.getInt("form_daily_sign_count", 0);
        if (cur < fsc.requiredDays()) {
            save.put("form_daily_sign_count", (long) (cur + 1));
        }
    }

    public record RetReward(int type, int param, int count, int effCfgId) {}

    public record PendingTravelData(long rid, long nekoUid, int nekoTypeId, long ts, int tutorialId,
                                     int groupId, int stage, int distance, int coins, int favor,
                                     List<Integer> photoIds, List<GameTables.CostItem> props,
                                     List<Integer> specIds, int catId, int suitPropId, int cgId,
                                     int suitId, List<Integer> fashions, List<RetReward> retRewards) {
        public PendingTravelData(long rid, long nekoUid, int nekoTypeId, long ts, int tutorialId,
                          int groupId, int stage, int distance, int coins, int favor,
                          List<Integer> photoIds, List<GameTables.CostItem> props) {
            this(rid, nekoUid, nekoTypeId, ts, tutorialId, groupId, stage, distance, coins, favor,
                    photoIds, props, Compat.listOf(), 0, 0, 0, 0, Compat.listOf(), Compat.listOf());
        }
        public PendingTravelData(long rid, long nekoUid, int nekoTypeId, long ts, int tutorialId,
                          int groupId, int stage, int distance, int coins, int favor,
                          List<Integer> photoIds, List<GameTables.CostItem> props,
                          List<Integer> specIds, int catId, int suitPropId, int cgId) {
            this(rid, nekoUid, nekoTypeId, ts, tutorialId, groupId, stage, distance, coins, favor,
                    photoIds, props, specIds, catId, suitPropId, cgId, 0, Compat.listOf(), Compat.listOf());
        }
    }

    public record ClaimTravelOutcome(int claimedCount, int beforeExploration, List<byte[]> awardBytes,
                                      List<Integer> newlyUnlockedPhotos, List<Integer> updatedPhotoIds,
                                      Map<Integer, Integer> changedProps, List<byte[]> retAwardBytes) {
        public ClaimTravelOutcome(int claimedCount, int beforeExploration, List<byte[]> awardBytes,
                           List<Integer> newlyUnlockedPhotos, List<Integer> updatedPhotoIds,
                           Map<Integer, Integer> changedProps) {
            this(claimedCount, beforeExploration, awardBytes, newlyUnlockedPhotos, updatedPhotoIds, changedProps, Compat.listOf());
        }
    }

    protected long resolveFallbackTravelNekoUid(LocalSave save) {
        if (!save.isFullTest() && save.getEntrustQuestId() == tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3)) {
            int fakeNeko = tables.commonInt("FAKE_TRAVEL_NEKO_ID", 1010);
            return (long) fakeNeko * 1000L + 1L;
        }
        return save.getMasterNekoUid();
    }

    protected long tutorialMailRid(int tutId) {
        return tutId == 1 ? (10001L + tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3)) : (10000L + tutId);
    }

    protected void queueTutorialTravelMailByRow(LocalSave save, GameTables.TravelTutorialRewardCfg tut, long now) {
        if (tut == null) return;
        String claimKey = "tut_travel_" + tut.id();
        if (save.getCounterMap("one_shot_claimed", claimKey, 0) > 0) return;
        long rid = tutorialMailRid(tut.id());
        String rk = String.valueOf(rid);
        if (save.getLongCounterMap("pending_travel_rewards", rk, 0L) > 0L) return;
        long nekoUid = (long) Math.max(1000, tut.nekoId()) * 1000L + 1L;
        save.setLongCounterMap("pending_travel_rewards", rk, nekoUid);
        save.setStringMapVal("pending_travel_records", rk, tut.id() + "|" + now);
    }


    protected boolean ensureTutorialTravelBaseline(LocalSave save, long now) {
        if (save.isFullTest()) return false;
        int qid = save.getEntrustQuestId();
        int comebackQid = tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3);
        List<Integer> finished = save.getIntList("entrust_finished_quests", Compat.listOf());
        boolean changed = false;
        // Row 1 retroactive settlement if past Q3
        if (((qid == comebackQid && !hasUnfinishedEntrustType(save, 44)) || qid > comebackQid)
                && save.getCounterMap("one_shot_claimed", "tut_travel_1", 0) == 0) {
            PendingTravelData tutRec = resolvePendingTravelData(save, tutorialMailRid(1), resolveFallbackTravelNekoUid(save), now);
            save.removeCounterMapKey("pending_travel_rewards", String.valueOf(tutRec.rid()));
            save.setStringMapVal("pending_travel_records", String.valueOf(tutRec.rid()), null);
            applyTravelRewardClaim(save, tutRec, now);
            changed = true;
        }
        // Rows 1..6: queue any unlocked tutorial travel reward mail whose condition has already passed
        for (GameTables.TravelTutorialRewardCfg tut : tables.travelTutorialRewards.values()) {
            if (save.getCounterMap("one_shot_claimed", "tut_travel_" + tut.id(), 0) > 0) continue;
            boolean prereqDone = (tut.endType() == 0 && (finished.contains(tut.endId()) || (qid > 0 && qid > tut.endId()) || qid == 0))
                    || (tut.endType() == 1 && save.getCounterMap("quest_group_claimed", String.valueOf(tut.endId()), 0) > 0);
            if (prereqDone) {
                queueTutorialTravelMailByRow(save, tut, now);
            }
        }
        return changed;
    }

    protected PendingTravelData resolvePendingTravelData(LocalSave save, long rid, long nekoUid, long now) {
        String rk = String.valueOf(rid);
        String encoded = save.getStringMapVal("pending_travel_records", rk, "");
        int barIdx = encoded.indexOf('|');
        if (barIdx > 0 && !encoded.contains(";")) {
            try {
                int tutId = Integer.parseInt(encoded.substring(0, barIdx));
                long ts = Long.parseLong(encoded.substring(barIdx + 1));
                if (tutId > 0) return buildTutorialPendingData(tutId, rid, ts);
            } catch (Exception ignored) {}
        }
        if (!encoded.isEmpty() && encoded.contains(";")) {
            String[] p = encoded.split(";", -1);
            try {
                int tutId = Integer.parseInt(p[0]);
                int gid = Integer.parseInt(p[1]);
                int stage = Integer.parseInt(p[2]);
                long ts = Long.parseLong(p[3]);
                int coins = Integer.parseInt(p[4]);
                int favor = Integer.parseInt(p[5]);
                List<Integer> pids = new ArrayList<>();
                if (!p[6].isEmpty()) {
                    for (String s : p[6].split(",")) pids.add(Integer.parseInt(s));
                }
                List<GameTables.CostItem> props = new ArrayList<>();
                if (p.length > 7 && !p[7].isEmpty()) {
                    for (String s : p[7].split(",")) {
                        String[] kv = s.split(":");
                        if (kv.length == 2) props.add(new GameTables.CostItem(3, Integer.parseInt(kv[0]), Integer.parseInt(kv[1])));
                    }
                }
                List<Integer> specIds = new ArrayList<>();
                int catId = 0, suitPropId = 0, cgId = 0;
                if (tutId < 0) {
                    GameTables.TravelTimesRewardCfg tr = tables.travelTimesRewards.stream()
                            .filter(x -> x.id() == -tutId).findFirst().orElse(null);
                    if (tr != null) {
                        specIds = tr.specIds();
                        catId = tr.catId();
                        cgId = tr.cgId();
                    }
                }
                int dist = (p.length > 8 && !p[8].isEmpty()) ? Math.max(50, Integer.parseInt(p[8]))
                        : (pids.isEmpty() ? 50 : Math.max(50, tables.photoGroupsByPhotoId.getOrDefault(pids.get(0),
                        new GameTables.PhotoGroupCfg(0, 0, 0, gid, stage, 15, 0, "", 1, 1, 0, 50)).distance()));
                if (p.length > 9 && !p[9].isEmpty()) {
                    int parsedCg = Integer.parseInt(p[9]);
                    if (parsedCg > 0) cgId = parsedCg;
                }
                int suitId = (p.length > 10 && !p[10].isEmpty()) ? Integer.parseInt(p[10]) : 0;
                List<Integer> fashions = new ArrayList<>();
                if (p.length > 11 && !p[11].isEmpty()) {
                    for (String s : p[11].split(",")) {
                        if (!s.isEmpty()) fashions.add(Integer.parseInt(s));
                    }
                }
                List<RetReward> retRewards = new ArrayList<>();
                if (p.length > 12 && !p[12].isEmpty()) {
                    for (String s : p[12].split(",")) {
                        String[] kv = s.split(":");
                        if (kv.length >= 4) {
                            retRewards.add(new RetReward(Integer.parseInt(kv[0]), Integer.parseInt(kv[1]),
                                    Integer.parseInt(kv[2]), Integer.parseInt(kv[3])));
                        }
                    }
                }
                int nekoTypeId = (int) (nekoUid > 10000L ? nekoUid / 1000L : nekoUid);
                return new PendingTravelData(rid, nekoUid, nekoTypeId, ts, tutId, gid, stage, dist, coins, favor,
                        pids, props, specIds, catId, suitPropId, cgId, suitId, Compat.copyList(fashions), Compat.copyList(retRewards));
            } catch (Exception ignored) {}
        }
        if (!save.isFullTest() && save.getEntrustQuestId() == tables.commonInt("FAKE_TRAVEL_COME_BACK_ENTRUST_ID", 3)
                && save.getCounterMap("one_shot_claimed", "tut_travel_1", 0) == 0) {
            return buildTutorialPendingData(1, rid, now - 60L);
        }
        int nekoTypeId = (int) (nekoUid > 10000L ? nekoUid / 1000L : nekoUid);
        int star = Math.max(1, Math.min(5, save.getCounterMap("neko_star", String.valueOf(nekoUid), 1)));
        int coins = tables.travelBaseRevenue.getOrDefault(star, 81);
        int gid = save.getInt("default_travel_group", tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
        long ts = rid > 10_000_000_000L ? (rid / 10000L) : (now - 60L);
        return new PendingTravelData(rid, nekoUid, nekoTypeId, Math.min(ts, now), 0, gid, 1, 50, coins, 1, Compat.listOf(), Compat.listOf());
    }

    protected PendingTravelData buildTutorialPendingData(int tutId, long rid, long ts) {
        GameTables.TravelTutorialRewardCfg tut = tables.travelTutorialRewards.get(tutId);
        int nekoId = tut != null ? tut.nekoId() : tables.commonInt("FAKE_TRAVEL_NEKO_ID", 1010);
        int routeId = tut != null ? tut.routeId() : tables.commonInt("TRAVEL_BASIC_ROUTE", 5);
        int photoId = tut != null ? tut.photoId() : (tutId == 1 ? 8075 : 0);
        int favor = tut != null ? Math.max(1, tut.favor()) : 1;
        List<GameTables.CostItem> props = tut != null ? tut.props() : Compat.listOf();
        List<Integer> specIds = tut != null ? tut.specIds() : Compat.listOf();
        int catId = tut != null ? tut.catId() : 0;
        int suitPropId = tut != null ? tut.suitPropId() : 0;
        int cgId = tut != null ? tut.cgId() : 0;
        int coinReward = tables.travelBaseRevenue.getOrDefault(1, 81);
        List<Integer> photos = photoId > 0 ? Compat.listOf(photoId) : Compat.listOf();
        int dist = photoId > 0 && tables.photoGroupsByPhotoId.containsKey(photoId)
                ? tables.photoGroupsByPhotoId.get(photoId).distance() : 50;
        return new PendingTravelData(rid, (long) nekoId * 1000L + 1L, nekoId, ts, tutId, routeId, 1, dist,
                coinReward, favor, photos, props, specIds, catId, suitPropId, cgId);
    }

    protected List<byte[]> buildPendingAwardPreview(LocalSave save, PendingTravelData rec) {
        List<byte[]> awards = new ArrayList<>();
        if (rec.coins() > 0) awards.add(builders.buildRewardData(1, 1, rec.coins()));
        for (GameTables.CostItem p : rec.props()) awards.add(builders.buildRewardData(3, p.param(), p.count()));
        for (int sid : rec.specIds()) awards.add(builders.buildRewardData(3, sid, 1));
        if (rec.catId() > 0) awards.add(builders.buildRewardData(4, rec.catId(), 1));
        if (rec.suitPropId() > 0) awards.add(builders.buildRewardData(3, rec.suitPropId(), 1));
        if (rec.favor() > 0 && isNekoOwned(save, rec.nekoTypeId())) awards.add(builders.buildRewardData(7, rec.nekoTypeId(), rec.favor()));
        for (int pid : rec.photoIds()) awards.add(builders.buildRewardData(5, pid, 1, pid));
        return awards;
    }

    protected ProtoWire.Writer buildTravelRewardDataMsg(LocalSave save, PendingTravelData rec) {
        int beforeExp = builders.computeRouteExploration(save, rec.groupId(), builders.collectOwnedPhotosInGroup(save, rec.groupId()));
        ProtoWire.Writer mail = ProtoWire.writer()
                .writeInt(1, rec.nekoUid())
                .writeInt(2, rec.rid())
                .writeInt(3, rec.ts())
                .writeInt(6, 0)
                .writeInt(10, rec.groupId())
                .writeInt(11, beforeExp)
                .writeInt(13, rec.stage())
                .writeInt(18, rec.distance())
                .writeInt(19, rec.suitId())
                .writeInt(22, rec.nekoTypeId())
                .writeInt(23, rec.cgId());
        for (RetReward rr : rec.retRewards()) {
            mail.writeBytes(15, builders.buildRewardData(rr.type(), rr.param(), rr.count(), rr.effCfgId()));
        }
        for (int fid : rec.fashions()) {
            if (fid > 0) mail.writeInt(17, fid);
        }
        for (int idx = 0; idx < rec.photoIds().size(); idx++) {
            int pid = rec.photoIds().get(idx);
            boolean isNew = save.getCounterMap("travel_photos", String.valueOf(pid), 0) == 0;
            mail.writeMsg(12, ProtoWire.writer()
                    .writeInt(1, rec.rid() * 100L + idx + 1L)
                    .writeInt(2, pid)
                    .writeInt(3, 10101)
                    .writeInt(4, rec.ts())
                    .writeInt(5, isNew ? 1 : 0)
                    .writeInt(6, 1));
        }
        for (byte[] rw : buildPendingAwardPreview(save, rec)) mail.writeBytes(14, rw);
        return mail;
    }

    protected ClaimTravelOutcome applyTravelRewardClaim(LocalSave save, PendingTravelData rec, long now) {
        int beforeExp = builders.computeRouteExploration(save, rec.groupId(), builders.collectOwnedPhotosInGroup(save, rec.groupId()));
        List<byte[]> awardBytes = new ArrayList<>();
        List<Integer> newPhotos = new ArrayList<>();
        List<Integer> updatedPhotos = new ArrayList<>();
        Map<Integer, Integer> changedProps = new LinkedHashMap<>();
        int defCnt = defaultPropCount(save);
        if (rec.coins() > 0) {
            save.addAssetDelta(1, rec.coins());
            awardBytes.add(builders.buildRewardData(1, 1, rec.coins()));
        }
        for (GameTables.CostItem p : rec.props()) {
            int cur = save.getPropCount(p.param(), defCnt) + p.count();
            save.setCounterMap("backpack", String.valueOf(p.param()), cur);
            changedProps.put(p.param(), cur);
            awardBytes.add(builders.buildRewardData(3, p.param(), p.count()));
        }
        for (int sid : rec.specIds()) {
            if (sid <= 0) continue;
            int cur = save.getPropCount(sid, defCnt) + 1;
            save.setCounterMap("backpack", String.valueOf(sid), cur);
            changedProps.put(sid, cur);
            awardBytes.add(builders.buildRewardData(3, sid, 1));
        }
        if (rec.catId() > 0) {
            int placedSlot = findIdleCatterySlot(save);
            if (placedSlot >= 0) {
                clearCatterySlot(save, String.valueOf(placedSlot), 1, rec.catId()); // CS_UNHATCHED
                awardBytes.add(builders.buildCatRewardData(rec.catId(), 1, placedSlot));
            } else {
                save.incrementCounterMap("cat_repo", String.valueOf(rec.catId()), 1, 0);
            }
        }
        if (rec.suitPropId() > 0) {
            int cur = save.getPropCount(rec.suitPropId(), defCnt) + 1;
            save.setCounterMap("backpack", String.valueOf(rec.suitPropId()), cur);
            changedProps.put(rec.suitPropId(), cur);
            GameTables.PropCfg pc = tables.propConfigs.get(rec.suitPropId());
            if (pc != null && pc.propType() == 30) {
                save.addUniqueInt("unlocked_treasures", rec.suitPropId());
            } else if (pc != null && pc.propType() == 9) {
                save.addUniqueInt("unlocked_fashions", rec.suitPropId());
                syncFashionCollectionProgress(save, rec.suitPropId());
            }
            awardBytes.add(builders.buildRewardData(3, rec.suitPropId(), 1));
        }
        if (rec.cgId() > 0) {
            save.addUniqueInt("unlocked_cgs", rec.cgId());
            save.addKv(1, Compat.listOf(rec.cgId()));
        }
        List<byte[]> retAwardBytes = new ArrayList<>();
        for (RetReward rr : rec.retRewards()) {
            if (rr.count() <= 0) continue;
            if (rr.type() == 3 && rr.param() > 0) {
                int cur = save.getPropCount(rr.param(), defCnt) + rr.count();
                save.setCounterMap("backpack", String.valueOf(rr.param()), cur);
                changedProps.put(rr.param(), cur);
            } else if (rr.type() == 1) {
                save.addAssetDelta(1, rr.count());
            } else if (rr.type() == 2) {
                save.addAssetDelta(2, rr.count());
            }
            retAwardBytes.add(builders.buildRewardData(rr.type(), rr.param(), rr.count(), rr.effCfgId()));
        }
        if (rec.favor() > 0 && isNekoOwned(save, rec.nekoTypeId())) {
            save.incrementCounterMap("neko_favor", String.valueOf(rec.nekoUid()), rec.favor(), 0);
            awardBytes.add(builders.buildRewardData(7, rec.nekoTypeId(), rec.favor()));
        }
        for (int pid : rec.photoIds()) {
            if (pid <= 0) continue;
            int prevCnt = save.getCounterMap("travel_photos", String.valueOf(pid), 0);
            if (prevCnt == 0) newPhotos.add(pid);
            recordTravelPhoto(save, rec.nekoTypeId(), pid, 1);
            updatedPhotos.add(pid);
            save.addUniqueInt("route_scene_nekos_" + rec.groupId() + "_" + pid, rec.nekoTypeId());
            awardBytes.add(builders.buildRewardData(5, pid, 1, pid));
            GameTables.PhotoGroupCfg pcfg = tables.photoGroupsByPhotoId.get(pid);
            int pgGid = pcfg != null ? pcfg.groupId() : rec.groupId();
            int newExp = builders.computeRouteExploration(save, pgGid, builders.collectOwnedPhotosInGroup(save, pgGid));
            save.setCounterMap("route_exploration", String.valueOf(pgGid), newExp);
        }
        if (!rec.photoIds().isEmpty() && save.getLong("travel_route_gift_last_ts", 0L) <= 0L) {
            save.put("travel_route_gift_last_ts", now);
        }
        if (rec.tutorialId() > 0) {
            save.setCounterMap("one_shot_claimed", "tut_travel_" + rec.tutorialId(), 1);
        }
        return new ClaimTravelOutcome(1, beforeExp, awardBytes, newPhotos, updatedPhotos, changedProps, retAwardBytes);
    }


    protected void settleFinishedTravels(LocalSave save, long now) {
        Map<String, Long> active = save.getCounterMapSnapshot("neko_travel_end");
        for (Map.Entry<String, Long> e : active.entrySet()) {
            long endT = e.getValue();
            if (endT > 0L && now >= endT) {
                try {
                    long uid = Long.parseLong(e.getKey());
                    int nkType = (int) (uid > 10000L ? uid / 1000L : uid);
                    save.removeCounterMapKey("neko_travel_end", e.getKey());
                    save.setCounterMap("neko_state", e.getKey(), 0);
                    consumeOneTravelBento(save, uid);
                    long rid = endT * 10000L + (Math.abs(uid / 1000L) % 10000L);
                    String rk = String.valueOf(rid);
                    save.setLongCounterMap("pending_travel_rewards", rk, uid);
                    int gid = save.getCounterMap("travel_group", e.getKey(),
                            save.getInt("default_travel_group", tables.commonInt("TRAVEL_BASIC_ROUTE", 5)));
                    if (!tables.travelRouteGroups.containsKey(gid)) gid = tables.commonInt("TRAVEL_BASIC_ROUTE", 5);
                    PayloadBuilders.TravelBonus travelBonus = builders.computeTravelBonus(save, uid, gid);
                    PayloadBuilders.SuitBonus suitBonus = builders.resolveWornSuitEffects(save, nkType);
                    int freq = save.incrementCounterMap("travel_group_count", String.valueOf(gid), 1, 0);
                    List<GameTables.PhotoGroupCfg> owned = builders.collectOwnedPhotosInGroup(save, gid);
                    int stage = Math.max(1, builders.computeRouteUnlockedStage(save, gid, owned));
                    int star = Math.max(1, Math.min(5, save.getCounterMap("neko_star", String.valueOf(uid), 1)));
                    double baseBagVal = Math.max(1.0, tables.commonInt("TRAVEL_LUGGAGE_BASIC_VALUE", 15));
                    int coins = (int) Math.max(1, Math.round(tables.travelBaseRevenue.getOrDefault(star, 81)
                            * travelBonus.stayFactor() * (travelBonus.basicValue() / baseBagVal)));
                    GameTables.TravelTimesRewardCfg trMatch = null;
                    for (GameTables.TravelTimesRewardCfg tr : tables.travelTimesRewards) {
                        if (tr.groupId() == gid && tr.frequency() == freq) {
                            trMatch = tr;
                            break;
                        }
                    }
                    int rolledPhoto = (trMatch != null && trMatch.photoId() > 0)
                            ? trMatch.photoId() : pickTravelPhoto(save, gid, stage, suitBonus.unknownPhotoPct());
                    List<Integer> rolledPhotos = new ArrayList<>();
                    if (rolledPhoto > 0) {
                        rolledPhotos.add(rolledPhoto);
                        if (suitBonus.extraPhotoPct() > 0 && ThreadLocalRandom.current().nextInt(100) < suitBonus.extraPhotoPct()) {
                            int extraPhoto = pickTravelPhoto(save, gid, stage, suitBonus.unknownPhotoPct());
                            if (extraPhoto > 0) rolledPhotos.add(extraPhoto);
                        }
                    }
                    StringBuilder pidSb = new StringBuilder();
                    for (int pId : rolledPhotos) {
                        if (pidSb.length() > 0) pidSb.append(",");
                        pidSb.append(pId);
                    }
                    String pidStr = pidSb.toString();
                    int basePhotoDist = rolledPhoto > 0
                            ? Math.max(50, tables.photoGroupsByPhotoId.getOrDefault(rolledPhoto,
                            new GameTables.PhotoGroupCfg(0, 0, 0, gid, stage, 15, 0, "", 1, 1, 0, 50)).distance())
                            : 50;
                    int dist = Math.max(50, basePhotoDist + travelBonus.extraDist());
                    StringBuilder propSb = new StringBuilder();
                    if (trMatch != null && !trMatch.props().isEmpty()) {
                        for (GameTables.CostItem p : trMatch.props()) {
                            if (propSb.length() > 0) propSb.append(",");
                            propSb.append(p.param()).append(":").append(p.count());
                        }
                    } else {
                        List<GameTables.TravelRouteNodeCfg> nodes = tables.travelRouteNodesByGroup.getOrDefault(gid, Compat.listOf());
                        int extraDrops = travelBonus.stayFactor() > 1.0 ? Math.max(1, (int) Math.floor(travelBonus.stayFactor() - 1.0)) : 0;
                        int maxPicks = 1 + extraDrops;
                        List<Integer> specPool = new ArrayList<>();
                        for (GameTables.TravelRouteNodeCfg n : nodes) {
                            if (n.stage() <= stage && n.lowSpec() > 0) specPool.add(n.lowSpec());
                        }
                        if (specPool.isEmpty()) {
                            for (GameTables.TravelRouteNodeCfg n : nodes) {
                                if (n.stage() <= stage && n.midSpec() > 0) specPool.add(n.midSpec());
                            }
                        }
                        if (specPool.isEmpty()) {
                            for (GameTables.TravelRouteNodeCfg n : nodes) {
                                if (n.stage() <= stage && n.highSpec() > 0) specPool.add(n.highSpec());
                            }
                        }
                        Collections.shuffle(specPool, ThreadLocalRandom.current());
                        int foodAllPct = suitBonus.foodRatePctByType().getOrDefault(-1, 0);
                        int pickedCnt = Math.min(maxPicks, specPool.size());
                        for (int i = 0; i < pickedCnt; i++) {
                            int qty = foodAllPct > 0 ? Math.max(1, (int) Math.round(1.0 + foodAllPct / 100.0)) : 1;
                            if (propSb.length() > 0) propSb.append(",");
                            propSb.append(specPool.get(i)).append(":").append(qty);
                        }
                    }
                    // TET_TRAVEL_DIS_DROP(86): desc "20个/(10000/rate)距离" => (dist * rate) / 500
                    for (int[] bonusDrop : builders.resolveTravelDisDropBonuses(save, nkType, gid)) {
                        int rolls = Math.min(20, (dist * bonusDrop[0]) / 500);
                        for (int r = 0; r < rolls; r++) {
                            for (GameTables.CostItem d : tables.rollDropPackage(bonusDrop[1])) {
                                if (d.type() == 3 && d.param() > 0 && d.count() > 0) {
                                    if (propSb.length() > 0) propSb.append(",");
                                    propSb.append(d.param()).append(":").append(d.count());
                                }
                            }
                        }
                    }
                    int tutTag = trMatch != null ? -trMatch.id() : 0;
                    int fav = trMatch != null ? Math.max(1, trMatch.favor()) : 1;
                    int wishId = builders.resolveNekoTravelWishId(save, nkType);
                    GameTables.TravelWishCfg wcfg = wishId > 0 ? tables.travelWishConfigs.get(wishId) : null;
                    if (wcfg != null && (gid == wcfg.travelGroupId()
                            || save.getCounterMap(luggageKey(uid, 1), String.valueOf(wcfg.travelItemId()), 0) > 0)) {
                        List<Integer> pkgs = tables.travelWishRewardPkgsByGroup.getOrDefault(wcfg.travelGroupId(), Compat.listOf());
                        if (!pkgs.isEmpty()) {
                            int pkgId = pkgs.get(ThreadLocalRandom.current().nextInt(pkgs.size()));
                            for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                                if (d.type() == 3 && d.param() > 0 && d.count() > 0) {
                                    if (propSb.length() > 0) propSb.append(",");
                                    propSb.append(d.param()).append(":").append(d.count());
                                } else if (d.type() == 1 && d.count() > 0) {
                                    coins += d.count();
                                } else if (d.type() == 7 && d.count() > 0) {
                                    fav += d.count();
                                }
                            }
                        }
                        save.setCounterMap("neko_travel_wish", String.valueOf(nkType), tables.nextTravelWishId(wishId));
                    }
                    int rolledCg = (trMatch != null && trMatch.cgId() > 0) ? trMatch.cgId() : 0;
                    if (rolledCg == 0) {
                        for (GameTables.CgUnlockCfg cgc : tables.travelCgUnlockConfigs) {
                            if (save.getUnlockedCgIds().contains(cgc.id())) continue;
                            if (cgc.c1() == 8 && cgc.c1p1() != nkType) continue;
                            if (cgc.c2() == 7 && cgc.c2p1() != gid) continue;
                            if (cgc.c3() == 9 && dist < cgc.c3p1()) continue;
                            int failCnt = save.getCounterMap("travel_cg_fail", String.valueOf(cgc.id()), 0);
                            double prob = cgc.prob() > 0f ? cgc.prob() : (cgc.floor() > 0 ? 1.0 / cgc.floor() : 0.05);
                            if ((cgc.floor() > 0 && failCnt + 1 >= cgc.floor()) || ThreadLocalRandom.current().nextDouble() < prob) {
                                rolledCg = cgc.id();
                                save.setCounterMap("travel_cg_fail", String.valueOf(cgc.id()), 0);
                                break;
                            } else {
                                save.setCounterMap("travel_cg_fail", String.valueOf(cgc.id()), failCnt + 1);
                            }
                        }
                    }
                    StringBuilder fashSb = new StringBuilder();
                    for (int fid : save.getWearingFashions(nkType, 1)) {
                        if (fid > 0) {
                            if (fashSb.length() > 0) fashSb.append(",");
                            fashSb.append(fid);
                        }
                    }
                    StringBuilder retSb = new StringBuilder();
                    for (GameTables.FashionCollectionEffCfg fce : suitBonus.dropEffs()) {
                        for (GameTables.CostItem d : tables.rollDropPackage(fce.param1())) {
                            if (d.count() > 0) {
                                if (retSb.length() > 0) retSb.append(",");
                                retSb.append(d.type()).append(":").append(d.param()).append(":").append(d.count()).append(":").append(fce.id());
                            }
                        }
                    }
                    save.setStringMapVal("pending_travel_records", rk,
                            tutTag + ";" + gid + ";" + stage + ";" + Math.min(endT, now) + ";" + coins + ";" + fav + ";"
                                    + pidStr + ";" + propSb + ";" + dist + ";" + rolledCg + ";" + suitBonus.suitId()
                                    + ";" + fashSb + ";" + retSb);
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    protected int pickTravelPhoto(LocalSave save, int gid, int maxStage, int unknownPhotoPct) {
        List<GameTables.PhotoGroupCfg> pool = new ArrayList<>();
        int totalWeight = 0;
        for (GameTables.PhotoGroupCfg pg : tables.photoGroupsByGroup.getOrDefault(gid, Compat.listOf())) {
            if (pg.stage() > maxStage) continue;
            boolean unowned = save.getCounterMap("travel_photos", String.valueOf(pg.photoId()), 0) == 0;
            int baseW = unowned && pg.firstWeight() > 0 ? pg.firstWeight() * 3 : Math.max(1, pg.weight());
            int w = Math.max(1, (unowned && unknownPhotoPct > 0)
                    ? (int) Math.round(baseW * (100.0 + unknownPhotoPct) / 100.0) : baseW);
            pool.add(pg);
            totalWeight += w;
        }
        if (pool.isEmpty() || totalWeight <= 0) return 0;
        int roll = ThreadLocalRandom.current().nextInt(totalWeight);
        int acc = 0;
        for (GameTables.PhotoGroupCfg pg : pool) {
            boolean unowned = save.getCounterMap("travel_photos", String.valueOf(pg.photoId()), 0) == 0;
            int baseW = unowned && pg.firstWeight() > 0 ? pg.firstWeight() * 3 : Math.max(1, pg.weight());
            int w = Math.max(1, (unowned && unknownPhotoPct > 0)
                    ? (int) Math.round(baseW * (100.0 + unknownPhotoPct) / 100.0) : baseW);
            acc += w;
            if (roll < acc) return pg.photoId();
        }
        return pool.get(0).photoId();
    }

    protected boolean advanceDailyQuestByType(LocalSave save, int dqType, int delta) {
        boolean changed = false;
        for (GameTables.DailyQuestCfg dq : tables.dailyQuests.values()) {
            if (dq.type() != dqType) continue;
            String qk = String.valueOf(dq.id());
            int cur = save.getCounterMap("daily_quest_progress", qk, 0);
            if (cur < dq.targetValue()) {
                int next = Math.min(dq.targetValue(), cur + Math.max(1, delta));
                if (next != cur) {
                    save.setCounterMap("daily_quest_progress", qk, next);
                    changed = true;
                }
            }
        }
        return changed;
    }


    // ==================== 原表驱动核心与新协议实现 ====================


    protected int[] rollJackpotReward(int jackpotId) {
        List<GameTables.JackpotEntry> pool = tables.jackpotsById.get(jackpotId);
        if (pool == null || pool.isEmpty()) {
            for (List<GameTables.JackpotEntry> v : tables.jackpotsById.values()) {
                if (!v.isEmpty()) { pool = v; break; }
            }
        }
        if (pool == null || pool.isEmpty()) return new int[]{14, LocalSave.STARTER_NEKO_TYPE_ID, 1};
        long sum = 0;
        for (GameTables.JackpotEntry e : pool) {
            if (e.basicWeight() > 0) sum += e.basicWeight();
        }
        GameTables.JackpotEntry chosen = null;
        if (sum > 0) {
            long pick = ThreadLocalRandom.current().nextLong(sum);
            long cur = 0;
            for (GameTables.JackpotEntry e : pool) {
                if (e.basicWeight() <= 0) continue;
                cur += e.basicWeight();
                if (pick < cur) { chosen = e; break; }
            }
        }
        if (chosen == null) chosen = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        int wNeko = Math.max(0, chosen.nkWeight());
        int wFash = Math.max(0, chosen.fashionsWeight());
        int wChip = Math.max(0, chosen.chipsWeight());
        int tot = wNeko + wFash + wChip;
        if (tot > 0) {
            int p = ThreadLocalRandom.current().nextInt(tot);
            if (p < wNeko && chosen.nekoId() > 0) {
                return new int[]{14, chosen.nekoId(), 1};
            }
            if (p < wNeko + wFash && !chosen.fashionsStr().isEmpty()) {
                int[] tr = parseTripletPick(chosen.fashionsStr());
                if (tr != null) return new int[]{18, tr[0], Math.max(1, tr[1])};
            }
            if (!chosen.chipsStr().isEmpty()) {
                int[] tr = parseTripletPick(chosen.chipsStr());
                if (tr != null) return new int[]{3, tr[0], Math.max(1, tr[1])};
            }
        }
        if (chosen.nekoId() > 0) return new int[]{14, chosen.nekoId(), 1};
        if (!chosen.fashionsStr().isEmpty()) {
            int[] tr = parseTripletPick(chosen.fashionsStr());
            if (tr != null) return new int[]{18, tr[0], Math.max(1, tr[1])};
        }
        if (!chosen.chipsStr().isEmpty()) {
            int[] tr = parseTripletPick(chosen.chipsStr());
            if (tr != null) return new int[]{3, tr[0], Math.max(1, tr[1])};
        }
        return new int[]{14, LocalSave.STARTER_NEKO_TYPE_ID, 1};
    }

    protected int[] parseTripletPick(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        List<int[]> list = new ArrayList<>();
        long sum = 0;
        for (String seg : raw.split(";")) {
            String t = seg.trim();
            if (t.isEmpty()) continue;
            String[] p = t.split(",");
            if (p.length >= 2) {
                try {
                    int id = Integer.parseInt(p[0].trim());
                    int cnt = Integer.parseInt(p[1].trim());
                    int w = p.length >= 3 ? Integer.parseInt(p[2].trim()) : 100;
                    if (id > 0 && w > 0) {
                        list.add(new int[]{id, cnt, w});
                        sum += w;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        if (list.isEmpty() || sum <= 0) return list.isEmpty() ? null : list.get(0);
        long pick = ThreadLocalRandom.current().nextLong(sum);
        long cur = 0;
        for (int[] e : list) {
            cur += e[2];
            if (pick < cur) return e;
        }
        return list.get(0);
    }


    protected static int secondsUntilDailyReset() {
        return Math.max(1, 86400 - LocalTime.now().toSecondOfDay());
    }


    protected static String luggageKey(long nkUid, int luggageType) {
        return luggageType <= 1 ? ("luggage_" + nkUid) : ("luggage_" + nkUid + "_" + luggageType);
    }

    protected long resolveTravelDurationSec(LocalSave save, long nkUid) {
        long overrideSec = Long.getLong("neko.travelDurationSec", 0L);
        if (overrideSec > 0L) return overrideSec;
        int minTime = tables.commonInt("TRAVEL_MIN_BASIC_TIME", 10440);
        // Scale 2.9h-3.5h table durations to ~5s in local offline mode, then apply TravelPropAdditionConfig speed/time additions
        long baseSec = Math.max(4L, Math.min(8L, minTime / 2000L));
        PayloadBuilders.TravelBonus travelBonus = builders.computeTravelBonus(save, nkUid);
        return Math.max(2L, Math.round(baseSec / (travelBonus.speedFactor() * travelBonus.timeFactor())));
    }


    protected void consumeOneTravelBento(LocalSave save, long uid) {
        String lk = luggageKey(uid, 1);
        Map<String, Long> items = save.getCounterMapSnapshot(lk);
        int consumePid = 0;
        for (Map.Entry<String, Long> e : items.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0L) continue;
            try {
                int pid = Integer.parseInt(e.getKey());
                GameTables.PropCfg pc = tables.propConfigs.get(pid);
                if (pc != null && pc.propType() == 1) { // IT_TRAVEL_BENTO
                    consumePid = pid;
                    break;
                }
                if (consumePid == 0 && pid > 0) consumePid = pid;
            } catch (NumberFormatException ignored) {}
        }
        if (consumePid > 0) {
            save.incrementCounterMap(lk, String.valueOf(consumePid), -1, 0);
        }
    }

    /** 根据 TravelAmuletItemConfig.bytes 与 TET_TRAVEL_DIR_WEIGHT(88) 加权解析目标旅行路线组 */
    protected int resolveTravelGroupId(LocalSave save, long nkUid, List<int[]> extraProps) {
        int nkType = (int) (nkUid > 10000L ? nkUid / 1000L : nkUid);
        List<int[]> candidates = new ArrayList<>();
        int totalWeight = 0;
        for (Map.Entry<String, Long> e : save.getCounterMapSnapshot(luggageKey(nkUid, 1)).entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0L) continue;
            try {
                int pid = Integer.parseInt(e.getKey());
                GameTables.TravelAmuletCfg ac = tables.travelAmulets.get(pid);
                if (ac != null && tables.travelRouteNodesByGroup.containsKey(ac.groupId())) {
                    int boostPct = builders.resolveTravelDirWeightBoostPct(save, nkType, ac.groupId());
                    int w = Math.max(1, (int) Math.round(ac.weight() * (100.0 + boostPct) / 100.0));
                    candidates.add(new int[]{ac.groupId(), w});
                    totalWeight += w;
                }
            } catch (NumberFormatException ignored) {}
        }
        if (extraProps != null) {
            for (int[] lp : extraProps) {
                if (lp.length < 2 || lp[0] <= 0 || lp[1] <= 0) continue;
                GameTables.TravelAmuletCfg ac = tables.travelAmulets.get(lp[0]);
                if (ac != null && tables.travelRouteNodesByGroup.containsKey(ac.groupId())) {
                    int boostPct = builders.resolveTravelDirWeightBoostPct(save, nkType, ac.groupId());
                    int w = Math.max(1, (int) Math.round(ac.weight() * (100.0 + boostPct) / 100.0));
                    candidates.add(new int[]{ac.groupId(), w});
                    totalWeight += w;
                }
            }
        }
        if (totalWeight > 0) {
            int roll = ThreadLocalRandom.current().nextInt(totalWeight);
            int acc = 0;
            for (int[] c : candidates) {
                acc += c[1];
                if (roll < acc) return c[0];
            }
            return candidates.get(candidates.size() - 1)[0];
        }
        int defGid = save.getInt("default_travel_group", tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
        List<int[]> dirCands = new ArrayList<>();
        int dirTotal = 0;
        for (int gid : tables.travelRouteGroups.keySet()) {
            int boostPct = builders.resolveTravelDirWeightBoostPct(save, nkType, gid);
            int w = (gid == defGid ? 100 : 0) + boostPct;
            if (w > 0 && tables.travelRouteNodesByGroup.containsKey(gid)) {
                dirCands.add(new int[]{gid, w});
                dirTotal += w;
            }
        }
        if (dirTotal > 0) {
            int roll = ThreadLocalRandom.current().nextInt(dirTotal);
            int acc = 0;
            for (int[] c : dirCands) {
                acc += c[1];
                if (roll < acc) return c[0];
            }
        }
        return defGid;
    }

    protected void dispatchTravelForLuggage(LocalSave save, long nkUid, int nkType, long now) {
        if (!isNekoOwned(save, nkType)) return;
        Map<String, Long> activeTravels = save.getCounterMapSnapshot("neko_travel_end");
        boolean alreadyTraveling = activeTravels.getOrDefault(String.valueOf(nkUid), 0L) > now;
        int activeCount = 0;
        for (long endTs : activeTravels.values()) {
            if (endTs > now) activeCount++;
        }
        int maxTravels = Math.max(1, tables.commonInt("TRAVEL_NEKO_COUNT_MAX", 4));
        if (!alreadyTraveling && activeCount >= maxTravels) return;
        int routeGid = resolveTravelGroupId(save, nkUid, Compat.listOf());
        save.setCounterMap("travel_group", String.valueOf(nkUid), routeGid);
        long endT = now + resolveTravelDurationSec(save, nkUid);
        save.setLongCounterMap("neko_travel_end", String.valueOf(nkUid), endT);
        save.setCounterMap("neko_state", String.valueOf(nkUid), 1);
    }


    protected void recordTravelPhoto(LocalSave save, int nekoId, int photoId, int count) {
        if (photoId <= 0 || count <= 0) return;
        int owner = nekoId >= 1000 ? nekoId : save.getLeadNekoTypeId();
        save.incrementCounterMap("travel_photos", String.valueOf(photoId), count, 0);
        save.incrementCounterMap("neko_travel_photos_" + owner, String.valueOf(photoId), count, 0);
        int formId = builders.resolvePrimaryFormId(save, owner);
        if (formId > 0) {
            save.incrementCounterMap("neko_photo_forms_" + owner, photoId + "_" + formId, count, 0);
        }
    }


    protected List<Integer> mergeChangedNekos(LocalSave save, Set<Integer> nekosBefore, Set<Integer> fashionsBefore) {
        LinkedHashSet<Integer> changed = new LinkedHashSet<>(collectFashionRewardNekoIds(save, fashionsBefore));
        for (int nid : save.getUnlockedNekoTypeIds()) {
            if (!nekosBefore.contains(nid)) changed.add(nid);
        }
        return Compat.copyList(changed);
    }


    protected List<Integer> collectFashionRewardNekoIds(LocalSave save, Set<Integer> fashionsBefore) {
        LinkedHashSet<Integer> changed = new LinkedHashSet<>();
        for (int fid : save.getIntList("unlocked_fashions", Compat.listOf())) {
            if (!fashionsBefore.contains(fid)) {
                GameTables.FashionCfg fc = tables.fashionConfigs.get(fid);
                if (fc != null && fc.nekoId() > 0 && isNekoOwned(save, fc.nekoId())) {
                    changed.add(fc.nekoId());
                }
            }
        }
        return Compat.copyList(changed);
    }

    public record SyncSnapshot(
            Map<String, Long> bag,
            Set<Integer> nekos,
            Set<Integer> fashions,
            Map<String, Long> assets,
            Map<String, Long> attrs,
            Map<String, Long> photos,
            Map<String, Long> creditsAcc,
            List<Integer> treasures,
            int prayCur,
            int prayChip,
            int visitEnergy,
            int visitRecharges,
            List<Integer> frameRedDots,
            int pedCanUse,
            int pedTotal,
            int pedToday,
            Map<String, Long> alcExp,
            List<Integer> alcRecipes,
            int days,
            List<Integer> visionScenes,
            Set<Integer> unlockedCgs,
            Map<String, Long> visitedCgs,
            int formSignCount,
            List<Integer> opBtns,
            String playerName,
            String playerPortrait,
            String playerSignature,
            int playerSex,
            List<Integer> playerLabels,
            int playerFrame,
            int visitGiftCount,
            int visitReturnGiftCount,
            long alcReadyAt,
            long alcStartAt,
            Map<String, Long> foodReadyAt,
            Map<String, Long> foodWbExp,
            Map<String, Long> catteryRepo,
            Map<String, Long> treasureState) {}

    protected SyncSnapshot snapshotSyncState(LocalSave save) {
        int stepDef = save.isFullTest() ? tables.commonInt("STEPS_CONVERT_LIMIT", 8000) : 0;
        String defName = save.isFullTest() ? "LocalPlayer" : "新晋铲屎官";
        return new SyncSnapshot(
                save.getCounterMapSnapshot("backpack"),
                new LinkedHashSet<>(save.getUnlockedNekoTypeIds()),
                new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf())),
                save.getAssets(),
                save.getCounterMapSnapshot("player_attrs"),
                save.getCounterMapSnapshot("travel_photos"),
                save.getCounterMapSnapshot("credits_acc"),
                Compat.copyList(save.getUnlockedTreasureIds()),
                save.getInt("pray_power_cur", 0),
                save.getInt("pray_power_chip", 0),
                save.getInt("visit_energy", tables.commonInt("VISIT_ENERGY_LIMIT", 3)),
                save.getCounterMap("visit_recharge_daily", "count", 0),
                Compat.copyList(save.getIntList("frame_red_dots", Compat.listOf())),
                save.getInt("pedometer_can_use_step", stepDef),
                save.getInt("pedometer_total_step", stepDef),
                save.getInt("pedometer_today_step", 0),
                save.getCounterMapSnapshot("alchemy_neko_exp"),
                Compat.copyList(save.getIntList("alchemy_unlocked_recipes", Compat.listOf())),
                save.getInt("days", save.isFullTest() ? 7 : 1),
                Compat.copyList(save.getIntList("use_vision_scene", Compat.listOf())),
                new LinkedHashSet<>(save.getUnlockedCgIds()),
                save.getCounterMapSnapshot("visited_cgs"),
                save.getInt("form_daily_sign_count", 0),
                Compat.copyList(save.getIntList("operation_btn_list", Compat.listOf())),
                save.getString("player_name", defName),
                save.getString("player_portrait", ""),
                save.getString("player_signature", ""),
                save.getInt("player_sex", 0),
                Compat.copyList(save.getIntList("player_labels", Compat.listOf())),
                save.getInt("player_frame", 0),
                save.getInt("daily_visit_gift_count", 0),
                save.getInt("daily_visit_return_gift_count", 0),
                save.getLong("alchemy_ready_at", 0L),
                save.getLong("alchemy_start_at", 0L),
                save.getCounterMapSnapshot("food_slot_ready_at"),
                save.getCounterMapSnapshot("food_wb_exp"),
                snapshotCatteryRepo(save),
                snapshotTreasureState(save));
    }

    protected static Map<String, Long> snapshotCatteryRepo(LocalSave save) {
        Map<String, Long> m = new LinkedHashMap<>();
        for (String mk : new String[]{"cattery_state", "cattery_breed", "cattery_type", "cattery_end_time",
                "cattery_duration", "cattery_rw_type", "cattery_rw_id", "cattery_rw_cnt", "cat_repo"}) {
            for (Map.Entry<String, Long> e : save.getCounterMapSnapshot(mk).entrySet()) {
                m.put(mk + "/" + e.getKey(), e.getValue());
            }
        }
        return m;
    }

    protected static Map<String, Long> snapshotTreasureState(LocalSave save) {
        Map<String, Long> m = new LinkedHashMap<>();
        for (String mk : new String[]{"treasure_active", "treasure_level"}) {
            for (Map.Entry<String, Long> e : save.getCounterMapSnapshot(mk).entrySet()) {
                m.put(mk + "/" + e.getKey(), e.getValue());
            }
        }
        return m;
    }

    protected static List<Integer> diffPositiveCountKeys(Map<String, Long> before, Map<String, Long> after) {
        List<Integer> changed = new ArrayList<>();
        for (Map.Entry<String, Long> e : after.entrySet()) {
            long cur = e.getValue() != null ? e.getValue() : 0L;
            long prev = before.getOrDefault(e.getKey(), 0L);
            if (cur > 0L && cur != prev) {
                try {
                    int id = Integer.parseInt(e.getKey());
                    if (id > 0) changed.add(id);
                } catch (NumberFormatException ignored) {}
            }
        }
        return changed;
    }

    protected void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures) throws IOException {
        pushSyncIfChanged(out, save, before, extraNekos, includePrayPower, includeCredits,
                includeEntrust, includeCatteryAndRepo, includeDailyQuests, includeTreasures,
                false, false, false, false, false, false, false);
    }

    protected void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures,
                                   boolean includeVisit, boolean includePhotoCollect,
                                   boolean includeFetters, boolean includeFrameRd) throws IOException {
        pushSyncIfChanged(out, save, before, extraNekos, includePrayPower, includeCredits,
                includeEntrust, includeCatteryAndRepo, includeDailyQuests, includeTreasures,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                false, false, false);
    }

    protected void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures,
                                   boolean includeVisit, boolean includePhotoCollect,
                                   boolean includeFetters, boolean includeFrameRd,
                                   boolean includeLimitNums, boolean includePhotosInfo,
                                   boolean includeAlchemy) throws IOException {
        pushSyncIfChanged(out, save, before, extraNekos, includePrayPower, includeCredits,
                includeEntrust, includeCatteryAndRepo, includeDailyQuests, includeTreasures,
                includeVisit, includePhotoCollect, includeFetters, includeFrameRd,
                includeLimitNums, includePhotosInfo, includeAlchemy,
                false, false, false, false);
    }

    protected void pushSyncIfChanged(OutputStream out, LocalSave save, SyncSnapshot before,
                                   Collection<Integer> extraNekos,
                                   boolean includePrayPower, boolean includeCredits,
                                   boolean includeEntrust, boolean includeCatteryAndRepo,
                                   boolean includeDailyQuests, boolean includeTreasures,
                                   boolean includeVisit, boolean includePhotoCollect,
                                   boolean includeFetters, boolean includeFrameRd,
                                   boolean includeLimitNums, boolean includePhotosInfo,
                                   boolean includeAlchemy, boolean includeDays,
                                   boolean includeColorEgg, boolean includePanelEgg,
                                   boolean includeVisionScene) throws IOException {
        Map<Integer, Integer> changedProps = diffBackpackChanges(save, before.bag());
        LinkedHashSet<Integer> changedNekos = new LinkedHashSet<>(mergeChangedNekos(save, before.nekos(), before.fashions()));
        if (extraNekos != null) {
            for (int nid : extraNekos) {
                if (nid > 0 && isNekoOwned(save, nid)) changedNekos.add(nid);
            }
        }
        List<Integer> changedPhotos = diffPositiveCountKeys(before.photos(), save.getCounterMapSnapshot("travel_photos"));
        boolean photosInfoChg = includePhotosInfo || !changedPhotos.isEmpty();
        boolean assetsChg = !before.assets().equals(save.getAssets());
        boolean attrsChg = !before.attrs().equals(save.getCounterMapSnapshot("player_attrs"));
        boolean prayChg = includePrayPower
                || before.prayCur() != save.getInt("pray_power_cur", 0)
                || before.prayChip() != save.getInt("pray_power_chip", 0);
        boolean credChg = includeCredits || !before.creditsAcc().equals(save.getCounterMapSnapshot("credits_acc"));
        boolean treasChg = includeTreasures || !before.treasures().equals(save.getUnlockedTreasureIds())
                || !before.treasureState().equals(snapshotTreasureState(save));
        boolean catteryChg = includeCatteryAndRepo || !before.catteryRepo().equals(snapshotCatteryRepo(save));
        boolean visitChg = includeVisit
                || before.visitEnergy() != save.getInt("visit_energy", tables.commonInt("VISIT_ENERGY_LIMIT", 3))
                || before.visitRecharges() != save.getCounterMap("visit_recharge_daily", "count", 0);
        boolean frameChg = includeFrameRd
                || !before.frameRedDots().equals(save.getIntList("frame_red_dots", Compat.listOf()));
        int stepDef = save.isFullTest() ? tables.commonInt("STEPS_CONVERT_LIMIT", 8000) : 0;
        boolean limitChg = includeLimitNums
                || before.pedCanUse() != save.getInt("pedometer_can_use_step", stepDef)
                || before.pedTotal() != save.getInt("pedometer_total_step", stepDef)
                || before.pedToday() != save.getInt("pedometer_today_step", 0);
        boolean alcChg = includeAlchemy
                || !before.alcExp().equals(save.getCounterMapSnapshot("alchemy_neko_exp"))
                || !before.alcRecipes().equals(save.getIntList("alchemy_unlocked_recipes", Compat.listOf()));
        boolean daysChg = includeDays || before.days() != save.getInt("days", save.isFullTest() ? 7 : 1);
        boolean visionChg = includeVisionScene
                || !before.visionScenes().equals(save.getIntList("use_vision_scene", Compat.listOf()));
        boolean dailyTourChg = daysChg;
        boolean cgDataChg = !before.unlockedCgs().equals(new LinkedHashSet<>(save.getUnlockedCgIds()))
                || !before.visitedCgs().equals(save.getCounterMapSnapshot("visited_cgs"));
        boolean formSignChg = before.formSignCount() != save.getInt("form_daily_sign_count", 0);
        boolean opBtnChg = !before.opBtns().equals(save.getIntList("operation_btn_list", Compat.listOf()));
        String defName = save.isFullTest() ? "LocalPlayer" : "新晋铲屎官";
        boolean personalChg = !before.playerName().equals(save.getString("player_name", defName))
                || !before.playerPortrait().equals(save.getString("player_portrait", ""))
                || !before.playerSignature().equals(save.getString("player_signature", ""))
                || before.playerSex() != save.getInt("player_sex", 0)
                || !before.playerLabels().equals(save.getIntList("player_labels", Compat.listOf()))
                || before.playerFrame() != save.getInt("player_frame", 0);
        boolean visitGiftChg = before.visitGiftCount() != save.getInt("daily_visit_gift_count", 0)
                || before.visitReturnGiftCount() != save.getInt("daily_visit_return_gift_count", 0);
        boolean foodChg = !before.foodReadyAt().equals(save.getCounterMapSnapshot("food_slot_ready_at"))
                || !before.foodWbExp().equals(save.getCounterMapSnapshot("food_wb_exp"));
        boolean refineChg = before.alcReadyAt() != save.getLong("alchemy_ready_at", 0L)
                || before.alcStartAt() != save.getLong("alchemy_start_at", 0L);
        if (changedProps.isEmpty() && changedNekos.isEmpty() && changedPhotos.isEmpty()
                && !assetsChg && !attrsChg && !prayChg && !credChg
                && !includeEntrust && !catteryChg && !includeDailyQuests && !treasChg
                && !visitChg && !includePhotoCollect && !includeFetters && !frameChg
                && !limitChg && !photosInfoChg && !alcChg
                && !daysChg && !includeColorEgg && !includePanelEgg && !visionChg
                && !dailyTourChg && !cgDataChg
                && !formSignChg && !opBtnChg && !personalChg && !visitGiftChg
                && !foodChg && !refineChg) {
            return;
        }
        sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps,
                new ArrayList<>(changedNekos), changedPhotos,
                prayChg, credChg, includeEntrust, catteryChg,
                includeDailyQuests, treasChg, attrsChg,
                visitChg, includePhotoCollect, includeFetters, frameChg,
                limitChg, photosInfoChg, alcChg,
                daysChg, includeColorEgg, includePanelEgg, visionChg,
                dailyTourChg, cgDataChg,
                formSignChg, opBtnChg, personalChg, visitGiftChg,
                foodChg, refineChg), 0);
    }

    protected Map<Integer, Integer> diffBackpackChanges(LocalSave save, Map<String, Long> before) {
        Map<String, Long> after = save.getCounterMapSnapshot("backpack");
        Map<Integer, Integer> diff = new LinkedHashMap<>();
        LinkedHashSet<String> allKeys = new LinkedHashSet<>(before.keySet());
        allKeys.addAll(after.keySet());
        for (String k : allKeys) {
            try {
                int pid = Integer.parseInt(k);
                int prev = before.getOrDefault(k, 0L).intValue();
                int cur = after.getOrDefault(k, 0L).intValue();
                if (pid > 0 && prev != cur) diff.put(pid, cur);
            } catch (NumberFormatException ignored) {}
        }
        return diff;
    }


    protected boolean hasUnfinishedEntrustType(LocalSave save, int eqType) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc != null && sc.type() == eqType) {
                int target = PayloadBuilders.subQuestTarget(sc);
                if (save.getEntrustSubProgress(subId) < target) return true;
            }
        }
        return false;
    }

    protected void advanceEntrustByType(OutputStream out, LocalSave save, int eqType, int param1, int delta) throws IOException {
        if (updateEntrustProgress(save, eqType, param1, delta)) {
            sendPacket(out, 1999, builders.buildPlayerDataSyncEntrust(save), 0);
        }
    }

    protected boolean updateEntrustProgress(LocalSave save, int eqType, int param1, int delta) {
        return updateEntrustProgress(save, eqType, param1, -1, delta);
    }

    protected boolean updateEntrustProgress(LocalSave save, int eqType, int param1, int param2, int delta) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != eqType) continue;
            if (sc.param1() > 0 && param1 > 0 && sc.param1() != param1) continue;
            if (sc.param1() > 0 && param1 <= 0) {
                // Reject specific-item mismatch when caller supplies no specific target id
                if (eqType == 10 || eqType == 53 || eqType == 55 || eqType == 18 || eqType == 31 || eqType == 28 || eqType == 56) {
                    continue;
                }
            }
            if (eqType == 18 && sc.param1() > 0 && param1 < sc.param1()) continue;
            if (eqType == 10 && sc.param2() > 0 && param2 > 0 && sc.param2() != param2) continue;
            int target = PayloadBuilders.subQuestTarget(sc);
            int cur = save.getEntrustSubProgress(subId);
            if (cur < target) {
                int next = Math.min(target, cur + Math.max(1, delta));
                save.setEntrustSubProgress(subId, next);
                changed = true;
                System.out.printf("[ENTRUST] qid=%d sub=%d (type=%d) progress %d -> %d/%d%n",
                        qid, subId, eqType, cur, next, target);
            }
        }
        return changed;
    }

    protected boolean setEntrustProgress(LocalSave save, int eqType, int param1, int value) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != eqType) continue;
            if (sc.param1() > 0 && param1 > 0 && sc.param1() != param1) continue;
            int target = PayloadBuilders.subQuestTarget(sc);
            int clamped = Math.min(target, Math.max(0, value));
            int cur = save.getEntrustSubProgress(subId);
            if (clamped > cur) {
                save.setEntrustSubProgress(subId, clamped);
                changed = true;
                System.out.printf("[ENTRUST] qid=%d sub=%d (type=%d) set %d -> %d/%d%n",
                        qid, subId, eqType, cur, clamped, target);
            }
        }
        return changed;
    }


    protected int creditRewardOrdinal(int assetType, int cid) {
        int idx = 0;
        for (GameTables.CreditRewardCfg cr : tables.creditRewards.values()) {
            if (cr.assetType() == assetType) {
                idx++;
                if (cr.id() == cid) return idx;
            }
        }
        return cid >= 1000 ? (cid % 100) : cid;
    }


    protected static int autoDirectToRouteGroup(int autoDirect) {
        return switch (autoDirect) {
            case 7 -> 3;  // NEKO_ACT_STATE_NORTH -> 北方
            case 8 -> 4;  // NEKO_ACT_STATE_SOUTH -> 南方
            case 9 -> 2;  // NEKO_ACT_STATE_WEST -> 西方
            case 10 -> 1; // NEKO_ACT_STATE_EAST -> 东方
            case 11 -> 5; // NEKO_ACT_STATE_CHINA -> 华夏
            case 12 -> 6; // NEKO_ACT_STATE_GLOBAL -> 环球
            default -> autoDirect;
        };
    }

    protected List<Integer> computeWornDirections(List<Integer> worn) {
        Map<Integer, Integer> weights = new LinkedHashMap<>();
        for (int fid : worn) {
            if (tables.nekoFormsByFashionId.containsKey(fid)) continue;
            int rawDir = tables.fashionAutoDirects.getOrDefault(fid, 0);
            int dir = autoDirectToRouteGroup(rawDir);
            int wgt = tables.fashionAutoWeights.getOrDefault(fid, 0);
            if (dir > 0 && wgt > 0) weights.merge(dir, wgt, Integer::sum);
        }
        List<Integer> dirs = new ArrayList<>(weights.keySet());
        dirs.sort((a, b) -> Integer.compare(weights.getOrDefault(b, 0), weights.getOrDefault(a, 0)));
        return dirs.size() > 3 ? dirs.subList(0, 3) : dirs;
    }

    protected int computeWornTravelDistance(LocalSave save, List<Integer> worn) {
        int defLv = save.isFullTest() ? 5 : 1;
        int total = 0;
        for (int fid : worn) {
            if (tables.nekoFormsByFashionId.containsKey(fid)) continue;
            int lv = Math.max(1, save.getCounterMap("fashion_level", String.valueOf(fid), defLv));
            total += tables.fashionLevelTravels.getOrDefault(fid + "_" + lv, 0);
        }
        return total;
    }


    protected boolean isSuitCollected(LocalSave save, int suitId) {
        GameTables.FashionSuitCfg sc = tables.fashionCollections.get(suitId);
        if (sc == null || sc.fashionIds().isEmpty()) return false;
        for (int fid : sc.fashionIds()) {
            if (!isFashionOwned(save, sc.nekoId(), fid)) return false;
        }
        return true;
    }

    protected int countCollectedSuits(LocalSave save, int nekoId) {
        int cnt = 0;
        for (GameTables.FashionSuitCfg sc : tables.fashionCollections.values()) {
            if (nekoId > 0 && sc.nekoId() != nekoId) continue;
            if (isSuitCollected(save, sc.suitId())) cnt++;
        }
        return cnt;
    }

    protected boolean syncFashionCollectionProgress(LocalSave save, int fid) {
        boolean changed = false;
        List<Integer> sids = tables.fashionToSuitIds.getOrDefault(fid, Compat.listOf());
        for (int sid : sids) {
            if (isSuitCollected(save, sid)) {
                changed |= setEntrustProgress(save, 35, sid, 1);
            }
        }
        GameTables.FashionCfg fc = tables.fashionConfigs.get(fid);
        if (fc != null && fc.nekoId() > 0) {
            changed |= setEntrustProgress(save, 36, fc.nekoId(), countCollectedSuits(save, fc.nekoId()));
        }
        return changed;
    }


    protected boolean matchesFashionStarReward(int nk, int lv, int p1, int p2) {
        if (p1 > 0 && p1 != nk) return false;
        GameTables.NekoFashionStarRewardCfg rcfg = tables.fashionStarRewards.get(nk + "_" + lv);
        return rcfg != null
                ? (rcfg.needStar() >= p2 * 10 || (p2 <= 2 && lv >= p2))
                : (lv >= p2);
    }

    protected boolean matchesHandbookSuit(int hbId, int p1, int p2) {
        GameTables.FashionHandbookCfg hcfg = tables.fashionHandbooks.get(hbId);
        return hcfg != null
                && (p1 <= 0 || hcfg.nekoId() == p1)
                && hcfg.condType() == 1
                && (p2 <= 0 || hcfg.awardLevel() >= p2);
    }

    protected boolean syncCurrentEntrustProgress(LocalSave save) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        List<Integer> completedPlots = save.getIntList("completed_plots", Compat.listOf());
        List<Integer> unlockedCgs = save.getIntList("unlocked_cgs", Compat.listOf());
        List<Integer> ownedNekos = save.getUnlockedNekoTypeIds();
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null) continue;
            int target = PayloadBuilders.subQuestTarget(sc);
            int cur = save.getEntrustSubProgress(subId);
            if (cur >= target) continue;
            int computed = cur;
            int p1 = sc.param1();
            int p2 = sc.param2();
            switch (sc.type()) {
                case 2 -> { // EQT_WORK_TIMES
                    int cnt = save.getCounterMap("stats", "work_count", 0);
                    if (cnt > 0) computed = cnt;
                }
                case 3 -> { // EQT_PVE_LEVEL
                    List<Integer> passed = save.getIntList("pve_passed_ids", Compat.listOf());
                    if (p1 > 0 && passed.contains(p1)) computed = 1;
                    else if (p1 <= 0) computed = passed.size();
                }
                case 8 -> { // EQT_NEKO_STAR
                    int nk = p1 > 0 ? p1 : save.getLeadNekoTypeId();
                    if (isNekoOwned(save, nk)) {
                        computed = save.getCounterMap("neko_star", (nk * 1000L + 1L) + "", save.isFullTest() ? 5 : 1);
                    }
                }
                case 9 -> { // EQT_NEKO_FAVOR
                    int nk = p1 > 0 ? p1 : save.getLeadNekoTypeId();
                    if (isNekoOwned(save, nk)) {
                        computed = save.getCounterMap("neko_favor", (nk * 1000L + 1L) + "", 0);
                    }
                }
                case 10 -> { // EQT_BUY_FASHION
                    if (p1 > 0 && save.getIntList("unlocked_fashions", Compat.listOf()).contains(p1)) {
                        computed = 1;
                    }
                }
                case 15 -> { // EQT_FORM_QUALITY / EQT_FORM_UPGRADE
                    if (p1 > 0) {
                        int q = save.getCounterMap("neko_form_quality", String.valueOf(p1), save.isFullTest() ? 3 : 1);
                        GameTables.NekoFormCfg fc = tables.nekoFormsByFashionId.get(p1);
                        boolean ownedFormOrFashion = fc != null
                                ? isFashionOwned(save, fc.nekoId(), p1)
                                : save.getIntList("unlocked_fashions", Compat.listOf()).contains(p1);
                        int star = ownedFormOrFashion ? save.getCounterMap("fashion_level", String.valueOf(p1), 1) : 1;
                        computed = Math.max(q, star);
                    }
                }
                case 21 -> { // EQT_WATCH_STORY
                    if (completedPlots.contains(p1) || (sc.supplyParam() > 0 && completedPlots.contains(sc.supplyParam()))) {
                        computed = 1;
                    }
                }
                case 22 -> { // EQT_WATCH_NEKO_STORY
                    if (completedPlots.contains(p1)) computed = 1;
                }
                case 25 -> { // EQT_NEKO_SUIT_UP
                    List<Integer> cands = p1 > 0 ? Compat.listOf(p1) : ownedNekos;
                    for (int nk : cands) {
                        if (p2 <= 0 || save.getWearingFashions(nk, 1).contains(p2)) {
                            computed = 1;
                            break;
                        }
                    }
                }
                case 26 -> { // EQT_PLAYER_NAMED
                    String curName = save.getString("player_name", "");
                    if (save.getInt("player_named", 0) > 0 || (!Compat.isBlank(curName) && !"LocalPlayer".equals(curName))) {
                        computed = 1;
                    }
                }
                case 31 -> { // EQT_ACTIVE_TREASURE
                    if (p1 > 0 && save.getCounterMap("treasure_active", String.valueOf(p1), 0) > 0) computed = 1;
                }
                case 33 -> { // EQT_TRAVEL_ROUTE_DESCOVER
                    if (p1 > 0) {
                        computed = builders.computeRouteExploration(save, p1, builders.collectOwnedPhotosInGroup(save, p1));
                    }
                }
                case 34 -> { // EQT_ROUTE_PHOTO
                    computed = builders.countTotalPhotosInGroup(save, p1);
                }
                case 35 -> { // EQT_SUIT_COLLECT
                    if (p1 > 0 && isSuitCollected(save, p1)) computed = 1;
                }
                case 36 -> { // EQT_SUIT_COUNT
                    computed = countCollectedSuits(save, p1);
                }
                case 43 -> { // EQT_ADD_ABILITY
                    int cnt = save.getCounterMap("stats", "ability_spec_used_count", 0);
                    if (cnt > 0) computed = cnt;
                }
                case 48 -> { // EQT_FASHION_STAR
                    if (p1 > 0 && save.getIntList("unlocked_fashions", Compat.listOf()).contains(p1)) {
                        computed = save.getCounterMap("fashion_level", String.valueOf(p1), 1);
                    }
                }
                case 50 -> { // EQT_ROUTE_STAGE_REWARD
                    if (p1 > 0 && p2 > 0 && save.getCounterMap("one_shot_claimed", "3933_" + p1 + "_" + p2, 0) > 0) {
                        computed = target;
                    }
                }
                case 51 -> { // EQT_NEKO_DIRECTION
                    List<Integer> cands = p1 > 0 ? Compat.listOf(p1) : ownedNekos;
                    for (int nk : cands) {
                        if (computeWornDirections(save.getWearingFashions(nk, 1)).contains(p2)) {
                            computed = 1;
                            break;
                        }
                    }
                }
                case 52 -> { // EQT_TRAVEL_DISTANCE
                    List<Integer> cands = p1 > 0 ? Compat.listOf(p1) : ownedNekos;
                    int best = 0;
                    for (int nk : cands) {
                        best = Math.max(best, computeWornTravelDistance(save, save.getWearingFashions(nk, 1)));
                        best = Math.max(best, save.getCounterMap("neko_travel_max_dist", String.valueOf(nk), 0));
                    }
                    computed = best;
                }
                case 56 -> { // EQT_TRAVEL_CG
                    if (p1 > 0 && unlockedCgs.contains(p1)) computed = 1;
                }
                case 57 -> { // EQT_TRAVEL_ALBUM_PAGE
                    if (p1 > 0) {
                        if (p2 == 1) {
                            GameTables.TravelAlbumPageCfg ap = tables.travelAlbumPages.get(p1);
                            if (ap != null && !ap.photoIds().isEmpty()) {
                                boolean allOwned = true;
                                for (int pid : ap.photoIds()) {
                                    if (save.getCounterMap("travel_photos", String.valueOf(pid), 0) <= 0) {
                                        allOwned = false;
                                        break;
                                    }
                                }
                                if (allOwned) computed = 1;
                            }
                        } else if (save.getCounterMap("one_shot_claimed", "3565_" + p1, 0) > 0) {
                            computed = 1;
                        }
                    }
                }
                case 60 -> { // EQT_HANDBOOK_STAR
                    for (String k : save.getCounterMapSnapshot("fashion_star_reward_claimed").keySet()) {
                        int sep = k.indexOf('_');
                        if (sep <= 0) continue;
                        try {
                            int nk = Integer.parseInt(k.substring(0, sep));
                            int lv = Integer.parseInt(k.substring(sep + 1));
                            if (matchesFashionStarReward(nk, lv, p1, p2)) {
                                computed = Math.max(computed, target);
                                break;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
                case 61 -> { // EQT_HANDBOOK_SUIT
                    for (String k : save.getCounterMapSnapshot("fashion_handbook_claimed").keySet()) {
                        try {
                            int hbId = Integer.parseInt(k);
                            if (matchesHandbookSuit(hbId, p1, p2)) {
                                computed = 1;
                                break;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
                case 58 -> { // EQT_VIP_TREASURE
                    for (GameTables.CreditRewardCfg cr : tables.creditRewards.values()) {
                        if (save.getCounterMap("credit_exchanged", "4209_" + cr.id(), 0) > 0
                                && (p1 <= 0 || p1 == cr.id() || p1 == creditRewardOrdinal(cr.assetType(), cr.id()))) {
                            computed = 1;
                            break;
                        }
                    }
                    if (computed == 0) {
                        for (GameTables.VipLevelCfg vc : tables.vipLevels) {
                            if (save.getCounterMap("treasure_active", String.valueOf(vc.treasureId()), 0) > 0
                                    && (p1 <= 0 || p1 == vc.vipLevel() || p1 == vc.treasureId())) {
                                computed = 1;
                                break;
                            }
                        }
                    }
                }
                default -> {}
            }
            int clamped = Math.min(target, Math.max(cur, computed));
            if (clamped > cur) {
                save.setEntrustSubProgress(subId, clamped);
                changed = true;
            }
        }
        return changed;
    }
}
