<#
.SYNOPSIS
    Install Wipro Lights for the current user.

.DESCRIPTION
    Installs to %LOCALAPPDATA%\Programs so no administrator rights are needed
    and nothing is written outside the user profile. Creates a Start Menu
    shortcut, registers an entry in Add/Remove Programs, and optionally starts
    the app at login.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\install.ps1
#>

[CmdletBinding()]
param(
    [string] $InstallDir = "$env:LOCALAPPDATA\Programs\WiproLights",
    [switch] $NoStartup,
    [switch] $DesktopShortcut,
    [switch] $NoLaunch
)

$ErrorActionPreference = 'Stop'
$AppName = 'WiproLights'
$DisplayName = 'Wipro Lights'
$Version = '1.0.0'

$root = Split-Path -Parent $PSScriptRoot
$source = Join-Path $root 'dist\WiproLights'

if (-not (Test-Path (Join-Path $source 'WiproLights.exe'))) {
    Write-Error "No build found at $source. Run tools\build.ps1 first."
}

Write-Host "Installing $DisplayName to $InstallDir" -ForegroundColor Cyan

# A running copy holds its own files open, so stop it before replacing them.
Get-Process -Name $AppName -ErrorAction SilentlyContinue | ForEach-Object {
    Write-Host "  stopping the running copy (pid $($_.Id))"
    $_ | Stop-Process -Force
    Start-Sleep -Milliseconds 700
}

if (Test-Path $InstallDir) {
    Write-Host '  removing the previous version'
    Remove-Item -Recurse -Force $InstallDir
}
New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null

Write-Host '  copying files'
Copy-Item -Recurse -Force (Join-Path $source '*') $InstallDir

# The uninstaller lives alongside the app and locates itself via $PSScriptRoot.
Copy-Item -Force (Join-Path $PSScriptRoot 'uninstall.ps1') $InstallDir

$exe = Join-Path $InstallDir 'WiproLights.exe'
$icon = Join-Path $InstallDir '_internal\assets\wipro-lights.ico'

function New-Shortcut([string] $Path, [string] $Target, [string] $IconPath, [string] $Arguments = '') {
    $shell = New-Object -ComObject WScript.Shell
    $link = $shell.CreateShortcut($Path)
    $link.TargetPath = $Target
    $link.Arguments = $Arguments
    $link.WorkingDirectory = Split-Path -Parent $Target
    $link.Description = 'Sync a Wipro smart bulb to your screen'
    if (Test-Path $IconPath) { $link.IconLocation = $IconPath }
    $link.Save()
}

$startMenu = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs'
New-Shortcut (Join-Path $startMenu "$DisplayName.lnk") $exe $icon
New-Shortcut (Join-Path $startMenu "$DisplayName Settings.lnk") $exe $icon '--settings'
Write-Host '  added Start Menu shortcuts'

if ($DesktopShortcut) {
    New-Shortcut (Join-Path ([Environment]::GetFolderPath('Desktop')) "$DisplayName.lnk") $exe $icon
    Write-Host '  added a desktop shortcut'
}

# Registering here is what makes the app appear in Settings > Apps, so it can
# be removed the same way as anything else rather than by deleting a folder.
$uninstallKey = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\$AppName"
New-Item -Path $uninstallKey -Force | Out-Null
$sizeKb = [int]((Get-ChildItem -Recurse $InstallDir | Measure-Object -Property Length -Sum).Sum / 1KB)
$props = @{
    DisplayName     = $DisplayName
    DisplayVersion  = $Version
    Publisher       = 'Wipro Lights'
    InstallLocation = $InstallDir
    DisplayIcon     = $icon
    UninstallString = "powershell -ExecutionPolicy Bypass -NoProfile -File `"$InstallDir\uninstall.ps1`""
    NoModify        = 1
    NoRepair        = 1
    EstimatedSize   = $sizeKb
}
foreach ($name in $props.Keys) {
    New-ItemProperty -Path $uninstallKey -Name $name -Value $props[$name] -Force | Out-Null
}
Write-Host '  registered in Add/Remove Programs'

if (-not $NoStartup) {
    $runKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
    New-ItemProperty -Path $runKey -Name $AppName -Value "`"$exe`"" -PropertyType String -Force | Out-Null
    Write-Host '  set to start when you sign in'
}

Write-Host ''
Write-Host "$DisplayName installed." -ForegroundColor Green
Write-Host "  Location : $InstallDir"
Write-Host "  Logs     : $env:APPDATA\WiproLights\wipro-lights.log"
Write-Host "  Settings : Start Menu > $DisplayName Settings"

if (-not $NoLaunch) {
    Write-Host ''
    Write-Host 'Starting it now - look for the colour wheel in your system tray.'
    Start-Process -FilePath $exe
}
