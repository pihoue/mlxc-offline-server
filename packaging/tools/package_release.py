#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Assemble the all-in-one offline package (client + server) under release/:

  release/mlxc-offline/        runnable folder
  release/mlxc-offline.zip     single-file distribution archive (client APK stored uncompressed)

Content:
  - server/          neko-server.jar (rebuilt via server-java/build.ps1) + run scripts
  - server-data/     table_data/*.bytes, proto_enums.json, lang_CN.lua
  - client/          mlxc_local_debug.apk, local_override.lua, patch/ scripts
  - start.bat/.ps1   one-click launcher (server + adb deploy + launch game)
  - README.md
"""

import argparse
import os
import shutil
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
TEMPLATES = os.path.join(HERE, "package_templates")
DEFAULT_RELEASE = os.path.join(ROOT, "release")
PKG_NAME = "mlxc-offline"


def run(cmd, cwd=None):
    print("[RUN]", " ".join(cmd), flush=True)
    subprocess.run(cmd, cwd=cwd, check=True)


def copy_tree(src, dst):
    if not os.path.exists(src):
        raise SystemExit(f"Missing required path: {src}")
    shutil.copytree(src, dst, dirs_exist_ok=True,
                    ignore=shutil.ignore_patterns("__pycache__", "*.pyc", "*.pyo"))


def copy_apk(src, dst, label):
    if not zipfile.is_zipfile(src):
        raise SystemExit(f"[ERROR] Source {label} is not a valid zip/APK: {src}")
    if os.path.exists(dst):
        ss, ds = os.stat(src), os.stat(dst)
        if ss.st_size == ds.st_size and zipfile.is_zipfile(dst):
            print(f"[SKIP] {label} already copied and valid: {dst} ({ds.st_size:,} bytes)", flush=True)
            return
    print(f"[COPY] {label} {src} -> {dst} ({os.path.getsize(src):,} bytes)", flush=True)
    shutil.copy2(src, dst)
    if not zipfile.is_zipfile(dst):
        raise SystemExit(f"[ERROR] Copied {label} is not a valid zip/APK: {dst}")


def write_bom_ps1(src, dst):
    with open(src, "r", encoding="utf-8-sig") as f:
        text = f.read()
    with open(dst, "w", encoding="utf-8-sig", newline="\r\n") as f:
        f.write(text)


def build_package(args):
    out_root = os.path.abspath(args.out)
    pkg = os.path.join(out_root, PKG_NAME)
    zip_path = os.path.join(out_root, PKG_NAME + ".zip")

    # Overwrite in place: files are large (APK) and recursive deletion is unnecessary.
    os.makedirs(pkg, exist_ok=True)

    # 1) Rebuild server jar
    if not args.skip_build:
        build_ps1 = os.path.join(REPO_ROOT, "build.ps1")
        run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", build_ps1])

    # 2) server/
    server_dir = os.path.join(pkg, "server")
    os.makedirs(server_dir, exist_ok=True)
    jar_src = os.path.join(ROOT, "build", "server", "neko-server.jar")
    if not os.path.exists(jar_src):
        jar_src = os.path.join(REPO_ROOT, "dist", "neko-server.jar")
    if not os.path.exists(jar_src):
        raise SystemExit(f"Missing built jar: {os.path.join(ROOT, 'build', 'server', 'neko-server.jar')} (run build.ps1 first)")
    shutil.copy2(jar_src, os.path.join(server_dir, "neko-server.jar"))
    write_bom_ps1(os.path.join(TEMPLATES, "run.ps1"), os.path.join(server_dir, "run.ps1"))
    shutil.copy2(os.path.join(TEMPLATES, "run.bat"), os.path.join(server_dir, "run.bat"))

    # 3) server-data/
    data_dir = os.path.join(pkg, "server-data")
    table_dst = os.path.join(data_dir, "table_data")
    os.makedirs(table_dst, exist_ok=True)
    table_src = os.path.join(ROOT, "unpacked", "table_data")
    bytes_files = [n for n in os.listdir(table_src) if n.endswith(".bytes")]
    if not bytes_files:
        raise SystemExit(f"No .bytes tables under {table_src}")
    for n in bytes_files:
        shutil.copy2(os.path.join(table_src, n), os.path.join(table_dst, n))
    shutil.copy2(os.path.join(ROOT, "tools", "proto_enums.json"), os.path.join(data_dir, "proto_enums.json"))
    shutil.copy2(
        os.path.join(ROOT, "decompiled", "lua", "Define", "languageTables", "lang_CN.lua"),
        os.path.join(data_dir, "lang_CN.lua"),
    )

    # 4) client/
    client_dir = os.path.join(pkg, "client")
    os.makedirs(client_dir, exist_ok=True)
    apk_src = args.apk or os.path.join(ROOT, "build", "mlxc_local_debug.apk")
    if not os.path.exists(apk_src):
        raise SystemExit(
            f"Missing patched APK: {apk_src}\n"
            "先运行 python tools\\build_local_debug_apk.py 生成，或用 --apk 指定路径。"
        )
    apk_dst = os.path.join(client_dir, "mlxc_local_debug.apk")
    copy_apk(apk_src, apk_dst, "APK")

    usb_apk_src = args.usb_apk or os.path.join(ROOT, "build", "mlxc_local_debug_usb.apk")
    if not os.path.exists(usb_apk_src):
        raise SystemExit(
            f"Missing real-device USB APK: {usb_apk_src}\n"
            "先运行 python server-java\\client-patch\\build_local_debug_apk.py --host 127.0.0.1 "
            "--out-apk build\\mlxc_local_debug_usb.apk 生成，或用 --usb-apk 指定路径。"
        )
    usb_apk_dst = os.path.join(client_dir, "mlxc_local_debug_usb.apk")
    copy_apk(usb_apk_src, usb_apk_dst, "USB APK")

    override_src = os.path.join(ROOT, "build", "local_override.lua")
    if not os.path.exists(override_src):
        override_src = os.path.join(REPO_ROOT, "client-patch", "local_override.lua")
    shutil.copy2(override_src, os.path.join(client_dir, "local_override.lua"))
    patch_dst = os.path.join(client_dir, "patch")
    patch_src = os.path.join(REPO_ROOT, "client-patch")
    copy_tree(patch_src, patch_dst)

    # 5) root launcher + README
    write_bom_ps1(os.path.join(TEMPLATES, "start.ps1"), os.path.join(pkg, "start.ps1"))
    shutil.copy2(os.path.join(TEMPLATES, "start.bat"), os.path.join(pkg, "start.bat"))
    shutil.copy2(os.path.join(TEMPLATES, "README.md"), os.path.join(pkg, "README.md"))
    os.makedirs(os.path.join(pkg, "saves"), exist_ok=True)
    with open(os.path.join(pkg, "saves", ".keep"), "w", encoding="utf-8") as f:
        f.write("")

    # 6) zip
    if not args.no_zip:
        print(f"[ZIP] Packaging {pkg} -> {zip_path} ...", flush=True)
        total = sum(len(files) for _, _, files in os.walk(pkg))
        done = 0
        with zipfile.ZipFile(zip_path, "w", allowZip64=True) as zf:
            for dirpath, dirs, files in os.walk(pkg):
                dirs[:] = [d for d in dirs if d != "__pycache__"]
                for n in sorted(files):
                    if n.endswith((".pyc", ".pyo")):
                        continue
                    full = os.path.join(dirpath, n)
                    arc = os.path.relpath(full, pkg).replace("\\", "/")
                    if arc == "saves/.keep":
                        zf.writestr("saves/", "")
                        continue
                    if n.lower().endswith(".apk"):
                        zf.write(full, arc, compress_type=zipfile.ZIP_STORED)
                    else:
                        zf.write(full, arc, compress_type=zipfile.ZIP_DEFLATED)
                    done += 1
                    if done % 50 == 0 or done == total:
                        print(f"  zipped {done}/{total} entries...", flush=True)
        print(f"[ZIP] Done: {zip_path} ({os.path.getsize(zip_path):,} bytes)", flush=True)

    print(f"[DONE] Package folder: {pkg}", flush=True)


def main():
    ap = argparse.ArgumentParser(description="Build the all-in-one client+server offline package")
    ap.add_argument("--out", default="", help="输出根目录（默认 release/）")
    ap.add_argument("--project-root", default="", help="项目根目录（含 unpacked/、decompiled/、tools/；默认自动探测）")
    ap.add_argument("--apk", default="", help="模拟器补丁 APK 路径（默认 build/mlxc_local_debug.apk）")
    ap.add_argument("--usb-apk", default="", help="真机 USB 补丁 APK 路径（默认 build/mlxc_local_debug_usb.apk）")
    ap.add_argument("--skip-build", action="store_true", help="跳过服务端 javac/jar 重建")
    ap.add_argument("--no-zip", action="store_true", help="只生成文件夹，不压缩 zip")
    args = ap.parse_args()
    global ROOT, DEFAULT_RELEASE
    if args.project_root:
        ROOT = os.path.abspath(args.project_root)
        DEFAULT_RELEASE = os.path.join(ROOT, "release")
    if not args.out:
        args.out = DEFAULT_RELEASE
    build_package(args)


if __name__ == "__main__":
    main()
