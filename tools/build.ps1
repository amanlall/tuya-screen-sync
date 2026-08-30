<#
.SYNOPSIS
    Build the Wipro Lights executable with PyInstaller.
#>

[CmdletBinding()]
param([switch] $Clean)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$python = Join-Path $root '.venv\Scripts\python.exe'
if (-not (Test-Path $python)) { Write-Error "No virtualenv at $python" }

if ($Clean) {
    foreach ($dir in @('build', 'dist')) {
        if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    }
}

Write-Host 'Regenerating the icon' -ForegroundColor Cyan
& $python (Join-Path $root 'tools\make_icon.py')

Write-Host 'Building with PyInstaller' -ForegroundColor Cyan
& $python -m PyInstaller WiproLights.spec --noconfirm --log-level WARN

$exe = Join-Path $root 'dist\WiproLights\WiproLights.exe'
if (-not (Test-Path $exe)) { Write-Error 'Build produced no executable.' }

Write-Host 'Running the self-test against the build' -ForegroundColor Cyan
& $exe --selftest
if ($LASTEXITCODE -ne 0) { Write-Error 'Self-test failed - see the log.' }

$size = [int]((Get-ChildItem -Recurse (Split-Path $exe) | Measure-Object -Property Length -Sum).Sum / 1MB)
Write-Host ''
Write-Host "Build ready: $exe ($size MB)" -ForegroundColor Green
Write-Host 'Install it with: powershell -ExecutionPolicy Bypass -File tools\install.ps1'
