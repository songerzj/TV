# 局域网 / 广域网（IPv6 / DDNS）增量历史同步

通过**中继优先 + 局域网 P2P 直连回退**的方式，在 TV 与手机之间增量同步观看进度与历史删除记录；既可在家庭局域网内零外网依赖运行，也支持通过 **DDNS + 家中 Windows 公网 IPv6**（或公网 IPv4 / HTTPS 反向代理）在外出用 4G/5G 时跨网同步。

## 架构概览

- **Windows 中继优先（双栈 IPv4 + IPv6 / 广域网）**：在常驻电脑上运行 `tools/lan-sync-relay/` 中的纯 Python 中继服务。默认双栈监听 `::`（同时服务局域网 IPv4 和公网 IPv6），各设备按单调递增序列号（`seq`）拉取增量并推送本地变更，支持离线异步同步，无需两台设备同时在线。
- **局域网 P2P 直连回退**：当中继离线或未部署，且开启“中继不可用时允许 P2P 直连回退”时，处于局域网内的客户端通过 UDP 发现（默认端口 `9980`）查找同一密码组内的在线 TV / 手机设备，直接经应用内置 HTTP 服务完成增量互推（每轮最多 3 台同组设备）。内置 P2P 服务与 UDP 发现始终严格限制在局域网内。
- **确定性合并**：每条记录按 `revision`、设备 ID、删除标记（删除优先）与规范化内容独立合并；本地日志（`journal.json`）在网络请求前记录变更与离线删除标记（tombstone），网络中断不会丢失修改。

## Windows 中继部署（NSSM 常驻服务）

