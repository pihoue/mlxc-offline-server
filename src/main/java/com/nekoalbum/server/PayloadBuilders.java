package com.nekoalbum.server;

import java.time.*;
import java.util.*;

/**
 * Constructs core Protobuf payloads for login, catgirls, fashions, dance performances, and rewards.
 */
public final class PayloadBuilders {
    private final GameTables tables;
    private final LocalSave save;

    public PayloadBuilders(GameTables tables, LocalSave save) {
        this.tables = tables;
        this.save = save;
    }

    public byte[] buildPingRsp(long pingId) {
        long nowS = System.currentTimeMillis() / 1000L;
        long nowNs = System.nanoTime();
        return ProtoWire.writer()
                .writeInt(1, pingId)
                .writeInt(2, nowS)
                .writeInt(3, nowNs)
                .toByteArray();
    }

    public byte[] buildUnlockFunctionListRsp() {
        ProtoWire.Writer w = ProtoWire.writer();
        for (int fid : tables.allFunctionIds) {
            w.writeSint(1, fid);
        }
        return w.toByteArray();
    }

    public byte[] buildRewardData(int type, int typeId, int count) {
        return ProtoWire.writer()
                .writeSint(1, type)
                .writeInt(3, typeId)
                .writeInt(4, Math.max(1, count))
                .toByteArray();
    }

    public byte[] buildSingleNekoActions(int nekoId) {
        ProtoWire.Writer acts = ProtoWire.writer();
        for (int g = 1; g <= 4; g++) {
            ProtoWire.Writer sa = ProtoWire.writer()
                    .writeInt(1, 1000 + g)
                    .writeInt(2, 1)
                    .writeInt(3, 1)
                    .writeInt(4, 5000)
                    .writeInt(5, g)
                    .writeInt(6, 0)
                    .writeInt(7, 100)
                    .writeInt(8, 500);
            acts.writeMsg(1, sa);
        }
        acts.writeInt(2, 30000)
                .writeInt(3, nekoId)
                .writeInt(4, 20000)
                .writeInt(5, 5000)
                .writeInt(6, 3000)
                .writeInt(7, 2000);
        return acts.toByteArray();
    }

    public byte[] buildFashionListRsp(int nkId, int sceneId, boolean onlyWearing) {
        Set<Integer> wearing = new HashSet<>(save.getWearingFashions(nkId, sceneId));
        List<Integer> allFids = tables.nekoFashions.getOrDefault(nkId, List.of());
        ProtoWire.Writer w = ProtoWire.writer().writeSint(1, 0);
        for (int fid : allFids) {
            if (onlyWearing && !wearing.contains(fid)) continue;
            ProtoWire.Writer fi = ProtoWire.writer()
                    .writeInt(1, fid)
                    .writeInt(2, wearing.contains(fid) ? 1 : 0)
                    .writeInt(3, 5);
            w.writeMsg(2, fi);
        }
        w.writeInt(3, nkId).writeInt(4, sceneId);
        return w.toByteArray();
    }

    public byte[] buildPlayerNekomm(int typeId) {
        long uid = (long) typeId * 1000L + 1L;
        int star = save.getCounterMap("neko_star", String.valueOf(uid), 5);
        int equipFetter = save.getCounterMap("neko_equip_fetter", String.valueOf(typeId), 0);
        ProtoWire.Writer w = ProtoWire.writer()
                .writeInt(1, uid)       // uid
                .writeInt(2, typeId)    // type_id
                .writeSint(3, 0)        // state (NS_IDLE)
                .writeInt(4, 0)         // end_time
                .writeInt(5, star)      // star
                .writeInt(7, 0);        // step_num

        for (int fid : save.getWearingFashions(typeId, 1)) {
            w.writeInt(8, fid);         // normalFashion
        }
        for (int fid : save.getWearingFashions(typeId, 2)) {
            w.writeInt(9, fid);         // arenaFashion
        }
        for (int fid : tables.nekoFashions.getOrDefault(typeId, List.of())) {
            w.writeMsg(10, ProtoWire.writer().writeInt(1, fid).writeInt(2, 5)); // own_fashion
        }
        w.writeInt(11, 100)             // max_hp
                .writeInt(12, 100)      // hp
                .writeInt(13, 100)      // motivation
                .writeInt(14, 0);       // is_injuryed
        int actCount = Math.min(6, tables.allDanceActionIds.size());
        for (int i = 0; i < actCount; i++) {
            w.writeMsg(17, ProtoWire.writer()
                    .writeInt(1, tables.allDanceActionIds.get(i))
                    .writeInt(2, 100)
                    .writeInt(3, 100)); // dance_action_container
        }
        List<Integer> nf = tables.nekoFashions.getOrDefault(typeId, List.of());
        if (!nf.isEmpty()) {
            w.writeMsg(26, ProtoWire.writer().writeInt(1, nf.get(0)).writeInt(2, 5)); // form_info
        }
        if (equipFetter > 0) {
            w.writeInt(36, equipFetter);
        }
        return w.toByteArray();
    }

