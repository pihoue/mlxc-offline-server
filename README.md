# 猫灵相册（Re: Neko Album）离线本地 Java 服务端

> 严格限于非商业、本机离线保存与技术研究使用，禁止搭建公开私服或分发官方资源。

本项目为《猫灵相册》（`com.sevendoc.mlxc.aligames`）的长期维护主服务端，基于 **Java 21+ / 25 LTS** 纯标准库与虚拟线程（Virtual Threads）编写，**零外部依赖**，替代早期 Python 原型 `server/mock_server.py`。

## 快速开始

- **环境要求**：JDK 21+（本机已验证 JDK 25.0.5 LTS）
- **一键编译打包**（项目内统一输出到 `..\build\server\neko-server.jar`；单独克隆本仓库时输出到 `dist\neko-server.jar`）：
  ```powershell
  .\build.ps1
  ```
- **一键启动（适配 MuMu 12，自动编译）**：
  ```powershell
  .\run.ps1
  ```
- **仅运行自检（验证表加载与登录包体 < 65,000 字节）**：
  ```powershell
  java -jar ..\build\server\neko-server.jar --self-test --project-root ..
  ```
- **查看当前存档列表 / 创建账号**：
  ```powershell
  curl http://127.0.0.1:17810/admin/accounts
  curl "http://127.0.0.1:17810/admin/create?template=fresh_new&activate=1"
  ```
- **在任意目录运行已打包的 jar**：传入包含 `server-data/`（`table_data/`、`proto_enums.json`、`lang_CN.lua`）的根目录：
  ```powershell
  java -jar .\neko-server.jar --project-root <整合包根目录>
  ```

## 服务端口

| 服务 | 默认端口 | 说明 |
|---|---:|---|
| Login / Config HTTP | `17810` | `versionT.bin`、`SDKConfig`、`/debuglogin`、`/giantfun` 及 `/admin` 账号切换面板 |
| Notice HTTP | `17610` | `/read_notice.py` 公告接口 |
| Lobby TCP | `18080` | 12 字节大端头 + Protobuf 主协议通道（单包限制 `1..65000` 字节） |

## 多账号切换与存档隔离

- **全新安装无任何预置账号**：首次启动 `saves/` 为空，不再自动创建测试账号；在游戏登录弹窗输入账号名点击「创建并登录」，或在管理面板创建即可。账号 ID 从 `100001` 起按序分配。
- **Web 管理面板**：启动服务端后浏览器访问 `http://127.0.0.1:17810/admin`，支持创建 `fresh_new`（纯净新号）/ `full_test`（满图鉴号）独立账号、切换当前账号或重置存档，无需修改 APK。
- **JSON API**：`/admin/accounts`、`/admin/switch?id=100002`、`/admin/create?template=fresh_new&activate=1`、`/admin/reset?id=100002`。
- **存档隔离**：所有账号独立持久化于 `saves/<account_id>.json`（索引在 `saves/accounts.json`）；开发目录中位于 `server-java/saves/`，独立整合包中位于 `<包根目录>/saves/`。旧版 `local_save.json` 仅在某账号尚无存档时作为兜底读取，不再自动迁移生成预设账号。
- **客户端登录接口**：`POST /local/login`，请求体 `{"AccountName":"账号名","CreateAccount":true|false}`，由 `client-patch/local_override.lua` 调用。
- **新手引导**：`fresh_new` 从猫灵和道具原表发放琉璃送礼道具。首个委托需要喂猫并孵化，离线新号使用 `TravelTutorialRewardsConfig` 中首个小猫奖励作为初始猫窝，并按该猫种在 `catBasicConfig` 中的配方补足一次喂养。旧档按当前委托和引导进度补齐一次，已消耗的道具在后续登录时保持扣除后的数量。

## 客户端补丁（`client-patch/`）

- `client-patch/local_override.lua`：游戏内账号登录/创建弹窗与离线登录回调接管脚本。
- `client-patch/build_local_debug_apk.py`：从原始 APK 生成离线调试 APK（改写服务器地址 + 替换 `SDKManager.lua` + 本地重签）。
- `client-patch/patch_lua_vfs.py`：单独生成补丁版 `LuaScript64.bytes`。
- 详细用法见 `client-patch/README.md`（含真机 USB 模式 `--host 127.0.0.1` + `adb reverse`，以及局域网 IP 方式）。
- 服务端返回给客户端的 `LobbyAddr`、登录地址、公告地址等会跟随请求的 `Host` 头（模拟器 `10.0.2.2`、USB 真机 `127.0.0.1`、局域网 IP 均可自动适配），无需修改 `--advertise-host`。

