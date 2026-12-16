#!/usr/bin/env python3
"""
Build a patched LuaScript64 VFS package (default: build/LuaScript64.bytes) that
replaces Interface/SDK/SDKManager.lua with a local offline mock, so the game
bypasses the dead AliGame / JuFeng SDK login Activity and loads the optional
local_override.lua from the app's external files directory instead.

Usage examples:
  python patch_lua_vfs.py
  python patch_lua_vfs.py --vfs-in D:/unpacked/bin_data_textassets/LuaScript64.txt --vfs-out out/LuaScript64.bytes

Strictly for local offline preservation research; do not redistribute.
"""

import argparse
import hashlib
import os
import struct

HERE = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))

PATCHED_SDK_MANAGER_LUA = r'''module("SDKManager", package.seeall)

local SDKSender = luanet.import_type("SDKSender")
local SDKReceiver = luanet.import_type("SDKReceiver")
local SDKConfig = luanet.import_type("SDKConfig").Ins

GetSDKType = SDKSender.GetSDKType
GetSDKChannelId = function()
    local ok, ch = pcall(SDKSender.GetSDKChannelId)
    if ok and ch then return ch end
    return "aligame615"
end
ShowLogin = function()
    print("[LOCAL_MOCK] SDKManager.ShowLogin bypassed")
end
IsSessionVaild = function() return true end
GetLoginState = SDKSender.GetLoginState
Logout = function() print("[LOCAL_MOCK] Logout ignored") end
ShowUserCenter = SDKSender.ShowUserCenter
ShowPay = SDKSender.ShowPay
GetSDKParam = SDKSender.GetSDKParam
SendSDKCommand = SDKSender.SendSDKCommand
IsSDKReady = function() return true end
GetInitParam = SDKReceiver.GetInitParam
GetLoginToken = function() return "local_dev_token" end
SDK_INIT_SUCCESS = SDKReceiver.SDK_INIT_SUCCESS
SDK_INIT_FAILED = SDKReceiver.SDK_INIT_FAILED
GetPlatform = SDKReceiver.GetPlatform
GetToken = function() return "local_dev_token" end

function SDKSendMsgToServer(a, b, c)
    if a == nil or b == nil or c == nil then TraceBack(); return false end
    return SDKSender.SDKSendMsgToServer(a, b, c)
end
subChannel = ""
function SetSubChannel(v) subChannel = v end
function GetSubChannel()
    local p = GetSDKParam("SubChannel")
    if p and string.len(p) > 0 then subChannel = p; return p end
    return subChannel
end
function AndroidPermissionCheck(p) return true end
_G.OFFLINE_LOGIN_PARAM = "OFFLINE"

local f = io.open("/sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua", "r")
if f then
    local src = f:read("*a"); f:close()
    local fn, err = loadstring(src, "local_override.lua")
    if fn then pcall(fn) else print("[LOCAL_OVERRIDE_ERR]", err) end
end
'''.encode("utf-8")


def xor7f(b: bytes) -> bytes:
    return bytes(x ^ 0x7F for x in b)


def main():
    ap = argparse.ArgumentParser(description="Patch LuaScript64 VFS with the offline SDKManager mock")
    ap.add_argument("--vfs-in", default=os.path.join(PROJECT_ROOT, "unpacked", "bin_data_textassets", "LuaScript64.txt"),
                    help="原始 LuaScript64.txt 路径")
    ap.add_argument("--vfs-out", default=os.path.join(PROJECT_ROOT, "build", "LuaScript64.bytes"),
                    help="补丁后的 VFS 输出路径")
    args = ap.parse_args()

    with open(args.vfs_in, "rb") as f:
        d = f.read()
    hdr_prefix = d[:28]  # magic + ver + build + flag
    count = struct.unpack_from("<I", d, 44)[0]

    out_body = bytearray()
    out_body.extend(struct.pack("<I", count))

    pos = 48
    replaced = False
    for _ in range(count):
        nlen = struct.unpack_from("<I", d, pos)[0]
        pos += 4
        raw_name = d[pos : pos + nlen]
        pos += nlen
        name = xor7f(raw_name).decode("utf-8")

        dlen = struct.unpack_from("<I", d, pos)[0]
        pos += 4
        raw_data = d[pos : pos + dlen]
        pos += dlen

        if name == "Interface/SDK/SDKManager.lua":
            raw_data = xor7f(PATCHED_SDK_MANAGER_LUA)
            dlen = len(raw_data)
            replaced = True
            print(f"[PATCH] Replaced {name} ({dlen} bytes plain Lua)")

        out_body.extend(struct.pack("<I", nlen))
        out_body.extend(raw_name)
        out_body.extend(struct.pack("<I", dlen))
        out_body.extend(raw_data)

    if pos != len(d):
        raise SystemExit(f"Walk mismatch: {pos} != {len(d)}")
    if not replaced:
        raise SystemExit("Interface/SDK/SDKManager.lua not found in VFS!")

    md5_digest = hashlib.md5(out_body).digest()
    out_dir = os.path.dirname(os.path.abspath(args.vfs_out))
    os.makedirs(out_dir, exist_ok=True)
    with open(args.vfs_out, "wb") as f:
        f.write(hdr_prefix)
        f.write(md5_digest)
        f.write(out_body)

    print(f"[DONE] Wrote {args.vfs_out} ({os.path.getsize(args.vfs_out):,} bytes, md5={md5_digest.hex()})")


if __name__ == "__main__":
    main()
