#Requires -Version 5.1
<#
.SYNOPSIS
    Installs the TV History Sync Relay as a 24/7 Windows service via NSSM (LAN + WAN/IPv6).
.DESCRIPTION
    Registers the pure-Python relay service (TVLanSyncRelay) with NSSM, enables
    stdout/stderr log rotation, UTF-8 process stdio, automatic startup, restart on
    failure, automatic dual-stack IPv4+IPv6 listening (with IPv4 fallback), optional
    native TLS (-TlsCert / -TlsKey), reverse-proxy support (-TrustProxy), strict auth
    (-RequireAuthAll), NTFS ACL hardening on the data directory, and Windows Firewall
    inbound rules for TCP (default 9979, Any profile unless -LanOnly) and LAN UDP
    discovery (default 9980, Private profile only).
#>
[CmdletBinding()]
param(
    [string]$ServiceName = "TVLanSyncRelay",
    [string]$PythonPath = "",
    [string]$NssmPath = "",
    [string]$DataDir = "",
    [string]$LogDir = "",
    [Alias("BindHost")]
    [string]$HostAddress = "",
    [int]$Port = 9979,
    [int]$DiscoverPort = 9980,
    [string]$RelayName = $env:COMPUTERNAME,
    [string]$Token = "",
    [string]$TlsCert = "",
    [string]$TlsKey = "",
    [switch]$LanOnly,
    [switch]$TrustProxy,
    [switch]$RequireAuthAll,
    [switch]$SkipFirewall
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Test-IsAdministrator {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Format-Win32Arg {
    param([string]$Value)
    $escaped = [Regex]::Replace($Value, '(\\*)"', '$1$1\"')
    $escaped = [Regex]::Replace($escaped, '(\\+)$', '$1$1')
    return "`"$escaped`""
}

function Invoke-ExternalCommand {
    param(
        [string]$Executable,
        [string[]]$Arguments = @()
    )
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Executable
    $psi.Arguments = ($Arguments | ForEach-Object { Format-Win32Arg $_ }) -join " "
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    $process = [System.Diagnostics.Process]::Start($psi)
    try {
        $stderrTask = $process.StandardError.ReadToEndAsync()
        $stdout = $process.StandardOutput.ReadToEnd()
        $process.WaitForExit()
        $stderr = $stderrTask.GetAwaiter().GetResult()
        return [PSCustomObject]@{
            ExitCode = $process.ExitCode
            StdOut   = $stdout
            StdErr   = $stderr
        }
    } finally {
        $process.Dispose()
    }
}

function Resolve-FullPath {
    param([string]$PathValue)
    $trimmed = $PathValue.Trim()
    if ([System.IO.Path]::IsPathRooted($trimmed)) {
        return [System.IO.Path]::GetFullPath($trimmed)
    }
    return [System.IO.Path]::GetFullPath((Join-Path (Get-Location).Path $trimmed))
}

function Resolve-PythonExecutable {
    param([string]$Requested)

    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Requested)) {
        $candidates.Add((Resolve-FullPath $Requested))
    } else {
        $pyLauncher = Get-Command py -ErrorAction SilentlyContinue
        if ($pyLauncher) {
            try {
                $probe = Invoke-ExternalCommand -Executable $pyLauncher.Source -Arguments @("-3", "-c", "import sys; print(sys.executable)")
                if ($probe.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($probe.StdOut)) {
                    $firstLine = ($probe.StdOut -split "(`r`n|`n|`r)")[0].Trim()
                    if (-not [string]::IsNullOrWhiteSpace($firstLine)) {
                        $candidates.Add($firstLine)
                    }
                }
            } catch {
            }
        }
        $pyCmd = Get-Command python -ErrorAction SilentlyContinue
        if ($pyCmd -and $pyCmd.Source -notlike "*\WindowsApps\python.exe") {
            $candidates.Add($pyCmd.Source)
        }
        $py3Cmd = Get-Command python3 -ErrorAction SilentlyContinue
        if ($py3Cmd -and $py3Cmd.Source -notlike "*\WindowsApps\python3.exe") {
            $candidates.Add($py3Cmd.Source)
        }
    }

    foreach ($candidate in $candidates) {
        if (-not (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            continue
        }
        try {
            $verCheck = Invoke-ExternalCommand -Executable $candidate -Arguments @("-c", "import sys; raise SystemExit(0 if sys.version_info >= (3, 10) else 1)")
            if ($verCheck.ExitCode -eq 0) {
                return (Resolve-Path -LiteralPath $candidate).Path
            }
        } catch {
        }
    }

    throw "Python 3.10+ was not found. Install Python 3.10+ from https://www.python.org/ or pass -PythonPath <path\to\python.exe>."
}

function Resolve-NssmExecutable {
    param([string]$Requested)

    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Requested)) {
        $candidates.Add((Resolve-FullPath $Requested))
    } else {
        $cmd = Get-Command nssm -ErrorAction SilentlyContinue
        if ($cmd) {
            $candidates.Add($cmd.Source)
        }
        $candidates.Add((Join-Path $PSScriptRoot "nssm.exe"))
        $candidates.Add("C:\nssm\win64\nssm.exe")
        $candidates.Add("C:\Program Files\nssm\win64\nssm.exe")
        if ($env:ChocolateyInstall) {
            $candidates.Add((Join-Path $env:ChocolateyInstall "bin\nssm.exe"))
        }
    }

    foreach ($candidate in $candidates) {
        if (-not [string]::IsNullOrWhiteSpace($candidate) -and (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }

    throw "nssm.exe was not found. Install NSSM (e.g. 'winget install NSSM.NSSM' or from https://nssm.cc/) or pass -NssmPath <path\to\nssm.exe>."
}

function Invoke-Nssm {
    param(
        [string]$Executable,
        [string[]]$Arguments
    )
    $res = Invoke-ExternalCommand -Executable $Executable -Arguments $Arguments
    if ($res.ExitCode -ne 0) {
        $detail = if (-not [string]::IsNullOrWhiteSpace($res.StdErr)) {
            $res.StdErr.Trim()
        } elseif (-not [string]::IsNullOrWhiteSpace($res.StdOut)) {
            $res.StdOut.Trim()
        } else {
            ""
        }
        if ($detail) {
            throw "NSSM command failed (exit $($res.ExitCode)): nssm $($Arguments -join ' ') -- $detail"
        }
        throw "NSSM command failed (exit $($res.ExitCode)): nssm $($Arguments -join ' ')"
    }
}

function Wait-ServiceStopped {
    param(
        [string]$Name,
        [int]$TimeoutSeconds = 15
    )
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        $svc = Get-Service -Name $Name -ErrorAction SilentlyContinue
        if (-not $svc -or $svc.Status -eq [System.ServiceProcess.ServiceControllerStatus]::Stopped) {
            return $true
        }
        Start-Sleep -Milliseconds 250
    }
    $svc = Get-Service -Name $Name -ErrorAction SilentlyContinue
    return (-not $svc -or $svc.Status -eq [System.ServiceProcess.ServiceControllerStatus]::Stopped)
}

function Protect-DataDirectoryAcl {
    param([string]$DirectoryPath)
    $icacls = Get-Command icacls.exe -ErrorAction SilentlyContinue
    if (-not $icacls) {
        Write-Warning "icacls.exe not found; skipping NTFS ACL hardening for '$DirectoryPath'."
        return
    }
    try {
        # Remove inherited BUILTIN\Users read access and grant Full Control to SYSTEM and Administrators only.
        $res = Invoke-ExternalCommand -Executable $icacls.Source -Arguments @(
            $DirectoryPath,
            "/inheritance:r",
            "/grant:r", "*S-1-5-18:(OI)(CI)F",
            "/grant:r", "*S-1-5-32-544:(OI)(CI)F",
            "/remove:g", "*S-1-5-32-545"
        )
        if ($res.ExitCode -ne 0) {
            $errDetail = if (-not [string]::IsNullOrWhiteSpace($res.StdErr)) { $res.StdErr.Trim() } else { $res.StdOut.Trim() }
            Write-Warning "Failed to restrict NTFS ACLs on '$DirectoryPath' (icacls exit $($res.ExitCode)): $errDetail"
        }
    } catch {
        Write-Warning "Failed to restrict NTFS ACLs on '$DirectoryPath': $($_.Exception.Message)"
    }
}

function Write-Utf8NoBomAtomic {
    param(
        [string]$Path,
        [string]$Content
    )
    $parent = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Path $parent -Force | Out-Null
    }
    $tmp = Join-Path $parent (".token." + [Guid]::NewGuid().ToString("N") + ".tmp")
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    try {
        [System.IO.File]::WriteAllText($tmp, $Content, $utf8NoBom)
        Move-Item -LiteralPath $tmp -Destination $Path -Force
    } finally {
        if (Test-Path -LiteralPath $tmp) {
            Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
        }
    }
}

if (-not (Test-IsAdministrator)) {
    throw "Please run this script from an elevated Administrator PowerShell prompt."
}

if ($Port -lt 1 -or $Port -gt 65535) {
    throw "Port must be between 1 and 65535."
}
if ($DiscoverPort -lt 0 -or $DiscoverPort -gt 65535) {
    throw "DiscoverPort must be between 0 and 65535."
}
if (-not [string]::IsNullOrEmpty($Token)) {
    $trimmedToken = $Token.Trim()
    if ([string]::IsNullOrEmpty($trimmedToken) -or $trimmedToken -notmatch '^[\x21-\x7E]+$') {
        throw "Token must contain only printable ASCII characters with no whitespace or control characters (0x21-0x7E)."
    }
    $Token = $trimmedToken
}
$hasTlsCert = -not [string]::IsNullOrWhiteSpace($TlsCert)
$hasTlsKey = -not [string]::IsNullOrWhiteSpace($TlsKey)
if ($hasTlsCert -ne $hasTlsKey) {
    throw "Both -TlsCert and -TlsKey must be specified together to enable native HTTPS."
}
if ($hasTlsCert) {
    if (-not (Test-Path -LiteralPath $TlsCert -PathType Leaf)) {
        throw "TLS certificate file not found: $TlsCert"
    }
    if (-not (Test-Path -LiteralPath $TlsKey -PathType Leaf)) {
        throw "TLS private key file not found: $TlsKey"
    }
    $TlsCert = (Resolve-Path -LiteralPath $TlsCert).Path
    $TlsKey = (Resolve-Path -LiteralPath $TlsKey).Path
}

if ([string]::IsNullOrWhiteSpace($DataDir)) {
    $baseData = if ($env:ProgramData) { $env:ProgramData } else { $PSScriptRoot }
    $DataDir = Join-Path $baseData "TVLanSync"
}
$DataDir = Resolve-FullPath $DataDir
if ([string]::IsNullOrWhiteSpace($LogDir)) {
    $LogDir = Join-Path $DataDir "logs"
}
$LogDir = Resolve-FullPath $LogDir
if ([string]::IsNullOrWhiteSpace($RelayName)) {
    $RelayName = "TV-Relay"
}

$relayScript = Join-Path $PSScriptRoot "lan_sync_relay.py"
if (-not (Test-Path -LiteralPath $relayScript -PathType Leaf)) {
    throw "Cannot find lan_sync_relay.py at $relayScript"
}

$resolvedPython = Resolve-PythonExecutable -Requested $PythonPath
$resolvedNssm = Resolve-NssmExecutable -Requested $NssmPath

New-Item -ItemType Directory -Path $DataDir -Force | Out-Null
Protect-DataDirectoryAcl -DirectoryPath $DataDir
New-Item -ItemType Directory -Path $LogDir -Force | Out-Null

$tokenFile = Join-Path $DataDir "token.txt"
if (-not [string]::IsNullOrEmpty($Token)) {
    # Persist explicit token to token.txt rather than putting secrets in process command-line args.
    Write-Utf8NoBomAtomic -Path $tokenFile -Content ($Token + "`n")
}

$existing = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
if ($existing) {
    Write-Host "Reinstalling existing service '$ServiceName'..."
    if ($existing.Status -ne [System.ServiceProcess.ServiceControllerStatus]::Stopped) {
        $stopRes = Invoke-ExternalCommand -Executable $resolvedNssm -Arguments @("stop", $ServiceName)
        if (-not (Wait-ServiceStopped -Name $ServiceName -TimeoutSeconds 15)) {
            throw "Timed out waiting for service '$ServiceName' to stop before reinstall (nssm stop exit $($stopRes.ExitCode))."
        }
    }
    Invoke-Nssm -Executable $resolvedNssm -Arguments @("remove", $ServiceName, "confirm")
}

$stdoutLog = Join-Path $LogDir "relay-stdout.log"
$stderrLog = Join-Path $LogDir "relay-stderr.log"

$paramList = New-Object System.Collections.Generic.List[string]
$paramList.Add("-u")
$paramList.Add((Format-Win32Arg $relayScript))
$trimmedBindHost = $HostAddress.Trim()
if (-not [string]::IsNullOrWhiteSpace($trimmedBindHost)) {
    $paramList.Add("--host")
    $paramList.Add((Format-Win32Arg $trimmedBindHost))
}
$paramList.Add("--port")
$paramList.Add("$Port")
$paramList.Add("--discover-port")
$paramList.Add("$DiscoverPort")
$paramList.Add("--data-dir")
$paramList.Add((Format-Win32Arg $DataDir))
$paramList.Add("--name")
$paramList.Add((Format-Win32Arg $RelayName))
if ($LanOnly) {
    $paramList.Add("--lan-only")
} else {
    $paramList.Add("--allow-wan")
}
if ($TrustProxy) {
    $paramList.Add("--trust-proxy")
}
if ($RequireAuthAll) {
    $paramList.Add("--require-auth-all")
}
if ($hasTlsCert) {
    $paramList.Add("--tls-cert")
    $paramList.Add((Format-Win32Arg $TlsCert))
    $paramList.Add("--tls-key")
    $paramList.Add((Format-Win32Arg $TlsKey))
}
$appParameters = $paramList -join " "

Invoke-Nssm -Executable $resolvedNssm -Arguments @("install", $ServiceName, $resolvedPython)
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppParameters", $appParameters)
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppDirectory", $PSScriptRoot)
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppEnvironmentExtra", "PYTHONUTF8=1", "PYTHONIOENCODING=utf-8:replace")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "DisplayName", "TV History Sync Relay")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "Description", "24/7 LAN & WAN/IPv6 incremental playback history sync relay for TV")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "Start", "SERVICE_AUTO_START")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppStdout", $stdoutLog)
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppStderr", $stderrLog)
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppStdoutCreationDisposition", "4")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppStderrCreationDisposition", "4")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppRotateFiles", "1")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppRotateOnline", "1")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppRotateSeconds", "86400")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppRotateBytes", "5242880")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppExit", "Default", "Restart")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppRestartDelay", "5000")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppThrottle", "1500")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppStopMethodSkip", "0")
Invoke-Nssm -Executable $resolvedNssm -Arguments @("set", $ServiceName, "AppStopMethodConsole", "5000")

