# 局域网增量播放历史同步设计文档（混合中继 + P2P 兜底）

- **日期**：2026-12-24
- **分支**：`feat/lan-history-sync`
- **状态**：待最终确认

---

## 1. 背景与目标（Intent & Why）

用户在卧室看完视频后，希望到客厅打开电视（以及偶尔在手机端）能够**无感继续上次的剧集与进度**，避免重复依赖或手动操作 WebDAV 同步。

家庭网络环境特点：
- **多端设备**：多台 Android TV / 电视盒子（`leanback`）以及 Android 手机（`mobile`），均使用**同一个点播订阅源地址**。
- **常开节点**：局域网内有一台 **24 小时开机的 Windows 主机**（通过 NSSM 注册运行纯 Python 同步中继服务）。
- **离线错峰接力 + 兜底**：卧室看完后通常会直接关闭卧室电视，再开启客厅电视，两台播放设备不一定同时在线；同时在 Windows 主机临时重启或关机时，局域网内同时在线的 App 之间仍能互相增量同步兜底。

---

## 2. 目标、非目标与反目标（Goals / Non-Goals / Anti-Goals）

### Goals
1. **真正的增量同步**：仅传输自上次同步游标之后发生变更的播放历史记录（新增、进度更新、换集、片头片尾、媒体库剧集坐标与删除标记），不再整包读写完整历史文档。
2. **混合架构（Windows 中继优先 + App P2P 直连兜底）**：
   - Windows 常开中继（纯 Python 标准库，支持 NSSM 服务）与每个 App 内建的 `Nano` HTTP 服务实现**完全同一套增量 HTTP 协议与局域网发现协议**。
   - 平时所有设备优先与 Windows 中继同步，彻底解决卧室关机后客厅再开机的离线接力。
   - 当 Windows 中继不可达（关机/重启/未配置）时，自动退回到局域网内在线的 App 同伴直连同步；中继恢复后再自动把差异补齐到中继。
3. **自动无感体验**：
   - 播放暂停、切换剧集、退出播放、删除历史、App 退入后台时自动防抖推送增量；播放中低频保底推送（防止突然断电丢太多进度）。
   - App 启动进前台、点播订阅源加载完成、打开历史页时自动增量拉取并即时刷新首页“继续观看”和历史列表。
4. **TV 端（含媒体库模式）与手机端统一覆盖**：
   - 正确同步便携的 TMDB 媒体库标识与季/集坐标，确保 TV 默认的 `ExperienceMode.LIBRARY` 详情页与海报墙续播完全正常，且手机端换集回传 TV 端时不会残留旧集数。
   - 在 TV 设置（`SettingActivity` / `JetStreamSettingView`）和手机设置（`SettingFragment`）同时提供简洁入口与共用配置弹窗；支持局域网扫描发现服务（TV 遥控器免输 IP）。
5. **默认强制随机密码鉴权 + 严格局域网隔离**：
   - 中继首次启动自动生成并持久化随机密码；所有增量同步读写接口强制校验共享密码与局域网私网来源 IP，且客户端严格执行对称 `groupHash` 校验。
6. **安全合并与零回归**：
   - 沿用现有 `SyncDocument` / `SyncMerger` 的跨设备订阅 `scope` 映射、逻辑时钟 `revision` 合并、删除墓碑（tombstone）与播放中并发写入乐观校验。
   - 保留各设备本地专用字段（倍速、画面缩放、解码器），导入时清空临时 `episodeUrl` 由本机源重新解析。
   - 与现有 WebDAV 同步（`WebDavSyncManager`、`SyncDocument`）和手机端旧版手动 `SyncDialog` / `/action?do=sync` 完全独立，互不破坏。

### Non-Goals（本期不做）
- 不做跨不同订阅源地址的模糊片名/TMDB 跨源合并（用户已确认多端使用同一订阅源）。
- 本期仅同步**点播播放历史**（`kind = "history"`），不同步收藏（`keep`）、订阅列表、弹幕偏好或直播频道（协议保留 `kind` 字段便于将来扩展）。
- 不支持公网/广域网同步或中继公网暴露；协议仅限局域网私有地址。
- 不做实时逐帧同屏联播（已有 Syncplay），不改动 CI/GitHub Actions 的 Release 二进制打包流程。

### Anti-Goals（绝对要避免的失败场景）
- **进度回退、集数错乱或删除复活**：客厅旧缓存覆盖卧室新进度；TV 媒体库模式因 `mediaEpisode` 残留而从旧集续播；或一端删除的历史在另一端复活。
- **同步风暴 / 无限回声循环**：在“中继 + P2P 混合模式”中，节点之间无休止互相转发或回推。
- **干扰播放或主线程卡顿**：同步阻塞 UI 线程、重建/打断当前播放器、覆盖正在播放中的最新进度，或修改本机倍速/缩放。
- **离家网络噪音**：手机切换到蜂窝网或公司 Wi-Fi 时反复弹错误提示（必须静默退避，回到家自动恢复）。
- **无鉴权裸奔或错组串数据**：局域网内未配置密码或密码不匹配的设备读到/写入本机播放历史。

---

## 3. 备选方案对比（Approaches）

在确定设计前，评估了以下方案（Windows SMB 共享目录因 Android 侧 SMB 依赖重、权限与版本兼容复杂且无法原子分配增量序号，直接排除）：

