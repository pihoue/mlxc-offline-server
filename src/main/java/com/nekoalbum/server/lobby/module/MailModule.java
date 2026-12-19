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

/** 邮件、出行奖励邮件与拜访礼物的收发协议。 */
public final class MailModule extends LobbySupport implements LobbyModule {
    public MailModule(GameTables tables, AccountManager accounts, PayloadBuilders builders) {
        super(tables, accounts, builders);
    }

    @Override
    public boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                          int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException {
        switch (cmdId) {
            case 3301 -> { // NK_FETCH_MAILS_REQ
                long mailType = f.getSint(1, 1);
                List<Map<String, Object>> mails = save.getOrInitMails();
                ProtoWire.Writer rsp = ProtoWire.writer()
                        .writeSint(1, mailType).writeInt(2, 0).writeInt(3, 0);
                int count = 0;
                for (Map<String, Object> m : mails) {
                    long mt = (m.get("mail_type") instanceof Number t) ? t.longValue() : 1L;
                    if (mailType > 0 && mailType != 3 && mt != mailType) continue;
                    long mid = (m.get("mail_id") instanceof Number id) ? id.longValue() : 1001L;
                    long rd = (m.get("read") instanceof Number r) ? r.longValue() : 0L;
                    long claimed = (m.get("is_award_get") instanceof Number c) ? c.longValue() : 0L;
                    long ts = (m.get("timestamp") instanceof Number t) ? t.longValue() : now;
                    String subj = String.valueOf(m.getOrDefault("subject", ""));
                    String bodyTxt = String.valueOf(m.getOrDefault("content", ""));
                    int rt = (m.get("reward_type") instanceof Number n) ? n.intValue() : 0;
                    int rp = (m.get("reward_param") instanceof Number n) ? n.intValue() : 0;
                    int rc = (m.get("reward_count") instanceof Number n) ? n.intValue() : 0;
                    ProtoWire.Writer mi = ProtoWire.writer()
                            .writeInt(1, mid).writeSint(2, mt).writeSint(3, rd)
                            .writeString(4, subj).writeString(5, bodyTxt);
                    if (rt > 0 && rc > 0) mi.writeBytes(6, builders.buildRewardData(rt, rp, rc));
                    mi.writeInt(7, ts).writeInt(8, claimed);
                    rsp.writeMsg(4, mi);
                    count++;
                }
                rsp.writeSint(5, 0).writeInt(6, count);
                sendPacket(out, 3302, rsp.toByteArray(), seqId);
            }

            case 3303 -> { // NK_MARK_MAIL_READ_REQ
                long mid = f.getLong(1, 0);
                save.markMailRead(mid);
                sendPacket(out, 3304, ProtoWire.writer().writeInt(1, mid).writeSint(2, f.getSint(2, 1)).toByteArray(), seqId);
            }

            case 3305 -> { // NK_DELETE_MAIL_REQ
                save.deleteMail(f.getLong(1, 0));
                sendPacket(out, 3306, ProtoWire.resultOkSint(), seqId);
            }

            case 3307 -> { // NK_RECEIVE_MAIL_ATTACHMENT_REQ
                long mid = f.getLong(1, 0);
                long mt = f.getSint(2, 1);
                SyncSnapshot snap = snapshotSyncState(save);
                ProtoWire.Writer rsp = ProtoWire.writer().writeInt(1, mid).writeSint(2, mt);
                Map<String, Object> claimed = save.claimMailAttachment(mid);
                if (claimed != null) {
                    int rt = (claimed.get("reward_type") instanceof Number n) ? n.intValue() : 0;
                    int rp = (claimed.get("reward_param") instanceof Number n) ? n.intValue() : 0;
                    int rc = (claimed.get("reward_count") instanceof Number n) ? n.intValue() : 0;
                    grantReward(save, rsp, 3, rt, rp, rc);
                }
                rsp.writeSint(4, 0);
                pushSyncIfChanged(out, save, snap, Compat.listOf(), false, false, false, false, false, false);
                sendPacket(out, 3308, rsp.toByteArray(), seqId);
            }

            case 3309 -> { // NK_DELETE_MAILS_REQ
                long mt = f.getSint(1, 1);
                save.deleteReadMails(mt);
                sendPacket(out, 3310, ProtoWire.writer().writeSint(1, mt).writeSint(2, 0).toByteArray(), seqId);
            }

            case 3311 -> { // NK_GET_SINGLE_TRAVEL_REWARD_REQ
                settleFinishedTravels(save, now);
                long rid = f.getLong(1, 0);
                long nekoUid = save.getLongCounterMap("pending_travel_rewards", String.valueOf(rid), resolveFallbackTravelNekoUid(save));
                PendingTravelData rec = resolvePendingTravelData(save, rid, nekoUid, now);
                byte[] rsp = ProtoWire.writer().writeSint(1, 0).writeMsg(2, buildTravelRewardDataMsg(save, rec)).toByteArray();
                sendPacket(out, 3312, rsp, seqId);
            }

            case 3313 -> sendPacket(out, 3314, ProtoWire.resultOkInt(), seqId);

            case 3315 -> sendPacket(out, 3316, ProtoWire.resultOkInt(), seqId);

            case 3317 -> sendPacket(out, 3318, ProtoWire.resultOkInt(), seqId);

            case 3319 -> sendPacket(out, 3320, ProtoWire.resultOkInt(), seqId);

            default -> {
                return false;
            }
        }
        return true;
    }
}
