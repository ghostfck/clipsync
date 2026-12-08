<#
.SYNOPSIS
    Builds ClipSync Windows (--onedir --noconsole) with PyInstaller, compiles ClipSyncSetup.exe with Inno Setup,
    and removes intermediate portable build folders (build/ and dist/) so everything stays consolidated in the installer.
#>
param(
    [switch]$SkipVenv,
    [switch]$KeepPortable
)

$ErrorActionPreference = "Stop"
$WinDir = Split-Path -Parent $PSScriptRoot
$RootDir = Split-Path -Parent $WinDir

Write-Host "==> 1/4 Regenerando iconos desde assets/clipsync_logo.svg..." -ForegroundColor Cyan
python "$RootDir\assets\generate_assets.py"
if ($LASTEXITCODE -ne 0) { throw "Error generando los iconos." }

$PythonExe = "python"
if (-not $SkipVenv) {
    $VenvDir = Join-Path $WinDir ".venv"
    if (-not (Test-Path $VenvDir)) {
        Write-Host "==> 2/4 Creando entorno virtual en $VenvDir..." -ForegroundColor Cyan
        python -m venv $VenvDir
    }
    $PythonExe = Join-Path $VenvDir "Scripts\python.exe"
    Write-Host "==> Instalando dependencias..." -ForegroundColor Cyan
    & $PythonExe -m pip install --upgrade pip
    & $PythonExe -m pip install -r (Join-Path $WinDir "requirements.txt")
}

Write-Host "==> 3/4 Empaquetando ClipSync.exe con PyInstaller (--onedir --noconsole)..." -ForegroundColor Cyan
Push-Location $WinDir
try {
    & $PythonExe -m PyInstaller --noconfirm --clean (Join-Path $PSScriptRoot "clipsync.spec")
    if ($LASTEXITCODE -ne 0) { throw "PyInstaller fallo durante la compilacion." }
} finally {
    Pop-Location
}

$DistExe = Join-Path $WinDir "dist\ClipSync\ClipSync.exe"
Write-Host "Compilacion temporal lista: $DistExe" -ForegroundColor Green

Write-Host "==> 4/4 Compilando ClipSyncSetup.exe con Inno Setup..." -ForegroundColor Cyan
$IsccCandidates = @(
    "C:\Program Files (x86)\Inno Setup 6\ISCC.exe",
    "C:\Program Files\Inno Setup 6\ISCC.exe",
    "$env:USERPROFILE\scoop\apps\inno-setup\current\ISCC.exe"
)
$Iscc = $IsccCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $Iscc) {
    $IsccCmd = Get-Command iscc -ErrorAction SilentlyContinue
    if ($IsccCmd) { $Iscc = $IsccCmd.Source }
}
if (-not $Iscc) {
    throw "No se encontro Inno Setup (ISCC.exe). Instalalo (ej. 'scoop install extras/inno-setup') y vuelve a ejecutar."
}
& $Iscc (Join-Path $PSScriptRoot "ClipSync.iss")
if ($LASTEXITCODE -ne 0) { throw "Inno Setup fallo al generar ClipSyncSetup.exe." }

if (-not $KeepPortable) {
    Write-Host "==> Limpiando carpetas temporales build/ y dist/..." -ForegroundColor Cyan
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue (Join-Path $WinDir "build")
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue (Join-Path $WinDir "dist")
}

Write-Host "Instalador actualizado en: $WinDir\installer\Output\ClipSyncSetup.exe" -ForegroundColor Green
