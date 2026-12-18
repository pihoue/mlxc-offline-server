package com.nekoalbum.local;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import com.nekoalbum.server.EmbeddedServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Auto-initialized ContentProvider embedded in the patched APK.
 * On app process start it extracts the bundled server data into the app's private files dir,
 * writes local_override.lua into the app's external files dir (where SDKManager.lua reads it),
 * and starts the offline Java server in-process on 127.0.0.1 so the game client connects to
 * its built-in server without any PC or adb reverse.
 */
public final class ServerBootstrapProvider extends ContentProvider {
    private static final String TAG = "NekoEmbedded";
    private static final int BUNDLE_REV = 1;
    private static final String DATA_ASSET_ZIP = "neko-server-data.zip";
    private static final String OVERRIDE_ASSET = "neko-server/local_override.lua";
    private static final int LOGIN_PORT = 17810;
    private static final int NOTICE_PORT = 17610;
    private static final int LOBBY_PORT = 18080;

    private static volatile EmbeddedServer server;

    @Override
    public boolean onCreate() {
        final Context ctx = getContext();
        if (ctx == null) return true;
        Thread t = new Thread(() -> boot(ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx),
                "neko-embedded-server-init");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static synchronized void boot(Context ctx) {
        if (server != null) return;
        try {
            if (Build.VERSION.SDK_INT < 26) {
                Log.w(TAG, "Android 8.0 (API 26)+ required for embedded server; SDK=" + Build.VERSION.SDK_INT);
                return;
            }
            File root = new File(ctx.getFilesDir(), "neko-server");
            if (!root.exists()) root.mkdirs();

            String want = dataSignature(ctx);
            File marker = new File(root, "bundle.version");
            String have = readText(marker);
            if (!root.isDirectory() || !want.equals(have) || !new File(root, "server-data/table_data").isDirectory()) {
                Log.i(TAG, "Extracting bundled server data...");
                extractData(ctx, root);
                writeText(marker, want);
            }

            copyOverride(ctx);

            long t0 = System.currentTimeMillis();
            EmbeddedServer es = new EmbeddedServer(root.toPath(), "127.0.0.1", "127.0.0.1",
                    LOGIN_PORT, NOTICE_PORT, LOBBY_PORT);
            server = es;
            Log.i(TAG, "Embedded server ready in " + (System.currentTimeMillis() - t0) + " ms: " + es.describe());
        } catch (Throwable t) {
            Log.e(TAG, "Embedded server failed to start", t);
        }
    }

    private static void extractData(Context ctx, File root) throws IOException {
        String rootPath = root.getCanonicalPath();
        try (InputStream raw = ctx.getAssets().open(DATA_ASSET_ZIP);
             ZipInputStream zin = new ZipInputStream(raw)) {
            ZipEntry e;
            byte[] buf = new byte[16 * 1024];
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.contains("..")) continue;
                File out = new File(root, name);
                String outPath = out.getCanonicalPath();
                if (!outPath.startsWith(rootPath + File.separator)) continue;
                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (OutputStream os = new FileOutputStream(out)) {
                    int n;
                    while ((n = zin.read(buf)) > 0) os.write(buf, 0, n);
                }
            }
        }
    }

    private static void copyOverride(Context ctx) {
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext == null) {
                Log.w(TAG, "getExternalFilesDir(null) returned null; local_override.lua not deployed");
                return;
            }
            if (!ext.exists()) ext.mkdirs();
            byte[] data;
            try (InputStream in = ctx.getAssets().open(OVERRIDE_ASSET);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                data = bos.toByteArray();
            }
            File target = new File(ext, "local_override.lua");
            byte[] existing = readBytes(target);
            if (existing != null && Arrays.equals(existing, data)) {
                return;
            }
            try (OutputStream os = new FileOutputStream(target)) {
                os.write(data);
            }
            Log.i(TAG, "Deployed local_override.lua -> " + target.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "Failed to deploy local_override.lua", t);
        }
    }

    private static String dataSignature(Context ctx) {
        int versionCode = 0;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            versionCode = pi.versionCode;
        } catch (Exception ignored) {}
        long crc = 0L;
        long total = 0L;
        try (InputStream raw = ctx.getAssets().open(DATA_ASSET_ZIP)) {
            CRC32 digest = new CRC32();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = raw.read(buf)) > 0) {
                digest.update(buf, 0, n);
                total += n;
            }
            crc = digest.getValue();
        } catch (IOException ignored) {}
        return versionCode + ":" + BUNDLE_REV + ":" + total + ":" + crc;
    }

    private static byte[] readBytes(File f) {
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static String readText(File f) {
        if (!f.isFile()) return "";
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[256];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeText(File f, String s) {
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
