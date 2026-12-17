# 猫灵相册 · 离线一体包（客户端 + 服务端）

> 严格限于非商业、本机离线保存与技术研究使用；未获原开发商/发行商授权，禁止搭建公开私服或分发官方资源。

本整合包已把 **Java 离线服务端**、**运行数据表** 与 **补丁客户端（APK + Lua 覆盖脚本 + 补丁脚本）** 打包在一起，开箱即可在 MuMu 12 等模拟器或 Android 真机中离线游玩。

## 目录结构

```
mlxc-offline/
├── start.bat                 一键启动（服务端 + 自动识别模拟器/真机 + 部署客户端 + 拉起游戏）
├── start.ps1
├── README.md
├── server/
│   ├── neko-server.jar       Java 21+ 零依赖服务端（已构建）
│   ├── run.ps1 / run.bat     仅启动服务端（控制台查看日志）
├── server-data/
│   ├── table_data/           原表 .bytes（308 个）
│   ├── proto_enums.json      协议枚举
│   └── lang_CN.lua           中文语言表
├── client/
│   ├── mlxc_local_debug.apk      模拟器补丁客户端（已指向 10.0.2.2，本地调试签名）
│   ├── mlxc_local_debug_usb.apk  真机 USB 补丁客户端（已指向 127.0.0.1，配合 adb reverse）
│   ├── local_override.lua        账号登录弹窗 / 离线登录回调脚本
│   └── patch/                    客户端补丁脚本（可自行重新生成 APK）
│       ├── build_local_debug_apk.py
│       ├── patch_lua_vfs.py
│       ├── local_override.lua
│       └── README.md
└── saves/                    首次创建账号后生成（不在包内预置）
```

## 快速开始

环境要求：

- Windows 10/11 + PowerShell
- JDK 21 或更高版本（`java` 在 PATH 中，已验证 JDK 25）
- 模拟器：MuMu 12（或任意支持 ADB 的 Android 模拟器）
- 真机：Android 手机 + USB 数据线，开启「USB 调试」

步骤：

1. 启动模拟器，或用 USB 连接已开启 USB 调试的真机（`adb devices` 能看到设备）。
2. 双击 **`start.bat`**。脚本会自动：
   - 启动本地服务端（登录/配置 `17810`、公告 `17610`、大厅 TCP `18080`）；
   - 根据设备类型自动选择客户端：
     - **模拟器** → 使用 `mlxc_local_debug.apk`（客户端连接 `10.0.2.2`，即模拟器访问宿主机的专用地址）；
     - **真机** → 使用 `mlxc_local_debug_usb.apk`（客户端连接手机自身回环 `127.0.0.1`），并执行 `adb reverse tcp:17810 / 17610 / 18080` 把手机回环端口转发到本机服务端；
   - 推送 `client/local_override.lua` 到
     `/sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua`；
   - 若尚未安装对应客户端，自动安装 APK（约 2.2 GB，首次需数分钟）；
   - 启动游戏。
3. 在游戏登录弹窗中输入账号名：
   - **首次**：点击「创建并登录」，服务端会创建一个全新的独立存档（ID 从 `100001` 起）；
   - **之后**：点击「登录」即可。
4. 浏览器打开 `http://127.0.0.1:17810/admin` 可查看账号列表、新建 `fresh_new`/`full_test` 账号、重置存档。

常用参数：

```powershell
# 只启动服务端（不部署客户端）
.\start.bat -ServerOnly

# 强制指定客户端模式（auto / emulator / usb）
.\start.bat -ClientMode usb

# 已安装旧 APK 时强制重装补丁客户端
.\start.bat -ReinstallClient

# 自定义 adb 路径
.\start.bat -AdbPath "D:\MuMu\shell\adb.exe"

# 只运行服务端控制台（查看协议日志）
.\server\run.bat
```

> 服务端返回的 `LobbyAddr`、登录地址等会跟随客户端实际请求的 `Host` 头（模拟器为 `10.0.2.2`，真机 USB 模式为 `127.0.0.1`），无需手工改服务端地址。

## 关于真机连接（重要）

- 模拟器里的 `10.0.2.2` 是 Android 模拟器访问「电脑宿主机」的专用别名，**在真机上无法访问**。
- 真机上的 `127.0.0.1` 指的是**手机自己**，不是电脑；因此真机模式需要 `adb reverse` 把手机回环端口转发到电脑的服务端。
- USB 真机模式请保持数据线连接和 USB 调试开启；不要拔线，也不要在游玩中重启 adb 服务。
- **不想插线？改用局域网 IP**：手机与电脑连同一个 Wi-Fi，用补丁脚本重新生成指向电脑局域网 IP 的 APK（见下一节），然后执行：
  ```powershell
  adb install -r <重新生成的APK>
  adb push client\local_override.lua /sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua
  ```
  同时确保 Windows 防火墙放行 TCP `17810`、`17610`、`18080` 入站。服务端会根据请求的 Host 头自动回填局域网地址，无需额外配置。

> 真机从模拟器模式切换安装时，脚本会自动识别并重装对应 APK；若设备装过官方版/其他签名版本，先执行 `adb uninstall com.sevendoc.mlxc.aligames`。

## 手动部署客户端（脚本找不到 adb 时）

模拟器：

```powershell
adb shell mkdir -p /sdcard/Android/data/com.sevendoc.mlxc.aligames/files
adb push client\local_override.lua /sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua
adb install -r client\mlxc_local_debug.apk
adb shell monkey -p com.sevendoc.mlxc.aligames -c android.intent.category.LAUNCHER 1
```

真机（USB + adb reverse）：

```powershell
adb reverse tcp:17810 tcp:17810
adb reverse tcp:17610 tcp:17610
adb reverse tcp:18080 tcp:18080
adb shell mkdir -p /sdcard/Android/data/com.sevendoc.mlxc.aligames/files
adb push client\local_override.lua /sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua
adb install -r client\mlxc_local_debug_usb.apk
adb shell monkey -p com.sevendoc.mlxc.aligames -c android.intent.category.LAUNCHER 1
```

## 重新生成补丁客户端

- 模拟器 APK 已按 `10.0.2.2` 打好补丁；真机 USB APK 已按 `127.0.0.1` 打好补丁。
- 若要改用局域网 IP 或其它地址重新生成：

```powershell
python client\patch\build_local_debug_apk.py --src-apk <原始APK路径> --out-apk <输出APK路径> --host 192.168.1.100
```

该脚本需要 Python 3.9+ 与 JDK（`jarsigner` / `keytool`），且不会修改原始 APK。详见 `client/patch/README.md`。

## 存档与账号说明

- 全新安装**没有任何预置测试账号**；`saves/` 会在首次创建账号时生成 `accounts.json` 与 `<账号ID>.json`。
- 每个账号独立存档、独立进度；删除 `saves/` 即可完全重置。
- 服务端接口：`POST http://<host>:17810/local/login`，请求 `{"AccountName":"名字","CreateAccount":true}`。

## 免责声明

本项目为已停运游戏《猫灵相册》（`com.sevendoc.mlxc.aligames`，2022-12-10 停服）的玩家社区非商业技术研究，未获得上海摩比舞思信息技术有限公司或七创社的任何授权。游戏美术、剧情、音乐、代码等著作权仍归原权利人所有。请勿将本整合包中的游戏资源或补丁 APK 用于公开分发、商业用途或公开私服。
