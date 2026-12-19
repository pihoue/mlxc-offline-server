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

/** 好友动态、明信片、相册与拜访关系协议。 */
public final class SocialModule extends LobbySupport implements LobbyModule {
    public SocialModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 4261 -> handleGetCustomPostcard(out, save, f, seqId); // GET_CUSTOM_POSTCARD_REQ

            case 4263 -> { // CUSTOM_POSTCARD_REQ (EDIT_POSTCARD_COST=5000 coins, TEXTWORDS_POSTCARD_LIMIT=50, require catgirl ownership)
                int nid = f.getInt(1, save.getLeadNekoTypeId());
                if (nid >= 1000 && !isNekoOwned(save, nid)) {
                    sendPacket(out, 4264, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                String msg = f.getString(2, "");
                int maxLen = Math.max(1, tables.commonInt("TEXTWORDS_POSTCARD_LIMIT", 50));
                if (msg.length() > maxLen) msg = msg.substring(0, maxLen);
                int editCost = tables.commonInt("EDIT_POSTCARD_COST", 5000);
                if (!save.isFullTest() && editCost > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(1, 1, editCost)))) {
                    sendPacket(out, 4264, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                save.addCustomPostcard(nid, msg);
                sendPacket(out, 4264, ProtoWire.resultOkInt(), seqId);
            }

            case 4285 -> { // NK_GET_VISIT_POSTCARD_REQ
                int nid = f.getInt(1, save.getLeadNekoTypeId());
                sendPacket(out, 4286, ProtoWire.writer().writeInt(1, 0).writeInt(2, nid).toByteArray(), seqId);
            }

            case 3079 -> sendPacket(out, 3080, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).toByteArray(), seqId);

            case 3091 -> sendPacket(out, 3092, ProtoWire.resultOkInt(), seqId);

            case 3087 -> sendPacket(out, 3088, ProtoWire.writer().writeSint(1, 0).writeInt(2, 0).writeInt(3, 0).writeInt(5, 0).writeInt(6, 0).toByteArray(), seqId);

            case 3027 -> { // NK_PERSONAL_MOMENT_INFO_REQ
                sendPacket(out, 3028, ProtoWire.writer()
                        .writeMsg(1, builders.buildPersonalInfo(save, sessionAcc[0]))
                        .writeInt(2, 0).writeInt(3, 0).writeInt(4, 0).toByteArray(), seqId);
            }

            case 3491 -> handleAskPhotoAlbum(out, save, seqId); // NK_PHOTO_ALBUM_REQ

            case 3493 -> handleAskNekoPhoto(out, save, f, seqId); // NK_NEKO_PHOTOS_REQ

            case 3025 -> { // NK_PLAYER_EDIT_INFO_REQ (name, portrait, signature, sex, labels, frame -> persist & sync 1999.60)
                boolean renamed = false;
                SyncSnapshot snap = snapshotSyncState(save);
                byte[] infoRaw = f.getBytes(1);
                if (infoRaw != null && infoRaw.length > 0) {
                    ProtoWire.DecodedFields inf = ProtoWire.decode(infoRaw);
                    String newName = inf.getString(2, "").trim();
                    if (newName.length() > 20) newName = newName.substring(0, 20);
                    if (!Compat.isBlank(newName)) {
                        save.put("player_name", newName);
                        save.put("player_named", 1L);
                        renamed = true;
                    }
                    String newPortrait = inf.getString(3, null);
                    if (newPortrait != null) {
                        save.put("player_portrait", newPortrait.trim());
                    }
                    String newSig = inf.getString(4, null);
                    if (newSig != null) {
                        int maxSig = Math.max(1, tables.commonInt("PLAYER_SUGGEST_MAX_WORDS", 70));
                        String trimmedSig = newSig.trim();
                        if (trimmedSig.length() > maxSig) trimmedSig = trimmedSig.substring(0, maxSig);
                        save.put("player_signature", trimmedSig);
                    }
                    if (!inf.getIntList(5).isEmpty()) {
                        save.put("player_sex", inf.getSint(5, 0L));
                    }
                    List<Integer> rawLabels = inf.getIntList(6);
                    if (!rawLabels.isEmpty()) {
                        List<Integer> decodedLabels = new ArrayList<>(rawLabels.size());
                        for (int rawZZ : rawLabels) {
                            decodedLabels.add((rawZZ >>> 1) ^ -(rawZZ & 1));
                        }
                        save.put("player_labels", decodedLabels);
                    }
                    if (!inf.getIntList(10).isEmpty()) {
                        save.put("player_frame", (long) Math.max(0, inf.getInt(10, 0)));
                    }
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 3026, ProtoWire.writer().writeSint(1, 0).toByteArray(), seqId);
                if (renamed) {
                    advanceEntrustByType(out, save, 26, 0, 1); // EQT_PLAYER_NAMED
                }
            }

            case 3155 -> handleShowLikeDegreeItems(out, save, seqId); // NK_ASK_SHOW_DEGREE_ITEM_REQ

            case 3095 -> handleCompanyGiveGift(out, save, f, seqId); // NK_GIVE_RECOMMEND_REQ

            case 3099 -> handleAskCompanyRelationValue(out, save, seqId); // NK_ASK_COMPANY_RELATION_VALUE_REQ

            case 4291 -> handleReturnVisitGift(out, save, f, seqId); // NK_RETURN_VISIT_GIFT

            case 3011 -> { // NK_SHARE_MOMENT_REQ
                long momentId = save.getLong("moment_id_seq", 0L) + 1L;
                save.put("moment_id_seq", momentId);
                boolean eChg = updateEntrustProgress(save, 27, 0, 1); // EQT_SHARE_MOMENT
                boolean dqChg = advanceDailyQuestByType(save, 3, 1);  // DQT_SHARE
                if (eChg || dqChg) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, Compat.mapOf(), Compat.listOf(), Compat.listOf(),
                            false, false, eChg, false, dqChg, false), 0);
                }
                sendPacket(out, 3012, ProtoWire.writer().writeInt(1, momentId).writeSint(2, 0).toByteArray(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
    }

    private void handleShowLikeDegreeItems(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        int hearsayId = tables.hearsays.isEmpty() ? 1 : tables.hearsays.get(0).id();
        int cnt = 0;
        for (Map.Entry<Integer, Integer> e : tables.giftFavorValues.entrySet()) {
            if (cnt++ >= 5) break;
            int likeDegreeId = tables.resolveCompanyLikeDegreeId(e.getValue());
            rsp.writeMsg(2, ProtoWire.writer()
                    .writeInt(1, likeDegreeId)
                    .writeInt(2, e.getKey())
                    .writeInt(3, hearsayId)
                    .writeInt(4, 1));
        }
        sendPacket(out, 3156, rsp.toByteArray(), seqId);
    }

    private void handleAskPhotoAlbum(OutputStream out, LocalSave save, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        builders.writeNekoPhotosSummaryMsgs(save, rsp, 2);
        sendPacket(out, 3492, rsp.toByteArray(), seqId);
    }

    private void handleAskNekoPhoto(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int nekoId = f.getInt(1, save.getLeadNekoTypeId());
        int beginPos = Math.max(0, f.getInt(2, 0));
        int endPos = f.getInt(3, beginPos + 29);
        Map<Integer, Integer> owned = builders.collectOwnedNekoPhotoCounts(save).getOrDefault(nekoId, Compat.mapOf());
        List<long[]> flat = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : owned.entrySet()) {
            int pid = e.getKey(), cnt = e.getValue();
            for (int i = 0; i < cnt; i++) {
                flat.add(new long[]{(long) pid * 1000L + i + 1L, pid});
            }
        }
        ProtoWire.Writer rsp = ProtoWire.writer()
                .writeInt(1, 0).writeInt(2, nekoId).writeInt(3, beginPos).writeInt(4, endPos);
        if (!flat.isEmpty() && beginPos < flat.size()) {
            int end = Math.min(flat.size() - 1, Math.max(beginPos, endPos));
            for (int i = beginPos; i <= end; i++) {
                rsp.writeMsg(5, builders.buildPhotoInfoMsg(save, nekoId, (int) flat.get(i)[1], flat.get(i)[0]));
            }
        }
        sendPacket(out, 3494, rsp.toByteArray(), seqId);
    }

    private static int resolveVisitGiftAssetType(GameTables.VisitGiftCfg matchedCfg, int rt) {
        if (matchedCfg != null && matchedCfg.assetType() > 0) return matchedCfg.assetType();
        return switch (rt) {
            case 1 -> 1;   // RT_COIN -> AT_COIN
            case 2 -> 2;   // RT_DIAMOND -> AT_DIAMOND
            case 6 -> 3;   // RT_UPVOTE -> AT_UPVOTE
            case 15 -> 4;  // RT_STEP -> AT_STEP
            case 28 -> 8;  // RT_WORSHIP
            case 31 -> 9;  // RT_WARM
            case 32 -> 10; // RT_CHEER -> AT_CHEER
            case 34 -> 11; // RT_NEKOLIGHT
            default -> 0;
        };
    }

    private void handleReturnVisitGift(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int giftType = f.getInt(2, 1);
        boolean isReturn = (giftType == 2);
        String countKey = isReturn ? "daily_visit_return_gift_count" : "daily_visit_gift_count";
        int maxCount = isReturn ? tables.commonInt("GIFT_SEND_MAX", 4) : tables.commonInt("GIFT_PLOT_MAX", 2);
        int curCount = save.getInt(countKey, 0);
        if (curCount >= maxCount) {
            sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50332).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
            return;
        }
        List<int[]> toConsume = new ArrayList<>();
        int defCnt = defaultPropCount(save);
        for (byte[] raw : f.getBytesList(5)) {
            ProtoWire.DecodedFields rf = ProtoWire.decode(raw);
            int rt = (int) rf.getSint(1, 0);
            int param = rf.getInt(3, 0);
            int cnt = Math.max(1, rf.getInt(4, 1));
            if (rt <= 0) continue;
            GameTables.VisitGiftCfg matched = null;
            for (GameTables.VisitGiftCfg vc : tables.visitGiftConfigs.values()) {
                if (vc.rewardType() == rt && vc.rewardId() == param) {
                    matched = vc;
                    break;
                }
            }
            int assetType = resolveVisitGiftAssetType(matched, rt);
            if (assetType > 0) {
                if (save.getAsset(assetType) < cnt && !save.isFullTest()) {
                    sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50331).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
                    return;
                }
                toConsume.add(new int[]{1, assetType, cnt});
            } else if (rt == 4 && param > 0) { // RT_CAT
                int repoCnt = save.getCounterMap("cat_repo", String.valueOf(param), 0);
                GameTables.CatBasicCfg ccfg = tables.catBasics.get(param);
                int propId = (ccfg != null && ccfg.propId() > 0) ? ccfg.propId() : param;
                if (repoCnt >= cnt) {
                    toConsume.add(new int[]{2, param, cnt});
                } else if (save.getPropCount(propId, defCnt) >= cnt) {
                    toConsume.add(new int[]{3, propId, cnt});
                } else if (!save.isFullTest()) {
                    sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50331).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
                    return;
                }
            } else if (param > 0) {
                if (save.getPropCount(param, defCnt) < cnt && !save.isFullTest()) {
                    sendPacket(out, 4292, ProtoWire.writer().writeInt(1, 50331).writeInt(2, giftType).writeInt(3, 1).toByteArray(), seqId);
                    return;
                }
                toConsume.add(new int[]{3, param, cnt});
            }
        }
        SyncSnapshot snap = snapshotSyncState(save);
        boolean catChanged = false;
        for (int[] c : toConsume) {
            if (c[0] == 1) {
                save.addAssetDelta(c[1], -c[2]);
            } else if (c[0] == 2) {
                save.incrementCounterMap("cat_repo", String.valueOf(c[1]), -c[2], 0);
                catChanged = true;
            } else {
                save.consumeProp(c[1], c[2], defCnt);
            }
        }
        save.put(countKey, (long) (curCount + 1));
        int winW = Math.max(0, tables.commonInt("GIFT_SEND_WIN", 70));
        int loseW = Math.max(0, tables.commonInt("GIFT_SEND_LOSE", 20));
        int strikeW = Math.max(0, tables.commonInt("GIFT_SEND_STRIKE", 10));
        int totalW = Math.max(1, winW + loseW + strikeW);
        int roll = ThreadLocalRandom.current().nextInt(totalW);
        int giftResult = (roll < winW) ? 0 : (roll < winW + loseW ? 1 : 2);
        pushSyncIfChanged(out, save, snap, Compat.listOf(),
                false, false, false, catChanged, false, false);
        sendPacket(out, 4292, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, giftType)
                .writeInt(3, giftResult)
                .toByteArray(), seqId);
    }

    private void handleGetCustomPostcard(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int reqNeko = f.getInt(1, 0);
        boolean allNeko = f.getInt(2, 1) > 0;
        String ownerName = save.getString("player_name", save.isFullTest() ? "LocalPlayer" : "新晋铲屎官");
        ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0);
        List<Map<String, Object>> list = save.getCustomPostcardsSnapshot();
        long idx = 1L;
        for (Map<String, Object> m : list) {
            int nid = (m.get("neko_id") instanceof Number n) ? n.intValue() : save.getLeadNekoTypeId();
            if (allNeko || reqNeko <= 0 || nid == reqNeko) {
                String msg = m.get("msg") != null ? String.valueOf(m.get("msg")) : "";
                long ts = (m.get("ts") instanceof Number t) ? t.longValue() : (System.currentTimeMillis() / 1000L);
                rsp.writeMsg(2, ProtoWire.writer()
                        .writeInt(1, idx)
                        .writeInt(2, nid)
                        .writeString(3, msg)
                        .writeString(4, "")
                        .writeString(5, ownerName)
                        .writeInt(6, ts));
            }
            idx++;
        }
        sendPacket(out, 4262, rsp.toByteArray(), seqId);
    }

    private int companyRemainGiveCount(LocalSave save, int favorVal) {
        GameTables.CompanyRelationCfg cfg = tables.resolveCompanyRelation(favorVal);
        int dailyMax = cfg != null ? Math.max(1, cfg.maxGiveGiftCount()) : 5;
        int used = save.getCounterMap("company_gift_daily", "count", 0);
        return Math.max(0, dailyMax - used);
    }

    private void handleAskCompanyRelationValue(OutputStream out, LocalSave save, int seqId) throws IOException {
        int val = save.getInt("company_relation_value", 0);
        sendPacket(out, 3100, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, val)
                .writeInt(3, companyRemainGiveCount(save, val))
                .toByteArray(), seqId);
    }

    private void handleCompanyGiveGift(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, int seqId) throws IOException {
        int defaultCnt = defaultPropCount(save);
        List<int[]> items = new ArrayList<>();
        int totalCount = 0;
        boolean enough = true;
        for (byte[] raw : f.getBytesList(1)) {
            ProtoWire.DecodedFields pf = ProtoWire.decode(raw);
            int pid = pf.getInt(2, 0);
            int cnt = Math.max(1, pf.getInt(3, 1));
            if (pid > 0) {
                if (save.getPropCount(pid, defaultCnt) < cnt) {
                    enough = false;
                    break;
                }
                items.add(new int[]{pid, cnt});
                totalCount += cnt;
            }
        }
        int curVal = save.getInt("company_relation_value", 0);
        int remain = companyRemainGiveCount(save, curVal);
        if (!enough || items.isEmpty() || remain < totalCount) {
            sendPacket(out, 3096, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
            return;
        }
        SyncSnapshot snap = snapshotSyncState(save);
        int favorGain = 0;
        for (int[] it : items) {
            save.consumeProp(it[0], it[1], defaultCnt);
            int unit = tables.giftFavorValues.getOrDefault(it[0], 5);
            favorGain += unit * it[1];
        }
        save.incrementCounterMap("company_gift_daily", "count", totalCount, 0);
        int newVal = curVal + favorGain;
        save.put("company_relation_value", (long) newVal);
        int avgFavor = Math.round((float) favorGain / Math.max(1, totalCount));
        int likeDegreeId = tables.resolveCompanyLikeDegreeId(avgFavor);
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
        sendPacket(out, 3096, ProtoWire.writer()
                .writeInt(1, 0)
                .writeInt(2, newVal)
                .writeInt(3, companyRemainGiveCount(save, newVal))
                .writeInt(4, likeDegreeId)
                .toByteArray(), seqId);
    }
}