## 内嵌服务端 APK（单 APK 一体化）

`tools/build_embedded_apk.py` 可把服务端直接编译进游戏 APK（`classes3.dex`），由 `android-embed/` 中的 `ServerBootstrapProvider`（`ContentProvider`）在应用启动时自动解包数据、部署 `local_override.lua` 并在同进程内监听 `127.0.0.1:17810 / 17610 / 18080`，客户端无需电脑、无需 adb reverse：

```powershell
python tools\build_embedded_apk.py --compile
```

- 服务端 HTTP 层使用内置 `MiniHttpServer`（不依赖 `com.sun.net.httpserver`），`Compat` 抹平 Android API 26 与桌面 JDK 的类库差异；`Executors.newCachedThreadPool()` 取代虚拟线程。
- 模块：`MiniHttpServer.java`、`EmbeddedServer.java`、`Compat.java`、`android-embed/src/main/java/com/nekoalbum/local/ServerBootstrapProvider.java`。
- 产物：`build/mlxc_embedded.apk`（客户端与内置服务端一体，`127.0.0.1` 回环连接）。

## 模块结构

- `Main.java`：命令行参数解析（含 `--account` / `--template`）、配置加载与 HTTP/TCP 三服务生命周期管理
- `AccountManager.java`：多账号索引与模板管理（`full_test` / `fresh_new`）、空账号启动、按需创建、独立存档加载与热切换
- `ProtoWire.java`：零依赖 Protobuf Wire 编解码器
- `JsonMini.java`：轻量 JSON 解析与序列化器
- `GameTables.java`：优先解析开发目录 `../unpacked/table_data`、`../tools/proto_enums.json`、`../decompiled/.../lang_CN.lua`，独立部署时自动回退到 `<project-root>/server-data/`（21 位猫娘、101 张 CG、2,701 件时装、226 类商店/3,385 商品、256 首曲目、238 个舞蹈动作、88 个功能开关、240 关 PVE、112 个互动动作、513 种道具）。`full_test` 默认背包道具按 `FeedPropsConfig`、`WorldTourPropConfig` 和 `PropsConfig` 原表顺序生成，存档已有道具也会同步。
- `LocalSave.java`：线程安全单账号本地存档（`saves/<account_id>.json`）
- `HttpServers.java`：虚拟线程 HTTP 登录/配置、`/admin` 账号管理面板与公告服
- `PayloadBuilders.java`：玩家登录/创角包、`1999` 同步包、猫娘信息（含舞蹈动作集与形态品质）、时装、舞蹈动作构造器
- `LobbyTcpServer.java`：虚拟线程 TCP 大厅服务网络层（连接管理、帧收发与协议分发入口），已覆盖 **195+ 对显式协议**（含全部非 field-1 `result` 协议与新号 `20003..20006` 创角/选初始猫灵、`50005/50103` 功能解锁、`3133/3137` 新手引导、`41001..41004` KV 持久化）与 `*_REQ -> *_RSP` 安全兜底
- `lobby/LobbySupport.java`：模块共享基类，集中提供表/账号/载荷构建器访问与跨领域通用工具（奖励发放、1999 同步快照、委托进度推进、猫窝/猫蛋仓库物品处理等）
- `lobby/LobbyModule.java`：领域协议模块统一接口，未命中协议返回 `false` 交由后续模块
- `lobby/module/*.java`：按领域拆分的 19 个协议模块（`LoginModule`、`CatModule`、`NekoModule`、`TravelModule`、`FashionModule`、`ItemModule`、`ShopModule`、`GachaModule`、`QuestModule`、`TreasureModule`、`FetterModule`、`DanceModule`、`PlotModule`、`WorkshopModule`、`MailModule`、`SocialModule`、`WorkModule`、`ActivityModule`、`MiscModule`），每个模块自带其专属处理辅助方法，新增协议按领域落入对应模块即可

### 服务端行为说明（猫窝 / 猫蛋仓库 / 秘宝）

