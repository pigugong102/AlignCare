@echo off
chcp 65001 > nul
cd /d "%~dp0"
echo ========================================================
echo [SCV-CORE] Windows Standalone Executable (scv-core.exe) Build
echo ========================================================

set "PYTHON_EXE=python"
if exist "..\.venv\Scripts\python.exe" (
    set "PYTHON_EXE=..\.venv\Scripts\python.exe"
) else if exist ".venv\Scripts\python.exe" (
    set "PYTHON_EXE=.venv\Scripts\python.exe"
) else if exist "C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe" (
    set "PYTHON_EXE=C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe"
)

echo [1/3] Using Python environment: %PYTHON_EXE%
"%PYTHON_EXE%" -m pip install -q --upgrade pyinstaller requests "mediapipe==0.10.14" opencv-python numpy flask onnxruntime
if errorlevel 1 (
    echo [ERROR] Failed to install/verify Python packages.
    if not "%~1"=="--no-pause" pause
    exit /b 1
)

echo [2/3] Building scv-core.exe with PyInstaller (optimized exclusions)...
"%PYTHON_EXE%" -m PyInstaller --noconfirm --clean --onedir --windowed --disable-windowed-traceback --log-level ERROR --name "scv-core" --paths "." --add-data "models;models" --hidden-import src.config --hidden-import src.tracker --hidden-import src.analyzer --hidden-import src.renderer --hidden-import src.sender --hidden-import src.streamer --hidden-import src.buffer --hidden-import src.scorer --hidden-import src.filter --hidden-import src.posture_cross_verifier --hidden-import src.sensor_interface --hidden-import requests --hidden-import onnxruntime --exclude-module matplotlib --exclude-module jax --exclude-module jaxlib --exclude-module scipy --exclude-module sounddevice --exclude-module tkinter --exclude-module tcl --exclude-module tk --exclude-module IPython --exclude-module pytest --exclude-module torch --exclude-module tensorflow --exclude-module pandas --exclude-module sympy --collect-all mediapipe --collect-all cv2 --collect-all flask --collect-all onnxruntime main.py
if errorlevel 1 (
    echo [ERROR] PyInstaller build failed.
    if not "%~1"=="--no-pause" pause
    exit /b 1
)

:: Conda 및 일반 Python 가상환경에서 다른 PC 배포 시 누락될 수 있는 C-Runtime/ffi DLL을 루트와 _internal 양쪽에 동기화
"%PYTHON_EXE%" -c "import sys, shutil, os, glob; lib_bin = os.path.join(sys.base_prefix, 'Library', 'bin'); dlls_dir = os.path.join(sys.base_prefix, 'DLLs'); internal = 'dist/scv-core/_internal'; root = 'dist/scv-core'; [shutil.copy2(f, target) for src_d in (lib_bin, dlls_dir) if os.path.isdir(src_d) for f in glob.glob(os.path.join(src_d, '*.dll')) for target in (internal, root) if os.path.isdir(target)]; [shutil.copy2(f, root) for f in glob.glob(os.path.join(internal, '*.dll')) if os.path.isdir(internal)]; ffi_src = next((os.path.join(internal, n) for n in ('ffi-8.dll', 'libffi-8.dll', 'ffi.dll', 'ffi-7.dll', 'libffi-7.dll') if os.path.isfile(os.path.join(internal, n))), None); [shutil.copy2(ffi_src, os.path.join(d, name)) for d in (internal, root) if ffi_src and os.path.isdir(d) for name in ('ffi.dll', 'ffi-8.dll', 'ffi-7.dll', 'libffi-8.dll', 'libffi-7.dll') if os.path.abspath(ffi_src) != os.path.abspath(os.path.join(d, name))]"

echo [3/3] Build complete!
echo Output folder: dist\scv-core\
echo Executable: dist\scv-core\scv-core.exe
echo ========================================================
if not "%~1"=="--no-pause" pause

