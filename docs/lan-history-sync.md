# 局域网增量历史同步

在局域网内通过**中继优先 + P2P 直连回退**的方式，在 TV 与手机之间增量同步观看进度与历史删除记录，不依赖外网或第三方云盘。

## 架构概览

- **Windows 中继优先**：在局域网常驻电脑上运行 `tools/lan-sync-relay/` 中的纯 Python 中继服务。各设备按单调递增序列号（`seq`）拉取增量并推送本地变更，支持离线异步同步，无需两台设备同时在线。
- **P2P 直连回退**：当中继离线或未部署，且开启“中继不可用时允许 P2P 直连回退”时，客户端通过局域网 UDP 发现（默认端口 `9980`）查找同一密码组内的在线 TV / 手机设备，直接经应用内置 HTTP 服务完成增量互推（每轮最多 3 台同组设备）。
- **确定性合并**：每条记录按 `revision`、设备 ID、删除标记（删除优先）与规范化内容独立合并；本地日志（`journal.json`）在网络请求前记录变更与离线删除标记（tombstone），网络中断不会丢失修改。

## Windows 中继部署（NSSM 常驻服务）

中继位于仓库 `tools/lan-sync-relay/`，仅依赖 **Python 3.10+ 标准库**，无需 `pip` 安装第三方包。若要安装为 24/7 Windows 服务，需先安装 [NSSM](https://nssm.cc/)（如 `winget install NSSM.NSSM`）。

1. 以**管理员身份**打开 PowerShell，进入 `tools\lan-sync-relay\` 并执行：

```powershell
.\install-nssm.ps1
```

默认配置：
- 服务名：`TVLanSyncRelay`（开机自启，异常自动重启）
- 数据目录：`C:\ProgramData\TVLanSync`（保存 `state.json` 与 `token.txt`）
- 日志目录：`C:\ProgramData\TVLanSync\logs`（按天 / 5 MiB 自动轮转）
- 防火墙规则：仅在 Windows **专用（Private）**网络配置文件放行入站 `TCP 9979`（HTTP）与 `UDP 9980`（局域网发现）；如需自行管理可加 `-SkipFirewall`

2. 首次启动会自动生成 12 位随机同步密码并写入 `<数据目录>\token.txt`。查看当前密码与密码组摘要：

```powershell
python lan_sync_relay.py --data-dir "C:\ProgramData\TVLanSync" --show-token
```

3. 如需更换密码，编辑（仅使用可打印 ASCII 字符）或删除 `token.txt` 后重启服务即可。仅做前台测试可直接运行 `python -u lan_sync_relay.py`。卸载服务执行：

```powershell
.\uninstall-nssm.ps1
```

卸载默认保留 `state.json` 与 `token.txt`；如需连同数据一起删除，追加 `-RemoveData`。完整 CLI 参数与环境变量见 `tools/lan-sync-relay/README.md`。

## TV 端与手机端配置

- **TV 端**：**设置 → 应用 → 局域网历史同步**
- **手机端**：**设置 → 局域网历史同步**（位于备份/还原下方）

配置步骤：
1. 勾选**启用局域网增量历史同步**。
2. 填写**同步密码**（必填，仅支持可打印 ASCII 字符），与 Windows 中继 `token.txt` 或其他同步设备保持一致。
3. **中继服务地址**可留空自动发现，也可点击**扫描局域网服务**从列表中选择中继，或手动输入如 `http://192.168.1.10:9979`。
   - 扫描列表会显示节点名称、角色（中继 / 直连设备）、地址；输入密码后还会显示“密码匹配 / 密码不匹配”。
   - 选择**中继**会自动填入中继地址；选择**直连设备**仅在状态栏显示可达信息，不会覆盖中继地址。
4. 按需保持勾选**中继不可用时允许 P2P 直连回退**。
5. 点击**保存**，或点击**立即同步**立即执行一次同步并查看模式与更新/删除/跳过/推送计数。

启用后，应用在进入前台、加载点播配置、打开历史页、播放保存与退出（1.5–2 秒防抖）、持续播放期间（60 秒节流）、删除历史以及退到后台前会自动触发增量同步；自动同步失败会指数退避，切回前台后重置。没有常驻 Android 后台服务。

## 协议与安全边界

- **严格局域网限制**：中继与内置 P2P 服务端均校验对端 IP 必须为局域网私有/回环/链路本地/IPv6 ULA 地址，公网来源返回 `403 Forbidden`；Android 客户端强制直连（绕过代理、禁用重定向）。
- **强制认证**：
  - `GET /lan-sync/v1/info`：仅暴露协议版本、节点名称/角色、`epoch`、`latestSeq` 与 16 位 SHA-256 前缀 `groupHash`，不返回密码或观看记录。
  - `GET /lan-sync/v1/history/changes?since=<seq>&limit=<n>` 与 `POST /lan-sync/v1/history/changes`：必须携带 `X-Lan-Sync-Token` 请求头，服务端使用常量时间校验，失败返回 `401 Unauthorized`。
- **UDP 发现防伪造**：客户端始终以实际 UDP 发包源 IP 组装目标地址，忽略报文内自报主机。
- **容量与落盘保护**：单次推送最多 500 条且 `Content-Length <= 1 MiB`，全量文档上限 8 MiB / 20,000 条记录；中继 `state.json`、`token.txt` 与客户端 `journal.json` 均原子替换落盘。同步密码独立存于本机 `lan-sync` 偏好中，不写入同步数据或普通备份。

## 数据范围与 TV Library 兼容性

- **仅同步观看历史与删除标记**：记录按订阅 URL、类型与来源键匹配，不复制跨设备的本地数据库 `cid`，默认要求两端已添加同一订阅。
- **TV Library 兼容字段**：同步 `vodName`、`vodPic`（仅便携 HTTP/HTTPS 地址）、`vodFlag`、`vodRemarks`、`createTime`、`position`、`duration`、片头片尾跳过字段，以及媒体库关联字段 `mediaRef`、`mediaSeason`、`mediaEpisode`、`episodeLabelGenerated`。
- **保留本机播放环境**：倍速（`speed`）、画面缩放（`scale`）、倒序设置（`revSort` / `revPlay`）留在本机；导入记录时会清空临时 `episodeUrl`，播放时由本机源重新解析有效地址。若远端缺少便携 `mediaRef` 而本机已有，合并时保留本机值；当剧集切换但远端未提供季/集号时，避免错误沿用旧剧集的季/集号。
- **并发与冲突保护**：同步期间正在播放产生的新进度不会被远端旧记录覆盖，留待下一轮推送；遇到不同订阅的相同主键冲突时会跳过并计入结果，保留本机原记录。

## 常见问题排查

- **提示“密码不匹配”或返回 401**：检查 TV、手机与中继 `token.txt` 的密码是否一致（仅支持可打印 ASCII 字符，避免多余空格），可在中继端运行 `--show-token` 核对 `groupHash`，或在设置页点“扫描局域网服务”直接查看密码匹配状态。
- **扫描不到服务 / 无法连接中继**：
  - 确认所有设备处于同一局域网，且路由器未开启 AP 隔离或访客网络隔离。
  - 在 Windows 网络设置中确认当前网络类型为**专用（Private）**，以便 `install-nssm.ps1` 创建的防火墙规则（`TCP 9979`、`UDP 9980`）生效。
  - 若路由器拦截局域网 UDP 广播，可直接在“中继服务地址”手动填写 `http://<电脑局域网IP>:9979`。
- **中继离线时未走 P2P 回退**：确认参与直连的设备都已开启“启用局域网增量历史同步”与“允许 P2P 直连回退”、同步密码一致，且对端应用位于前台（P2P 发现响应仅在前台开启）。
- **同步结果中“跳过”数量大于 0**：通常是本机尚未添加该记录对应的订阅、同步期间本机正在更新同一条记录（下一轮会同步），或本机存在跨订阅同主键记录。