    /**
     * Builds cmd=1999 (NK_PLAYER_DATA_SYNC) pushing nekomms so FashionDataMgr.ownfashions1/2
     * is populated via RefreshNekoFashion right after login.
     */
    public byte[] buildPlayerDataSyncNekomms() {
        ProtoWire.Writer datas = ProtoWire.writer();
        for (int typeId : tables.allNekoTypeIds) {
            datas.writeBytes(5, buildPlayerNekomm(typeId));
        }
        return ProtoWire.writer().writeMsg(1, datas).toByteArray();
    }

    public byte[] buildLobbyLoginRsp(long accountId) {
        long now = System.currentTimeMillis() / 1000L;
        long zeroTime = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond();

        String playerName = save.getString("player_name", "LocalPlayer");
        int level = save.getInt("level", 30);
        long masterUid = save.getLong("master_nekomm", 1001001L);
        int plotRoute = save.getInt("plot_route", 1001);
        int lobbyId = save.getInt("lobby_id", 1);

        ProtoWire.Writer nekommData = ProtoWire.writer();
        for (int typeId : tables.allNekoTypeIds) {
            nekommData.writeBytes(1, buildPlayerNekomm(typeId));
        }
        nekommData.writeInt(2, 0).writeInt(4, 1).writeInt(5, 0);

        ProtoWire.Writer backpack = ProtoWire.writer();
        int idx = 1;
        for (int pid : tables.starterPropIds) {
            backpack.writeMsg(1, ProtoWire.writer().writeInt(1, idx++).writeInt(2, pid).writeInt(3, 99));
        }

        ProtoWire.Writer limitNums = ProtoWire.writer()
                .writeInt(1, 100)
                .writeInt(2, 100)
                .writeInt(3, 0)
                .writeInt(4, 10)
                .writeInt(5, 10)
                .writeInt(6, 5)
                .writeInt(7, 5)
                .writeInt(8, zeroTime)
                .writeInt(9, now)
                .writeInt(10, 5);

        ProtoWire.Writer prayPower = ProtoWire.writer()
                .writeInt(1, 999)
                .writeInt(2, 999)
                .writeInt(3, 99);

        ProtoWire.Writer tutorialData = ProtoWire.writer().writeInt(1, 1);
        ProtoWire.Writer plotComp = ProtoWire.writer().writeInt(2, 0);
        ProtoWire.Writer preparePlot = ProtoWire.writer().writeInt(1, 1001).writeInt(2, 0);

        ProtoWire.Writer subQuest = ProtoWire.writer()
                .writeInt(1, 1).writeInt(2, 1).writeSint(3, 1).writeInt(4, 0);
        ProtoWire.Writer entrustQuests = ProtoWire.writer()
                .writeInt(1, 1)
                .writeSint(2, 1)
                .writeSint(3, 1)
                .writeMsg(4, subQuest)
                .writeSint(5, 1)
                .writeSint(7, 1)
                .writeSint(8, 1);

        ProtoWire.Writer cumulativeSignIn = ProtoWire.writer()
                .writeBool(1, true)
                .writeInt(2, 7);
        for (int d = 1; d <= 7; d++) cumulativeSignIn.writeInt(3, d);

        ProtoWire.Writer player = ProtoWire.writer()
                .writeInt(1, accountId)
                .writeString(2, playerName)
                .writeInt(3, level)
                .writeInt(4, 1)
                .writeInt(5, masterUid)
                .writeInt(6, now - 86400L);

        for (Map.Entry<String, Long> e : save.getAssets().entrySet()) {
            player.writeMsg(7, ProtoWire.writer()
                    .writeInt(1, Integer.parseInt(e.getKey()))
                    .writeSint(2, e.getValue()));
        }

        player.writeMsg(9, nekommData)
                .writeMsg(10, backpack)
                .writeMsg(11, limitNums)
                .writeBytes(12, new byte[0])
                .writeMsg(14, plotComp)
                .writeInt(21, 7)
                .writeMsg(22, prayPower)
                .writeMsg(23, tutorialData)
                .writeInt(25, 1)
                .writeInt(26, lobbyId)
                .writeMsg(27, entrustQuests)
                .writeMsg(30, preparePlot)
                .writeInt(32, plotRoute)
                .writeMsg(36, cumulativeSignIn);

        for (int cgId : tables.allCgIds) {
            player.writeMsg(46, ProtoWire.writer().writeInt(1, cgId).writeInt(2, 1));
        }

        return ProtoWire.writer()
                .writeInt(1, 0)
                .writeMsg(2, player)
                .writeInt(3, 0)
                .writeBool(4, false)
                .toByteArray();
    }
}
