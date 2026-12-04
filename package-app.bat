@echo off
chcp 65001 > nul
echo ===================================================
echo [AlignCare Personal] Standalone Ultra-Light Packaging
echo ===================================================

echo [1/5] Terminating running AlignCare processes...
taskkill /f /im AlignCare.exe > nul 2>&1
taskkill /f /im scv-core.exe > nul 2>&1
ping 127.0.0.1 -n 2 > nul

echo [2/5] Checking Python runtime and PyInstaller...
set "PYTHON_EXE=python"
if exist ".venv\Scripts\python.exe" (
    set "PYTHON_EXE=.venv\Scripts\python.exe"
) else if exist "C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe" (
    set "PYTHON_EXE=C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe"
)

echo [3/5] Building standalone AlignCare.exe (pure Python, no JVM/DB/WebView)...
pushd core
"..\%PYTHON_EXE%" -m PyInstaller --noconfirm --clean --onedir --windowed --disable-windowed-traceback --log-level ERROR --name "AlignCare" --icon "..\icon.ico" --paths "." --add-data "..\icon.ico;." --hidden-import src.face_posture --hidden-import src.filter --hidden-import src.tray_toast --hidden-import tkinter --hidden-import tkinter.ttk --exclude-module PIL --exclude-module Pillow --exclude-module sqlite3 --exclude-module onnxruntime --exclude-module flask --exclude-module werkzeug --exclude-module requests --exclude-module urllib3 --exclude-module matplotlib --exclude-module jax --exclude-module jaxlib --exclude-module scipy --exclude-module sounddevice --exclude-module IPython --exclude-module pytest --exclude-module torch --exclude-module tensorflow --exclude-module pandas --exclude-module sympy --collect-all mediapipe --collect-all cv2 personal_app.py
if errorlevel 1 (
    echo [ERROR] PyInstaller build failed.
    popd
    if not "%1"=="--no-pause" pause
    exit /b 1
)
popd

echo [4/5] Pruning unused MediaPipe/FFmpeg files and syncing ffi/C-Runtime DLLs...
"%PYTHON_EXE%" -c "import shutil, os, glob; mod_dir = 'core/dist/AlignCare/_internal/mediapipe/modules'; unused = ('hand_landmark', 'palm_detection', 'pose_landmark', 'pose_detection', 'holistic_landmark', 'objectron', 'selfie_segmentation', 'iris_landmark'); [shutil.rmtree(os.path.join(mod_dir, d), ignore_errors=True) for d in unused if os.path.isdir(os.path.join(mod_dir, d))]; attn = os.path.join(mod_dir, 'face_landmark', 'face_landmark_with_attention.tflite'); (os.path.isfile(attn) and os.remove(attn)); [os.remove(f) for f in glob.glob('core/dist/AlignCare/_internal/cv2/opencv_videoio_ffmpeg*.dll') if os.path.isfile(f)]"
"%PYTHON_EXE%" -c "import sys, shutil, os, glob; lib_bin = os.path.join(sys.base_prefix, 'Library', 'bin'); dlls_dir = os.path.join(sys.base_prefix, 'DLLs'); internal = 'core/dist/AlignCare/_internal'; root = 'core/dist/AlignCare'; patterns = ('*ffi*.dll', 'vcruntime*.dll', 'msvcp*.dll', 'concrt*.dll'); [shutil.copy2(f, target) for src_d in (lib_bin, dlls_dir) if os.path.isdir(src_d) for pat in patterns for f in glob.glob(os.path.join(src_d, pat)) for target in (internal, root) if os.path.isdir(target)]; ffi_src = next((os.path.join(internal, n) for n in ('ffi-8.dll', 'libffi-8.dll', 'ffi.dll', 'ffi-7.dll', 'libffi-7.dll') if os.path.isfile(os.path.join(internal, n))), None); [shutil.copy2(ffi_src, os.path.join(d, name)) for d in (internal, root) if ffi_src and os.path.isdir(d) for name in ('ffi.dll', 'ffi-8.dll', 'ffi-7.dll', 'libffi-8.dll', 'libffi-7.dll') if os.path.abspath(ffi_src) != os.path.abspath(os.path.join(d, name))]"

echo [5/5] Publishing release\AlignCare\AlignCare.exe...
if exist "release\AlignCare" (
    rmdir /s /q "release\AlignCare" > nul 2>&1
    ping 127.0.0.1 -n 2 > nul
)
if not exist "release\AlignCare" mkdir "release\AlignCare"
xcopy /e /i /y "core\dist\AlignCare" "release\AlignCare\" > nul
if errorlevel 1 (
    echo [ERROR] Failed to copy dist files to release\AlignCare.
    if not "%1"=="--no-pause" pause
    exit /b 1
)
if exist "icon.ico" copy /y "icon.ico" "release\AlignCare\icon.ico" > nul

echo Refreshing Windows Explorer icon cache...
ie4uinit.exe -show > nul 2>&1

echo ===================================================
echo [SUCCESS] AlignCare Personal 패키징 완료!
echo 실행 파일 위치: release\AlignCare\AlignCare.exe
echo ===================================================
if not "%1"=="--no-pause" pause
exit /b 0
