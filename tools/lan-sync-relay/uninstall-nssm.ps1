#Requires -Version 5.1
<#
.SYNOPSIS
    Uninstalls the TV LAN History Sync Relay NSSM service and firewall rules.
.DESCRIPTION
    Stops and removes the TVLanSyncRelay Windows service and deletes its Private
    Windows Firewall rules. Persisted history data (state.json, token.txt) is
    preserved by default unless -RemoveData is specified.
#>
[CmdletBinding()]
param(
    [string]$ServiceName = "TVLanSyncRelay",
    [string]$NssmPath = "",
    [string]$DataDir = "",
    [switch]$RemoveData,
    [switch]$KeepFirewall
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

function Resolve-NssmOptional {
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
    return $null
}

if (-not (Test-IsAdministrator)) {
    throw "Please run this script from an elevated Administrator PowerShell prompt."
}

if ([string]::IsNullOrWhiteSpace($DataDir)) {
    $baseData = if ($env:ProgramData) { $env:ProgramData } else { $PSScriptRoot }
    $DataDir = Join-Path $baseData "TVLanSync"
}
$DataDir = Resolve-FullPath $DataDir

$resolvedNssm = Resolve-NssmOptional -Requested $NssmPath
$existing = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
if ($existing) {
    if ($resolvedNssm) {
        if ($existing.Status -ne [System.ServiceProcess.ServiceControllerStatus]::Stopped) {
            $stopRes = Invoke-ExternalCommand -Executable $resolvedNssm -Arguments @("stop", $ServiceName)
            if (-not (Wait-ServiceStopped -Name $ServiceName -TimeoutSeconds 15)) {
                throw "Timed out waiting for service '$ServiceName' to stop (nssm stop exit $($stopRes.ExitCode))."
            }
        }
        $rmRes = Invoke-ExternalCommand -Executable $resolvedNssm -Arguments @("remove", $ServiceName, "confirm")
        if ($rmRes.ExitCode -ne 0) {
            $detail = if (-not [string]::IsNullOrWhiteSpace($rmRes.StdErr)) { $rmRes.StdErr.Trim() } else { $rmRes.StdOut.Trim() }
            throw "Failed to remove service '$ServiceName' via NSSM (exit $($rmRes.ExitCode)): $detail"
        }
    } else {
        if ($existing.Status -ne [System.ServiceProcess.ServiceControllerStatus]::Stopped) {
            Stop-Service -Name $ServiceName -Force
            if (-not (Wait-ServiceStopped -Name $ServiceName -TimeoutSeconds 15)) {
                throw "Timed out waiting for service '$ServiceName' to stop."
            }
        }
        $scRes = Invoke-ExternalCommand -Executable "sc.exe" -Arguments @("delete", $ServiceName)
        if ($scRes.ExitCode -ne 0) {
            $detail = if (-not [string]::IsNullOrWhiteSpace($scRes.StdErr)) { $scRes.StdErr.Trim() } else { $scRes.StdOut.Trim() }
            throw "Failed to delete service '$ServiceName' via sc.exe (exit $($scRes.ExitCode)): $detail"
        }
    }
    Write-Host "Service '$ServiceName' removed."
} else {
    Write-Host "Service '$ServiceName' is not installed."
}

if (-not $KeepFirewall) {
    $tcpRuleName = "$ServiceName-HTTP-TCP"
    $udpRuleName = "$ServiceName-Discovery-UDP"
    Get-NetFirewallRule -DisplayName $tcpRuleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    Get-NetFirewallRule -DisplayName $udpRuleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    Write-Host "Firewall rules '$tcpRuleName' and '$udpRuleName' removed (if present)."
}

if ($RemoveData) {
    if (Test-Path -LiteralPath $DataDir) {
        Remove-Item -LiteralPath $DataDir -Recurse -Force
        Write-Host "Data directory removed: $DataDir"
    }
} else {
    Write-Host "Data directory preserved: $DataDir (pass -RemoveData to delete)"
}
