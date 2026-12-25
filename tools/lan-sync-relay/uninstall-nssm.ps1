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

function Resolve-NssmOptional {
    param([string]$Requested)

    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Requested)) {
        $candidates.Add($Requested)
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

$resolvedNssm = Resolve-NssmOptional -Requested $NssmPath
$existing = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
if ($existing) {
    if ($resolvedNssm) {
        if ($existing.Status -ne "Stopped") {
            & $resolvedNssm stop $ServiceName | Out-Null
            Start-Sleep -Seconds 2
        }
        & $resolvedNssm remove $ServiceName confirm
        if ($LASTEXITCODE -ne 0) {
            throw "Failed to remove service '$ServiceName' via NSSM (exit $LASTEXITCODE)."
        }
    } else {
        if ($existing.Status -ne "Stopped") {
            Stop-Service -Name $ServiceName -Force
        }
        & sc.exe delete $ServiceName | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Failed to delete service '$ServiceName' via sc.exe (exit $LASTEXITCODE)."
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
