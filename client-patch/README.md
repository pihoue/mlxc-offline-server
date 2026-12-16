# 客户端补丁脚本（猫灵相册离线本地研究）

> 严格限于本机离线保存与技术研究，不对外分发修改后的客户端或资源包。

本目录是客户端侧的全部补丁脚本，配合服务端使用即可离线运行《猫灵相册》。

| 文件 | 作用 |
|---|---|
| `local_override.lua` | 客户端 Lua 覆盖脚本：在游戏内提供账号登录/创建弹窗、绕过旧 SDK 登录、接管登录回调、加载本地服务端数据 |
| `build_local_debug_apk.py` | 从原始 APK 生成离线调试 APK：改写 Config/SDKConfig/开发配置中的服务器地址，替换 VFS 中的 `Interface/SDK/SDKManager.lua`，并用本地调试证书重新签名 |
| `patch_lua_vfs.py` | 单独生成补丁版 `LuaScript64.bytes`（只做 VFS 内 `SDKManager.lua` 替换，便于增量调试） |

## 环境要求

- Python 3.9+（仅标准库）
- JDK（`jarsigner`、`keytool` 在 PATH 中）

## 使用步骤

1. **生成补丁 APK**（默认读取项目根目录的 `unpacked/猫灵相册开发版本.apk`，输出到 `build/mlxc_local_debug.apk`）：
   ```powershell
   python client-patch\build_local_debug_apk.py
   ```
   模拟器场景默认 `--host 10.0.2.2`；真机可指定局域网地址：
   ```powershell
   python client-patch\build_local_debug_apk.py --host 192.168.1.100 --src-apk D:\猫灵相册.apk --out-apk D:\out\mlxc_local_debug.apk
   ```
2. **部署覆盖脚本到设备/模拟器**：
   ```powershell
   adb push client-patch\local_override.lua /sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua
   ```
3. **安装并启动**：
   ```powershell
   adb install -r build\mlxc_local_debug.apk
   adb shell monkey -p com.sevendoc.mlxc.aligames -c android.intent.category.LAUNCHER 1
   ```
4. 在游戏登录弹窗输入账号名，点击「创建并登录」（首次）或「登录」。首次登录会自动在服务端创建独立存档。

## 补丁原理摘要

- `Config.txt` / `SDKConfig.txt` / `_65_developer_config.properties`：把官方已下线的 CDN、公告、SDK 登录地址原地改写为本地服务端 `<host>:17810` / `<host>:17610`（保持字节长度不变，不改变 APK 其他结构）。
- `SDKManager.lua`：原 SDK 登录 Activity 已不可用，替换为离线桩；在加载完所有 Lua 后尝试读取外部 `local_override.lua` 并执行。
- `local_override.lua`：复用游戏原生兑换码面板作为登录框；通过 `POST http://<host>:17810/local/login` 完成本地账号登录/创建，并把服务端返回的登录响应注入游戏登录事件流程。
- APK 使用本地调试 keystore 重签（`build/local_debug.keystore` 首次自动生成，不入库）。

## 说明

- 本项目未获得原开发商/发行商授权，游戏著作权仍归原权利人所有。
- 请勿将补丁后 APK、完整资源包上传至公开仓库或对外分发。
