package com.nekoalbum.server;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Lightweight, zero-dependency Protobuf Wire Format encoder/decoder.
 * Uses standard wire types: 0 (varint), 1 (64-bit), 2 (length-delimited), 5 (32-bit).
 */
public final class ProtoWire {
    private ProtoWire() {}

    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(256);

        public Writer writeVarint(long value) {
            long v = value;
            while ((v & ~0x7FL) != 0L) {
                out.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
            out.write((int) v);
            return this;
        }

        public Writer writeTag(int fieldNo, int wireType) {
            return writeVarint(((long) fieldNo << 3) | (wireType & 7));
        }

        public Writer writeInt(int fieldNo, long value) {
            writeTag(fieldNo, 0);
            return writeVarint(value);
        }

        public Writer writeSint(int fieldNo, long value) {
            long zz = (value << 1) ^ (value >> 63);
            writeTag(fieldNo, 0);
            return writeVarint(zz);
        }

        public Writer writeBool(int fieldNo, boolean value) {
            writeTag(fieldNo, 0);
            out.write(value ? 1 : 0);
            return this;
        }

        public Writer writeBytes(int fieldNo, byte[] data) {
            if (data == null) data = new byte[0];
            writeTag(fieldNo, 2);
            writeVarint(data.length);
            out.write(data, 0, data.length);
            return this;
        }

        public Writer writeMsg(int fieldNo, Writer nested) {
            return writeBytes(fieldNo, nested.toByteArray());
        }

        public Writer writeString(int fieldNo, String str) {
            return writeBytes(fieldNo, (str == null ? "" : str).getBytes(StandardCharsets.UTF_8));
        }

        public Writer writeRaw(byte[] raw) {
            if (raw != null && raw.length > 0) {
                out.write(raw, 0, raw.length);
            }
            return this;
        }

        public int size() {
            return out.size();
        }

        public byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    public static Writer writer() {
        return new Writer();
    }

    public static byte[] resultOkInt() {
        return writer().writeInt(1, 0).toByteArray();
    }

    public static byte[] resultOkSint() {
        return writer().writeSint(1, 0).toByteArray();
    }

    public static final class DecodedFields {
        private final Map<Integer, List<Object>> map = new LinkedHashMap<>();

        void add(int fieldNo, Object val) {
            map.computeIfAbsent(fieldNo, k -> new ArrayList<>()).add(val);
        }

        public long getLong(int fieldNo, long defaultVal) {
            List<Object> list = map.get(fieldNo);
            if (list == null || list.isEmpty()) return defaultVal;
            Object v = list.get(0);
            return (v instanceof Long l) ? l : defaultVal;
        }

        public int getInt(int fieldNo, int defaultVal) {
            return (int) getLong(fieldNo, defaultVal);
        }

        public long getSint(int fieldNo, long defaultVal) {
            List<Object> list = map.get(fieldNo);
            if (list == null || list.isEmpty()) return defaultVal;
            Object v = list.get(0);
            if (v instanceof Long zz) {
                return (zz >>> 1) ^ -(zz & 1L);
            }
            return defaultVal;
        }

        public List<Integer> getIntList(int fieldNo) {
            List<Object> list = map.get(fieldNo);
            if (list == null) return Compat.listOf();
            List<Integer> res = new ArrayList<>(list.size());
            for (Object o : list) {
                if (o instanceof Long l) res.add(l.intValue());
            }
            return res;
        }

        public byte[] getBytes(int fieldNo) {
            List<Object> list = map.get(fieldNo);
            if (list == null || list.isEmpty()) return null;
            Object v = list.get(0);
            return (v instanceof byte[] b) ? b : null;
        }

        public List<byte[]> getBytesList(int fieldNo) {
            List<Object> list = map.get(fieldNo);
            if (list == null) return Compat.listOf();
            List<byte[]> res = new ArrayList<>(list.size());
            for (Object o : list) {
                if (o instanceof byte[] b) res.add(b);
            }
            return res;
        }

        public String getString(int fieldNo, String defaultVal) {
            byte[] b = getBytes(fieldNo);
            if (b != null) return new String(b, StandardCharsets.UTF_8);
            List<Object> list = map.get(fieldNo);
            if (list != null && !list.isEmpty() && list.get(0) instanceof Long l) {
                return Long.toString(l);
            }
            return defaultVal;
        }
    }

    public static DecodedFields decode(byte[] data) {
        DecodedFields out = new DecodedFields();
        if (data == null || data.length == 0) return out;
        int i = 0;
        int n = data.length;
        while (i < n) {
            long tag = 0;
            int shift = 0;
            while (i < n) {
                int b = data[i++] & 0xFF;
                tag |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
                if (shift >= 64) return out;
            }
            int fno = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (wt == 0) {
                long v = 0;
                shift = 0;
                while (i < n) {
                    int b = data[i++] & 0xFF;
                    v |= (long) (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) break;
                    shift += 7;
                    if (shift >= 64) break;
                }
                out.add(fno, v);
            } else if (wt == 2) {
                long len = 0;
                shift = 0;
                while (i < n) {
                    int b = data[i++] & 0xFF;
                    len |= (long) (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) break;
                    shift += 7;
                    if (shift >= 64) break;
                }
                int ilen = (int) Math.max(0, Math.min(len, n - i));
                byte[] val = Arrays.copyOfRange(data, i, i + ilen);
                i += ilen;
                out.add(fno, val);
            } else if (wt == 1) {
                if (i + 8 > n) break;
                out.add(fno, Arrays.copyOfRange(data, i, i + 8));
                i += 8;
            } else if (wt == 5) {
                if (i + 4 > n) break;
                out.add(fno, Arrays.copyOfRange(data, i, i + 4));
                i += 4;
            } else {
                break;
            }
        }
        return out;
    }
}
