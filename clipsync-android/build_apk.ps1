<#
.SYNOPSIS
    Compiles ClipSync Android APK and exports it to clipsync-android\output\ClipSync.apk.
#>
$ErrorActionPreference = "Stop"
$AndroidDir = $PSScriptRoot

if (-not $env:JAVA_HOME) {
    $jbr = "C:\Program Files\Android\Android Studio\jbr"
    if (Test-Path $jbr) { $env:JAVA_HOME = $jbr }
}
if (-not $env:ANDROID_HOME) {
    $sdk = "$env:LOCALAPPDATA\Android\Sdk"
    if (Test-Path $sdk) { $env:ANDROID_HOME = $sdk }
}

Push-Location $AndroidDir
try {
    & ".\gradlew.bat" assembleDebug --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Error compilando el APK de Android." }
    New-Item -ItemType Directory -Force -Path "output" | Out-Null
    Copy-Item "app\build\outputs\apk\debug\app-debug.apk" "output\ClipSync.apk" -Force
    Write-Host "APK listo en: $AndroidDir\output\ClipSync.apk" -ForegroundColor Green
} finally {
    Pop-Location
}