if (-not $SkipFirewall) {
    $tcpRuleName = "$ServiceName-HTTP-TCP"
    $udpRuleName = "$ServiceName-Discovery-UDP"
    Get-NetFirewallRule -DisplayName $tcpRuleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    Get-NetFirewallRule -DisplayName $udpRuleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule

    $tcpProfile = if ($LanOnly) { "Private" } else { "Any" }
    New-NetFirewallRule `
        -DisplayName $tcpRuleName `
        -Direction Inbound `
        -Protocol TCP `
        -LocalPort $Port `
        -Profile $tcpProfile `
        -Action Allow | Out-Null

    if ($DiscoverPort -gt 0) {
        New-NetFirewallRule `
            -DisplayName $udpRuleName `
            -Direction Inbound `
            -Protocol UDP `
            -LocalPort $DiscoverPort `
            -Profile Private `
            -Action Allow | Out-Null
    }
}

Invoke-Nssm -Executable $resolvedNssm -Arguments @("start", $ServiceName)

for ($i = 0; $i -lt 25; $i++) {
    if (Test-Path -LiteralPath $tokenFile -PathType Leaf) {
        break
    }
    Start-Sleep -Milliseconds 200
}

$scheme = if ($hasTlsCert) { "https" } else { "http" }
$lanIps = @()
$globalIpv6s = @()
try {
    $lanIps = @(
        Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
            Where-Object {
                $_.IPAddress -notlike "127.*" -and
                $_.IPAddress -notlike "169.254.*" -and
                $_.PrefixOrigin -ne "WellKnown"
            } |
            Select-Object -ExpandProperty IPAddress -Unique
    )
    $globalIpv6s = @(
        Get-NetIPAddress -AddressFamily IPv6 -ErrorAction SilentlyContinue |
            Where-Object {
                $_.AddressState -eq "Preferred" -and
                $_.IPAddress -ne "::1" -and
                $_.IPAddress -notlike "fe80:*" -and
                $_.IPAddress -notlike "fc*" -and
                $_.IPAddress -notlike "fd*" -and
                $_.SuffixOrigin -ne "Random" -and
                $_.PrefixOrigin -ne "WellKnown"
            } |
            Select-Object -ExpandProperty IPAddress -Unique
    )
} catch {
}

