# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller specification for ClipSync Windows (--onedir, --noconsole)."""

from pathlib import Path
from PyInstaller.utils.hooks import collect_data_files, collect_submodules

ROOT = Path(SPECPATH).resolve().parent

ctk_datas = collect_data_files("customtkinter")
uvicorn_hidden = collect_submodules("uvicorn.logging") + collect_submodules("uvicorn.loops") + collect_submodules("uvicorn.protocols")

a = Analysis(
    [str(ROOT / "run.py")],
    pathex=[str(ROOT)],
    binaries=[],
    datas=[
        (str(ROOT / "assets"), "assets"),
        *ctk_datas,
    ],
    hiddenimports=[
        *uvicorn_hidden,
        "uvicorn.lifespan.on",
        "websockets.legacy",
        "websockets.legacy.server",
        "pystray._win32",
        "win32timezone",
    ],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["matplotlib", "numpy", "scipy", "pandas"],
    noarchive=False,
)

pyz = PYZ(a.pure, a.zipped_data)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="ClipSync",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    console=False,
    disable_windowed_traceback=False,
    icon=str(ROOT / "assets" / "clipsync.ico"),
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=True,
    upx_exclude=[],
    name="ClipSync",
)