| 方案 | 核心做法 | 优点 | 代价与风险 |
| --- | --- | --- | --- |
| **方案 A**：纯 Windows 轻量中继 + App 自动发现 | 仅在 Windows 24h 主机跑增量中继服务，所有 TV/手机只对接该中继 | 拓扑最简单（单中心游标）、代码量最少、排错简单 | Windows 临时关机/重启期间，即使两台设备同时在线也无法同步 |
| **方案 B（用户选定）**：Windows 轻量中继 + App 间 P2P 增量直连兜底 | Windows 中继与每个 App 内建 `Nano` 服务端共享同一套增量协议；平时优先走中继，中继不可达时自动降级与局域网在线 App 互传 | 兼顾离线接力与高可用；中继关机时在线设备仍可直连同步，中继恢复后自动收敛 | 每台设备需维护按目标节点（`nodeId`）划分的游标表、中继优先/降级调度以及防循环机制，实现与测试复杂度高于方案 A |
| **方案 C**：放宽现有 WebDAV 仅 HTTPS 限制，在 Windows 跑局域网 HTTP WebDAV | 允许内网 HTTP WebDAV 并提高自动同步频次 | App 改动最小 | 仍为整包全量同步、依赖第三方 WebDAV 强 ETag 与 `MOVE Overwrite: F` 语义，不符合增量更新诉求 |

**最终选择**：用户选定 **方案 B**，并指定 Windows 中继采用**纯 Python 脚本（支持注册为 NSSM 服务）**、鉴权采用**自动生成随机密码**。

---

## 4. 关键约束（Constraints）

1. **现有代码基线**：
   - `Server` / `Nano`（`app/src/main/java/com/fongmi/android/tv/server/`）在 `BaseConfig` 加载源时自动启动，默认监听 `9978`（冲突时顺延至 `9998`）。
   - `DiagnosticManager.isLocalPeer(ip)` 已实现私网/环回/链路本地/IPv6 ULA 校验，可直接复用为局域网边界守卫。
   - `CalendarAccount.kt` 展示了在 `Nano.serve()` 调用 `session.parseBody()` 之前拦截并按 `Content-Length` 有界读取 JSON body 的安全写法。
   - TV 端默认开启 `ExperienceMode.LIBRARY`（`LibraryDetailActivity`），依赖 `History.mediaRef`（便携 `DiscoverMediaKey` 如 `tmdb:tv:123`）、`mediaSeason`、`mediaEpisode` 进行详情页定位与续播；而现有 `SyncDocument.java` 对 WebDAV v1 的 `history` 字段有严格 11 字段白名单。
   - `AppDatabase` 当前版本为 39，`History` 表以 `key` 为主键并含 `cid` 字段；本方案**不修改 Room 表结构**（免数据库迁移风险），同步日志与游标使用独立 `AtomicFile` 持久化。
2. **代码规范与语言**：
   - 按 `AGENTS.md`：Android 侧新增代码优先使用 **Kotlin**，修改现有 Java 文件保持 Java；4 空格缩进；界面保持简洁，不堆砌多余说明文字。
3. **Android 权限与网络限制**：
   - `AndroidManifest.xml` 已具备 `INTERNET`、`ACCESS_WIFI_STATE`、`ACCESS_NETWORK_STATE`、`CHANGE_WIFI_MULTICAST_STATE` 和 `usesCleartextTraffic="true"`，无需新增危险权限。
   - 不做常驻后台保活 Service；App 在前台运行且开启局域网同步时响应 P2P 与 UDP 发现，退到后台前完成最后一次防抖推送后停止 UDP 监听以省电。
   - 设备标识（我们的工程决策）：共享稳定 `nodeId`——优先复用 `webdav-sync` 中已有 `device` UUID，不存在时生成并持久化在 `lan-sync` 偏好中，避免同一设备多套 ID。

---

## 5. 架构与协议设计

### 5.1 系统拓扑与角色

```
             ┌─────────────────────────────────────────────┐
             │  Windows 24h Python Relay (NSSM Service)    │
             │  role="relay" | HTTP :9979 | UDP :9980      │
             └──────────────▲───────────────▲──────────────┘
                            │  优先增量同步   │
            ┌───────────────┴──┐         ┌──┴──────────────┐
            │ 卧室 TV (peer)    │◄───────►│ 客厅 TV (peer)   │
            │ Nano :9978..     │ P2P兜底  │ Nano :9978..    │
            └────────▲─────────┘         └────────▲────────┘
                     │          P2P 兜底           │
                     └──────► 手机 (peer) ◄────────┘
                              Nano :9978..
```

- **Relay（Windows 24h 主机）**：始终在线的中心增量日志存储；无本地 Room 数据库，只负责持久化合并后的 `history` 变更日志、响应增量拉取/推送与 UDP 发现。
- **Peer（TV / 手机 App）**：本地 Room 数据库 + 独立增量日志（`AtomicFile`）+ 按目标节点维护的游标表；同时通过内建 `Nano` 对局域网暴露相同增量接口，用于中继离线时的 P2P 兜底。

### 5.2 数据模型与确定性合并规则（含 TV 媒体库字段处理）

**工程决策（与 WebDAV 解耦以兼容 TV 媒体库模式）**：
为避免破坏现有 WebDAV v1 的严格 11 字段校验（`SyncDocument.FIELDS`），局域网增量同步定义独立的 `LanHistoryEntry` 模型，复用 `SyncDocument.scope()`、`SyncDocument.hash()`、`SyncDocument.canonical()`、`SyncDocument.portableSubscription()` 以及与 `SyncMerger` 完全一致的比较/时钟语义，并在 `value` 中额外支持 TV 媒体库便携字段：

- **标识与元数据**：
  - `kind`：固定 `"history"`（本期仅接受 `"history"`）。
  - `scope`：`SyncDocument.scope(0, config.getUrl())`（VOD 订阅类型 `0` + 订阅地址的 SHA-256）。
  - `key`：`history.getKey()`（`siteKey@@@vodId`）。
  - `id`：`SHA-256("history\n" + scope + "\n" + key)`。
  - `revision`：逻辑单调递增版本号 `max(clock + 1, latestKnownRevision + 1, nowMillis)`；首次观察到已有历史且之前从未同步过时，沿用 `Math.max(1, history.getCreateTime())`（避免新加入设备的旧记录覆盖其他设备的新进度）。
  - `device`：产生该版本的设备唯一 `nodeId`。
  - `deleted`：`true` 表示删除墓碑（此时 `value` 必须为空对象 `{}`）。
