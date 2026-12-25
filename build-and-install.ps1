# Build and install BongDa TV onto TCL Android TV / Google TV over Wi-Fi.
param(
    [string]$TvHost = $(if ($env:TV_HOST) { $env:TV_HOST } else { '192.168.1.12' }),
    [switch]$BuildOnly
)

$ErrorActionPreference = 'Stop'
$OutputEncoding = New-Object System.Text.UTF8Encoding $false
Set-Location $PSScriptRoot

if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME\bin\java.exe")) {
    $fallbackJdk = 'D:\Projects_Backup\android-tv\jdk-17'
    if (Test-Path "$fallbackJdk\bin\java.exe") {
        $env:JAVA_HOME = $fallbackJdk
    } else {
        throw 'JAVA_HOME not found. Point JAVA_HOME to D:\Projects_Backup\android-tv\jdk-17.'
    }
}

$fallbackSdk = 'D:\Projects_Backup\android-tv\android-sdk'
$sdk = if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) { $env:ANDROID_HOME } elseif (Test-Path $fallbackSdk) { $fallbackSdk } else { "$env:LOCALAPPDATA\Android\Sdk" }
if (-not (Test-Path $sdk)) {
    throw "Android SDK not found at $sdk"
}
if (-not (Test-Path 'local.properties')) {
    "sdk.dir=$($sdk -replace '\\', '\\')" | Out-File -Encoding ascii 'local.properties'
}

Write-Host 'Running unit tests...'
.\gradlew.bat testDebugUnitTest --console=plain
if ($LASTEXITCODE -ne 0) { throw 'Unit tests failed.' }

Write-Host 'Running lintDebug...'
.\gradlew.bat lintDebug --console=plain
if ($LASTEXITCODE -ne 0) { throw 'Lint failed.' }

Write-Host 'Building release APK...'
.\gradlew.bat assembleRelease --console=plain
if ($LASTEXITCODE -ne 0) { throw 'Release build failed.' }

$apk = Join-Path $PSScriptRoot 'app\build\outputs\apk\release\app-release.apk'
if (-not (Test-Path $apk)) { throw "APK not found: $apk" }
$sizeKb = [Math]::Round((Get-Item $apk).Length / 1KB, 1)
Write-Host "Built APK: $apk ($sizeKb KB)"

if ($BuildOnly) {
    exit 0
}

$adb = (Get-Command adb -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Source)
if (-not $adb -and (Test-Path "$sdk\platform-tools\adb.exe")) {
    $adb = "$sdk\platform-tools\adb.exe"
}
if (-not $adb) { throw 'adb not found.' }

Write-Host "Connecting ADB to ${TvHost}:5555..."
& $adb connect "${TvHost}:5555"
& $adb -s "${TvHost}:5555" install -r $apk
if ($LASTEXITCODE -ne 0) { throw 'adb install failed.' }
& $adb -s "${TvHost}:5555" shell am start -W -n com.bongda.tv/.ui.MainActivity
Write-Host 'BongDa TV installed and launched!'