$displayBind = if ([string]::IsNullOrWhiteSpace($trimmedBindHost)) {
    "[::]:$Port (auto dual-stack, IPv4 fallback)"
} elseif ($trimmedBindHost -match ":") {
    "[${trimmedBindHost}]:$Port"
} else {
    "${trimmedBindHost}:$Port"
}
$modeParts = New-Object System.Collections.Generic.List[string]
$modeParts.Add($(if ($LanOnly) { "LAN-only" } else { "LAN + WAN/IPv6" }))
$modeParts.Add($(if ($hasTlsCert) { "HTTPS" } else { "HTTP" }))
if ($TrustProxy) {
    $modeParts.Add("trust-proxy")
}
if ($RequireAuthAll) {
    $modeParts.Add("require-auth-all")
}

Write-Host ""
Write-Host "Service '$ServiceName' installed and started."
Write-Host "Python       : $resolvedPython"
Write-Host "Bind / Mode  : $displayBind ($($modeParts -join ', '))"
Write-Host "Data dir     : $DataDir"
Write-Host "Token file   : $tokenFile"
Write-Host "Logs         : $LogDir"
if ($lanIps.Count -gt 0) {
    Write-Host "LAN IPv4 Relay URLs:"
    foreach ($ip in $lanIps) {
        Write-Host "  ${scheme}://${ip}:$Port"
    }
}
if (-not $LanOnly -and $globalIpv6s.Count -gt 0) {
    Write-Host "Global IPv6 Relay URLs (ensure router IPv6 firewall allows inbound TCP $Port):"
    foreach ($ip6 in $globalIpv6s) {
        Write-Host "  ${scheme}://[${ip6}]:$Port"
    }
}
if (-not $LanOnly) {
    Write-Host "DDNS Relay URL example:"
    Write-Host "  ${scheme}://<your-ddns-domain>:$Port"
}
Write-Host ""
Write-Host "Open the token file above (or run the command below) to read the sync password for your TV/phone:"
Write-Host "  `"$resolvedPython`" `"$relayScript`" --data-dir `"$DataDir`" --show-token"