- **`value` 允许字段（15 个）**：
  - 基础 11 字段（与 WebDAV 一致）：`vodName`, `vodPic`（仅便携 HTTP(S) URL）, `vodFlag`, `vodRemarks`, `createTime`, `position`, `duration`, `opening`, `ending`, `openingSource`, `endingSource`。
  - 媒体库与剧集扩展 4 字段（全部可选）：
    - `mediaRef`（`String`）：**仅当 `DiscoverMediaKey.parse(mediaRef) != null`**（即便携 TMDB 标识如 `tmdb:tv:12345`）时才导出与接受；设备本地的 `source:<cid>:...` 引用绝不跨设备同步。
    - `mediaSeason`（`Integer`, `>= 0`）：对应季号。
    - `mediaEpisode`（`Integer`, `>= 0`）：对应集号。
    - `episodeLabelGenerated`（`Boolean`）：剧集标签是否为自动生成。
- **合并优先级**：严格沿用 `SyncMerger.compare(a, b)` 全序：
  1. `revision` 更大者胜出；
  2. 相同则 `device` 字典序更大者胜出；
  3. 再相同则 `deleted`（`true > false`），最后比较 `canonical(value)`。
- **本地 Room 落库与防残留规则（`LanHistoryStore`）**：
  - 写入 Room 事务内，逐条比对请求前快照的完整行指纹；若同步网络耗时期间本机播放器更新了该行，则跳过覆盖，并保留旧指纹让下一轮同步把最新进度推出去。
  - 若目标 `scope` 在本机 `Config` 表中不存在，或存在不同 `cid` 的主键冲突，跳过并计数，绝不破坏其他订阅数据。
  - 保留本机 `speed`、`scale`、`revSort`、`revPlay`、解码器等字段；导入记录时重置 `episodeUrl = ""`，由本机按 `vodFlag` + `vodRemarks` 重新解析有效播放链接。
  - **TV ↔ 手机跨端媒体库字段一致性保护（工程决策）**：
    - 若传入记录携带有效便携 `mediaRef` / `mediaSeason` / `mediaEpisode`，直接覆盖写入。
    - 若传入记录省略 `mediaRef`，且本地已有有效便携 `DiscoverMediaKey`，保留本地 `mediaRef`。
    - 若传入记录省略 `mediaSeason` 或 `mediaEpisode`（例如由手机端切集产生，因手机端 `VodHistoryPolicy.updateEpisode` 不维护该字段），且 `vodRemarks` 或 `vodFlag` 相对本地旧记录发生变化，则**将本地 `mediaSeason` 与 `mediaEpisode` 清空为 `null`**，防止 TV 媒体库详情页残留旧集数导致续播错集。
- **首次加入空设备保护**：新设备 `observed` 为空，不会把远端已有但本地没有的历史误判为“删除”。

### 5.3 统一增量日志与游标模型

每个节点（无论 Relay 还是 App Peer）维护：
1. `epoch`（UUID）：节点存储实例标识。若节点存储被清空重建，生成新的 `epoch`。
2. `latestSeq`（`long`，从 `0` 起）：本节点本地变更序号。
3. `entries`：`Map<entryId, StoredChange>`，每条包含：
   - `seq`（`long`）：该条记录在本节点最近一次**严格胜出更新**时获得的单调序号；
   - `entry`（`LanHistoryEntry`）；
   - `originNodeId`（`String`，仅保存在节点内部，不通过协议对外暴露）：产生本次更新的来源节点 ID（本机编辑为本机 `nodeId`，来自对端 `T` 则为 `T.nodeId`）。
4. （仅 App Peer）`observed`：`Map<entryId, fingerprint>`，用于与 Room 对比感知本地新增、修改与删除。
5. （仅 App Peer）`peers`：`Map<targetNodeId, PeerCursor>`，每个已同步目标节点保存：
   - `epoch`（`String`）
   - `lastPulledSeq`（`long`）：已从该目标拉取并处理到的对方 `seq`
   - `lastPushedLocalSeq`（`long`）：已推送给该目标的本机 `localSeq`

**核心防循环与收敛不变量**：
- **不变量 1（严格胜出才递增 `seq`）**：节点收到任何远端 `entry` 时，只有当 `compare(incoming, existing) > 0`（或本地不存在该 `id`）时，才覆盖存储并分配 `seq = ++latestSeq`；相等或更旧的记录一律忽略且**不递增 `seq`**。
- **不变量 2（来源抑制）**：App 向目标节点 `T` 推送增量时，只推送 `seq > cursor.lastPushedLocalSeq` **且** `originNodeId != T.nodeId` 的条目（首次接触 `T` 或 `T` 的 `epoch` 变化时例外，全量推送当前有效记录以完成初次对齐）。
- **不变量 3（被推不回声）**：App 的 `Nano` 端点收到 `POST /lan-sync/v1/history/changes` 后，合并写入本机状态与 Room 并通知 UI 刷新，**不会**反向触发向 `fromNodeId` 的立即回推。
- **不变量 4（`epoch` 重置自愈）**：客户端发现响应中的 `epoch != cursor.epoch`（例如中继数据文件被重建），自动将该目标的 `lastPulledSeq` 与 `lastPushedLocalSeq` 归零并重新对齐，双方数据不丢失。
- **容量与墓碑策略**（我们的工程决策）：单节点历史记录上限 `20,000` 条、8 MiB 文档上限；家庭常规观看历史仅数百至数千条，墓碑长期保留。若极端情况触达上限，优先裁剪最旧的超过 90 天墓碑并轮换 `epoch`。

