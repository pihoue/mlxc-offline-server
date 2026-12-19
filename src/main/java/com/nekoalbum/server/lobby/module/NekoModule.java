package com.nekoalbum.server.lobby.module;

import com.nekoalbum.server.*;
import com.nekoalbum.server.lobby.LobbyModule;
import com.nekoalbum.server.lobby.LobbySupport;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;

/** 猫灵养成、互动、状态与猫屋展示协议。 */
public final class NekoModule extends LobbySupport implements LobbyModule {
    public NekoModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3007 -> { // NK_NEKOMM_SWITCH_REQ (require catgirl ownership)
                long defUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defUid);
                if (uid <= 0) uid = defUid;
                int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, typeId)) {
                    sendPacket(out, 3008, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                long normUid = (long) typeId * 1000L + 1L;
                save.put("master_nekomm", normUid);
                byte[] rsp = ProtoWire.writer().writeInt(1, 0).writeBytes(2, builders.buildPlayerNekomm(save, typeId)).toByteArray();
                sendPacket(out, 3008, rsp, seqId);
            }

            case 3035 -> { // NK_NEKOMM_TOUCH_REQ (FAVORABILITY_REWARD_NUM=10 daily limit, PROP_REWARD_NUM=5 drop limit, nekoActionAppear favornum & packageid)
                long defaultUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int touchTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, touchTypeId)) {
                    sendPacket(out, 3036, ProtoWire.writer().writeInt(1, 1).writeInt(2, uid).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                int maxTouches = Math.max(1, tables.commonInt("FAVORABILITY_REWARD_NUM", 10));
                int maxProps = Math.max(1, tables.commonInt("PROP_REWARD_NUM", 5));
                String uk = String.valueOf(uid);
                int used = save.getCounterMap("neko_touch_used", uk, 0);
                int propUsed = save.getCounterMap("neko_prop_drop_used", "count", 0);
                int added = 0;
                int favor = save.getCounterMap("neko_favor", uk, 0);
                GameTables.NekoActionAppearCfg chosenAppear = pickActionAppear(touchTypeId, favor);
                boolean grantedProp = false;
                if (used < maxTouches) {
                    used = save.incrementCounterMap("neko_touch_used", uk, 1, 0);
                    int baseTouchFavor = (chosenAppear != null && chosenAppear.favorNum() > 0) ? chosenAppear.favorNum() : 1;
                    int touchBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 16, touchTypeId, -1)); // TET_NEKO_FEELING_TOUCH = 16
                    added = baseTouchFavor + touchBonus;
                    favor = save.incrementCounterMap("neko_favor", uk, added, 0);
                }
                int touchRemain = Math.max(0, maxTouches - used);
                int appearId = chosenAppear != null ? chosenAppear.id() : tables.allActionAppearIds.get(0);
                ProtoWire.Writer rspW = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, uid).writeInt(3, appearId).writeInt(4, added)
                        .writeInt(5, touchRemain);
                if (added > 0 && propUsed < maxProps && chosenAppear != null && chosenAppear.dropPkgId() > 0) {
                    List<GameTables.CostItem> drops = tables.rollDropPackage(chosenAppear.dropPkgId());
                    for (GameTables.CostItem d : drops) {
                        if (d.count() > 0) {
                            grantReward(save, rspW, 6, d.type(), d.param(), d.count());
                            grantedProp = true;
                        }
                    }
                    if (grantedProp) {
                        propUsed = save.incrementCounterMap("neko_prop_drop_used", "count", 1, 0);
                    }
                }
                int propRemain = Math.max(0, maxProps - propUsed);
                rspW.writeInt(7, propRemain).writeInt(8, favor);
                boolean e19 = updateEntrustProgress(save, 19, touchTypeId, 1); // EQT_ADD_MOOD_VALUE
                boolean e9 = updateEntrustProgress(save, 9, touchTypeId, 1);   // EQT_NEKO_FAVOR
                boolean dqChg = advanceDailyQuestByType(save, 12, 1);          // DQT_INTERACT
                pushSyncIfChanged(out, save, snap, added > 0 ? Compat.listOf(touchTypeId) : Compat.listOf(),
                        false, false, e19 || e9, false, dqChg, false);
                sendPacket(out, 3036, rspW.toByteArray(), seqId);
            }

            case 3037 -> { // NK_NEKOMM_STEP_REQ (STEPS_CONVERT_LIMIT=8000)
                int rawStep = Math.max(0, f.getInt(1, 0));
                int dailyLimit = Math.max(1, tables.commonInt("STEPS_CONVERT_LIMIT", 8000));
                int todayStep = save.getInt("pedometer_today_step", 0);
                int remain = Math.max(0, dailyLimit - todayStep);
                int stepAdd = Math.min(rawStep, remain);
                if (stepAdd > 0) {
                    SyncSnapshot snap = snapshotSyncState(save);
                    todayStep += stepAdd;
                    int canUse = save.getInt("pedometer_can_use_step", 0) + stepAdd;
                    save.put("pedometer_today_step", (long) todayStep);
                    save.put("pedometer_can_use_step", (long) canUse);
                    pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false,
                            false, false, false, false, true, false, false);
                }
                sendPacket(out, 3038, ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeInt(2, todayStep)
                        .writeInt(3, stepAdd)
                        .toByteArray(), seqId);
            }

            case 3233 -> { // NK_ASK_REFRESH_NEKO_HP_REQ (NEKO_HP_RECORER_UINT_CIRCLE_TIME=300s + TET_NEKO_MAX_HP/HP_RATE)
                long defaultUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int nekoType = (int) (uid > 10000 ? uid / 1000 : uid);
                String uk = String.valueOf(uid);
                int star = save.getCounterMap("neko_star", uk, save.isFullTest() ? 5 : 1);
                int maxHp = builders.computeNekoMaxHp(save, nekoType, star);
                int hpCircle = Math.max(1, tables.commonInt("NEKO_HP_RECORER_UINT_CIRCLE_TIME", 300));
                int hpAdd = builders.computeNekoHpRecoverPerTick(save, nekoType);
                int curHp = save.getCounterMap("neko_hp", uk, maxHp);
                long hpTs = save.getLongCounterMap("neko_hp_ts", uk, 0L);
                int nextRemain = 0;
                if (curHp < maxHp) {
                    if (hpTs <= 0L) {
                        hpTs = now;
                        save.setLongCounterMap("neko_hp_ts", uk, hpTs);
                    }
                    long elapsed = Math.max(0L, now - hpTs);
                    long ticks = elapsed / hpCircle;
                    if (ticks > 0L) {
                        curHp = (int) Math.min(maxHp, curHp + ticks * hpAdd);
                        save.setCounterMap("neko_hp", uk, curHp);
                        hpTs += ticks * hpCircle;
                        save.setLongCounterMap("neko_hp_ts", uk, hpTs);
                    }
                    nextRemain = curHp >= maxHp ? 0 : (int) Math.max(1L, hpCircle - (now - hpTs));
                }
                byte[] rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, uid).writeInt(3, nextRemain).writeInt(4, 0).toByteArray();
                sendPacket(out, 3234, rsp, seqId);
            }

            case 4227 -> { // VISIT_NEKO_ROOM_REQ (allow visiting unowned room on island for Entrust e.g. 1010)
                int nid = f.getInt(1, 0);
                if (nid <= 0 || !tables.nekoBasics.containsKey(nid)) {
                    sendPacket(out, 4228, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                if (isNekoOwned(save, nid)) {
                    save.put("master_nekomm", (long) nid * 1000L + 1L);
                }
                sendPacket(out, 4228, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 54, nid, 1); // EQT_VISIT_NEKO_ROOM
            }

            case 3075 -> handleChangeNekoState(out, save, f, now, seqId); // NK_NEKOMM_CHANGE_STATE_REQ

            case 3017 -> { // NK_UPGRADE_REQ (NekoLevelConfig.bytes propnum of neko_basic_config.pieceid + awardsuitid)
                long uid = f.getLong(1, save.getMasterNekoUid());
                int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
                int defaultStar = save.isFullTest() ? 5 : 1;
                int curStar = save.getCounterMap("neko_star", String.valueOf(uid), defaultStar);
                if (!isNekoOwned(save, typeId) || curStar >= 5) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                int nextStar = curStar + 1;
                GameTables.NekoLevelCfg lvCfg = tables.nekoLevels.get(typeId + "_" + nextStar);
                GameTables.NekoBasicCfg basicCfg = tables.nekoBasics.get(typeId);
                if (lvCfg == null && !save.isFullTest()) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                SyncSnapshot snap = snapshotSyncState(save);
                int needPieces = lvCfg != null ? lvCfg.propNum() : 20;
                int piecePropId = (basicCfg != null && basicCfg.pieceId() > 0) ? basicCfg.pieceId() : 100301;
                if (needPieces > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(3, piecePropId, needPieces)))) {
                    sendPacket(out, 3018, ProtoWire.writer().writeInt(1, uid).writeInt(2, curStar).toByteArray(), seqId);
                    break;
                }
                int star = save.incrementCounterMap("neko_star", String.valueOf(uid), 1, defaultStar);
                int newMaxHp = builders.computeNekoMaxHp(save, typeId, star);
                int curHp = save.getCounterMap("neko_hp", String.valueOf(uid), newMaxHp);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, uid).writeInt(2, star).writeInt(3, curHp).writeInt(4, newMaxHp);
                if (lvCfg != null && lvCfg.awardSuitId() > 0) {
                    GameTables.FashionSuitCfg suit = tables.fashionCollections.get(lvCfg.awardSuitId());
                    if (suit != null) {
                        for (int fid : suit.fashionIds()) {
                            grantReward(save, rsp, 5, 18, fid, 1);
                        }
                    }
                }
                boolean eChg = setEntrustProgress(save, 8, typeId, star) | syncCurrentEntrustProgress(save);
                pushSyncIfChanged(out, save, snap, Compat.listOf(typeId), false, false, eChg, false, false, false);
                sendPacket(out, 3018, rsp.toByteArray(), seqId);
            }

            case 3047, 3711 -> { // NK_NEKOMM_USE_FAVOR_PROP / NK_NEKOMM_GIFT_GIVING (require catgirl ownership)
                long uid = f.getLong(1, 1014001L);
                if (uid <= 0) uid = 1014001L;
                int giftTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, giftTypeId)) {
                    sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int maxDailyGifts = tables.commonInt("DAY_GIFT_GIVE_COUNTS", 10);
                int usedDailyGifts = save.getCounterMap("daily_gift_used", "count", 0);
                int defaultCnt = defaultPropCount(save);
                SyncSnapshot snap = snapshotSyncState(save);
                int totalDeltaFavor = 0;
                int giftCountTotal = 0;
                List<byte[]> updatedProps = new ArrayList<>();
                if (cmdId == 3047) {
                    long propUid = f.getLong(2, 0);
                    int count = Math.max(1, f.getInt(3, 1));
                    if (propUid > 0) {
                        Integer perGift = tables.giftFavorValues.get((int) propUid);
                        if ((perGift == null && !save.isFullTest()) || usedDailyGifts + count > maxDailyGifts || save.getPropCount((int) propUid, defaultCnt) < count) {
                            sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                            break;
                        }
                        int favorBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 8, giftTypeId, (int) propUid)); // TET_NEKO_FEELING_PROP = 8
                        totalDeltaFavor = ((perGift != null ? perGift : 25) + favorBonus) * count;
                        giftCountTotal = count;
                        int remain = save.consumeProp((int) propUid, count, defaultCnt);
                        updatedProps.add(ProtoWire.writer().writeInt(1, propUid).writeInt(2, propUid).writeInt(3, remain).toByteArray());
                    }
                } else {
                    List<long[]> giftReqs = new ArrayList<>();
                    boolean enough = true;
                    int reqSum = 0;
                    for (byte[] rawGift : f.getBytesList(2)) {
                        ProtoWire.DecodedFields gf = ProtoWire.decode(rawGift);
                        long propUid = gf.getLong(1, 0);
                        int count = Math.max(1, gf.getInt(2, 1));
                        reqSum += count;
                        if (propUid <= 0 || (!tables.giftFavorValues.containsKey((int) propUid) && !save.isFullTest()) || save.getPropCount((int) propUid, defaultCnt) < count) {
                            enough = false;
                            break;
                        }
                        giftReqs.add(new long[]{propUid, count});
                    }
                    if (!enough || giftReqs.isEmpty() || usedDailyGifts + reqSum > maxDailyGifts) {
                        sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                        break;
                    }
                    giftCountTotal = reqSum;
                    for (long[] gr : giftReqs) {
                        long propUid = gr[0];
                        int count = (int) gr[1];
                        int perGift = tables.giftFavorValues.getOrDefault((int) propUid, 0);
                        int favorBonus = Math.max(0, builders.sumOwnedTreasureEffect(save, 8, giftTypeId, (int) propUid)); // TET_NEKO_FEELING_PROP = 8
                        totalDeltaFavor += (perGift + favorBonus) * count;
                        if (propUid > 0) {
                            int remain = save.consumeProp((int) propUid, count, defaultCnt);
                            updatedProps.add(ProtoWire.writer().writeInt(1, propUid).writeInt(2, propUid).writeInt(3, remain).toByteArray());
                        }
                    }
                }
                if (giftCountTotal > 0) {
                    save.setCounterMap("daily_gift_used", "count", usedDailyGifts + giftCountTotal);
                }
                int favor = save.incrementCounterMap("neko_favor", String.valueOf(uid), totalDeltaFavor, 0);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, 0).writeInt(2, uid).writeInt(3, totalDeltaFavor);
                for (byte[] up : updatedProps) {
                    rsp.writeBytes(4, up);
                }
                rsp.writeInt(5, favor);
                boolean e19 = updateEntrustProgress(save, 19, giftTypeId, 1); // EQT_ADD_MOOD_VALUE
                boolean e9 = setEntrustProgress(save, 9, giftTypeId, favor);  // EQT_NEKO_FAVOR
                boolean dqChg = advanceDailyQuestByType(save, 14, 1);         // DQT_GIVE_GIFTS
                pushSyncIfChanged(out, save, snap, Compat.listOf(giftTypeId), false, false, e19 || e9, false, dqChg, false);
                sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
                System.out.printf("[TCP-LOBBY] SEND cmd=%d (FAVOR_GIFT_RSP) uid=%d delta=%d finalFavor=%d propsUpdated=%d%n",
                        cmdId + 1, uid, totalDeltaFavor, favor, updatedProps.size());
            }

            case 3191 -> sendPacket(out, 3192, ProtoWire.writer().writeInt(1, 0).writeInt(2, f.getLong(1, 100001L)).writeInt(3, f.getLong(2, 0)).toByteArray(), seqId); // NK_CLICK_BUBBLE

            case 4233 -> sendPacket(out, 4234, ProtoWire.resultOkInt(), seqId); // VISIT_NEKO_NEW_FORM

            case 4249 -> { // NEKO_STAY_HOME_REQ (require ownership + enforce NEKO_ATHOME_LIMIT + TET_NEKO_ATHOME(82))
                int nkId = f.getInt(1, save.getLeadNekoTypeId());
                int op = f.getInt(2, 1);
                if (!isNekoOwned(save, nkId)) {
                    sendPacket(out, 4250, ProtoWire.writer().writeInt(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                    break;
                }
                if (op == 1) {
                    int limit = builders.computeNekoAtHomeMaxLimit(save);
                    int curStay = 0;
                    String nkStr = String.valueOf(nkId);
                    for (Map.Entry<String, Long> se : save.getCounterMapSnapshot("neko_stay_home").entrySet()) {
                        if (!se.getKey().equals(nkStr) && se.getValue() != null && se.getValue() > 0L) {
                            curStay++;
                        }
                    }
                    if (!save.isFullTest() && curStay >= limit) {
                        sendPacket(out, 4250, ProtoWire.writer().writeInt(1, 1).writeInt(2, nkId).toByteArray(), seqId);
                        break;
                    }
                }
                save.setCounterMap("neko_stay_home", String.valueOf(nkId), op == 1 ? 1 : 0);
                sendPacket(out, 4250, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkId).toByteArray(), seqId);
            }

            case 4317 -> { // CHANGE_NEKO_ROOM_BACKGROUND_REQ (require catgirl ownership & NekoRoomBackgroundConfig)
                int nk = f.getInt(1, save.getLeadNekoTypeId()), bg = f.getInt(2, 0);
                if (!isNekoOwned(save, nk)) {
                    sendPacket(out, 4318, ProtoWire.writer().writeInt(1, 1).writeInt(2, nk).writeInt(3, bg).toByteArray(), seqId);
                    break;
                }
                if (bg <= 0) bg = tables.nekoDefaultBgIds.getOrDefault(nk, 1);
                save.setCounterMap("neko_bg", String.valueOf(nk), bg);
                save.put("room_bg_" + nk, (long) bg);
                sendPacket(out, 4318, ProtoWire.writer().writeInt(1, 0).writeInt(2, nk).writeInt(3, bg).toByteArray(), seqId);
            }

            case 3219 -> handleUnlockNeko(out, save, f, seqId); // NK_UNLOCK_REQ

            case 3045 -> handleArPhoto(out, save, f, seqId); // NK_NEKOMM_AR_PHOTO_REQ (AR合影拍照)

            default -> {
                return false;
            }
        }
        return true;
    }

    private GameTables.NekoActionAppearCfg pickActionAppear(int nekoId, int favor) {
        List<GameTables.NekoActionAppearCfg> pool = new ArrayList<>();
        long sum = 0;
        for (GameTables.NekoActionAppearCfg a : tables.actionAppears.values()) {
            if (a.roleId() != 0 && a.roleId() != nekoId) continue;
            if (favor < a.minFavor() || (a.maxFavor() > 0 && favor > a.maxFavor())) continue;
            if (a.weight() <= 0) continue;
            pool.add(a);
            sum += a.weight();
        }
        if (pool.isEmpty() || sum <= 0) return null;
        long pick = ThreadLocalRandom.current().nextLong(sum);
        long cur = 0;
        for (GameTables.NekoActionAppearCfg a : pool) {
            cur += a.weight();
            if (pick < cur) return a;
        }
        return pool.get(0);
    }

    private void handleArPhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long defaultUid = save.getMasterNekoUid();
        long uid = f.getLong(1, defaultUid);
        if (uid <= 0) uid = defaultUid;
        int typeId = (int) (uid > 10000 ? uid / 1000 : uid);
        if (!isNekoOwned(save, typeId)) {
            sendPacket(out, 3046, ProtoWire.writer().writeInt(1, 1).writeInt(2, uid).toByteArray(), seqId);
            return;
        }
        int maxAr = Math.max(1, tables.commonInt("ARPHOTO_REWARD_NUM", 5));
        int maxGold = Math.max(1, tables.commonInt("ARPHOTO_GOLDCOIN_NUM", 5));
        int usedAr = save.getCounterMap("ar_photo_daily", "count", 0);
        int usedGold = save.getCounterMap("ar_gold_daily", "count", 0);
        int addFavor = 0;
        if (usedAr < maxAr) {
            int fmin = Math.max(1, tables.commonInt("ARPHOTO_REWARD_MIN", 1));
            int fmax = Math.max(fmin, tables.commonInt("ARPHOTO_REWARD_MAX", 3));
            addFavor = fmin == fmax ? fmin : ThreadLocalRandom.current().nextInt(fmin, fmax + 1);
            usedAr = save.incrementCounterMap("ar_photo_daily", "count", 1, 0);
            save.incrementCounterMap("neko_favor", String.valueOf(uid), addFavor, 0);
        }
        long addCoins = 0;
        if (usedGold < maxGold) {
            // commonConfig 仅定义了每日金币次数 ARPHOTO_GOLDCOIN_NUM=5，未下发单次金币数
            addCoins = 500;
            usedGold = save.incrementCounterMap("ar_gold_daily", "count", 1, 0);
            save.addAssetDelta(1, addCoins);
        }
        int finalFavor = save.getCounterMap("neko_favor", String.valueOf(uid), 0);
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0).writeInt(2, uid).writeInt(3, addFavor)
                .writeInt(4, Math.max(0, maxAr - usedAr));
        if (addCoins > 0) {
            rsp.writeMsg(5, ProtoWire.writer().writeInt(1, 1).writeSint(2, addCoins));
        }
        rsp.writeInt(6, Math.max(0, maxGold - usedGold)).writeInt(7, finalFavor);
        if (advanceDailyQuestByType(save, 21, 1)) { // DQT_VISIT_GET_VR_REWARD
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                    false, false, false, false, true, false), 0);
        }
        sendPacket(out, 3046, rsp.toByteArray(), seqId);
    }

    private void handleChangeNekoState(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now, int seqId) throws IOException {
        long raw = f.getLong(1, save.getMasterNekoUid());
        long uid = raw > 10000L ? raw : raw * 1000L + 1L;
        int nkType = (int) (uid / 1000L);
        int newState = (int) f.getSint(2, 0);
        if (!isNekoOwned(save, nkType)) {
            sendPacket(out, 3076, ProtoWire.writer().writeInt(1, uid).writeSint(2, newState).writeSint(3, 1).toByteArray(), seqId);
            return;
        }
        if (newState == 1) {
            dispatchTravelForLuggage(save, uid, nkType, now);
        } else {
            if (newState == 0) {
                save.removeCounterMapKey("neko_travel_end", String.valueOf(uid));
            }
            save.setCounterMap("neko_state", String.valueOf(uid), Math.max(0, newState));
        }
        sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(nkType),
                Compat.listOf(), false, false, false), 0);
        sendPacket(out, 3076, ProtoWire.writer().writeInt(1, uid).writeSint(2, newState).writeSint(3, 0).toByteArray(), seqId);
    }

    private void handleUnlockNeko(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long raw = f.getLong(1, 0L);
        int typeId = (int) (raw > 10000L ? raw / 1000L : raw);
        GameTables.NekoBasicCfg bcfg = tables.nekoBasics.get(typeId);
        if (bcfg == null || isNekoOwned(save, typeId)) {
            sendPacket(out, 3220, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        int pieceId = bcfg.pieceId();
        int pieceNeed = bcfg.pieceCount() > 0 ? bcfg.pieceCount() : 20;
        int defCnt = defaultPropCount(save);
        if (pieceId > 0 && save.getPropCount(pieceId, defCnt) < pieceNeed) {
            sendPacket(out, 3220, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        if (pieceId > 0) save.consumeProp(pieceId, pieceNeed, defCnt);
        save.addUniqueInt("unlocked_nekos", typeId);
        long nUid = (long) typeId * 1000L + 1L;
        if (save.getCounterMap("neko_star", String.valueOf(nUid), 0) <= 0) {
            save.setCounterMap("neko_star", String.valueOf(nUid), 1);
        }
        if (save.getCounterMap("neko_motivation", String.valueOf(nUid), -1) < 0) {
            save.setCounterMap("neko_motivation", String.valueOf(nUid), save.defaultNekoMotivation());
        }
        if (save.getCounterMap("neko_hp", String.valueOf(nUid), 0) <= 0) {
            save.setCounterMap("neko_hp", String.valueOf(nUid), tables.commonInt("NEKO_BORN_HP_LIMIT", 1000));
        }
        boolean eChg = syncCurrentEntrustProgress(save);
        Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
        sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(typeId),
                Compat.listOf(), false, false, eChg), 0);
        sendPacket(out, 3220, ProtoWire.resultOkInt(), seqId);
    }
}
