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

/** 猫灵外出旅行、路线奖励、行李与旅行相册协议。 */
public final class TravelModule extends LobbySupport implements LobbyModule {
    public TravelModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3005 -> { // NK_NEKOMM_TRAVEL_REQ (enforce ownership + TRAVEL_NEKO_COUNT_MAX + no duplicate dispatch)
                long uid = f.getLong(1, 1001001L);
                int travelTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                String uk = String.valueOf(uid);
                Map<String, Long> activeTravels = save.getCounterMapSnapshot("neko_travel_end");
                int activeCount = 0;
                for (long endTs : activeTravels.values()) {
                    if (endTs > now) activeCount++;
                }
                int maxTravels = Math.max(1, tables.commonInt("TRAVEL_NEKO_COUNT_MAX", 5));
                if (!isNekoOwned(save, travelTypeId) || activeTravels.getOrDefault(uk, 0L) > now || activeCount >= maxTravels) {
                    sendPacket(out, 3006, ProtoWire.writer().writeInt(1, uid).writeSint(2, 0).toByteArray(), seqId);
                    break;
                }
                int defaultCnt = defaultPropCount(save);
                List<int[]> luggageProps = new ArrayList<>();
                boolean hasLuggage = true;
                for (byte[] rawProp : f.getBytesList(2)) {
                    ProtoWire.DecodedFields pf = ProtoWire.decode(rawProp);
                    int pid = pf.getInt(2, pf.getInt(1, 0));
                    int cnt = Math.max(1, pf.getInt(3, 1));
                    if (pid > 0) {
                        if (save.getPropCount(pid, defaultCnt) < cnt) {
                            hasLuggage = false;
                            break;
                        }
                        luggageProps.add(new int[]{pid, cnt});
                    }
                }
                if (!hasLuggage) {
                    sendPacket(out, 3006, ProtoWire.writer().writeInt(1, uid).writeSint(2, 0).toByteArray(), seqId);
                    break;
                }
                for (int[] lp : luggageProps) {
                    save.consumeProp(lp[0], lp[1], defaultCnt);
                }
                int routeGid = resolveTravelGroupId(save, uid, luggageProps);
                save.setCounterMap("travel_group", uk, routeGid);
                long travelDur = resolveTravelDurationSec(save, uid);
                long endT = now + travelDur;
                save.setLongCounterMap("neko_travel_end", String.valueOf(uid), endT);
                save.setCounterMap("neko_state", String.valueOf(uid), 1);
                byte[] rsp = ProtoWire.writer()
                        .writeInt(1, uid).writeSint(2, 1).writeInt(3, endT).writeInt(4, endT).writeInt(5, endT)
                        .toByteArray();
                if (advanceDailyQuestByType(save, 13, 1)) { // DQT_TRAVAL_PACK
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, false, false, true, false), 0);
                }
                sendPacket(out, 3006, rsp, seqId);
            }

            case 3015 -> { // NK_NEKOMM_TRAVEL_CANCEL_REQ (require catgirl ownership)
                long uid = f.getLong(1, 1001001L);
                int cancelTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (isNekoOwned(save, cancelTypeId)) {
                    save.removeCounterMapKey("neko_travel_end", String.valueOf(uid));
                    save.setCounterMap("neko_state", String.valueOf(uid), 0);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(),
                            Compat.listOf(cancelTypeId), Compat.listOf(), false, false, false), 0);
                }
                byte[] rsp = ProtoWire.writer().writeInt(1, uid).writeSint(2, 0).toByteArray();
                sendPacket(out, 3016, rsp, seqId);
            }

            case 3039 -> { // NK_NEKOMM_ATTEND_TRAVAL_REQ (STEPS_TO_FAVOR=1000)
                long defaultUid = save.getMasterNekoUid();
                long uid = f.getLong(1, defaultUid);
                if (uid <= 0) uid = defaultUid;
                int nekoTypeId = (int) (uid > 10000 ? uid / 1000 : uid);
                if (!isNekoOwned(save, nekoTypeId)) {
                    sendPacket(out, 3040, ProtoWire.writer().writeInt(1, 1).writeInt(3, 0).toByteArray(), seqId);
                    break;
                }
                long nekoUid = (long) nekoTypeId * 1000L + 1L;
                int stepPerFavor = Math.max(1, tables.commonInt("STEPS_TO_FAVOR", 1000));
                int canUse = save.getInt("pedometer_can_use_step", 0);
                int favorAdd = canUse / stepPerFavor;
                SyncSnapshot snap = snapshotSyncState(save);
                if (canUse > 0) {
                    int totalStep = save.getInt("pedometer_total_step", 0) + canUse;
                    save.put("pedometer_total_step", (long) totalStep);
                    save.put("pedometer_can_use_step", 0L);
                }
                int finalFavor = favorAdd > 0
                        ? save.incrementCounterMap("neko_favor", String.valueOf(nekoUid), favorAdd, 0)
                        : save.getCounterMap("neko_favor", String.valueOf(nekoUid), 0);
                boolean e9 = favorAdd > 0 && updateEntrustProgress(save, 9, nekoTypeId, 1);
                pushSyncIfChanged(out, save, snap, Compat.listOf(nekoTypeId), false, false, e9, false, false, false,
                        false, false, false, false, true, false, false);
                sendPacket(out, 3040, ProtoWire.writer()
                        .writeInt(1, 0)
                        .writeBytes(2, builders.buildPlayerNekomm(save, nekoTypeId))
                        .writeInt(3, favorAdd)
                        .writeInt(4, finalFavor)
                        .toByteArray(), seqId);
            }

            case 3057 -> { // NK_GET_TRAVEL_REWARD_LIST_REQ
                settleFinishedTravels(save, now);
                if (hasUnfinishedEntrustType(save, 44) && save.getCounterMapSnapshot("pending_travel_rewards").isEmpty()) {
                    queueTutorialTravelMail(save, now);
                }
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                Map<String, Long> pending = save.getCounterMapSnapshot("pending_travel_rewards");
                for (Map.Entry<String, Long> e : pending.entrySet()) {
                    try {
                        long rid = Long.parseLong(e.getKey());
                        long nekoUid = e.getValue();
                        PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                        rsp.writeMsg(2, buildTravelRewardDataMsg(save, rec));
                    } catch (NumberFormatException ignored) {}
                }
                sendPacket(out, 3058, rsp.toByteArray(), seqId);
            }

            case 3059 -> { // NK_RECEIVE_TRAVEL_REWARD_REQ
                long rid = f.getLong(1, 0);
                Map<String, Long> pending = save.getCounterMapSnapshot("pending_travel_rewards");
                String rk = String.valueOf(rid);
                boolean exists = pending.containsKey(rk) || hasUnfinishedEntrustType(save, 44);
                long nekoUid = pending.getOrDefault(rk, resolveFallbackTravelNekoUid(save));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, rid).writeInt(2, nekoUid);
                if (exists) {
                    PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                    save.removeCounterMapKey("pending_travel_rewards", rk);
                    save.setStringMapVal("pending_travel_records", rk, null);
                    ClaimTravelOutcome claim = applyTravelRewardClaim(save, rec, now);
                    for (byte[] rwBytes : claim.awardBytes()) {
                        rsp.writeBytes(3, rwBytes);
                    }
                    for (byte[] rrw : claim.retAwardBytes()) {
                        rsp.writeBytes(6, rrw);
                    }
                    rsp.writeSint(4, 0)
                            .writeInt(9, rec.groupId())
                            .writeInt(10, claim.beforeExploration())
                            .writeInt(12, rec.stage())
                            .writeInt(13, rec.suitId())
                            .writeInt(16, rec.nekoTypeId())
                            .writeInt(18, rec.cgId());
                    for (int fid : rec.fashions()) {
                        if (fid > 0) rsp.writeInt(15, fid);
                    }
                    for (int idx = 0; idx < rec.photoIds().size(); idx++) {
                        int pid = rec.photoIds().get(idx);
                        boolean isNew = claim.newlyUnlockedPhotos().contains(pid);
                        rsp.writeMsg(11, ProtoWire.writer()
                                .writeInt(1, rid * 100L + idx + 1L)
                                .writeInt(2, pid)
                                .writeInt(3, 10101)
                                .writeInt(4, rec.ts())
                                .writeInt(5, isNew ? 1 : 0)
                                .writeInt(6, 1));
                    }
                    pushTravelSettlementSync(out, save, claim, rec.groupId());
                    sendPacket(out, 3060, rsp.toByteArray(), seqId);
                } else {
                    rsp.writeSint(4, 1);
                    sendPacket(out, 3060, rsp.toByteArray(), seqId);
                }
            }

            case 3071 -> { // NK_GET_TRAVEL_REWARD_INFO_REQ
                long rid = f.getLong(1, 0);
                long nekoUid = save.getLongCounterMap("pending_travel_rewards", String.valueOf(rid), resolveFallbackTravelNekoUid(save));
                PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeInt(1, rid).writeInt(2, rec.nekoUid()).writeSint(4, 0)
                        .writeInt(9, rec.groupId())
                        .writeInt(10, builders.computeRouteExploration(save, rec.groupId(), builders.collectOwnedPhotosInGroup(save, rec.groupId())))
                        .writeInt(11, rec.suitId())
                        .writeInt(12, rec.distance())
                        .writeInt(13, rec.stage())
                        .writeInt(17, rec.nekoTypeId())
                        .writeInt(19, rec.cgId());
                for (byte[] rw : buildPendingAwardPreview(save, rec)) rsp.writeBytes(3, rw);
                for (RetReward rr : rec.retRewards()) {
                    rsp.writeBytes(5, builders.buildRewardData(rr.type(), rr.param(), rr.count(), rr.effCfgId()));
                }
                for (int fid : rec.fashions()) {
                    if (fid > 0) rsp.writeInt(14, fid);
                }
                for (int idx = 0; idx < rec.photoIds().size(); idx++) {
                    int pid = rec.photoIds().get(idx);
                    boolean isNew = save.getCounterMap("travel_photos", String.valueOf(pid), 0) == 0;
                    rsp.writeMsg(16, ProtoWire.writer()
                            .writeInt(1, rid * 100L + idx + 1L)
                            .writeInt(2, pid)
                            .writeInt(3, 10101)
                            .writeInt(4, rec.ts())
                            .writeInt(5, isNew ? 1 : 0)
                            .writeInt(6, 1));
                }
                sendPacket(out, 3072, rsp.toByteArray(), seqId);
            }

            case 3125 -> { // NK_RECEIVE_TRAVEL_REWARD_ALL_REQ
                Map<String, Long> pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
                ClaimTravelOutcome merged = claimAllPendingTravels(save, pendingAll, now);
                if (merged.claimedCount() > 0) {
                    pushTravelSettlementSync(out, save, merged, tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
                }
                sendPacket(out, 3126, ProtoWire.resultOkInt(), seqId);
            }

            case 3127 -> { // NK_RECEIVE_TRAVEL_AND_STUDY_REWARD_ALL_REQ (result=5)
                Map<String, Long> pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
                ClaimTravelOutcome merged = claimAllPendingTravels(save, pendingAll, now);
                if (merged.claimedCount() > 0) {
                    pushTravelSettlementSync(out, save, merged, tables.commonInt("TRAVEL_BASIC_ROUTE", 5));
                }
                sendPacket(out, 3128, ProtoWire.writer().writeInt(5, 0).toByteArray(), seqId);
            }

            case 3931 -> { // NK_TRAVEL_ROUTE_DATA_REQ
                ensureTutorialTravelBaseline(save, now);
                sendPacket(out, 3932, builders.buildTravelRouteDataRsp(save, now), seqId);
            }

            case 4223 -> { // VISIT_TRAVEL_PANEL
                sendPacket(out, 4224, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 45, 0, 1); // EQT_TRAVEL_PANEL
            }

            case 4225 -> { // VISIT_TRAVEL_REPO
                sendPacket(out, 4226, ProtoWire.resultOkInt(), seqId);
                advanceEntrustByType(out, save, 46, 0, 1); // EQT_TRAVEL_REPO
            }

            case 3235, 3237 -> handleLuggageSingle(out, save, cmdId, f, seqId);

            case 3241 -> handleQuickPutLuggage(out, save, f, seqId);

            case 3243 -> sendPacket(out, 3244, ProtoWire.resultOkInt(), seqId);

            case 3245 -> handleClearTravelLuggage(out, save, f, seqId); // NK_CLEAR_TRAVEL_LUGGAGE_REQ

            case 3521 -> handleTravelSceneAlbum(out, save, f, seqId); // NK_TRAVEL_SCENE_ALBUM

            case 3523 -> handleTravelScenePhoto(out, save, f, seqId); // NK_TRAVEL_SCENE_PHOTO

            case 4271 -> handleCheckPhotoIsHave(out, save, f, seqId); // CHECK_PHOTO_REQ

            case 4315 -> handlePlayerTravelSceneAlbum(out, save, f, seqId); // PLAYER_TRAVEL_SCENE_ALBUM

            case 3911 -> { // NK_SELECT_DEFAULT_TRAVEL_GROUP_REQ
                int gid = f.getInt(1, 1);
                if (gid <= 0 || (!tables.travelRouteGroups.isEmpty() && !tables.travelRouteGroups.containsKey(gid))) {
                    sendPacket(out, 3912, ProtoWire.writer().writeInt(1, 1).writeInt(2, gid).toByteArray(), seqId);
                    break;
                }
                save.put("default_travel_group", (long) gid);
                sendPacket(out, 3912, ProtoWire.writer().writeInt(1, 0).writeInt(2, gid).toByteArray(), seqId);
            }

            case 3561 -> { // NK_TRAVEL_ALBUM_PAGE_REQ
                int pageId = Math.max(1, f.getInt(1, 1));
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, pageId);
                GameTables.TravelAlbumPageCfg pageCfg = tables.travelAlbumPages.get(pageId);
                if (pageCfg != null) {
                    for (int pid : pageCfg.photoIds()) {
                        int cnt = save.getCounterMap("travel_photos", String.valueOf(pid), 0);
                        if (cnt > 0) {
                            int isRead = save.getCounterMap("travel_photos_read", String.valueOf(pid), 0) > 0 ? 1 : 0;
                            rsp.writeMsg(3, ProtoWire.writer().writeInt(1, pid).writeInt(2, cnt).writeInt(3, isRead));
                        }
                    }
                }
                int rewardState = save.getCounterMap("one_shot_claimed", "3565_" + pageId, 0) > 0 ? 1 : 0;
                rsp.writeInt(4, rewardState);
                sendPacket(out, 3562, rsp.toByteArray(), seqId);
            }

            case 3563 -> handleGetNekoTravelPhotos(out, save, f, seqId); // NK_TRAVEL_PHOTOS_REQ

            case 3573 -> handleGetCollectTravelPhotos(out, save, f, seqId); // NK_GET_COLLECT_TRAVEL_PHOTO_REQ

            case 3567 -> handleSubmitTravelPhoto(out, save, f, seqId); // NK_SUBMIT_TRAVEL_PHOTO_REQ

            case 3565 -> { // NK_TRAVEL_ALBUM_UNLOCK_REWARD_REQ (TravelAlbumConfig.bytes -> DropPackageConfig, no fake 500 coin fallback)
                int aid = f.getInt(1, 1);
                String ak = "3565_" + aid;
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, aid);
                Integer pkgId = tables.travelAlbumDropPkg.get(aid);
                if (pkgId != null && save.getCounterMap("one_shot_claimed", ak, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", ak, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 3, d.type(), d.param(), d.count());
                    }
                }
                boolean eChg = updateEntrustProgress(save, 57, aid, 1); // EQT_TRAVEL_ALBUM_PAGE
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3566, rsp.toByteArray(), seqId);
            }

            case 3569, 3571 -> handleClaimPhotoCollectionReward(out, save, cmdId, f, seqId); // NK_GET_TRAVEL_PHOTO_COLLECT(_RATE)_REWARD_REQ

            case 3575 -> { // NK_TRAVEL_ALBUM_UNLOCK_REQ
                int reqPage = f.getInt(1, 1);
                int curUnlocked = Math.max(1, save.getInt("travel_album_unlocked_page", 1));
                int nextUnlocked = Math.max(curUnlocked, reqPage);
                save.put("travel_album_unlocked_page", (long) nextUnlocked);
                sendPacket(out, 3576, ProtoWire.writer().writeInt(1, 0).writeInt(2, nextUnlocked).toByteArray(), seqId);
            }

            case 3933 -> { // TravelRouteUnlockConfig.bytes -> DropPackageConfig
                int gid = f.getInt(1, 1), stage = f.getInt(2, 1);
                String tk = "3933_" + gid + "_" + stage;
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeInt(2, gid).writeInt(3, stage);
                GameTables.TravelRouteUnlockCfg ucfg = tables.travelRouteUnlocks.get(gid + "_" + stage);
                if (ucfg != null && ucfg.dropId() > 0 && save.getCounterMap("one_shot_claimed", tk, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", tk, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(ucfg.dropId())) {
                        grantReward(save, rsp, 4, d.type(), d.param(), d.count());
                    }
                }
                boolean eChg = updateEntrustRouteStageReward(save, gid, stage);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, eChg, false, false, false);
                sendPacket(out, 3934, rsp.toByteArray(), seqId);
            }

            case 3935 -> { // NK_GET_TRAVEL_ROUTE_GIFT_REQ (TRAVEL_GIFT_INTERVAL_TIME=30min + TravelRouteGiftConfig)
                ensureTutorialTravelBaseline(save, now);
                PayloadBuilders.TravelRouteGiftSummary gift = builders.computeTravelRouteGiftSummary(save, now);
                if (!gift.hasScene() || (gift.accruedGold() <= 0L && gift.giftBag().isEmpty() && gift.ticks() <= 0)) {
                    sendPacket(out, 3936, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                Map<Integer, Integer> changedProps = new LinkedHashMap<>();
                if (gift.accruedGold() > 0L) {
                    save.addAssetDelta(1, gift.accruedGold());
                }
                int defCnt = defaultPropCount(save);
                for (Map.Entry<Integer, Integer> ge : gift.giftBag().entrySet()) {
                    int pid = ge.getKey(), cnt = ge.getValue();
                    if (pid > 0 && cnt > 0) {
                        int nv = save.getPropCount(pid, defCnt) + cnt;
                        save.setCounterMap("backpack", String.valueOf(pid), nv);
                        changedProps.put(pid, nv);
                    }
                }
                save.put("travel_route_gift_last_ts", now);
                save.put("travel_route_gift_speedup_sec", 0L);
                save.put("travel_route_gift_gold_pending", 0L);
                save.clearCounterMap("travel_gift_bag");
                boolean dqChg = advanceDailyQuestByType(save, 31, 1); // DQT_GET_TRAVEL_ROUTE_REWARD
                updateEntrustProgress(save, 59, 0, 1); // EQT_ROUTE_GIFT_REWARD
                syncCurrentEntrustProgress(save);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                        false, false, true, false, dqChg, false), 0);
                sendPacket(out, 3936, ProtoWire.resultOkSint(), seqId);
            }

            case 3937 -> { // NK_SPEEDUP_TRAVEL_ROUTE_GIFT_REQ (TravelGiftSpeedTimes.bytes + EQT_TRAVEL_ROUTE_GIFT=49)
                ensureTutorialTravelBaseline(save, now);
                PayloadBuilders.TravelRouteGiftSummary gift = builders.computeTravelRouteGiftSummary(save, now);
                GameTables.CostItem speedCost = tables.resolveTravelGiftSpeedCost(gift.usedSpeedTimes() + 1);
                SyncSnapshot snap = snapshotSyncState(save);
                if ((!gift.hasScene() && !save.isFullTest()) || gift.usedSpeedTimes() >= gift.speedLimit()
                        || (speedCost.count() > 0 && !consumeCosts(save, Compat.listOf(speedCost)))) {
                    sendPacket(out, 3938, ProtoWire.writer().writeSint(1, 1).toByteArray(), seqId);
                    break;
                }
                save.setCounterMap("daily_travel_gift_speedup_used", "count", gift.usedSpeedTimes() + 1);
                if (save.getLong("travel_route_gift_last_ts", 0L) <= 0L) {
                    save.put("travel_route_gift_last_ts", now);
                }
                long speedSec = Math.max(60L, tables.commonInt("TRAVEL_GIFT_SPEEDUP_TIME", 3) * 3600L);
                long curSpeedSec = Math.max(0L, save.getLong("travel_route_gift_speedup_sec", 0L));
                save.put("travel_route_gift_speedup_sec", curSpeedSec + speedSec);
                boolean questUpdated = updateEntrustProgress(save, 49, 0, 1); // EQT_TRAVEL_ROUTE_GIFT
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, questUpdated, false, false, false);
                sendPacket(out, 3938, ProtoWire.resultOkSint(), seqId);
            }

            case 3217 -> { // ADD_PHOTO
                long nkUid = f.getLong(1, save.getMasterNekoUid());
                int photoId = f.getInt(2, 0);
                int nekoId = (int) (nkUid > 10000 ? nkUid / 1000 : nkUid);
                if (photoId > 0) recordTravelPhoto(save, nekoId, photoId, 1);
                sendPacket(out, 3218, ProtoWire.resultOkInt(), seqId);
            }

            case 3497 -> sendPacket(out, 3498, ProtoWire.resultOkInt(), seqId); // NK_RECEIVE_TRAVEL_PHOTO_LIST_REQ

            case 3013 -> { // NK_NEKOMM_CHANGE_RESUMES_REQ (恢复/结算外出状态)
                long uid = f.getLong(1, save.getMasterNekoUid());
                int nkType = (int) (uid > 10000 ? uid / 1000 : uid);
                if (isNekoOwned(save, nkType)) {
                    save.removeCounterMapKey("neko_travel_end", String.valueOf(uid));
                    save.setCounterMap("neko_state", String.valueOf(uid), 0);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(),
                            Compat.listOf(nkType), Compat.listOf(), false, false, false), 0);
                }
                sendPacket(out, 3014, ProtoWire.writer().writeSint(1, 0).toByteArray(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
    }

    private void queueTutorialTravelMail(LocalSave save, long now) {
        GameTables.TravelTutorialRewardCfg tut = tables.travelTutorialRewards.get(1);
        if (tut != null) queueTutorialTravelMailByRow(save, tut, now);
    }

    private ClaimTravelOutcome claimAllPendingTravels(LocalSave save, Map<String, Long> pendingAll, long now) {
        if (pendingAll.isEmpty() && hasUnfinishedEntrustType(save, 44)) {
            ensureTutorialTravelBaseline(save, now);
            pendingAll = save.getCounterMapSnapshot("pending_travel_rewards");
        }
        int totalCount = 0;
        List<byte[]> awards = new ArrayList<>();
        List<Integer> newPhotos = new ArrayList<>();
        List<Integer> updatedPhotos = new ArrayList<>();
        Map<Integer, Integer> changedProps = new LinkedHashMap<>();
        save.clearCounterMap("pending_travel_rewards");
        for (Map.Entry<String, Long> e : pendingAll.entrySet()) {
            try {
                long rid = Long.parseLong(e.getKey());
                PendingTravelData rec = resolvePendingTravelData(save, rid, e.getValue(), now);
                save.setStringMapVal("pending_travel_records", e.getKey(), null);
                ClaimTravelOutcome one = applyTravelRewardClaim(save, rec, now);
                totalCount += one.claimedCount();
                awards.addAll(one.awardBytes());
                newPhotos.addAll(one.newlyUnlockedPhotos());
                updatedPhotos.addAll(one.updatedPhotoIds());
                changedProps.putAll(one.changedProps());
            } catch (NumberFormatException ignored) {}
        }
        return new ClaimTravelOutcome(totalCount, 0, awards, newPhotos, updatedPhotos, changedProps);
    }

    private void pushTravelSettlementSync(OutputStream out, LocalSave save, ClaimTravelOutcome claim, int gid) throws IOException {
        boolean dqChg = false;
        if (claim.claimedCount() > 0) {
            updateEntrustProgress(save, 44, 0, claim.claimedCount()); // EQT_TRAVEL_EMAIL
            dqChg = advanceDailyQuestByType(save, 1, claim.claimedCount()); // DQT_TRAVEL
        }
        syncCurrentEntrustProgress(save);
        if (claim.claimedCount() > 0 || !claim.changedProps().isEmpty() || !claim.updatedPhotoIds().isEmpty()) {
            boolean hasPhotos = !claim.updatedPhotoIds().isEmpty();
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, claim.changedProps(), save.getUnlockedNekoTypeIds(),
                    claim.updatedPhotoIds(), false, false, true, true, dqChg, true,
                    false, false, hasPhotos, false, true,
                    false, hasPhotos, false,
                    false, false, false, false, false, true), 0);
        }
    }

    private boolean hasAnyLuggageItem(LocalSave save, String key) {
        return save.getCounterMapSnapshot(key).values().stream().anyMatch(v -> v != null && v > 0L);
    }

    private void handleLuggageSingle(OutputStream out, LocalSave save, int cmdId, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long nkUid = f.getLong(1, save.getMasterNekoUid());
        int nkType = (int) (nkUid > 10000L ? nkUid / 1000L : nkUid);
        int luggageType = Math.max(1, f.getInt(4, 1));
        String lk = luggageKey(nkUid, luggageType);
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        byte[] itemRaw = f.getBytes(2);
        List<Integer> addedPids = new ArrayList<>();
        boolean mutated = false;
        if (itemRaw != null && itemRaw.length > 0) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(itemRaw);
            int pid = pf.getInt(2, 0);
            if (pid <= 0) pid = pf.getInt(1, 0);
            int cnt = Math.max(1, pf.getInt(3, 1));
            int defCnt = defaultPropCount(save);
            if (pid > 0) {
                if (cmdId == 3235 && save.getPropCount(pid, defCnt) >= cnt) {
                    save.consumeProp(pid, cnt, defCnt);
                    save.incrementCounterMap(lk, String.valueOf(pid), cnt, 0);
                    addedPids.add(pid);
                    mutated = true;
                } else if (cmdId == 3237 && save.getCounterMap(lk, String.valueOf(pid), 0) >= cnt) {
                    save.incrementCounterMap(lk, String.valueOf(pid), -cnt, 0);
                    grantReward(save, ProtoWire.writer(), 1, 3, pid, cnt);
                    mutated = true;
                }
            }
        }
        boolean chg = false;
        for (int pid : addedPids) chg |= updateEntrustLuggageEquip(save, nkType, pid);
        if (hasAnyLuggageItem(save, lk)) {
            chg |= updateEntrustProgress(save, 16, nkType, 1);
            if (luggageType == 1 && cmdId == 3235) {
                dispatchTravelForLuggage(save, nkUid, nkType, System.currentTimeMillis() / 1000L);
            }
        }
        boolean dqChg = (cmdId == 3235 && mutated) && advanceDailyQuestByType(save, 13, 1); // DQT_TRAVAL_PACK
        if (mutated || chg || dqChg) {
            syncCurrentEntrustProgress(save);
            Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkType),
                    Compat.listOf(), false, false, true, false, dqChg, false), 0);
        }
        sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkUid).writeInt(3, luggageType).toByteArray(), seqId);
    }

    private void handleQuickPutLuggage(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long nkUid = f.getLong(1, save.getMasterNekoUid());
        int nkType = (int) (nkUid > 10000L ? nkUid / 1000L : nkUid);
        int luggageType = Math.max(1, f.getInt(3, 1));
        String lk = luggageKey(nkUid, luggageType);
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        int defCnt = defaultPropCount(save);
        List<Integer> addedPids = new ArrayList<>();
        for (byte[] uRaw : f.getBytesList(2)) {
            ProtoWire.DecodedFields uf = ProtoWire.decode(uRaw);
            byte[] innerRaw = uf.getBytes(1);
            int pid;
            int cnt;
            if (innerRaw != null && innerRaw.length > 0) {
                ProtoWire.DecodedFields pf = ProtoWire.decode(innerRaw);
                pid = pf.getInt(2, 0);
                if (pid <= 0) pid = pf.getInt(1, 0);
                cnt = Math.max(1, pf.getInt(3, 1));
            } else {
                pid = uf.getInt(2, uf.getInt(1, 0));
                cnt = Math.max(1, uf.getInt(2, 1));
            }
            if (pid > 0 && save.getPropCount(pid, defCnt) >= cnt) {
                save.consumeProp(pid, cnt, defCnt);
                save.incrementCounterMap(lk, String.valueOf(pid), cnt, 0);
                addedPids.add(pid);
            }
        }
        if (!addedPids.isEmpty()) {
            for (int pid : addedPids) updateEntrustLuggageEquip(save, nkType, pid);
            if (hasAnyLuggageItem(save, lk)) {
                updateEntrustProgress(save, 16, nkType, 1);
                if (luggageType == 1) {
                    dispatchTravelForLuggage(save, nkUid, nkType, System.currentTimeMillis() / 1000L);
                }
            }
            syncCurrentEntrustProgress(save);
            Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkType),
                    Compat.listOf(), false, false, true), 0);
        }
        sendPacket(out, 3242, ProtoWire.writer().writeInt(1, 0).writeInt(2, nkUid).writeInt(3, luggageType).toByteArray(), seqId);
    }

    private void handleClearTravelLuggage(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        long raw = f.getLong(1, save.getLeadNekoTypeId());
        int nkType = (int) (raw > 10000L ? raw / 1000L : raw);
        long nkUid = raw > 10000L ? raw : (long) nkType * 1000L + 1L;
        Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
        List<String> keysToClear = new ArrayList<>();
        keysToClear.add(luggageKey(nkUid, 1));
        keysToClear.add("luggage_" + nkType);
        for (int t = 2; t <= 5; t++) keysToClear.add(luggageKey(nkUid, t));
        for (String key : keysToClear) {
            for (Map.Entry<String, Long> e : save.getCounterMapSnapshot(key).entrySet()) {
                long val = e.getValue() != null ? e.getValue() : 0L;
                if (val <= 0L) continue;
                try {
                    int pid = Integer.parseInt(e.getKey());
                    if (pid > 0) grantReward(save, ProtoWire.writer(), 1, 3, pid, (int) Math.min(Integer.MAX_VALUE, val));
                } catch (NumberFormatException ignored) {}
            }
            save.clearCounterMap(key);
        }
        long now = System.currentTimeMillis() / 1000L;
        if (save.getLongCounterMap("neko_travel_end", String.valueOf(nkUid), 0L) <= now) {
            save.setCounterMap("neko_state", String.valueOf(nkUid), 0);
        }
        Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
        if (nkType > 0) {
            sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(nkType),
                    Compat.listOf(), false, false, false), 0);
        }
        sendPacket(out, 3246, ProtoWire.resultOkInt(), seqId);
    }

    private void handleGetNekoTravelPhotos(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int photoId = f.getInt(1, 0);
        int beginPos = f.getInt(2, 0);
        int endPos = f.getInt(3, 1);
        int ownedCnt = photoId > 0 ? save.getCounterMap("travel_photos", String.valueOf(photoId), 0) : 0;
        if (photoId <= 0 || ownedCnt <= 0) {
            sendPacket(out, 3564, ProtoWire.writer().writeInt(1, 1).writeInt(2, photoId)
                    .writeInt(3, beginPos).writeInt(4, endPos).toByteArray(), seqId);
            return;
        }
        save.setCounterMap("travel_photos_read", String.valueOf(photoId), 1);
        int leadNeko = save.getLeadNekoTypeId();
        int start = Math.max(0, beginPos);
        int end = endPos >= start ? Math.min(ownedCnt - 1, endPos) : Math.min(ownedCnt - 1, start + 19);
        if (start > end) {
            start = 0;
            end = Math.min(ownedCnt - 1, 19);
        }
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, photoId)
                .writeInt(3, beginPos)
                .writeInt(4, endPos);
        for (int idx = start; idx <= end; idx++) {
            rsp.writeMsg(5, builders.buildPhotoInfoMsg(save, leadNeko, photoId, (long) photoId * 1000L + idx + 1L));
        }
        sendPacket(out, 3564, rsp.toByteArray(), seqId);
    }

    private void handleTravelSceneAlbum(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        Map<Integer, Integer> owned = builders.collectOwnedNekoPhotoCounts(save).getOrDefault(nekoId, Compat.mapOf());
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, nekoId);
        for (Map.Entry<Integer, Integer> e : owned.entrySet()) {
            if (e.getValue() > 0) {
                rsp.writeMsg(3, ProtoWire.writer().writeInt(1, e.getKey()).writeInt(2, e.getValue()));
            }
        }
        sendPacket(out, 3522, rsp.toByteArray(), seqId);
    }

    private void handleTravelScenePhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        int photoId = f.getInt(2, 0);
        int cnt = builders.collectOwnedNekoPhotoCounts(save).getOrDefault(nekoId, Compat.mapOf()).getOrDefault(photoId, 0);
        if (cnt <= 0) {
            cnt = save.getCounterMap("travel_photos", String.valueOf(photoId), 0);
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, nekoId).writeInt(3, photoId);
        for (int idx = 0; idx < cnt; idx++) {
            rsp.writeMsg(4, builders.buildPhotoInfoMsg(save, nekoId, photoId, (long) photoId * 1000L + idx + 1L));
        }
        sendPacket(out, 3524, rsp.toByteArray(), seqId);
    }

    private void handleCheckPhotoIsHave(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        for (int pid : f.getIntList(1)) {
            if (pid > 0 && (save.isFullTest() || save.getCounterMap("travel_photos", String.valueOf(pid), 0) > 0)) {
                rsp.writeInt(2, pid);
            }
        }
        sendPacket(out, 4272, rsp.toByteArray(), seqId);
    }

    private void handlePlayerTravelSceneAlbum(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        int playerId = f.getInt(2, (int) save.getAccountId());
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, nekoId)
                .writeInt(4, playerId);
        if (playerId <= 0 || playerId == save.getAccountId()) {
            builders.writePlayerTravelSceneAlbumPhotos(save, nekoId, rsp, 3);
        }
        sendPacket(out, 4316, rsp.toByteArray(), seqId);
    }

    private void handleGetCollectTravelPhotos(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int collectId = f.getInt(1, 1);
        int groupId = save.getInt("photo_collect_group_id", 1001);
        List<int[]> targets = new ArrayList<>();
        for (byte[] raw : f.getBytesList(2)) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(raw);
            int pid = pf.getInt(1, 0), fid = pf.getInt(2, 0);
            if (pid > 0) targets.add(new int[]{pid, fid});
        }
        if (targets.isEmpty()) {
            GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(groupId, collectId);
            if (cfg != null) targets.addAll(cfg.photoForms());
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, collectId);
        for (int[] t : targets) {
            int pid = t[0], fid = t[1];
            int ownedCnt = Math.max(save.getCounterMap("travel_photos", String.valueOf(pid), 0),
                    save.isFullTest() ? 1 : 0);
            long subUid = save.getLongCounterMap("photo_collect_submitted", groupId + "_" + collectId + "_" + pid + "_" + fid, 0L);
            if (ownedCnt > 0) {
                ProtoWire.Writer data = ProtoWire.writer().writeInt(1, pid).writeInt(2, fid);
                for (int idx = 0; idx < ownedCnt; idx++) {
                    long uid = (long) pid * 1000L + idx + 1L;
                    if (subUid > 0L && uid == subUid) continue;
                    data.writeInt(3, uid);
                }
                rsp.writeMsg(3, data);
            }
        }
        sendPacket(out, 3574, rsp.toByteArray(), seqId);
    }

    private void handleSubmitTravelPhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int collectId = f.getInt(1, 1);
        int pid = f.getInt(2, 0);
        int fid = f.getInt(3, 0);
        long photoUid = f.getLong(4, 0L);
        int groupId = save.getInt("photo_collect_group_id", 1001);
        GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(groupId, collectId);
        boolean inCfg = cfg == null;
        if (cfg != null) {
            for (int[] pf : cfg.photoForms()) {
                if (pf[0] == pid && (fid <= 0 || pf[1] == fid)) {
                    if (fid <= 0) fid = pf[1];
                    inCfg = true;
                    break;
                }
            }
        }
        String subKey = groupId + "_" + collectId + "_" + pid + "_" + fid;
        if (pid <= 0 || (!save.isFullTest() && (!inCfg || save.getCounterMap("travel_photos", String.valueOf(pid), 0) <= 0))
                || save.getLongCounterMap("photo_collect_submitted", subKey, 0L) > 0L) {
            sendPacket(out, 3568, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        save.setLongCounterMap("photo_collect_submitted", subKey, photoUid > 0L ? photoUid : (long) pid * 1000L + 1L);
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int singlePkg = (cfg != null && cfg.singleDropPkgId() > 0) ? cfg.singleDropPkgId() : 700901;
        for (GameTables.CostItem d : tables.rollDropPackage(singlePkg)) {
            grantReward(save, rsp, 2, d.type(), d.param(), d.count());
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false, false, true, false, false);
        sendPacket(out, 3568, rsp.toByteArray(), seqId);
    }

    private int countPhotoCollectSubmitted(LocalSave save, int groupId, GameTables.TravelPhotoCollectCfg cfg) {
        if (cfg == null) return 0;
        int cnt = 0;
        for (int[] pf : cfg.photoForms()) {
            if (save.getLongCounterMap("photo_collect_submitted", groupId + "_" + cfg.collectId() + "_" + pf[0] + "_" + pf[1], 0L) > 0L) {
                cnt++;
            }
        }
        return cnt;
    }

    private void handleClaimPhotoCollectionReward(OutputStream out, LocalSave save, int cmdId, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int aid = f.getInt(1, 1);
        int groupId = save.getInt("photo_collect_group_id", 1001);
        String ak = (cmdId == 3569) ? ("3569_" + groupId + "_" + aid) : ("3571_" + aid);
        Integer pkgId;
        boolean ready;
        if (cmdId == 3569) {
            GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(groupId, aid);
            pkgId = cfg != null ? cfg.dropPkgId() : tables.photoCollectDropPkg.get(aid);
            int submitted = countPhotoCollectSubmitted(save, groupId, cfg);
            int need = cfg != null ? Math.max(1, cfg.needCount()) : 1;
            ready = save.isFullTest() || (cfg != null && submitted >= need);
        } else {
            pkgId = tables.photoCollectRateDropPkg.get(aid);
            boolean allPagesReady = true;
            for (int cid = 1; cid <= 3; cid++) {
                GameTables.TravelPhotoCollectCfg cfg = tables.findTravelPhotoCollect(aid, cid);
                if (cfg != null && countPhotoCollectSubmitted(save, aid, cfg) < Math.max(1, cfg.needCount())) {
                    allPagesReady = false;
                    break;
                }
            }
            ready = save.isFullTest() || allPagesReady;
        }
        if (pkgId == null || !ready || save.getCounterMap("one_shot_claimed", ak, 0) > 0
                || (cmdId == 3569 && save.getCounterMap("one_shot_claimed", "3569_" + aid, 0) > 0)) {
            sendPacket(out, cmdId + 1, ProtoWire.writer().writeInt(1, 1).writeInt(2, aid).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        save.setCounterMap("one_shot_claimed", ak, 1);
        if (cmdId == 3569) {
            save.setCounterMap("one_shot_claimed", "3569_" + aid, 1);
        }
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeInt(2, aid);
        for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
            grantReward(save, rsp, 3, d.type(), d.param(), d.count());
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false, false, true, false, false);
        sendPacket(out, cmdId + 1, rsp.toByteArray(), seqId);
    }

    private boolean updateEntrustLuggageEquip(LocalSave save, int nkType, int pid) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != 29) continue;
            if ((sc.param1() <= 0 || sc.param1() == nkType) && (sc.param2() <= 0 || sc.param2() == pid)) {
                if (save.getEntrustSubProgress(subId) < 1) {
                    save.setEntrustSubProgress(subId, 1);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private boolean updateEntrustRouteStageReward(LocalSave save, int gid, int stage) {
        int qid = save.getEntrustQuestId();
        GameTables.EntrustQuestCfg cfg = tables.entrustQuests.get(qid);
        if (qid <= 0 || cfg == null) return false;
        boolean changed = false;
        for (int subId : cfg.subTaskIds()) {
            GameTables.SubEntrustQuestCfg sc = tables.subEntrustQuests.get(subId);
            if (sc == null || sc.type() != 50) continue;
            if ((sc.param1() <= 0 || sc.param1() == gid) && stage >= sc.param2()) {
                int target = PayloadBuilders.subQuestTarget(sc);
                if (save.getEntrustSubProgress(subId) < target) {
                    save.setEntrustSubProgress(subId, target);
                    changed = true;
                }
            }
        }
        return changed;
    }
}