- 猫窝 4 个槽位默认解锁 0/1/2，第 4 格（索引 3）由秘宝 `600057` 的效果解锁；未解锁槽位下发 `CS_LOCK(4)`，客户端显示锁定提示
- 猫蛋奖励（`RT_CAT`）优先放入空闲已解锁猫窝槽并携带槽位 `option_field`，猫窝已满时存入猫蛋仓库；`4229 recycle_cat_req`（存放猫进仓库）与 `4001 use_cat_req`（取出）按 `cat_repo` 计数双向流转，`4231 cat_free_req` 从仓库放生
- 猫蛋仓库容量取 `commonConfig` 的 `CATTERY_REPO_DEFAULT_CAPACITY(40)`，月卡 1 生效（或 `full_test`）额外 +`CATTERY_REPO_MONTH_CARD(10)`
- `treasure_data` 按拥有关系（`unlocked_treasures` / 背包中的 `IT_TREASURE` 道具 / 已激活）下发，已拥有未激活秘宝 `is_active=0` 可在 UI 中显示并点击激活；`62003` 激活会校验拥有关系；`full_test` 默认拥有全部 151 件秘宝（未激活）
- `1999` 同步包每次都会附带当前猫窝、猫蛋仓库与秘宝状态，避免领奖/购买/抽卡等入口遗漏同步导致界面过期

## 已支持核心系统

1. **登录与 3D 主岛解锁**：`20001/20002` + 自动推送 `50008`/`50106`（88 项功能全解锁）、`1051/1052` 心跳、`50003/50004` 红点（合法 `red_dot_info`）、`50101/50102` 校验、`3025/3026` 玩家改名持久化
2. **猫娘房间、养成、换装与猫窝**：切换/抚摸（真实 `nekoActionAppear` 动作 ID）/送礼与好感道具/升星/状态/体力/房间背景持久化（`3007/3008`, `3017/3018`, `3035/3036`, `3047/3048`, `3075/3076`, `3191/3192`, `3233/3234`, `3711/3712`, `4227/4228`, `4233..4236`, `4249/4250`, `4317/4318`）、全量时装穿脱/升级/星级奖励/形态品质升级/一键套装（`3181..3190`, `3195..3200`, `3239/3240`, `4215/4216`）、猫窝孵化/回收与小猫展示（`3001/3002`, `3281..3284`, `3707/3708`, `4001/4002`, `4229/4230`, `4231/4232`）
3. **舞蹈 PVE、演艺厅、舞蹈教室、世界巡演与雪舞**：曲目全解锁（`3701/3702`）、动作组与舞蹈动作（`3159..3170`）、PVE 演出/结算/挂机/扫荡（`3351..3360`）、世界巡演（`3371..3374`）、演艺厅编队与演出（`3451..3454`, `3461/3462`）、舞蹈教室与课堂成绩单（`3471..3484`）、雪舞活动（`4321..4326`）
4. **剧情、随机事件、任务、秘宝、羁绊圣物与建筑科技**：经典/周目/Plot 4.0/随机剧情（`3101..3122`, `30101..30108`, `30201..30206`）、大地图随机事件（`3511..3514`）、任务与委托奖励（`3501/3502`, `3505/3506`, `4217/4218`）、秘宝与 VIP 秘宝（`62001..62006`）、羁绊圣物红点/转换/升星/升级/装备（`4329..4332`, `62101..62108`）、建筑解锁与科技升级（`3515..3518`）
5. **琉璃杂货铺、商店、商城、打工、扭蛋与工坊**：琉璃杂货铺随机事件与领奖（`4219..4222`）、全商店购买（`3211..3214`, `3815..3818`）、月卡/商城/活动/兑换码与优惠券（`4239..4242`, `55001/55002`, `60001..60008`, `61001..61014`）、打工/雇佣系统（`3251..3264`）、扭蛋单抽/十连（`3811/3812`）、炼金工坊与配方研究/材料生产（`4201..4208`, `4213/4214`, `4293..4300`）、秘境花园（`63001..63004`）、美食工坊（`64001..64006`）
6. **旅行、行李、相册、明信片、邮件、签到与社交**：旅行出发/召回/行李/路线奖励/拜访（`3005/3006`, `3015/3016`, `3057..3060`, `3071/3072`, `3125..3128`, `3235..3246`, `3931..3938`, `4223..4226`）、旅行景点相册与图鉴页（`3521..3524`, `3561..3576`, `4315/4316`）、明信片（`4261..4264`, `4285/4286`）、邮件全套（`3301..3310`, `3313..3320`）、签到（`3135/3136`, `3139/3140`, `4243/4244`, `4273/4274`）、好友/关注/传闻/朋友圈/相册/CG KV（`3021/3022`, `3027/3028`, `3079/3080`, `3087/3088`, `3091/3092`, `3097/3098`, `3491/3492`, `4401/4402`, `41001..41004`, `4211/4212`）