### 5.4 HTTP 增量接口（`/lan-sync/v1/...`）与强制随机密码鉴权

Relay 与 App `Nano` 实现完全相同的 3 个端点；所有请求均要求来源 IP 满足局域网私有地址校验（`isLocalPeer`），非局域网来源一律返回 `403 Forbidden`。响应均附带 `Cache-Control: no-store`、`X-Content-Type-Options: nosniff` 与 `Content-Type: application/json; charset=utf-8`。

#### 强制共享密码与严格对称 `groupHash`（用户选定强制密码 + 对称校验工程决策）
- **必须配置非空密码**：
  - Windows Python 中继首次启动时若未显式指定密码，自动生成随机密码并持久化（详见第 6 节）。
  - App 端开启局域网同步时必须填写非空同步密码；未开启或密码为空时，`Nano` 的 `/lan-sync/v1/*` 接口直接返回 `404` / `503` 拒绝提供同步服务。
  - 所有 `/lan-sync/v1/history/changes`（`GET` 与 `POST`）请求必须携带请求头 `X-Lan-Sync-Token`，服务端采用常量时间比较（Python `hmac.compare_digest`、Kotlin `MessageDigest.isEqual`）校验；缺失或不匹配返回 `401 Unauthorized`（`{"error":"UNAUTHORIZED"}`）。
- **严格对称 `groupHash` 校验（工程决策）**：
  - `groupHash = SHA256("tv-lan-sync-group\n" + token).substring(0, 16)`（仅发布 16 位十六进制前缀用于组匹配，绝不在 UDP 或 `/info` 中传输密码明文）。
  - `/lan-sync/v1/info` 只返回非敏感元信息（固定 `authRequired: true` 与 `groupHash`），不返回任何历史记录。
  - 客户端自动同步与 P2P 兜底发起前先校验对端 `authRequired == true` 且 `groupHash == localGroupHash`；若不匹配直接拒绝通信并报告 `AUTH_MISMATCH`，绝不向密码不一致的节点推送或拉取数据。
  - 弹窗“扫描局域网服务”仍展示扫描到的局域网节点，并在列表中标注“密码匹配”或“需输入匹配密码”，方便 TV 用户先选中 Windows 主机再填入密码。

#### 端点定义

1. **`GET /lan-sync/v1/info`**
   ```json
   {
     "protocol": 1,
     "nodeId": "550e8400-e29b-41d4-a716-446655440000",
     "role": "relay",
     "name": "Home-PC",
     "deviceType": "relay",
     "epoch": "7c9e6679-7425-40de-944b-e07fc1f90ae7",
     "latestSeq": 128,
     "authRequired": true,
     "groupHash": "a1b2c3d4e5f60718"
   }
   ```
   - `role`：`"relay"`（Windows 中继）或 `"peer"`（TV / 手机 App）。
   - `deviceType`：`"relay"` | `"tv"` | `"mobile"`。

2. **`GET /lan-sync/v1/history/changes?since=<long>&limit=<int>`**（需 `X-Lan-Sync-Token`）
   - `since` 默认 `0`（必须 `>= 0`）；`limit` 默认 `200`，上限 `500`。
   - 返回所有 `seq > since` 的条目，按 `seq` 升序排列：
   ```json
   {
     "protocol": 1,
     "nodeId": "550e8400-e29b-41d4-a716-446655440000",
     "epoch": "7c9e6679-7425-40de-944b-e07fc1f90ae7",
     "latestSeq": 128,
     "nextSeq": 128,
     "hasMore": false,
     "changes": [
       {
         "seq": 128,
         "entry": {
           "kind": "history",
           "scope": "<64-hex-sha256>",
           "key": "site@@@vod123",
           "revision": 1735032000123,
           "device": "<origin-device-id>",
           "deleted": false,
           "value": {
             "vodName": "示例剧集",
             "vodPic": "https://example.com/poster.jpg",
             "vodFlag": "线路1",
             "vodRemarks": "第05集",
             "createTime": 1735032000000,
             "position": 1450000,
             "duration": 2700000,
             "opening": 90000,
             "ending": 120000,
             "openingSource": "manual",
             "endingSource": "manual",
             "mediaRef": "tmdb:tv:12345",
             "mediaSeason": 1,
             "mediaEpisode": 5,
             "episodeLabelGenerated": false
           }
         }
       }
     ]
   }
   ```
   - 若无更新：`changes: []`, `nextSeq: max(since, latestSeq)` 校正为 `since <= latestSeq ? latestSeq : since`（实际若 `since > latestSeq` 且 `epoch` 未变，仍返回 `changes: []`, `nextSeq: latestSeq`）, `hasMore: false`。

3. **`POST /lan-sync/v1/history/changes`**（需 `X-Lan-Sync-Token`）
   - Body 大小上限：1 MiB，单批 `entries` 上限 `500` 条，仅接受 `Content-Type: application/json`，要求明确 `Content-Length`（与 `CalendarAccount.kt` 一致，禁止无界流式读取）。
   ```json
   {
     "protocol": 1,
     "fromNodeId": "<sender-node-id>",
     "entries": [ /* LanHistoryEntry JSON 数组，仅允许 kind == "history" */ ]
   }
   ```
   - 响应：
   ```json
   {
     "protocol": 1,
     "nodeId": "<receiver-node-id>",
     "epoch": "<receiver-epoch>",
     "accepted": 2,
     "ignored": 0,
     "latestSeq": 130
   }
   ```
   - 校验失败（非法 JSON、非 `history` 类型、不支持字段、非法 `mediaRef`、条数超限）返回 `400 Bad Request`；超大小返回 `413 Payload Too Large`；密码错误返回 `401 Unauthorized`。

