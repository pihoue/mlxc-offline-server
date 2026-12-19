package com.nekoalbum.server.lobby;

import com.nekoalbum.server.LocalSave;
import com.nekoalbum.server.ProtoWire;

import java.io.IOException;
import java.io.OutputStream;

/**
 * 大厅协议模块统一入口：按 cmdId 认领并处理自己负责的协议，未命中返回 false 交给后续模块。
 */
public interface LobbyModule {
    boolean handle(OutputStream out, LocalSave save, ProtoWire.DecodedFields f, long now,
                   int cmdId, String cmdName, byte[] body, int seqId, long[] sessionAcc) throws IOException;

    default String name() {
        return getClass().getSimpleName();
    }
}
