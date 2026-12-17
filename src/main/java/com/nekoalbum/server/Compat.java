package com.nekoalbum.server;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.*;

/**
 * Small compatibility layer so the server runs on both desktop JDK 17+ and Android API 26+.
 * Android's java.* library lacks Java 9+ collection factories, Files.readString/writeString,
 * String.isBlank/strip/repeat and URLDecoder.decode(String, Charset).
 */
public final class Compat {
    private Compat() {}

    public static <T> List<T> listOf() {
        return Collections.emptyList();
    }

    public static <T> List<T> listOf(T a) {
        return Collections.singletonList(a);
    }

    public static <T> List<T> listOf(T a, T b) {
        return Collections.unmodifiableList(Arrays.asList(a, b));
    }

    @SafeVarargs
    public static <T> List<T> listOf(T... items) {
        return Collections.unmodifiableList(new ArrayList<>(Arrays.asList(items)));
    }

    public static <K, V> Map<K, V> mapOf() {
        return Collections.emptyMap();
    }

    @SafeVarargs
    public static <K, V> Map<K, V> mapOf(K k, V v, Object... rest) {
        Map<K, V> m = new LinkedHashMap<>();
        m.put(k, v);
        for (int i = 0; i + 1 < rest.length; i += 2) {
            @SuppressWarnings("unchecked") K kk = (K) rest[i];
            @SuppressWarnings("unchecked") V vv = (V) rest[i + 1];
            m.put(kk, vv);
        }
        return Collections.unmodifiableMap(m);
    }

    public static <T> Set<T> setOf() {
        return Collections.emptySet();
    }

    public static <T> List<T> copyList(Collection<? extends T> c) {
        return Collections.unmodifiableList(new ArrayList<>(c));
    }

    public static <K, V> Map<K, V> copyMap(Map<? extends K, ? extends V> m) {
        return Collections.unmodifiableMap(new HashMap<>(m));
    }

    public static <T> Set<T> copySet(Collection<? extends T> c) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(c));
    }

    public static String readString(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    public static void writeString(Path path, CharSequence cs, OpenOption... options) throws IOException {
        Files.write(path, cs.toString().getBytes(StandardCharsets.UTF_8), options);
    }

    public static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    public static String strip(String s) {
        return s == null ? null : s.trim();
    }

    public static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) sb.append(s);
        return sb.toString();
    }

    public static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
