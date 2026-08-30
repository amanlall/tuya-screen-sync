<#
.SYNOPSIS
    Remove Wipro Lights for the current user.

.DESCRIPTION
    Reverses everything install.ps1 did: stops the app, removes the startup
    entry, shortcuts, Add/Remove Programs registration and the program folder.

    Settings and logs in %APPDATA%\WiproLights are kept by default, so
    reinstalling does not mean setting the bulb up again. Pass -PurgeSettings
    to remove those too.
#>

[CmdletBinding()]
param(
    [switch] $PurgeSettings,
    [switch] $Quiet
)

$ErrorActionPreference = 'Continue'
$AppName = 'WiproLights'
$DisplayName = 'Wipro Lights'
$InstallDir = $PSScriptRoot

Write-Host "Removing $DisplayName" -ForegroundColor Cyan

Get-Process -Name $AppName -ErrorAction SilentlyContinue | ForEach-Object {
    Write-Host "  stopping the running copy (pid $($_.Id))"
    $_ | Stop-Process -Force
}
Start-Sleep -Milliseconds 700

$runKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
if (Get-ItemProperty -Path $runKey -Name $AppName -ErrorAction SilentlyContinue) {
    Remove-ItemProperty -Path $runKey -Name $AppName -Force
    Write-Host '  removed the startup entry'
}

$startMenu = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs'
$desktop = [Environment]::GetFolderPath('Desktop')
@(
    (Join-Path $startMenu "$DisplayName.lnk"),
    (Join-Path $startMenu "$DisplayName Settings.lnk"),
    (Join-Path $desktop "$DisplayName.lnk")
) | ForEach-Object {
    if (Test-Path $_) { Remove-Item -Force $_; Write-Host "  removed $(Split-Path -Leaf $_)" }
}

$uninstallKey = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\$AppName"
if (Test-Path $uninstallKey) {
    Remove-Item -Path $uninstallKey -Recurse -Force
    Write-Host '  removed the Add/Remove Programs entry'
}

$settingsDir = Join-Path $env:APPDATA 'WiproLights'
if ($PurgeSettings) {
    if (Test-Path $settingsDir) {
        Remove-Item -Recurse -Force $settingsDir
        Write-Host '  removed settings and logs'
    }
} elseif (Test-Path $settingsDir) {
    Write-Host "  kept settings in $settingsDir (use -PurgeSettings to remove)"
}

# The folder holds this very script, so deletion is handed to a detached
# process that waits for PowerShell to let go of it first.
if (Test-Path $InstallDir) {
    Write-Host '  removing the program folder'
    $cmd = "Start-Sleep -Seconds 2; Remove-Item -Recurse -Force '$InstallDir'"
    Start-Process powershell -ArgumentList '-NoProfile', '-WindowStyle', 'Hidden',
        '-Command', $cmd -WindowStyle Hidden
}

Write-Host ''
Write-Host "$DisplayName removed." -ForegroundColor Green
if (-not $Quiet) {
    Write-Host 'Press any key to close.'
    $null = $Host.UI.RawUI.ReadKey('NoEcho,IncludeKeyDown')
}