### 5.5 单轮同步算法（Pull-Then-Push）

客户端与某一目标节点 `T`（Relay 或 Peer）执行一次同步：
1. **预检（Preflight）**：调用 `GET /lan-sync/v1/info`，验证 `protocol == 1`、`nodeId != selfNodeId`、`authRequired == true` 且 `groupHash == localGroupHash`。
2. **本地观察（Observe）**：在 Room 事务内拍快照 `before`，比对 `observed` 感知本地新增/修改/删除，给新变化分配 `revision` 与新的本机 `localSeq`（`originNodeId = selfNodeId`），并立即将本机日志原子落盘（防止网络中断丢掉本地待推送变更或离线删除记录）。
3. **拉取增量（Pull）**：
   - 读出 `cursor = peers[T.nodeId]`（若无则 `epoch=""`, `lastPulledSeq=0`, `lastPushedLocalSeq=0`）。
   - 若 `info.epoch != cursor.epoch`（或 `cursor.lastPulledSeq > info.latestSeq`），重置 `cursor.lastPulledSeq = 0`、`cursor.lastPushedLocalSeq = 0`，更新 `cursor.epoch = info.epoch`。
   - 若 `cursor.lastPulledSeq < info.latestSeq`（否则跳过 Pull，0 次拉取请求！），循环调用 `GET /lan-sync/v1/history/changes?since=<cursor.lastPulledSeq>&limit=200` 直到 `hasMore == false`，收集拉回条目并推进 `cursor.lastPulledSeq = resp.nextSeq`。
4. **落库应用（Apply）**：
   - 若有严格胜出本机文档的远端条目，调用安全 Room 事务写库（逐条核对 `before.fingerprints`，并发被播放器修改的行跳过不覆盖），同时把严格胜出的远端条目记入本机日志（分配新 `localSeq`，`originNodeId = T.nodeId`，以便稍后同步给**其他**节点如恢复上线的中继，但不会回推给 `T`）。
   - 更新 `observed`（仅对本次实际 `settled` 的行）并原子落盘；若有新增/更新/删除，派发 `RefreshEvent.history()`。
5. **推送增量（Push）**：
   - 选出需推送给 `T` 的条目：
     - 若 `cursor.lastPushedLocalSeq == 0`：本机所有当前历史记录（含墓碑），分批（每批最多 200 条）推送；
     - 否则：本机日志中 `seq > cursor.lastPushedLocalSeq && originNodeId != T.nodeId` 的条目，按 `seq` 升序分批推送。
   - 若待推送列表为空，跳过 `POST`（0 写入请求）。
   - 每批推送成功后推进 `cursor.lastPushedLocalSeq` 并原子落盘。

### 5.6 混合调度策略（Relay 优先 + P2P 兜底）

1. **优先尝试 Windows 中继**：
   - 若用户配置了固定中继地址（或通过 UDP 发现缓存了同 `groupHash` 的 `role == "relay"` 地址），优先与中继同步（连接超时 1.5s，读写超时 4s）。
   - 若中继因 DHCP 换 IP，只要 `nodeId` 与 `groupHash` 匹配，游标无缝沿用并更新缓存地址。
   - **中继成功**：本轮同步结束（不再找 P2P 同伴，避免多余局域网流量）。
2. **自动 P2P 兜底**（仅当“允许 P2P 兜底”开启，且中继未配置或本次不可达时）：
   - 对不可达的中继记录短冷却窗口（30s 内不反复等 1.5s 超时，到期或手动点击同步时立即重探；一旦探活恢复就切回中继优先）。
   - 从局域网发现缓存（或发起一次 1.2s 的轻量 UDP 发现）筛选同 `groupHash` 的在线 `role == "peer"` 设备列表（排除自身 `nodeId`），最多依次同步最近活跃的 3 台在线同伴（短连接超时 1.2s）。
   - **中继恢复自愈**：当 Windows 中继重新上线，任意一台持有新进度的设备与中继同步时，由于其 `localSeq > relayCursor.lastPushedLocalSeq`，通过 P2P 汇总的新进度会自动增量推送回中继，再分发给其他离线设备。
3. **非局域网 / 离线静默处理**：
   - 通过 `ConnectivityManager` 检查本地网络（Wi-Fi / 以太网）；若仅蜂窝网络，直接跳过自动同步。
   - 自动同步遇到连接超时/不可达时，仅更新内部状态并指数退避（15s → 30s → 60s → 最大 5min，前台切回或手动同步重置退避），**绝不弹出 Toast 骚扰用户**；仅手动点击“立即同步”时在弹窗状态栏显示结果或错误（含“密码不匹配”等明确提示）。

### 5.7 局域网发现协议（UDP 9980）

- **选择 UDP 广播而非 `NsdManager`**：规避部分 Android TV / 盒子 ROM 上 `NsdManager` 卡死或回调丢失的问题；纯标准库零依赖、跨 Windows/Android 行为一致、单包 < 300 字节。
- **端口**：UDP `9980`（Windows 中继可通过 `--discover-port` 修改，设 `0` 可关闭；App 仅在局域网同步开启且处于前台时绑定监听 `9980`，退后台时立即关闭 socket 省电；端口被占用时仅关闭被动监听，仍可主动发现和 HTTP 通信）。
- **发现报文（JSON，UTF-8）**：
  - 探测包（发往 `255.255.255.255:9980` 及当前本地网卡子网广播地址如 `192.168.1.255:9980`）：
    ```json
    {"magic":"tv-lan-sync","protocol":1,"type":"discover","fromNodeId":"<self>","groupHash":"<16-hex>"}
    ```
  - 应答包（中继或在线 App 单播回发给探测包来源 `ip:port`）：
    ```json
    {
      "magic": "tv-lan-sync",
      "protocol": 1,
      "type": "announce",
      "nodeId": "<nodeId>",
      "role": "relay",
      "name": "Home-PC",
      "deviceType": "relay",
      "httpPort": 9979,
      "authRequired": true,
      "groupHash": "a1b2c3d4e5f60718"
    }
    ```
  - 发现端直接以收到 UDP 包的 `packet.address.hostAddress` 拼接 `http://<senderIp>:<httpPort>`，避免 Windows 多网卡/WSL/Hyper-V 虚拟网卡上报错误 IP。
  - 若路由器禁用广播（AP 隔离/特殊 VLAN），用户在弹窗中手动填写 Windows 主机 `http://IP:9979` + 密码依然完全可用。

