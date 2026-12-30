param(
    [string]$Device = "192.168.10.172:39805",
    [string]$Apk = (Join-Path $PSScriptRoot "..\app\build\outputs\apk\release\app-release.apk"),
    [string]$BackupDir = (Join-Path $env:TEMP "tv-ware-backup"),
    [string]$Adb = ""
)

$ErrorActionPreference = "Stop"
$package = "com.rslnmzhn.tvware.lrclib"

if (-not $Adb) {
    $candidates = @(
        (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"),
        "adb"
    )
    foreach ($candidate in $candidates) {
        if ($candidate -eq "adb" -or (Test-Path $candidate)) {
            $Adb = $candidate
            break
        }
    }
}
if (-not $Adb) { throw "adb not found; pass -Adb <path>" }

$apkPath = (Resolve-Path $Apk).Path
if (-not (Test-Path $apkPath)) { throw "APK not found: $apkPath" }

& $Adb connect $Device | Out-Host
$state = (& $Adb -s $Device get-state 2>$null | Select-Object -First 1)
if ($state -ne "device") { throw "Device $Device is not available (state=$state)" }

New-Item -ItemType Directory -Force -Path $BackupDir | Out-Null
$pathLine = (& $Adb -s $Device shell "pm path $package" 2>$null | Select-Object -First 1)
if ($pathLine -match '^package:(.+)$') {
    $remotePath = $Matches[1].Trim()
    $version = (& $Adb -s $Device shell "dumpsys package $package" | Select-String "versionName=" | Select-Object -First 1).ToString().Trim()
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $backupFile = Join-Path $BackupDir "tvware-lrclib-$stamp.apk"
    & $Adb -s $Device pull $remotePath $backupFile | Out-Host
    if (-not (Test-Path $backupFile)) { throw "Backup failed" }
    Write-Host "Backup saved: $backupFile ($version)"
}

# Only in-place update: keeps data, HOME, granted permissions and settings untouched.
& $Adb -s $Device install -r $apkPath
if ($LASTEXITCODE -ne 0) { throw "adb install -r failed" }

& $Adb -s $Device shell "dumpsys package $package" | Select-String "versionName=|versionCode=" | Select-Object -First 2
Write-Host "Installed. Server port check from this PC: Test-NetConnection <TV-IP> -Port 8767"
