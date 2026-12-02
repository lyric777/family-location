
$ErrorActionPreference = "Stop"
Set-Location "C:\H\family-location"

function Run($command, $arguments) {
    & $command @arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$command failed with exit code $LASTEXITCODE"
    }
}

Write-Host "`n[1/5] Checking network..." -ForegroundColor Cyan

$ip = Get-NetIPAddress -AddressFamily IPv4 |
    Where-Object {
        $_.InterfaceAlias -eq "WLAN" -and
        $_.IPAddress -like "192.168.*"
    } |
    Select-Object -First 1 -ExpandProperty IPAddress

if (-not $ip) {
    throw "WLAN IP not found. Check your Wi-Fi connection."
}

$relayUrl = "http://${ip}:8787"
Set-Content ".env" "EXPO_PUBLIC_RELAY_URL=$relayUrl" -Encoding ascii

Write-Host "Relay URL: $relayUrl" -ForegroundColor Green

Write-Host "`n[2/5] Updating project..." -ForegroundColor Cyan
Run git @("pull", "--ff-only", "origin", "main")

Write-Host "`n[3/5] Checking Expo config..." -ForegroundColor Cyan
$configJson = & npx expo config --type public --json
if ($LASTEXITCODE -ne 0) {
    throw "Expo config failed"
}

$config = $configJson | ConvertFrom-Json
if ($config.extra.relayUrl -ne $relayUrl) {
    throw "Relay URL mismatch in Expo config"
}

Write-Host "Expo config OK" -ForegroundColor Green

Write-Host "`n[4/5] Building Release APK..." -ForegroundColor Cyan
Set-Location "android"
Run ".\gradlew.bat" @(":app:assembleRelease")

$apk = Join-Path (Get-Location) "app\build\outputs\apk\release\app-release.apk"

if (-not (Test-Path $apk)) {
    throw "APK not found"
}

Write-Host "`n[5/5] Installing APK..." -ForegroundColor Cyan

$devices = @(
    & adb devices |
    Select-String "^\S+\s+device$" |
    ForEach-Object { ($_ -split "\s+")[0] }
)

if ($devices.Count -eq 0) {
    Write-Warning "No devices connected. APK was built successfully."
} else {
    foreach ($device in $devices) {
        Write-Host "Installing on $device..."
        Run adb @("-s", $device, "install", "-r", $apk)
    }
}

Write-Host "`nDone! APK: $apk" -ForegroundColor Green
Write-Host "Relay URL: $relayUrl"