### 5.8 同步触发时机与生命周期接入

在 App 内由单线程串行执行器 `LanSyncManager` 统一调度（带防重入合并、防抖与节流）：

| 触发事件 | 接入位置 | 策略 |
| --- | --- | --- |
| 退出播放 | [`VodHistoryPolicy.save(history, true)`](file:///home/antigravity/songerzj/TV/app/src/main/java/com/fongmi/android/tv/playback/vod/VodHistoryPolicy.java#L71-L76) | 防抖 1.5s 后触发同步（推最新退出进度） |
| 暂停 / 切集 / 刷新保存 | [`VodHistoryPolicy.save(history, false)`](file:///home/antigravity/songerzj/TV/app/src/main/java/com/fongmi/android/tv/playback/vod/VodHistoryPolicy.java#L67-L76) | 防抖 2s 后触发同步 |
| 播放中定期保存进度 | [`VodHistoryPolicy.sync(history)`](file:///home/antigravity/songerzj/TV/app/src/main/java/com/fongmi/android/tv/playback/vod/VodHistoryPolicy.java#L78-L80) | 节流每 60s 至多推一次（突然断电保底，不影响播放） |
| 删除单条/清空历史 | TV `HomeActivity`、`WatchHistoryActivity`；Mobile `HistoryActivity`、`HistoryAdapter` | 防抖 1.5s 后触发同步（传播删除墓碑） |
| App 切回前台 | [`App.onActivityStarted`](file:///home/antigravity/songerzj/TV/app/src/main/java/com/fongmi/android/tv/App.java#L146-L152)（`0 -> 1`） | 启动前台 UDP 发现监听 + 触发同步（最小间隔 5s 节流） |
| App 退入后台 | [`App.onActivityStopped`](file:///home/antigravity/songerzj/TV/app/src/main/java/com/fongmi/android/tv/App.java#L155-L162)（`-> 0` 延迟 2s） | 触发一次后台收尾推送，并停止 UDP 监听 |
| 点播订阅加载完成 | `VodConfig` / `ConfigEvent.VOD` | 冷启动源配置就绪后拉取一次（确保 `scope` 已可匹配） |
| 打开历史页 | TV `WatchHistoryActivity` / Mobile `HistoryActivity` `onResume` | 触发轻量同步（5s 节流），有更新则通过 `RefreshEvent.history()` 刷新 |
| 手动同步 | `LanSyncDialog` “立即同步”按钮 | 绕过冷却与退避，立即执行并在弹窗返回统计结果（更新/删除/跳过、命中中继还是 P2P） |

**同步入库后刷新**：本地有更新或删除时，通过 `RefreshEvent.history()` 刷新 TV 首页（含经典首页与海报墙首页 `mPosterHome.updateHistoryOrder()`）、TV 历史页与手机历史页；不重建播放器、不抢焦点。

---

## 6. Windows 24 小时纯 Python 中继服务（NSSM 服务就绪）

### 实现与零依赖要求（用户选定纯 Python + NSSM）
- **目录**：`tools/lan-sync-relay/`，仅使用 **Python 3.10+ 标准库**（`http.server.ThreadingHTTPServer`、`socket`、`json`、`hashlib`、`hmac`、`secrets`、`pathlib`、`signal`、`argparse`、`threading`、`ipaddress`），**零第三方 pip 依赖**。
- **随机密码生成与持久化（用户选定随机密码 + 我们的格式决策）**：
  - 优先级：命令行 `--token` / 环境变量 `TV_LAN_SYNC_TOKEN` > 数据目录已有 `token.txt` > **首次启动自动生成并持久化到 `<data-dir>/token.txt`**。
  - **随机密码格式（工程决策）**：使用 `secrets.choice` 生成 12 位去歧义小写字母+数字随机串（字符集 `abcdefghjkmnpqrstuvwxyz23456789`，去掉易混淆的 `0/o/1/l/i`，约 60 bit 熵，方便在 Windows 上直接打开 `token.txt` 查看并在 TV 遥控器上输入一次）。
  - NSSM 服务重启时沿用已持久化的 `token.txt`，不会每次重启重新随机导致设备掉线；若用户想重置密码，直接修改或删除 `token.txt` 并重启服务即可。
  - 首次生成时在启动日志中打印 `token.txt` 路径（不在每次常规请求日志中输出明文密码）。
- **默认参数与持久化**：
  - HTTP 监听：`0.0.0.0:9979`（`--host`, `--port` 或 `TV_LAN_SYNC_HOST`, `TV_LAN_SYNC_PORT`）。
  - UDP 发现监听：`:9980`（`--discover-port` 或 `TV_LAN_SYNC_DISCOVER_PORT`，设 `0` 关闭）。
  - 数据目录：默认脚本同级 `data/` 或 `--data-dir` / `TV_LAN_SYNC_DATA_DIR`（NSSM 注册时默认指向稳定目录如 `%ProgramData%\TVLanSync` 或脚本同级 `data/`）。
  - 状态文件：`<data-dir>/state.json`，采用同目录临时文件写入 + `flush` + `os.fsync` + `os.replace` 原子替换，并带线程锁串行化写操作，防止 Windows 意外断电损坏历史数据。
  - 设备显示名：默认取 Windows 主机名 `socket.gethostname()`（`--name` 可覆盖）。
  - 局域网校验：使用 `ipaddress.ip_address` 校验 `is_private or is_loopback or is_link_local`（兼容 IPv4-mapped IPv6 `::ffff:192.168.x.x` 拆包），拒绝公网 IP。
- **NSSM 服务友好性**：
  - 入口脚本 `lan_sync_relay.py` 前台常驻运行，支持 `python -u` 无缓冲输出日志到 stdout/stderr，完美契合 NSSM 日志重定向与轮转。
  - 注册 `SIGINT`/`SIGTERM` 信号处理，优雅停止 HTTP/UDP 线程并确保已完成的落盘不中断。
  - 配套提供 `install-nssm.ps1` / `uninstall-nssm.ps1` 和 `README.md`：
    - 一键检测 `python` 与 `nssm`（支持指定 `nssm.exe` 路径），执行 `nssm install TVLanSyncRelay` 配置工作目录、`-u` 参数、日志轮转（`AppStdout`/`AppStderr`/`AppRotateFiles`）、失败自动重启与开机自启；
    - 自动添加 Windows 防火墙专有网络（`Private`）入站规则（TCP `9979` + UDP `9980`）；
    - 安装完成后提示随机生成的同步密码位置（`<data-dir>\token.txt`）与本机局域网地址，方便直接在 TV/手机端填写。

---

## 7. App 端设置界面设计（TV + 手机）

遵循 `AGENTS.md` 原则：“避免不必要的副标题和冗余描述，让布局自己说话”。

### 入口位置
- **TV 端（Leanback）**：在 [`JetStreamSettingView.kt`](file:///home/antigravity/songerzj/TV/app/src/leanback/java/com/fongmi/android/tv/ui/custom/JetStreamSettingView.kt) 的 `KEY_WEBDAV` 紧邻位置新增 `KEY_LAN_SYNC`（标题：“局域网历史同步” / `LAN History Sync`），在 [`SettingActivity.java`](file:///home/antigravity/songerzj/TV/app/src/leanback/java/com/fongmi/android/tv/ui/activity/SettingActivity.java) 右侧展示简洁状态（`未开启` / `同步中…` / `中继 · MM-dd HH:mm` / `直连 · MM-dd HH:mm` / `密码不匹配` / `已开启`）。
- **手机端（Mobile）**：在 [`fragment_setting.xml`](file:///home/antigravity/songerzj/TV/app/src/mobile/res/layout/fragment_setting.xml) 备份/恢复区域旁新增“局域网历史同步”一行，在 [`SettingFragment.java`](file:///home/antigravity/songerzj/TV/app/src/mobile/java/com/fongmi/android/tv/ui/fragment/SettingFragment.java) 绑定相同状态文本与弹窗入口。

### 共用配置弹窗（`LanSyncDialog`）

参考现有 [`WebDavSyncDialog.java`](file:///home/antigravity/songerzj/TV/app/src/main/java/com/fongmi/android/tv/ui/dialog/WebDavSyncDialog.java) 风格，兼顾 TV 遥控器方向键焦点顺序与手机触控操作：

```
┌──────────────────────────────────────────────┐
│  局域网历史同步                                │
├──────────────────────────────────────────────┤
│  [✓] 启用局域网增量同步                         │
│  [✓] 中继不可用时允许局域网设备直连兜底          │
│                                              │
│  中继地址（选填，留空仅直连或自动发现）          │
│  [ http://192.168.1.10:9979               ]  │
│  [ 扫描局域网服务 ]   ← 弹窗选择发现的 PC/设备  │
│                                              │
│  同步密码（必填）                              │
│  [ ••••••••••••                        👁 ]  │
│                                              │
│  状态：中继同步成功 · 更新 2 / 删除 0           │
│  [══════════ 进度条（同步/扫描时显示）════════] │
├──────────────────────────────────────────────┤
│  取消              保存            立即同步    │
└──────────────────────────────────────────────┘
```

- **必填校验**：勾选“启用局域网增量同步”时，同步密码不能为空；点击保存或立即同步若密码为空，在状态栏提示“请填写同步密码”。
- 点击**“扫描局域网服务”**：发起 2 秒 UDP 局域网发现，列出发现的节点（如 `Home-PC（中继 · 192.168.1.10:9979）` 并标注密码是否匹配），选中中继自动回填中继地址；若仅发现 App 同伴则提示已发现局域网设备。
- 多语言文案补全：`values`（英文）、`values-zh-rCN`（简中）、`values-zh-rTW`（繁中）。

---

## 8. 代码模块划分

- **Android 共享层（`app/src/main/java/com/fongmi/android/tv/sync/lan/`，Kotlin）**：
  - `LanSyncSettings.kt`：独立 `SharedPreferences("lan-sync")`，存储启用开关、中继地址（规范化并校验为合法局域网 `http://host:port`）、必填同步密码、P2P 兜底开关、最后同步状态/模式/时间、稳定 `nodeId`（优先复用已有 `webdav-sync` 的 `device` UUID）。
  - `LanHistoryEntry.kt`：独立局域网历史记录与校验模型（11 基础字段 + 4 媒体库扩展字段，含 `DiscoverMediaKey` 便携校验与确定性 `compare`）。
  - `LanSyncJournal.kt`：基于 `AtomicFile` 的本地增量日志、变化序号 `localSeq`、`originNodeId`、`observed` 指纹与 `Map<nodeId, PeerCursor>` 编解码。
  - `LanSyncProtocol.kt`：`/lan-sync/v1/*` 请求/响应 DTO、严格校验、`groupHash` 与常量时间鉴权辅助（纯 JVM 可测）。
  - `LanHistoryStore.kt`：面向 Room `HistoryDao` / `ConfigDao` 的安全事务快照与乐观写入器（含便携 `mediaRef` 过滤与手机换集回传时清理过期 `mediaSeason`/`mediaEpisode` 的逻辑，不改动 `WebDavSyncStore`）。
  - `LanSyncTransport.kt`：基于 `OkHttp` 的增量 HTTP 客户端（短超时、禁用重定向防泄露、仅允许局域网目标、`X-Lan-Sync-Token` 请求头）。
  - `LanSyncDiscovery.kt`：UDP `9980` 探测发包 + 前台应答监听。
  - `LanSyncCoordinator.kt`：单目标 Preflight + Pull-Then-Push 同步引擎与 Relay 优先 + P2P 兜底调度器（纯 JVM 可测）。
  - `LanSyncManager.kt`：单例调度入口，负责防抖、节流、退避、网络检查、`RefreshEvent.history()` 通知和生命周期钩子。
- **Android 内建服务 P2P 端点（`app/src/main/java/com/fongmi/android/tv/server/process/`）**：
  - `LanSyncProcess.kt`：在 [`Nano.java`](file:///home/antigravity/songerzj/TV/app/src/main/java/com/fongmi/android/tv/server/Nano.java) 中于 `parse(session, files)` 之前注册，参考 `CalendarAccount.kt` 做 `isLocalPeer` + 有界 JSON 读取 + 强制密码鉴权，直接对接 `LanSyncManager` 的增量状态。
- **UI 层**：
  - 共享：`app/src/main/java/com/fongmi/android/tv/ui/dialog/LanSyncDialog.kt`
  - TV 端：`JetStreamSettingView.kt`、`SettingActivity.java`、`HomeActivity.java`、`WatchHistoryActivity.java`
  - 手机端：`fragment_setting.xml`、`SettingFragment.java`、`HistoryActivity.java`、`HistoryAdapter.java`
- **Windows 纯 Python 中继服务（`tools/lan-sync-relay/`）**：
  - `lan_sync_relay.py`（入口与 CLI/信号管理）
  - `relay_store.py`（记录校验、合并、增量序号、原子落盘与随机 `token.txt` 生成）
  - `relay_server.py`（HTTP `/lan-sync/v1/*` 与 UDP `9980` 发现应答）
  - `test_relay.py`（`unittest` 单元与回环集成测试）
  - `install-nssm.ps1`、`uninstall-nssm.ps1`、`README.md`
- **文档**：
  - 新增使用文档 `docs/lan-history-sync.md`（同步协议、Python + NSSM 部署与防火墙说明），集成时再更新 `docs/README.md`。

---

## 9. 测试与验证计划

1. **Android JVM 单元测试（`app/src/test/java/com/fongmi/android/tv/sync/lan/`）**：
   - `LanSyncProtocolTest`：编解码、15 字段校验、非法 `mediaRef`（`source:<cid>:...`）拒收、`kind != history` 拒收、超限拒收、`groupHash` 与常量时间鉴权。
   - `LanSyncCoordinatorTest`：Preflight 对称 `groupHash` 拒收（包括目标未开鉴权或密码不匹配）、增量 Pull/Push、首次空设备不误删、无变动零 Pull/零 POST、`epoch` 变更自动重对齐、离线删除墓碑传播、并发播放写入不覆盖、TV 媒体库 `mediaRef`/`mediaSeason`/`mediaEpisode` 同步与手机换集清理过期 `mediaEpisode`、Relay 优先与失败降级 P2P、中继恢复后把 P2P 增量回补至中继、防回声无限循环收敛验证。
   - `LanSyncProcessTest`：非局域网 IP 拒绝（403）、密码缺失/错误拒绝（401）、未启用拒绝（503/404）、超长 body 拒绝（413）、正常增量读写与回环 HTTP 集成验证。
   - 回归执行现有 `SyncMergerTest`、`SyncCoordinatorTest`、`WebDavTransportTest`，确认零影响。
2. **Windows Python 中继测试（`tools/lan-sync-relay/`）**：
   - `python3 -m unittest discover -s tools/lan-sync-relay -v`：覆盖首次自动生成 12 位随机 `token.txt` 与重启复用、常量时间鉴权拒收（401）、非局域网 IP 拒收（403，含 IPv4-mapped IPv6）、并发读写合并、增量分页、幂等不涨 `seq`、原子落盘重启恢复、UDP 发现应答与 `groupHash` 一致性（与 Android 端测试向量对齐）。
3. **构建与 Lint 验证**：
   - `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest`
   - `./gradlew :app:lintLeanbackArm64_v8aDebug`
   - `./gradlew :app:assembleLeanbackArm64_v8aDebug :app:assembleMobileArm64_v8aDebug`（若本地 SDK/环境不足则按 `AGENTS.md` 走 GHA 验证）。

---

## 10. 明确留给实现者决定的细节（Left to the Builder）

以下实现细节不影响产品行为，实现阶段可由开发者自行拍板：
- Kotlin 类/文件内部拆分的细粒度辅助函数与协程/单线程 `ExecutorService` 选择（保证同步状态机单线程串行、不阻塞主线程即可）。
- `LanSyncDialog` 的具体间距、颜色 token 与 TV 焦点样式（保持与 `WebDavSyncDialog` 和 `JetStreamDialogDecor` 一致即可）。
- 指数退避的具体步长、UDP 发现的多网卡遍历细节与短连接重用策略。
- Python 中继的内部日志格式（不输出密码明文即可）与 `install-nssm.ps1` 的参数命名细节。
