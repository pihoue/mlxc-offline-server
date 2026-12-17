# 打包脚本（Android 一体 APK / 离线整合包）

> 仅用于本机离线研究与非商业保存；不包含游戏原始 APK、数据表或签名密钥。

本目录是从项目根 `tools/` 同步过来的打包工具，按仓库内 `packaging/tools/` 布局也能自动识别项目根目录。

## 目录

| 文件 | 用途 |
|---|---|
| `tools/build_embedded_apk.py` | 把服务端（`src/main/java` + `android-embed`）编译成 `classes3.dex`，注入 `ServerBootstrapProvider` 与 `<provider>` 声明、`assets/neko-server-data.zip`、`local_override.lua`，构建单 APK 内嵌服务端版本（客户端直连 `127.0.0.1`） |
| `tools/package_release.py` | 组装 `release/mlxc-offline/` 与 `release/mlxc-offline.zip`（电脑 Java 服务端 + 模拟器/真机 USB 双客户端 APK + 一键启动脚本） |
| `tools/package_templates/` | 整合包用 `start.ps1/start.bat`、`server/run.ps1/run.bat`、`README.md` 模板 |
| `tools/check_android_api.py` | 扫描编译出的 `.class` 是否引用了 Android API 26 缺失的方法（用于 Android 兼容性检查） |

## 项目目录约定

打包脚本需要原始 APK、原表和反编译语言表，因此需保持如下项目布局（本仓库位于 `server-java/`）：

```text
项目根/
├── server-java/                     # 本仓库（src/、android-embed/、client-patch/、packaging/、build.ps1）
├── unpacked/
│   ├── 猫灵相册开发版本.apk            # 原始 APK（约 2.27 GB，自行准备，不入库）
│   └── table_data/*.bytes            # 308 个原表
├── decompiled/lua/Define/languageTables/lang_CN.lua
├── tools/proto_enums.json
├── build/local_override.lua          # 客户端覆盖脚本（仓库 client-patch/local_override.lua 为同一份）
├── android-build-tools/              # Android 构建工具（见下）
├── build/                            # 唯一构建目录
│   ├── server/neko-server.jar        #   服务端 jar（build.ps1 输出）
│   ├── mlxc_embedded.apk             #   单 APK 内嵌服务端产物
│   └── embedded/                     #   构建中间产物（成功后自动清理）
└── release/                          # 最终交付副本
```

如果克隆到其他目录名，可传入 `--project-root <含 unpacked/ 的项目根>`。

## 准备 Android 构建工具

`build_embedded_apk.py` 需要以下文件（Windows 路径）：

```text
android-build-tools/
├── android-15/aapt2.exe, dexdump.exe, lib/d8.jar   # build-tools_r35_windows.zip 解压后的 android-15/
├── android-8.0.0/android.jar                      # platform-26_r02.zip 解压
├── android-11/android.jar                         # platform-30_r03.zip 解压（可选）
└── android-34/android.jar                         # platform-34-ext7_r03.zip 解压
```

下载来源（Google 官方仓库）：

- `https://dl.google.com/android/repository/build-tools_r35_windows.zip`
- `https://dl.google.com/android/repository/platform-26_r02.zip`
- `https://dl.google.com/android/repository/platform-30_r03.zip`
- `https://dl.google.com/android/repository/platform-34-ext7_r03.zip`

环境要求：Windows + PowerShell、JDK 17+（已在 JDK 25 测试）、Python 3.9+（仅标准库）。

## 使用

在项目根目录执行（两条路径等价）：

```powershell
# 1) 构建单 APK 内嵌服务端版本（JDK 编译 + D8 + 注入 Provider + 签名）
python server-java\packaging\tools\build_embedded_apk.py --compile
# 或
python tools\build_embedded_apk.py --compile

# 2) 构建电脑服务端 + 客户端一体包（需先生成模拟器/USB 两个补丁 APK）
python server-java\packaging\tools\package_release.py
# 或
python tools\package_release.py
```

常用参数：

```powershell
# 只生成文件夹，不写 4.5 GB 压缩包
python server-java\packaging\tools\package_release.py --no-zip

# 跳过服务端 jar 重建
python server-java\packaging\tools\package_release.py --skip-build

# 指定项目根 / 原始 APK / 输出路径
python server-java\packaging\tools\build_embedded_apk.py --project-root F:\miaolingxiangce --src-apk F:\miaolingxiangce\unpacked\猫灵相册开发版本.apk --out-apk F:\miaolingxiangce\build\mlxc_embedded.apk
```

## 产物

- `build/mlxc_embedded.apk`：客户端 + 内置服务端（`classes3.dex`，`minSdk 26`，客户端连接 `127.0.0.1`；首次启动自动解包 `server-data` 并写入 `local_override.lua`）；构建成功后 `build/embedded/` 中间产物自动清理。
- `release/mlxc-offline/` 与 `release/mlxc-offline.zip`：电脑 Java 服务端 + 模拟器 APK + 真机 USB APK + 一键启动脚本（旧方案整合包，按需运行 `package_release.py` 重新生成）。

注意事项：

- `client-patch/build_local_debug_apk.py` 首次运行会生成 `build/local_debug.keystore`（仅本地调试签名，已在 `.gitignore` 中排除，不会入库）。
- `build/`、`release/`、`android-build-tools/` 下的产物与工具链均不入库；`build/` 是唯一构建目录（不再生成 `server-java/out`、`server-java/dist`）。请仅上传/分享脚本，不要公开分发原始或修改后的客户端 APK。
