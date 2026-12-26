# TV History Sync Relay (LAN + WAN / IPv6)

Standalone 24/7 incremental playback history sync relay using **Python 3.10+ standard library only** (zero third-party `pip` dependencies). Supports dual-stack **IPv4 + IPv6**, **LAN** and **WAN / DDNS** access, brute-force rate limiting, and optional native **HTTPS (TLS 1.2+)**.

## Requirements

- Python 3.10 or newer
- For 24/7 Windows background service installation: [NSSM](https://nssm.cc/) (`winget install NSSM.NSSM`)

## Quick Start (Foreground)

```powershell
python -u lan_sync_relay.py
```

By default, the relay binds dual-stack `::` (accepting both IPv4 and IPv6 on port `9979`, falling back to `0.0.0.0` on IPv4-only hosts), allows WAN / global IPv6 clients with mandatory token authentication on all endpoints, and runs LAN-only UDP discovery on `:9980`.

On first run, the relay automatically generates a 12-character random sync password and saves it to `<data-dir>/token.txt` (default: `./data/token.txt`). The password is reused across restarts and is never printed in regular request logs.

To display the active sync password explicitly:

```powershell
python lan_sync_relay.py --data-dir "C:\ProgramData\TVLanSync" --show-token
```

To rotate the password, edit or delete `token.txt` and restart the service.

## Windows 24/7 Service Installation (NSSM)

Run from an **Administrator** PowerShell window inside `tools\lan-sync-relay\`:

```powershell
.\install-nssm.ps1
```

Optional parameters (including native HTTPS with Let's Encrypt / acme.sh / win-acme PEM files, reverse-proxy support, strict local auth, or strict LAN-only mode):

```powershell
.\install-nssm.ps1 `
    -ServiceName TVLanSyncRelay `
    -DataDir "C:\ProgramData\TVLanSync" `
    -Port 9979 `
    -DiscoverPort 9980 `
    -RelayName "Home-PC" `
    -TlsCert "C:\certs\fullchain.pem" `
    -TlsKey "C:\certs\privkey.pem" `
    -NssmPath "C:\nssm\win64\nssm.exe"
```

Pass `-LanOnly` to restrict HTTP strictly to local/private LAN peers (`--lan-only` + Windows Firewall `Private` profile only), `-TrustProxy` when running behind a local loopback HTTPS reverse proxy (`--trust-proxy`), or `-RequireAuthAll` to require `X-Lan-Sync-Token` on `/lan-sync/v1/info` even from LAN clients (`--require-auth-all`). `-HostAddress` (alias `-BindHost`) is omitted by default so the relay automatically binds dual-stack `::` with IPv4 `0.0.0.0` fallback.

What `install-nssm.ps1` configures:
- Registers `TVLanSyncRelay` with `python.exe -u lan_sync_relay.py --allow-wan --data-dir ...` and `AppEnvironmentExtra` (`PYTHONUTF8=1`, `PYTHONIOENCODING=utf-8:replace`)
- Restricts `<DataDir>` NTFS permissions to `SYSTEM` and `Administrators`
- Enables automatic start on boot and automatic restart on failure
- Configures daily / 5 MiB rotating logs under `<DataDir>\logs\`
- Adds Windows Firewall inbound rules: `TCP 9979` (`Any` profile by default for WAN/IPv6, or `Private` when `-LanOnly`), `UDP 9980` (`Private` profile only for LAN discovery; pass `-SkipFirewall` to skip)
- Prints detected LAN IPv4 URLs, preferred global IPv6 URLs, DDNS URL format, and the path to `token.txt`

For **DDNS → Home Windows IPv6**, also allow inbound IPv6 `TCP 9979` (or your custom port) to this Windows host in your router's IPv6 firewall, and point your DDNS `AAAA` record to this Windows host's non-temporary global IPv6 address.

To uninstall (preserves `state.json` and `token.txt` unless `-RemoveData` is passed):

```powershell
.\uninstall-nssm.ps1
```

## CLI Options & Environment Variables

| CLI Flag | Environment Variable | Default | Description |
| --- | --- | --- | --- |
| `--host` | `TV_LAN_SYNC_HOST` | `::` (fallback `0.0.0.0`) | HTTP bind address (`::` enables dual-stack IPv4 + IPv6) |
| `--port` | `TV_LAN_SYNC_PORT` | `9979` | HTTP/HTTPS listen port |
| `--discover-port` | `TV_LAN_SYNC_DISCOVER_PORT` | `9980` | LAN-only IPv4 UDP discovery port (`0` disables discovery) |
| `--data-dir` | `TV_LAN_SYNC_DATA_DIR` | `./data` | Directory for `state.json` and `token.txt` |
| `--name` | `TV_LAN_SYNC_NAME` | Hostname | Relay display name |
| `--token` | `TV_LAN_SYNC_TOKEN` | `token.txt` | Optional auth token override |
| `--allow-wan` / `--lan-only` | `TV_LAN_SYNC_ALLOW_WAN` | `true` | Allow WAN / global IPv6 HTTP clients (`--lan-only` returns `403` to non-LAN peers) |
| `--trust-proxy` | `TV_LAN_SYNC_TRUST_PROXY` | `false` | Trust `X-Forwarded-For` / `X-Real-IP` / `Forwarded` headers from loopback reverse proxies for client IP & per-client rate limiting |
| `--require-auth-all` | `TV_LAN_SYNC_REQUIRE_AUTH_ALL` | `false` | Require `X-Lan-Sync-Token` on every endpoint including `/lan-sync/v1/info` even from local LAN peers |
| `--tls-cert` | `TV_LAN_SYNC_TLS_CERT` | — | Optional PEM certificate chain path for native HTTPS (TLS 1.2+, hot-reloads automatically on disk update) |
| `--tls-key` | `TV_LAN_SYNC_TLS_KEY` | — | Optional PEM private key path (must be paired with `--tls-cert`) |
| `--show-token` | — | `false` | Print active token + `groupHash` and exit |

Token precedence: `--token` / `TV_LAN_SYNC_TOKEN` > existing `<data-dir>/token.txt` > auto-generated 12-character password written atomically to `<data-dir>/token.txt`. Custom tokens must use printable ASCII characters only (`0x20`–`0x7E`, leading/trailing whitespace trimmed; `install-nssm.ps1 -Token` requires printable non-whitespace ASCII `0x21`–`0x7E`).

## Security & Protocol Boundaries

- **WAN endpoint authentication**: For non-LAN peers (public IPv4 and global IPv6), **every** HTTP endpoint—including `GET /lan-sync/v1/info` and unknown paths—requires a valid `X-Lan-Sync-Token` checked in constant time (`401 Unauthorized` otherwise, preventing metadata or `groupHash` disclosure). LAN peers retain backward-compatible unauthenticated `/info` for LAN scanning unless `--require-auth-all` is enabled.
- **Reverse-proxy safety**: Loopback requests carrying `X-Forwarded-For`, `X-Real-IP`, or `Forwarded` headers are always treated as non-local unless `--trust-proxy` resolves them to a LAN client, closing accidental reverse-proxy auth bypasses. Forwarding headers from non-loopback peers are always ignored. Pass `--trust-proxy` (or `-TrustProxy`) behind a local reverse proxy so rate limiting tracks each real client IP instead of sharing a single `127.0.0.1` bucket.
- **Brute-force rate limiting**: Failed auth attempts are tracked per IPv4 `/32` or public IPv6 `/64` prefix in a bounded sliding window (12 failures / 60s → `429 Too Many Requests` with `Retry-After`).
- **Transport encryption & auto-reload**: For WAN / DDNS usage, pass `--tls-cert` and `--tls-key` for native HTTPS (TLS 1.2+; renewed PEM files on disk are reloaded automatically without restarting the service), or terminate HTTPS in front of the relay with Lucky / Caddy / Nginx (the Android client supports `https://` and optional reverse-proxy base paths).
- **LAN-only UDP discovery**: UDP `:9980` always enforces `is_local_peer` and never responds to WAN packets; when native TLS is enabled, announces include `"scheme": "https"`.
- **Bounds**: Concurrent requests are bounded (64 active connections), `POST` requires `Content-Type: application/json`, explicit `Content-Length <= 1 MiB` (`413` if exceeded), and at most `500` entries per batch. `state.json` and `token.txt` are persisted atomically via temp file + `fsync` + retried `os.replace`.

## Tests

```bash
python3 -m unittest discover -s tools/lan-sync-relay -v
```
