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

/** 商店、百货、特惠商店、商城与月卡协议。 */
public final class ShopModule extends LobbySupport implements LobbyModule {
    public ShopModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3211 -> { // NK_GET_SHOP_REQ (ShopConfig.bytes -> CommodityConfig.bytes)
                int shopType = f.getInt(1, 1);
                List<Integer> items = tables.resolveShopItemIds(shopType);
                ProtoWire.Writer shop = ProtoWire.writer();
                for (int iid : items) {
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    int remain = limit > 0 ? Math.max(0, limit - bought) : 99;
                    shop.writeMsg(1, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain));
                }
                shop.writeInt(2, shopType).writeInt(3, secondsUntilDailyReset());
                sendPacket(out, 3212, ProtoWire.writer().writeInt(1, 0).writeMsg(2, shop).toByteArray(), seqId);
            }

            case 3213 -> { // NK_SHOP_REQ
                ProtoWire.Writer rsp = ProtoWire.writer();
                int totalBought = 0;
                boolean ok = true;
                List<ProtoWire.DecodedFields> reqItems = new ArrayList<>();
                Map<Integer, Long> totalCosts = new HashMap<>();
                for (byte[] raw : f.getBytesList(1)) {
                    ProtoWire.DecodedFields itf = ProtoWire.decode(raw);
                    reqItems.add(itf);
                    int iid = itf.getInt(1, 6001), inum = Math.max(1, itf.getInt(2, 1));
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    if (c == null && !save.isFullTest()) {
                        ok = false;
                        break;
                    }
                    if (!save.isFullTest() && c != null && c.nekoId() >= 1000 && c.needFavor() > 0) {
                        int favor = save.getCounterMap("neko_favor", (c.nekoId() * 1000L + 1L) + "", 0);
                        if (!isNekoOwned(save, c.nekoId()) || favor < c.needFavor()) {
                            ok = false;
                            break;
                        }
                    }
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    if (limit > 0 && bought + inum > limit) {
                        ok = false;
                        break;
                    }
                    int unitPrice = builders.computeEffectiveCommodityPrice(save, c);
                    if (c != null && unitPrice > 0) {
                        totalCosts.merge(c.assetType(), (long) unitPrice * inum, Long::sum);
                    }
                }
                if (reqItems.isEmpty()) ok = false;
                if (ok) {
                    for (Map.Entry<Integer, Long> ce : totalCosts.entrySet()) {
                        if (save.getAsset(ce.getKey()) < ce.getValue()) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (!ok) {
                    sendPacket(out, 3214, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                Set<Integer> fashBefore = new LinkedHashSet<>(save.getIntList("unlocked_fashions", Compat.listOf()));
                boolean creditsChanged = false;
                List<int[]> boughtFashions = new ArrayList<>();
                List<int[]> boughtItems = new ArrayList<>();
                rsp.writeInt(1, 0);
                for (ProtoWire.DecodedFields itf : reqItems) {
                    int iid = itf.getInt(1, 6001), inum = Math.max(1, itf.getInt(2, 1));
                    totalBought += inum;
                    int boughtNow = save.incrementCounterMap("shop_bought", String.valueOf(iid), inum, 0);
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int remain = limit > 0 ? Math.max(0, limit - boughtNow) : 99;
                    if (c != null) {
                        int unitPrice = builders.computeEffectiveCommodityPrice(save, c);
                        if (unitPrice > 0) save.addAssetDelta(c.assetType(), -(long) unitPrice * inum);
                        if (c.vipCredits() > 0) {
                            long vc = (long) c.vipCredits() * inum;
                            save.addAssetDelta(6, vc);  // AT_CASH (VIP/皮克手册积分)
                            save.incrementCounterMap("credits_acc", "6", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                            save.addAssetDelta(11, vc);
                            save.incrementCounterMap("credits_acc", "11", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                            creditsChanged = true;
                        }
                        if (c.actCredits() > 0) {
                            long ac = (long) c.actCredits() * inum;
                            save.addAssetDelta(12, ac);
                            save.incrementCounterMap("credits_acc", "12", (int) Math.min(Integer.MAX_VALUE, ac), 0);
                            creditsChanged = true;
                        }
                        int addCnt = c.sellNum() * inum;
                        int rwType = tables.resolveCommodityRewardType(c.propId());
                        grantReward(save, rsp, 3, rwType, c.propId(), addCnt);
                        boughtItems.add(new int[]{c.propId(), inum});
                        GameTables.PropCfg pc = tables.propConfigs.get(c.propId());
                        if (rwType == 18 || (pc != null && pc.propType() == 9)) {
                            int fNeko = c.nekoId() > 0 ? c.nekoId()
                                    : (tables.fashionConfigs.containsKey(c.propId()) ? tables.fashionConfigs.get(c.propId()).nekoId() : 0);
                            boughtFashions.add(new int[]{c.propId(), fNeko});
                        }
                    } else {
                        save.addAssetDelta(1, -10L * inum);
                        grantReward(save, rsp, 3, 3, iid, inum);
                        boughtItems.add(new int[]{iid, inum});
                    }
                    rsp.writeMsg(2, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain));
                }
                if (totalBought > 0) {
                    for (int[] bi : boughtItems) {
                        updateEntrustProgress(save, 4, bi[0], bi[1]);  // EQT_STORE_BUY
                        updateEntrustProgress(save, 13, bi[0], bi[1]); // EQT_SACRIFICE_SHOP
                        updateEntrustProgress(save, 53, bi[0], bi[1]); // EQT_DAILY_SHOP_TRAVEL
                        updateEntrustProgress(save, 55, bi[0], bi[1]); // EQT_DAILY_SHOP_COIN
                    }
                    for (int[] bf : boughtFashions) {
                        updateEntrustProgress(save, 10, bf[0], bf[1], 1); // EQT_BUY_FASHION (p1=fid, p2=nekoId)
                    }
                    syncCurrentEntrustProgress(save);
                    boolean dqChg = advanceDailyQuestByType(save, 15, totalBought); // DQT_STORE_BUY
                    Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                    List<Integer> changedNekos = collectFashionRewardNekoIds(save, fashBefore);
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                            true, creditsChanged, true, false, dqChg, false), 0);
                }
                sendPacket(out, 3214, rsp.toByteArray(), seqId);
            }

            case 3815 -> { // NK_GET_SPECIAL_SHOP_REQ (PreferentShopConfig -> CommodityConfig.bytes)
                int shopType = f.getInt(1, 0);
                List<Integer> items = selectSpecialShopItems(shopType);
                ProtoWire.Writer shop = ProtoWire.writer().writeInt(1, shopType);
                for (int iid : items) {
                    GameTables.CommodityCfg c = tables.commodities.get(iid);
                    if (c == null) continue;
                    int limit = builders.computeEffectiveCommodityLimit(save, c);
                    int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                    int remain = limit > 0 ? Math.max(0, limit - bought) : 99;
                    int refreshRemain = shopCountdownSec(c.shopId());
                    shop.writeMsg(2, ProtoWire.writer().writeInt(1, iid).writeInt(2, remain).writeInt(3, refreshRemain));
                }
                sendPacket(out, 3816, ProtoWire.writer().writeInt(1, 0).writeMsg(2, shop).toByteArray(), seqId);
            }

            case 3817 -> { // NK_SPECIAL_SHOP_REQ (effectivePrice + TET_SHOP_DISCOUNT(30) + TET_SHOP_ITEM_LIMIT(31))
                int iid = f.getInt(1, 0), inum = Math.max(1, f.getInt(2, 1));
                GameTables.CommodityCfg c = tables.commodities.get(iid);
                int limit = builders.computeEffectiveCommodityLimit(save, c);
                int bought = save.getCounterMap("shop_bought", String.valueOf(iid), 0);
                int unitPrice = builders.computeEffectiveCommodityPrice(save, c);
                if (c == null
                        || (limit > 0 && bought + inum > limit)
                        || (unitPrice > 0 && save.getAsset(c.assetType()) < (long) unitPrice * inum)) {
                    sendPacket(out, 3818, ProtoWire.writer().writeInt(1, 1).toByteArray(), seqId);
                    break;
                }
                int boughtNow = save.incrementCounterMap("shop_bought", String.valueOf(iid), inum, 0);
                int remain = limit > 0 ? Math.max(0, limit - boughtNow) : 99;
                int refreshRemain = shopCountdownSec(c.shopId());
                ProtoWire.Writer good = ProtoWire.writer().writeInt(1, iid).writeInt(2, remain).writeInt(3, refreshRemain);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, 0).writeMsg(2, good);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (unitPrice > 0) save.addAssetDelta(c.assetType(), -(long) unitPrice * inum);
                boolean creditsChanged = false;
                if (c.vipCredits() > 0) {
                    long vc = (long) c.vipCredits() * inum;
                    save.addAssetDelta(6, vc);
                    save.incrementCounterMap("credits_acc", "6", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                    save.addAssetDelta(11, vc);
                    save.incrementCounterMap("credits_acc", "11", (int) Math.min(Integer.MAX_VALUE, vc), 0);
                    creditsChanged = true;
                }
                if (c.actCredits() > 0) {
                    long ac = (long) c.actCredits() * inum;
                    save.addAssetDelta(12, ac);
                    save.incrementCounterMap("credits_acc", "12", (int) Math.min(Integer.MAX_VALUE, ac), 0);
                    creditsChanged = true;
                }
                int rwType = tables.resolveCommodityRewardType(c.propId());
                grantReward(save, rsp, 3, rwType, c.propId(), c.sellNum() * inum);
                List<Integer> changedNekos = new ArrayList<>();
                if (rwType == 18) {
                    GameTables.FashionCfg fc = tables.fashionConfigs.get(c.propId());
                    if (fc != null && fc.nekoId() > 0) changedNekos.add(fc.nekoId());
                }
                int nkParam = changedNekos.isEmpty() ? save.getLeadNekoTypeId() : changedNekos.get(0);
                updateEntrustProgress(save, 4, c.propId(), inum);
                updateEntrustProgress(save, 13, c.propId(), inum);
                updateEntrustProgress(save, 53, c.propId(), inum);
                updateEntrustProgress(save, 55, c.propId(), inum);
                if (rwType == 18) {
                    updateEntrustProgress(save, 10, c.propId(), nkParam, inum);
                }
                syncCurrentEntrustProgress(save);
                boolean dqChg = advanceDailyQuestByType(save, 15, inum); // DQT_STORE_BUY
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, changedNekos, Compat.listOf(),
                        false, creditsChanged, true, false, dqChg, false), 0);
                sendPacket(out, 3818, rsp.toByteArray(), seqId);
            }

            case 4219 -> { // SHOP_EVENT_OPTION_REQ (ShopEventOption.bytes + SpecialEventConfig[1])
                GameTables.SpecialEventCfg seCfg = tables.specialEvents.get(1);
                int maxOpt = seCfg != null && seCfg.count() > 0 ? seCfg.count() : 2;
                List<GameTables.ShopEventOptionCfg> pool = new ArrayList<>();
                for (GameTables.ShopEventOptionCfg opt : tables.shopEventOptions.values()) {
                    if (opt.weight() > 0) pool.add(opt);
                }
                List<Integer> picked = pickWeightedDistinct(pool, maxOpt);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(2, 0);
                for (int oid : picked) rsp.writeInt(1, oid);
                sendPacket(out, 4220, rsp.toByteArray(), seqId);
            }

            case 4221 -> { // SHOP_EVENT_REWARD_REQ (ShopEventOption.bytes + daily cap RANDOM_EVENT_MAX_COUNT=10, result=2)
                int optId = f.getInt(1, 0);
                int maxEv = tables.commonInt("RANDOM_EVENT_MAX_COUNT", 10);
                int usedEv = save.getCounterMap("daily_shop_event_used", "count", 0);
                ProtoWire.Writer rsp = ProtoWire.writer();
                GameTables.ShopEventOptionCfg opt = tables.shopEventOptions.get(optId);
                int isFirst = 0;
                SyncSnapshot snap = snapshotSyncState(save);
                if (opt != null && usedEv < maxEv) {
                    save.setCounterMap("daily_shop_event_used", "count", usedEv + 1);
                    isFirst = save.getCounterMap("shop_event_first", String.valueOf(optId), 0) == 0 ? 1 : 0;
                    if (isFirst == 1) save.setCounterMap("shop_event_first", String.valueOf(optId), 1);
                    save.addUniqueInt("shop_event_triggered", optId);
                    int dropId = isFirst == 1 ? opt.firstDropId() : opt.normalDropId();
                    if (dropId <= 0) dropId = opt.firstDropId() > 0 ? opt.firstDropId() : opt.normalDropId();
                    for (GameTables.CostItem d : tables.rollDropPackage(dropId)) {
                        grantReward(save, rsp, 1, d.type(), d.param(), d.count());
                    }
                }
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                rsp.writeInt(2, opt != null ? 0 : 1).writeInt(3, isFirst).writeInt(4, optId);
                sendPacket(out, 4222, rsp.toByteArray(), seqId);
            }

            case 4239 -> { // EXCHANGE_COUPON_CODE (offline mode has no official CDKEY batch table -> ERRCODE_CDKEY_CODE_NOT_EXIST=54003)
                String code = f.getString(1, "").trim();
                sendPacket(out, 4240, ProtoWire.writer().writeInt(1, 54003).writeString(2, code).toByteArray(), seqId);
            }

            case 4241 -> sendPacket(out, 4242, ProtoWire.writer().writeInt(1, 0).writeInt(2, 0).writeInt(4, 0).writeInt(5, f.getInt(1, 0)).toByteArray(), seqId);

            case 55001 -> { // LOBBY_EXCHANGE_REDEEM_CODE (offline mode has no official CDKEY table -> ERRCODE_CDKEY_CODE_NOT_EXIST=54003)
                sendPacket(out, 55002, ProtoWire.writer().writeSint(1, 54003).toByteArray(), seqId);
            }

            case 61001 -> handleMonthCardPull(out, save, now, seqId); // LOBBY_MONTH_CARD_PULL_DATA_REQ

            case 61005 -> handleMallPullData(out, save, now, seqId); // LOBBY_MALL_PULL_DATA_REQ

            case 61007 -> handleMallPurchase(out, save, f, now, seqId); // LOBBY_MALL_PURCHASE_REQ

            case 61009 -> sendPacket(out, 61010, ProtoWire.resultOkSint(), seqId);

            case 61013 -> sendPacket(out, 61014, ProtoWire.resultOkSint(), seqId);

            case 61003 -> { // MONTH_CARD daily claim (MonthCard.bytes -> DropPackageConfig, no fake fallback for unknown cardId)
                int cardId = Math.max(1, f.getInt(1, 1));
                String dayKey = "mc_" + cardId + "_" + LocalDate.now();
                ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
                GameTables.MonthCardCfg mcfg = tables.monthCards.get(cardId);
                Integer pkgId = mcfg != null ? mcfg.dailyDrop() : tables.monthCardDailyDropPkg.get(cardId);
                Map<String, Long> bagBefore = save.getCounterMapSnapshot("backpack");
                if (pkgId != null && pkgId > 0 && save.getCounterMap("one_shot_claimed", dayKey, 0) == 0) {
                    save.setCounterMap("one_shot_claimed", dayKey, 1);
                    for (GameTables.CostItem d : tables.rollDropPackage(pkgId)) {
                        grantReward(save, rsp, 2, d.type(), d.param(), d.count());
                    }
                }
                boolean dqChg = advanceDailyQuestByType(save, 23, 1); // DQT_MONTHCARD_REWARD
                Map<Integer, Integer> changedProps = diffBackpackChanges(save, bagBefore);
                if (dqChg || !changedProps.isEmpty()) {
                    sendPacket(out, 1999, builders.buildPlayerDataSync(save, changedProps, Compat.listOf(), Compat.listOf(),
                            true, false, false, false, dqChg, false), 0);
                }
                sendPacket(out, 61004, rsp.toByteArray(), seqId);
            }

            default -> {
                return false;
            }
        }
        return true;
    }

    private List<Integer> pickWeightedDistinct(List<GameTables.ShopEventOptionCfg> pool, int count) {
        List<GameTables.ShopEventOptionCfg> rem = new ArrayList<>(pool);
        List<Integer> out = new ArrayList<>();
        for (int k = 0; k < count && !rem.isEmpty(); k++) {
            long sum = 0;
            for (GameTables.ShopEventOptionCfg o : rem) sum += Math.max(0, o.weight());
            int pickIdx = 0;
            if (sum > 0) {
                long r = ThreadLocalRandom.current().nextLong(sum), cur = 0;
                for (int i = 0; i < rem.size(); i++) {
                    cur += Math.max(0, rem.get(i).weight());
                    if (r < cur) { pickIdx = i; break; }
                }
            }
            out.add(rem.remove(pickIdx).id());
        }
        return out;
    }

    private List<Integer> selectSpecialShopItems(int specialShopType) {
        List<GameTables.PreferentShopRule> rules = tables.preferentShopsByType.getOrDefault(specialShopType, Compat.listOf());
        List<Integer> out = new ArrayList<>();
        Set<Integer> seen = new LinkedHashSet<>();
        for (GameTables.PreferentShopRule rule : rules) {
            if (rule.refreshNum() <= 0) continue;
            List<Integer> list = tables.shopItemsByType.getOrDefault(rule.shopId(), Compat.listOf());
            int take = Math.min(rule.refreshNum(), list.size());
            for (int i = 0; i < take && out.size() < 30; i++) {
                if (seen.add(list.get(i))) out.add(list.get(i));
            }
            if (out.size() >= 30) break;
        }
        if (out.isEmpty()) {
            for (GameTables.PreferentShopRule rule : rules) {
                for (int iid : tables.shopItemsByType.getOrDefault(rule.shopId(), Compat.listOf())) {
                    if (seen.add(iid)) out.add(iid);
                    if (out.size() >= 30) break;
                }
                if (out.size() >= 30) break;
            }
        }
        return out;
    }

    private int shopCountdownSec(int shopIdOrType) {
        GameTables.PreferentShopRule rule = tables.preferentShopByShopId.get(shopIdOrType);
        if (rule != null && rule.offshelfHours() > 0) {
            return rule.offshelfHours() * 3600;
        }
        GameTables.ShopScheduleCfg pref = tables.preferentShopSchedules.get(shopIdOrType);
        if (pref != null && pref.refreshIntervalSec() > 0) {
            return pref.refreshIntervalSec();
        }
        return Math.max(60, secondsUntilDailyReset());
    }

    private void handleMonthCardPull(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0);
        for (GameTables.MonthCardCfg mc : tables.monthCards.values()) {
            long expAt = save.getLongCounterMap("month_card_expire", String.valueOf(mc.id()), 0L);
            if (expAt > now || save.isFullTest()) {
                String dayKey = "mc_" + mc.id() + "_" + LocalDate.now();
                int canDaily = save.getCounterMap("one_shot_claimed", dayKey, 0) == 0 ? 1 : 0;
                rsp.writeMsg(2, ProtoWire.writer()
                        .writeInt(1, mc.id())
                        .writeInt(2, save.getLongCounterMap("month_card_buy", String.valueOf(mc.id()), now))
                        .writeInt(3, expAt > now ? expAt : now + (long) Math.max(1, mc.days()) * 86400L)
                        .writeInt(5, canDaily));
            }
        }
        sendPacket(out, 61002, rsp.toByteArray(), seqId);
    }

    private void handleMallPullData(OutputStream out, LocalSave save, long now, int seqId) throws IOException {
        ProtoWire.Writer mallW = ProtoWire.writer();
        for (GameTables.MallItemCfg item : tables.mallItems.values()) {
            int bought = save.getCounterMap("mall_bought", String.valueOf(item.id()), 0);
            if (bought > 0) {
                mallW.writeMsg(2, ProtoWire.writer().writeInt(1, item.id()).writeInt(2, bought));
            }
            if (item.limitRule() > 0) {
                GameTables.MallLimitRuleCfg lr = tables.mallLimitRules.get(item.limitRule());
                if (lr != null && lr.limitNum() > 0) {
                    mallW.writeMsg(1, ProtoWire.writer()
                            .writeInt(1, item.id())
                            .writeInt(2, Math.max(0, lr.limitNum() - bought))
                            .writeInt(3, now));
                }
            }
        }
        for (GameTables.MonthCardCfg mc : tables.monthCards.values()) {
            long expAt = save.getLongCounterMap("month_card_expire", String.valueOf(mc.id()), 0L);
            if (expAt > now || save.isFullTest()) {
                mallW.writeMsg(3, ProtoWire.writer()
                        .writeInt(1, mc.id())
                        .writeInt(2, save.getLongCounterMap("month_card_buy", String.valueOf(mc.id()), now))
                        .writeInt(3, expAt > now ? expAt : now + (long) Math.max(1, mc.days()) * 86400L));
            }
        }
        sendPacket(out, 61006, ProtoWire.writer().writeSint(1, 0).writeMsg(2, mallW).toByteArray(), seqId);
    }

    private void handleMallPurchase(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now, int seqId) throws IOException {
        int itemId = f.getInt(1, 0);
        String channel = f.getString(2, "local");
        GameTables.MallItemCfg item = tables.mallItems.get(itemId);
        // 仅允许非人民币直购的站内货币购买，真实货币(currencyType==6)在离线模式下拒绝伪造发货
        if (item == null || item.currencyType() == 6) {
            sendPacket(out, 61008, ProtoWire.writer().writeSint(1, 1).writeString(2, channel).toByteArray(), seqId);
            return;
        }
        if (item.limitRule() > 0) {
            GameTables.MallLimitRuleCfg lr = tables.mallLimitRules.get(item.limitRule());
            int bought = save.getCounterMap("mall_bought", String.valueOf(itemId), 0);
            if (lr != null && lr.limitNum() > 0 && bought >= lr.limitNum()) {
                sendPacket(out, 61008, ProtoWire.writer().writeSint(1, 1).writeString(2, channel).toByteArray(), seqId);
                return;
            }
        }
        SyncSnapshot snap = snapshotSyncState(save);
        if (item.price() > 0 && !consumeCosts(save, Compat.listOf(new GameTables.CostItem(item.currencyType(), item.currencyType(), item.price())))) {
            sendPacket(out, 61008, ProtoWire.writer().writeSint(1, 1).writeString(2, channel).toByteArray(), seqId);
            return;
        }
        save.incrementCounterMap("mall_bought", String.valueOf(itemId), 1, 0);
        String orderId = "LOCAL_" + save.getAccountId() + "_" + itemId + "_" + now;
        ProtoWire.Writer rsp = ProtoWire.writer().writeSint(1, 0).writeString(2, channel).writeString(3, orderId);
        int dropId = item.normalDropGift() > 0 ? item.normalDropGift() : (item.itemType() == 11 ? item.itemParam() : 0);
        if (dropId > 0) {
            for (GameTables.CostItem d : tables.rollDropPackage(dropId)) {
                grantReward(save, rsp, 4, d.type(), d.param(), d.count());
            }
        }
        pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
        sendPacket(out, 61008, rsp.toByteArray(), seqId);
    }
}
