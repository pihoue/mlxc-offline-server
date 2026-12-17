#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Build the all-in-one embedded APK: game client + in-process offline server + data payload.

Compared with mlxc_local_debug_usb.apk this APK additionally contains:
  - classes3.dex: the Java server (compiled to Android DEX) + ServerBootstrapProvider
  - AndroidManifest.xml patched with the bootstrap <provider> (auto-start on app launch)
  - assets/neko-server-data.zip: table_data + proto_enums.json + lang_CN.lua
  - assets/neko-server/local_override.lua: login UI script auto-deployed by the provider
All client URLs point to 127.0.0.1 (loopback inside the same Android device/process).

Prerequisites:
  - android-8.0.0/android.jar, android-34/android.jar, android-15/lib/d8.jar under android-build-tools/
  - intermediates under build/embedded/ (auto-cleaned after success; use --keep-intermediates to keep)
Run this script with --compile to do javac + d8 automatically before packaging.
"""

import argparse
import importlib.util
import io
import os
import shutil
import struct
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))


def _detect_layout():
    """Return (repo_root, project_root). Works from <project>/tools/ and <repo>/packaging/tools/."""
    parent = os.path.abspath(os.path.join(HERE, ".."))
    marker = os.path.join("src", "main", "java", "com", "nekoalbum", "server", "Main.java")
    candidates = [os.path.abspath(os.path.join(HERE, "..", "..")), os.path.join(parent, "server-java")]
    for cand in candidates:
        if os.path.isfile(os.path.join(cand, marker)):
            return cand, os.path.dirname(cand)
    return os.path.join(parent, "server-java"), parent


REPO_ROOT, ROOT = _detect_layout()
TOOLS = os.path.join(ROOT, "android-build-tools")
BT = os.path.join(TOOLS, "android-15")
ANDROID26_JAR = os.path.join(TOOLS, "android-8.0.0", "android.jar")
ANDROID34_JAR = os.path.join(TOOLS, "android-34", "android.jar")
D8_JAR = os.path.join(BT, "lib", "d8.jar")

PROVIDER_CLASS = "com.nekoalbum.local.ServerBootstrapProvider"
PROVIDER_AUTHORITY = "com.sevendoc.mlxc.aligames.neko.server"
DATA_ASSET = "assets/neko-server-data.zip"
OVERRIDE_ASSET = "assets/neko-server/local_override.lua"
DEX_ENTRY = "classes3.dex"


def load_base_module():
    path = os.path.join(REPO_ROOT, "client-patch", "build_local_debug_apk.py")
    spec = importlib.util.spec_from_file_location("base_apk_builder", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


# ---------------- AXML manifest patching ----------------

def parse_string_pool(d, off):
    ct, hs, csz = struct.unpack_from("<HHI", d, off)
    assert ct == 0x0001
    sc, styc, flags, soff, ssty = struct.unpack_from("<IIIII", d, off + 8)
    assert (flags & 0x100) == 0, "only UTF-16 string pools supported"
    offsets = struct.unpack_from("<%dI" % sc, d, off + 28)
    base = off + soff
    strs = []
    for o in offsets:
        p = base + o
        ln = struct.unpack_from("<H", d, p)[0]
        p += 2
        if ln & 0x8000:
            ln = struct.unpack_from("<H", d, p)[0]
            p += 2
        strs.append(d[p:p + 2 * ln].decode("utf-16le", "replace"))
    return strs, csz


def build_string_pool(strs, header_size=28):
    data = bytearray()
    offsets = []
    for s in strs:
        offsets.append(len(data))
        raw = s.encode("utf-16le")
        if len(s) > 0x7FFF:
            raise ValueError("string too long for AXML")
        data += struct.pack("<H", len(s))
        data += raw
        data += b"\x00\x00"
        while len(data) % 4:
            data += b"\x00"
    strings_start = header_size + 4 * len(strs)
    chunk = bytearray()
    chunk += struct.pack("<HHIIIIII", 0x0001, header_size, strings_start + len(data), len(strs), 0, 0, strings_start, 0)
    for o in offsets:
        chunk += struct.pack("<I", o)
    chunk += data
    while len(chunk) % 4:
        chunk += b"\x00"
    return bytes(chunk)


def patch_manifest(d, provider_class, authority, min_sdk=26):
    # parse chunks
    ct, hs, total = struct.unpack_from("<HHI", d, 0)
    assert ct == 0x0003 and hs == 8
    d = bytearray(d)
    sp_off = 8
    strs, sp_size = parse_string_pool(d, sp_off)
    pos = sp_off + sp_size
    ct2, hs2, csz2 = struct.unpack_from("<HHI", d, pos)
    assert ct2 == 0x0180
    resmap_chunk = d[pos:pos + csz2]
    pos += csz2
    nodes_start = pos

    def idx_of(s):
        return strs.index(s)

    s_name = idx_of("name")
    s_auth = idx_of("authorities")
    s_exported = idx_of("exported")
    s_provider = idx_of("provider")
    s_application = idx_of("application")
    s_uses_sdk = idx_of("uses-sdk")
    s_min_sdk = idx_of("minSdkVersion")

    new_class_idx = len(strs)
    strs2 = strs + [provider_class]
    new_auth_idx = len(strs2)
    strs2.append(authority)

    # walk nodes: compute patched uses-sdk bytes, capture template provider chunks, find application end
    prefix = bytearray()
    inserted = None
    application_end = None
    depth = 0
    app_depth = None
    provider_start_tpl = None
    provider_end_tpl = None
    pending_provider = False
    p = nodes_start
    while p < len(d):
        t, hs_, cs = struct.unpack_from("<HHI", d, p)
        chunk = bytearray(d[p:p + cs])
        if t == 0x0102:
            ns, nm = struct.unpack_from("<II", d, p + 16)
            astart, asize, acount = struct.unpack_from("<HHH", d, p + 24)
            ename = strs[nm]
            if ename == "uses-sdk":
                ap = p + 16 + astart
                for i in range(acount):
                    ans, an, rv, sz, r0, dt, dv = struct.unpack_from("<IIIHBBI", d, ap + i * asize)
                    if strs[an] == "minSdkVersion":
                        struct.pack_into("<I", d, ap + i * asize + 16, min_sdk)  # typed data (in-place)
            elif ename == "provider":
                if provider_start_tpl is None and acount == 3:
                    # template with name/exported/authorities
                    names = []
                    ap = p + 16 + astart
                    for i in range(acount):
                        ans, an, rv, sz, r0, dt, dv = struct.unpack_from("<IIIHBBI", d, ap + i * asize)
                        names.append((strs[an], (ap - p) + i * asize, dt))
                    if {n for n, _, _ in names} == {"name", "exported", "authorities"}:
                        provider_start_tpl = chunk
                        pending_provider = True
            if ename == "application" and app_depth is None:
                app_depth = depth
            depth += 1
        elif t == 0x0103:
            depth -= 1
            ns, nm = struct.unpack_from("<II", d, p + 16)
            ename = strs[nm]
            if ename == "provider" and pending_provider and provider_end_tpl is None:
                provider_end_tpl = chunk
                pending_provider = False
            if ename == "application" and app_depth is not None and depth == app_depth:
                application_end = p
        p += cs

    assert provider_start_tpl is not None, "no template <provider> found"
    assert provider_end_tpl is not None, "no template </provider> found"
    assert application_end is not None, "application end not found"

    # build our provider start chunk from template
    pst = bytearray(provider_start_tpl)
    astart, asize, acount = struct.unpack_from("<HHH", pst, 24)
    ap = 16 + astart
    for i in range(acount):
        ans, an, rv, sz, r0, dt, dv = struct.unpack_from("<IIIHBBI", pst, ap + i * asize)
        aname = strs[an]
        if aname == "name" and dt == 0x03:
            struct.pack_into("<I", pst, ap + i * asize + 8, new_class_idx)
            struct.pack_into("<I", pst, ap + i * asize + 16, new_class_idx)
        elif aname == "authorities" and dt == 0x03:
            struct.pack_into("<I", pst, ap + i * asize + 8, new_auth_idx)
            struct.pack_into("<I", pst, ap + i * asize + 16, new_auth_idx)
        elif aname == "exported" and dt == 0x12:
            struct.pack_into("<I", pst, ap + i * asize + 16, 0)

    new_sp = build_string_pool(strs2)
    before = bytes(d[sp_off + sp_size + csz2:application_end])
    after = bytes(d[application_end:])
    body = new_sp + resmap_chunk + before + bytes(pst) + bytes(provider_end_tpl) + after
    out = bytearray()
    out += struct.pack("<HHI", 0x0003, 8, 8 + len(body))
    out += body
    assert len(out) % 4 == 0
    return bytes(out)


# ---------------- build steps ----------------

def compile_server_dex():
    classes_dir = os.path.join(ROOT, "build", "embedded", "classes")
    dex_dir = os.path.join(ROOT, "build", "embedded", "dex")
    if os.path.exists(classes_dir):
        shutil.rmtree(classes_dir)
    if os.path.exists(dex_dir):
        shutil.rmtree(dex_dir)
    os.makedirs(classes_dir)
    os.makedirs(dex_dir)
    src_roots = [
        os.path.join(REPO_ROOT, "src", "main", "java"),
        os.path.join(REPO_ROOT, "android-embed", "src", "main", "java"),
    ]
    javas = []
    for r in src_roots:
        for dp, _, fs in os.walk(r):
            for f in fs:
                if f.endswith(".java"):
                    javas.append(os.path.join(dp, f))
    print(f"[JAVAC] {len(javas)} Java files -> {classes_dir}", flush=True)
    cmd = ["javac", "--release", "17", "-encoding", "UTF-8", "-cp", ANDROID34_JAR, "-d", classes_dir] + javas
    subprocess.run(cmd, check=True)
    class_files = []
    for dp, _, fs in os.walk(classes_dir):
        for f in fs:
            if f.endswith(".class"):
                class_files.append(os.path.join(dp, f))
    argfile = os.path.join(ROOT, "build", "embedded", "classes.txt")
    with open(argfile, "w", encoding="utf-8") as f:
        f.write("\n".join(class_files) + "\n")
    print(f"[D8] dexing {len(class_files)} classes, min-api 26", flush=True)
    subprocess.run([
        "java", "-cp", D8_JAR, "com.android.tools.r8.D8",
        "--release", "--min-api", "26", "--lib", ANDROID26_JAR,
        "--output", dex_dir, "@" + argfile,
    ], check=True)
    dex = os.path.join(dex_dir, "classes.dex")
    if not zipfile.is_zipfile(ROOT + "/unpacked/猫灵相册开发版本.apk"):
        raise SystemExit("original APK missing")
    if not os.path.exists(dex):
        raise SystemExit("D8 did not produce classes.dex")
    print(f"[D8] OK -> {dex} ({os.path.getsize(dex):,} bytes)", flush=True)
    return dex


def build_data_zip():
    buf = io.BytesIO()
    table_dir = os.path.join(ROOT, "unpacked", "table_data")
    count = 0
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        for n in sorted(os.listdir(table_dir)):
            if n.endswith(".bytes"):
                zf.write(os.path.join(table_dir, n), "server-data/table_data/" + n)
                count += 1
        zf.write(os.path.join(ROOT, "tools", "proto_enums.json"), "server-data/proto_enums.json")
        zf.write(
            os.path.join(ROOT, "decompiled", "lua", "Define", "languageTables", "lang_CN.lua"),
            "server-data/lang_CN.lua",
        )
    data = buf.getvalue()
    out = os.path.join(ROOT, "build", "embedded", "neko-server-data.zip")
    with open(out, "wb") as f:
        f.write(data)
    print(f"[DATA] {count} tables + proto_enums.json + lang_CN.lua -> {out} ({len(data):,} bytes)", flush=True)
    return data


def build_embedded_apk(args):
    base = load_base_module()
    src_apk = args.src_apk or os.path.join(ROOT, "unpacked", "猫灵相册开发版本.apk")
    out_apk = args.out_apk or os.path.join(ROOT, "build", "mlxc_embedded.apk")
    keystore = args.keystore or os.path.join(ROOT, "build", "local_debug.keystore")
    host = "127.0.0.1"

    if args.compile:
        compile_server_dex()
    dex_path = os.path.join(ROOT, "build", "embedded", "dex", "classes.dex")
    if not os.path.exists(dex_path):
        raise SystemExit("Missing build/embedded/dex/classes.dex; run with --compile (intermediates are cleaned after each build)")
    data_zip = build_data_zip()
    with open(dex_path, "rb") as f:
        dex_bytes = f.read()
    override_path = os.path.join(ROOT, "build", "local_override.lua")
    if not os.path.exists(override_path):
        override_path = os.path.join(REPO_ROOT, "client-patch", "local_override.lua")
    with open(override_path, "rb") as f:
        override_bytes = f.read()

    manifest_orig = zipfile.ZipFile(src_apk).read("AndroidManifest.xml")
    manifest_new = patch_manifest(manifest_orig, PROVIDER_CLASS, PROVIDER_AUTHORITY, min_sdk=26)
    os.makedirs(os.path.join(ROOT, "build", "embedded"), exist_ok=True)
    with open(os.path.join(ROOT, "build", "embedded", "AndroidManifest.xml"), "wb") as f:
        f.write(manifest_new)
    print(f"[MANIFEST] {len(manifest_orig)} -> {len(manifest_new)} bytes (provider injected, minSdk=26)", flush=True)

    os.makedirs(os.path.dirname(out_apk), exist_ok=True)
    if os.path.exists(out_apk):
        os.remove(out_apk)
    print(f"[BUILD] Source: {src_apk}", flush=True)
    print(f"[BUILD] Embedded APK -> {out_apk} (host={host})", flush=True)

    with zipfile.ZipFile(src_apk, "r") as zin, zipfile.ZipFile(out_apk, "w", allowZip64=True) as zout:
        infos = zin.infolist()
        total = len(infos)
        skip_names = {"classes3.dex", DATA_ASSET, OVERRIDE_ASSET, "AndroidManifest.xml"}
        for idx, info in enumerate(infos):
            name = info.filename
            if name.startswith("META-INF/") and (
                name.endswith(".SF") or name.endswith(".RSA") or name.endswith(".DSA") or name == "META-INF/MANIFEST.MF"
            ):
                continue
            if name in ("classes3.dex", DATA_ASSET, OVERRIDE_ASSET):
                continue
            if name == "AndroidManifest.xml":
                zout.writestr(name, manifest_new, compress_type=info.compress_type)
            elif name == base.CONFIG_ENTRY:
                zout.writestr(name, base.patch_config_asset(zin.read(info), host), compress_type=info.compress_type)
            elif name == base.SDK_CONFIG_ENTRY:
                zout.writestr(name, base.patch_sdk_config_asset(zin.read(info), host), compress_type=info.compress_type)
            elif name == base.DEV_PROPS_ENTRY:
                zout.writestr(name, base.patch_dev_props(zin.read(info), host), compress_type=info.compress_type)
            elif name in base.LUA_VFS_ENTRIES:
                zout.writestr(name, base.patch_lua_vfs_asset(zin.read(info), os.path.basename(name)),
                              compress_type=info.compress_type)
            else:
                out_info = zipfile.ZipInfo(name, date_time=info.date_time)
                out_info.compress_type = info.compress_type
                out_info.external_attr = info.external_attr
                out_info.flag_bits = info.flag_bits & ~0x8
                with zin.open(info, "r") as src_f, zout.open(out_info, "w") as dst_f:
                    shutil.copyfileobj(src_f, dst_f, length=4 * 1024 * 1024)
            if (idx + 1) % 500 == 0 or idx + 1 == total:
                print(f"  packed {idx + 1}/{total} entries...", flush=True)

        zout.writestr(DEX_ENTRY, dex_bytes, compress_type=zipfile.ZIP_DEFLATED)
        zout.writestr(OVERRIDE_ASSET, override_bytes, compress_type=zipfile.ZIP_DEFLATED)
        zout.writestr(DATA_ASSET, data_zip, compress_type=zipfile.ZIP_DEFLATED)
        print(f"[EMBED] added {DEX_ENTRY}, {OVERRIDE_ASSET}, {DATA_ASSET}", flush=True)

    base.ensure_keystore(keystore)
    base.sign_apk(out_apk, keystore)
    if not zipfile.is_zipfile(out_apk):
        raise SystemExit(f"[ERROR] Output is not a valid APK: {out_apk}")
    if not args.keep_intermediates:
        shutil.rmtree(os.path.join(ROOT, "build", "embedded"), ignore_errors=True)
        print("[CLEAN] removed build/embedded intermediates", flush=True)
    print(f"[DONE] {out_apk} ({os.path.getsize(out_apk):,} bytes)", flush=True)


def main():
    ap = argparse.ArgumentParser(description="Build embedded APK (client + in-process server)")
    ap.add_argument("--src-apk", default="")
    ap.add_argument("--out-apk", default="")
    ap.add_argument("--keystore", default="")
    ap.add_argument("--compile", action="store_true", help="compile Java sources to DEX before packaging")
    ap.add_argument("--project-root", default="", help="项目根目录（含 unpacked/、decompiled/、tools/；默认自动探测）")
    ap.add_argument("--keep-intermediates", action="store_true", help="保留 build/embedded/ 中间产物（默认构建成功后清理）")
    args = ap.parse_args()
    global ROOT, TOOLS, ANDROID26_JAR, ANDROID34_JAR, D8_JAR
    if args.project_root:
        ROOT = os.path.abspath(args.project_root)
        TOOLS = os.path.join(ROOT, "android-build-tools")
        ANDROID26_JAR = os.path.join(TOOLS, "android-8.0.0", "android.jar")
        ANDROID34_JAR = os.path.join(TOOLS, "android-34", "android.jar")
        D8_JAR = os.path.join(TOOLS, "android-15", "lib", "d8.jar")
    build_embedded_apk(args)


if __name__ == "__main__":
    main()
