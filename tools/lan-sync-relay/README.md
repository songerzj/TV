# TV LAN History Sync Relay

Standalone 24/7 LAN incremental playback history sync relay using **Python 3.10+ standard library only** (zero third-party `pip` dependencies).

## Requirements

- Python 3.10 or newer
- For 24/7 Windows background service installation: [NSSM](https://nssm.cc/) (`winget install NSSM.NSSM`)

## Quick Start (Foreground)

```powershell
python -u lan_sync_relay.py
```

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

Optional parameters:

```powershell
.\install-nssm.ps1 `
    -ServiceName TVLanSyncRelay `
    -DataDir "C:\ProgramData\TVLanSync" `
    -Port 9979 `
    -DiscoverPort 9980 `
    -RelayName "Home-PC" `
    -NssmPath "C:\nssm\win64\nssm.exe"
```

What `install-nssm.ps1` configures:
- Registers `TVLanSyncRelay` with `python.exe -u lan_sync_relay.py --data-dir ...`
- Enables automatic start on boot and automatic restart on failure
- Configures daily / 5 MiB rotating logs under `<DataDir>\logs\`
- Adds Windows Firewall inbound rules on the **Private** profile only (`TCP 9979`, `UDP 9980`; pass `-SkipFirewall` to skip)
- Prints detected LAN URLs and the path to `token.txt`

To uninstall (preserves `state.json` and `token.txt` unless `-RemoveData` is passed):

```powershell
.\uninstall-nssm.ps1
```

## CLI Options & Environment Variables

| CLI Flag | Environment Variable | Default | Description |
| --- | --- | --- | --- |
| `--host` | `TV_LAN_SYNC_HOST` | `0.0.0.0` | HTTP bind address |
| `--port` | `TV_LAN_SYNC_PORT` | `9979` | HTTP listen port |
| `--discover-port` | `TV_LAN_SYNC_DISCOVER_PORT` | `9980` | UDP discovery port (`0` disables discovery) |
| `--data-dir` | `TV_LAN_SYNC_DATA_DIR` | `./data` | Directory for `state.json` and `token.txt` |
| `--name` | `TV_LAN_SYNC_NAME` | Hostname | Relay display name |
| `--token` | `TV_LAN_SYNC_TOKEN` | `token.txt` | Optional auth token override |
| `--show-token` | — | `false` | Print active token + `groupHash` and exit |

Token precedence: `--token` / `TV_LAN_SYNC_TOKEN` > existing `<data-dir>/token.txt` > auto-generated 12-character password written atomically to `<data-dir>/token.txt`. Custom tokens must use printable ASCII characters only (`0x20`–`0x7E`, leading/trailing whitespace trimmed).

## Security & Protocol Boundaries

- **LAN-only**: All HTTP and UDP requests require a local/private peer IP (loopback, RFC1918 private, link-local, or IPv6 ULA; IPv4-mapped IPv6 addresses are unwrapped). Non-LAN clients receive `403 Forbidden`.
- **Mandatory auth**: `GET` and `POST /lan-sync/v1/history/changes` require `X-Lan-Sync-Token` checked in constant time (`401 Unauthorized` otherwise). `GET /lan-sync/v1/info` and UDP `announce` expose only non-sensitive metadata and `groupHash` (16-hex SHA-256 prefix), never the token or playback records.
- **Bounds**: `POST` requires `Content-Type: application/json`, explicit `Content-Length <= 1 MiB` (`413` if exceeded), and at most `500` entries per batch. `state.json` and `token.txt` are persisted atomically via temp file + `fsync` + `os.replace`.

## Tests

```bash
python3 -m unittest discover -s tools/lan-sync-relay -v
```
