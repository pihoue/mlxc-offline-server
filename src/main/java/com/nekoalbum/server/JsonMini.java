package com.nekoalbum.server;

import java.util.*;

/**
 * Minimal zero-dependency JSON parser and pretty-printer supporting Map, List, String, Long/Double, Boolean, null.
 */
public final class JsonMini {
    private final String s;
    private int pos;

    private JsonMini(String s) {
        this.s = s;
    }

    public static Object parse(String json) {
        if (json == null || Compat.isBlank(json)) return null;
        JsonMini p = new JsonMini(json);
        p.skipWs();
        return p.parseValue();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String json) {
        Object v = parse(json);
        if (v instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return new LinkedHashMap<>();
    }

    private void skipWs() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
            else break;
        }
    }

    private Object parseValue() {
        skipWs();
        if (pos >= s.length()) return null;
        char c = s.charAt(pos);
        return switch (c) {
            case '{' -> parseObj();
            case '[' -> parseArr();
            case '"' -> parseStr();
            case 't' -> { pos += 4; yield Boolean.TRUE; }
            case 'f' -> { pos += 5; yield Boolean.FALSE; }
            case 'n' -> { pos += 4; yield null; }
            default -> parseNum();
        };
    }

    private Map<String, Object> parseObj() {
        Map<String, Object> m = new LinkedHashMap<>();
        pos++; // '{'
        skipWs();
        if (pos < s.length() && s.charAt(pos) == '}') {
            pos++;
            return m;
        }
        while (pos < s.length()) {
            skipWs();
            String key = parseStr();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ':') pos++;
            Object val = parseValue();
            m.put(key, val);
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ',') {
                pos++;
            } else if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                break;
            } else {
                break;
            }
        }
        return m;
    }

    private List<Object> parseArr() {
        List<Object> list = new ArrayList<>();
        pos++; // '['
        skipWs();
        if (pos < s.length() && s.charAt(pos) == ']') {
            pos++;
            return list;
        }
        while (pos < s.length()) {
            list.add(parseValue());
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ',') {
                pos++;
            } else if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                break;
            } else {
                break;
            }
        }
        return list;
    }

    private String parseStr() {
        StringBuilder sb = new StringBuilder();
        pos++; // '"'
        while (pos < s.length()) {
            char c = s.charAt(pos++);
            if (c == '"') break;
            if (c == '\\' && pos < s.length()) {
                char esc = s.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 <= s.length()) {
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                    }
                    default -> sb.append(esc);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private Number parseNum() {
        int start = pos;
        boolean isFloat = false;
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+') {
                pos++;
            } else if (c == '.' || c == 'e' || c == 'E') {
                isFloat = true;
                pos++;
            } else {
                break;
            }
        }
        String num = s.substring(start, pos);
        if (num.isEmpty()) return 0L;
        return isFloat ? Double.parseDouble(num) : Long.parseLong(num);
    }

    public static String stringify(Object obj, boolean pretty) {
        StringBuilder sb = new StringBuilder(512);
        writeVal(sb, obj, pretty ? 0 : -1);
        return sb.toString();
    }

    private static void writeVal(StringBuilder sb, Object obj, int indent) {
        if (obj == null) {
            sb.append("null");
        } else if (obj instanceof String str) {
            writeEscaped(sb, str);
        } else if (obj instanceof Number || obj instanceof Boolean) {
            sb.append(obj);
        } else if (obj instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append('{');
            int nextIndent = indent >= 0 ? indent + 2 : -1;
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                if (nextIndent >= 0) {
                    sb.append('\n');
                    sb.append(Compat.repeat(" ", nextIndent));
                }
                writeEscaped(sb, String.valueOf(e.getKey()));
                sb.append(nextIndent >= 0 ? ": " : ":");
                writeVal(sb, e.getValue(), nextIndent);
            }
            if (indent >= 0) {
                sb.append('\n');
                sb.append(Compat.repeat(" ", indent));
            }
            sb.append('}');
        } else if (obj instanceof Collection<?> col) {
            if (col.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append('[');
            boolean simple = true;
            for (Object x : col) {
                if (x instanceof Map<?, ?> || x instanceof Collection<?>) {
                    simple = false;
                    break;
                }
            }
            int nextIndent = (indent >= 0 && !simple) ? indent + 2 : -1;
            boolean first = true;
            for (Object item : col) {
                if (!first) sb.append(simple && indent >= 0 ? ", " : ",");
                first = false;
                if (nextIndent >= 0) {
                    sb.append('\n');
                    sb.append(Compat.repeat(" ", nextIndent));
                }
                writeVal(sb, item, nextIndent);
            }
            if (nextIndent >= 0) {
                sb.append('\n');
                sb.append(Compat.repeat(" ", indent));
            }
            sb.append(']');
        } else {
            writeEscaped(sb, String.valueOf(obj));
        }
    }

    private static void writeEscaped(StringBuilder sb, String str) {
        sb.append('"');
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
