import glob
import os
import sys

CORE_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(CORE_DIR)
SPEC_PATH = os.path.join(CORE_DIR, "AlignCare_onefile.spec")
OUT_EXE = os.path.join(CORE_DIR, "dist", "AlignCare.exe")

SPEC_TEMPLATE = r"""# -*- mode: python ; coding: utf-8 -*-
import glob
import os
import sys
from PyInstaller.utils.hooks import collect_all

datas = [(r'__ICON_PATH__', '.')]
binaries = []
hiddenimports = ['src.face_posture', 'src.filter', 'src.tray_toast', 'tkinter', 'tkinter.ttk']

for pkg in ('mediapipe', 'cv2'):
    tmp_d, tmp_b, tmp_h = collect_all(pkg)
    datas += tmp_d
    binaries += tmp_b
    hiddenimports += tmp_h

a = Analysis(
    [r'__ENTRY_PATH__'],
    pathex=[r'__CORE_DIR__'],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[
        'PIL', 'Pillow', 'sqlite3', 'onnxruntime', 'flask', 'werkzeug',
        'requests', 'urllib3', 'matplotlib', 'jax', 'jaxlib', 'scipy',
        'sounddevice', 'IPython', 'pytest', 'torch', 'tensorflow', 'pandas', 'sympy',
    ],
    noarchive=False,
    optimize=0,
)

UNUSED_MP_PREFIXES = (
    'mediapipe/modules/hand_landmark/',
    'mediapipe/modules/palm_detection/',
    'mediapipe/modules/pose_landmark/',
    'mediapipe/modules/pose_detection/',
    'mediapipe/modules/holistic_landmark/',
    'mediapipe/modules/objectron/',
    'mediapipe/modules/selfie_segmentation/',
    'mediapipe/modules/iris_landmark/',
)

def _keep_toc_entry(dest_name: str, src_path: str) -> bool:
    norm = dest_name.replace('\\', '/').lower()
    if 'opencv_videoio_ffmpeg' in norm:
        return False
    if 'face_landmark_with_attention.tflite' in norm:
        return False
    for prefix in UNUSED_MP_PREFIXES:
        if prefix in norm:
            return False
    return True

a.binaries = [entry for entry in a.binaries if _keep_toc_entry(entry[0], entry[1])]
a.datas = [entry for entry in a.datas if _keep_toc_entry(entry[0], entry[1])]

# Sync ffi / C-Runtime DLLs cleanly into onefile archive without duplicating existing entries
existing_bins = {entry[0].replace('\\', '/').lower() for entry in a.binaries}
extra_patterns = ('*ffi*.dll', 'vcruntime*.dll', 'msvcp*.dll', 'concrt*.dll')
ffi_source = None

for src_dir in (
    os.path.join(sys.base_prefix, 'Library', 'bin'),
    os.path.join(sys.base_prefix, 'DLLs'),
):
    if not os.path.isdir(src_dir):
        continue
    for pat in extra_patterns:
        for dll_path in glob.glob(os.path.join(src_dir, pat)):
            base_lower = os.path.basename(dll_path).lower()
            if 'ffi' in base_lower and ffi_source is None:
                ffi_source = dll_path
            if base_lower not in existing_bins:
                a.binaries.append((os.path.basename(dll_path), dll_path, 'BINARY'))
                existing_bins.add(base_lower)

if ffi_source is None:
    for entry in a.binaries:
        bname = os.path.basename(entry[0]).lower()
        if bname in ('ffi-8.dll', 'libffi-8.dll', 'ffi.dll', 'ffi-7.dll', 'libffi-7.dll') and os.path.isfile(entry[1]):
            ffi_source = entry[1]
            break

if ffi_source and os.path.isfile(ffi_source):
    for alias in ('ffi.dll', 'ffi-8.dll', 'ffi-7.dll', 'libffi-8.dll', 'libffi-7.dll'):
        if alias not in existing_bins:
            a.binaries.append((alias, ffi_source, 'BINARY'))
            existing_bins.add(alias)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='AlignCare',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=True,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=[r'__ICON_PATH__'],
)
"""


def main() -> int:
    import PyInstaller.__main__

    entry_path = os.path.join(CORE_DIR, "personal_app.py")
    icon_path = os.path.join(REPO_ROOT, "icon.ico")
    spec_text = (
        SPEC_TEMPLATE
        .replace("__ICON_PATH__", icon_path)
        .replace("__ENTRY_PATH__", entry_path)
        .replace("__CORE_DIR__", CORE_DIR)
    )
    with open(SPEC_PATH, "w", encoding="utf-8") as f:
        f.write(spec_text)

    old_cwd = os.getcwd()
    try:
        os.chdir(CORE_DIR)
        PyInstaller.__main__.run([
            "--noconfirm",
            "--clean",
            "--log-level",
            "ERROR",
            "--distpath",
            os.path.join(CORE_DIR, "dist"),
            "--workpath",
            os.path.join(CORE_DIR, "build"),
            SPEC_PATH,
        ])
    finally:
        os.chdir(old_cwd)
        if os.path.isfile(SPEC_PATH):
            try:
                os.remove(SPEC_PATH)
            except OSError:
                pass

    if not os.path.isfile(OUT_EXE):
        print(f"[ERROR] Single-file exe missing: {OUT_EXE}", file=sys.stderr)
        return 1

    size_mb = os.path.getsize(OUT_EXE) / (1024 * 1024)
    print(f"[AlignCare Personal] Built single exe: {OUT_EXE} ({size_mb:.1f} MB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