中继位于仓库 `tools/lan-sync-relay/`，仅依赖 **Python 3.10+ 标准库**，无需 `pip` 安装第三方包。若要安装为 24/7 Windows 服务，需先安装 [NSSM](https://nssm.cc/)（如 `winget install NSSM.NSSM`）。

1. 以**管理员身份**打开 PowerShell，进入 `tools\lan-sync-relay\` 并执行：

```powershell
.\install-nssm.ps1
```

默认配置：
- 服务名：`TVLanSyncRelay`（开机自启，异常自动重启）
- 监听地址：`[::]:9979`（双栈同时监听 IPv4 与 IPv6，默认允许广域网/公网 IPv6 访问；如只需局域网可加 `-LanOnly`）
- 数据目录：`C:\ProgramData\TVLanSync`（保存 `state.json` 与 `token.txt`）
- 日志目录：`C:\ProgramData\TVLanSync\logs`（按天 / 5 MiB 自动轮转）
- 防火墙规则：默认放行入站 `TCP 9979`（全部网络配置，`-LanOnly` 时仅放行专用网络）与 `UDP 9980`（仅专用网络，局域网发现）；如需自行管理可加 `-SkipFirewall`

2. **公网 IPv6 + DDNS 接入步骤**：
   - 在路由器中放行发往该 Windows 主机公网 IPv6 地址的入站 `TCP 9979`（或自定义端口）。
   - 在 DDNS 客户端（如 ddns-go、Lucky 等）中将域名 `AAAA` 记录指向该 Windows 主机的非临时公网 IPv6 地址（`install-nssm.ps1` 安装完成后会直接打印检测到的候选 IPv6 地址）。
   - **建议开启 HTTPS**：可直接传证书给中继启用原生 TLS 1.2+（磁盘证书续期更新后自动热重载，无需重启服务）：
     ```powershell
     .\install-nssm.ps1 -TlsCert "C:\certs\fullchain.pem" -TlsKey "C:\certs\privkey.pem"
     ```
     也可在前端用 Lucky / Caddy / Nginx 终止 HTTPS 并反代到 `http://127.0.0.1:9979`（安装时加 `-TrustProxy` 或命令行加 `--trust-proxy` 以识别真实客户端 IP 并按客户端独立限流；客户端支持 `https://` 与子路径前缀，如 `https://home.example.com:8443/tv-sync`）。

3. 首次启动会自动生成 12 位随机同步密码并写入 `<数据目录>\token.txt`。查看当前密码与密码组摘要：

```powershell
python lan_sync_relay.py --data-dir "C:\ProgramData\TVLanSync" --show-token
```

4. 如需更换密码，编辑（仅使用可打印 ASCII 字符）或删除 `token.txt` 后重启服务即可。卸载服务执行：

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
3. **中继服务地址**支持以下任意格式：
   - 留空：仅在局域网自动发现中继
   - 局域网 IP：点击**扫描局域网服务**填入，或手动输入 `http://192.168.1.10:9979`
   - DDNS / 公网 IPv6 / HTTPS：`http://home.example.com:9979`、`https://home.example.com:9979`、`https://home.example.com/tv-sync` 或 `http://[240e:...]:9979`
   - 扫描列表会显示节点名称、角色（中继 / 直连设备）、地址；输入密码后还会显示“密码匹配 / 密码不匹配”。选择**直连设备**仅显示可达信息，不会覆盖中继地址。
4. 按需保持勾选**中继不可用时允许 P2P 直连回退**（仅在局域网生效）。
5. 点击**保存**，或点击**立即同步**立即执行一次同步并查看模式与更新/删除/跳过/推送计数。

启用后，应用在进入前台、加载点播配置、打开历史页、播放保存与退出（1.5–2 秒防抖）、持续播放期间（60 秒节流）、删除历史以及退到后台前会自动触发增量同步；当配置了 DDNS / 公网 IPv6 中继时，手机在 4G/5G 蜂窝网络下也会自动同步（并跳过局域网 UDP 扫描与 P2P 回退），在家回连 Wi-Fi 若遇到路由器回流不通还会自动回退到局域网发现同一中继。

## 协议与安全边界

- **外网全接口强鉴权 + 防爆破限速**：
  - 局域网来源保留免鉴权 `GET /lan-sync/v1/info`（兼容扫描发现；如加 `--require-auth-all` / `-RequireAuthAll` 则局域网访问 `/info` 也强制要求密码），`/history/changes` 强制校验 `X-Lan-Sync-Token`。
  - 广域网来源（公网 IPv4 / 公网 IPv6）访问**所有路径**（包括 `GET /lan-sync/v1/info` 与未知路径）都强制要求有效 `X-Lan-Sync-Token`（常量时间校验，失败返回 `401`，不泄露主机名、`nodeId` 或 `groupHash`）；来自回环地址且携带 `X-Forwarded-For` / `X-Real-IP` / `Forwarded` 的反代请求即使未开启 `--trust-proxy` 也会按外网鉴权，非回环来源的转发头始终被忽略。
  - 按 IPv4 `/32` 或公网 IPv6 `/64` 前缀做滑动窗口防爆破限速（60 秒内连续失败 12 次返回 `429 Too Many Requests` 与 `Retry-After`）；通过本机反代暴露时请启用 `--trust-proxy`（`-TrustProxy`）以按真实来源 IP 独立限流。
  - 如不需要广域网访问，可在中继端加 `--lan-only`（或 NSSM 脚本加 `-LanOnly`），对所有非局域网来源及反代外网请求直接返回 `403 Forbidden`。
- **P2P 与 UDP 发现严格局域网限制**：Android 应用内置 P2P 服务端与中继 UDP 发现（`:9980`）始终强校验 `isLocalPeer`，绝不响应公网请求。
- **客户端直连与超时**：Android 客户端对中继强制直连（绕过系统代理、禁用重定向），局域网中继使用 1.5s/4s 快速超时，公网/DDNS/IPv6/HTTPS 中继自动放宽为 6s/12s 超时。
- **容量与落盘保护**：单次推送最多 500 条且 `Content-Length <= 1 MiB`，全量文档上限 8 MiB / 20,000 条记录；中继 `state.json`、`token.txt` 与客户端 `journal.json` 均原子替换落盘。同步密码独立存于本机 `lan-sync` 偏好中，不写入同步数据或普通备份。

## 数据范围与 TV Library 兼容性

- **仅同步观看历史与删除标记**：记录按订阅 URL、类型与来源键匹配，不复制跨设备的本地数据库 `cid`，默认要求两端已添加同一订阅。
- **TV Library 兼容字段**：同步 `vodName`、`vodPic`（仅便携 HTTP/HTTPS 地址）、`vodFlag`、`vodRemarks`、`createTime`、`position`、`duration`、片头片尾跳过字段，以及媒体库关联字段 `mediaRef`、`mediaSeason`、`mediaEpisode`、`episodeLabelGenerated`。
- **保留本机播放环境**：倍速（`speed`）、画面缩放（`scale`）、倒序设置（`revSort` / `revPlay`）留在本机；导入记录时会清空临时 `episodeUrl`，播放时由本机源重新解析有效地址。若远端缺少便携 `mediaRef` 而本机已有，合并时保留本机值；当剧集切换但远端未提供季/集号时，避免错误沿用旧剧集的季/集号。
- **并发与冲突保护**：同步期间正在播放产生的新进度不会被远端旧记录覆盖，留待下一轮推送；遇到不同订阅的相同主键冲突时会跳过并计入结果，保留本机原记录。

## 常见问题排查

- **外网 DDNS / IPv6 无法连接**：
  - 确认光猫/路由器已放行发往 Windows 主机公网 IPv6 的入站 TCP 端口（如 `9979`），且手机当前 4G/5G 或 Wi-Fi 网络已分配到 IPv6 地址。
  - 确认 DDNS 的 `AAAA` 记录指向 Windows 的固定公网 IPv6（非临时随机隐私地址），可在 Windows 上确认 `install-nssm.ps1` 已创建 TCP 防火墙规则。
  - 若启用了自签名证书，Android 系统默认不信任自签名 HTTPS；建议使用 Let's Encrypt 等受信任证书或通过反代提供受信任 HTTPS 证书。
- **提示“密码不匹配”或返回 401 / 429**：检查 TV、手机与中继 `token.txt` 的密码是否一致（仅支持可打印 ASCII 字符，避免多余空格）；若多次输错触发限流（`429`），等待约 1 分钟后用正确密码重试即可自动恢复。
- **局域网扫描不到服务**：确认设备在同一局域网且未开启 AP 隔离，Windows 网络类型为**专用（Private）**以便 `UDP 9980` 规则生效；若路由器拦截 UDP 广播，直接手动填写中继地址即可。
- **中继离线时未走 P2P 回退**：确认参与直连的设备均在局域网内、已开启“允许 P2P 直连回退”、同步密码一致，且对端应用位于前台。
- **同步结果中“跳过”数量大于 0**：通常是本机尚未添加该记录对应的订阅、同步期间本机正在更新同一条记录（下一轮会同步），或本机存在跨订阅同主键记录。
