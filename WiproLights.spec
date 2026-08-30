# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller build definition for the Wipro Lights desktop app.

Built as a one-folder app rather than one-file. A one-file build unpacks
itself to a temporary directory on every launch, which adds seconds to a
program that is meant to start silently at login.
"""

from PyInstaller.utils.hooks import collect_submodules

hidden = [
    # pystray and PIL pick their backends at runtime, so static analysis
    # cannot see them.
    "pystray._win32",
    "PIL._tkinter_finder",
]
# dxcam talks to DXGI through comtypes, which builds COM wrappers on the fly;
# without the whole package present the fast capture path silently disappears
# and the app falls back to the much slower GDI one.
hidden += collect_submodules("comtypes")
hidden += collect_submodules("dxcam")

a = Analysis(
    ["run_app.py"],
    pathex=[],
    binaries=[],
    datas=[("assets/wipro-lights.ico", "assets"), ("assets/wipro-lights.png", "assets")],
    hiddenimports=hidden,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    # Nothing here needs a plotting stack or a test runner; excluding them
    # keeps the install a good deal smaller.
    excludes=[
        "matplotlib", "scipy", "pandas", "pytest", "IPython",
        "notebook", "sphinx", "setuptools", "pip",
    ],
    noarchive=False,
    optimize=0,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="WiproLights",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    # No console: this is a tray app, and a console window flashing up at every
    # login would be unacceptable. Diagnostics go to the log file instead.
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon="assets/wipro-lights.ico",
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name="WiproLights",
)
