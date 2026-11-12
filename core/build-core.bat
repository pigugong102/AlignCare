@echo off
chcp 65001 > nul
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
"%PYTHON_EXE%" -m pip install --upgrade pyinstaller requests "mediapipe==0.10.14" opencv-python numpy flask matplotlib
if errorlevel 1 (
    echo [ERROR] Failed to install/verify Python packages.
    pause
    exit /b 1
)

echo [2/3] Building scv-core.exe with PyInstaller (optimized exclusions)...
"%PYTHON_EXE%" -m PyInstaller --noconfirm --clean --onedir --windowed --name "scv-core" --paths "." --hidden-import src.config --hidden-import src.tracker --hidden-import src.analyzer --hidden-import src.renderer --hidden-import src.sender --hidden-import src.streamer --hidden-import src.buffer --hidden-import src.scorer --hidden-import src.filters --hidden-import requests --exclude-module jax --exclude-module jaxlib --exclude-module scipy --exclude-module sounddevice --exclude-module tkinter --exclude-module tcl --exclude-module tk --exclude-module IPython --exclude-module pytest --exclude-module torch --exclude-module tensorflow --exclude-module pandas --exclude-module sympy --collect-all mediapipe --collect-all cv2 --collect-all flask main.py
if errorlevel 1 (
    echo [ERROR] PyInstaller build failed.
    pause
    exit /b 1
)

:: Conda 가상환경에서 누락되는 C-Runtime DLL(ffi.dll 등 _ctypes 필수 파일) 자동 동기화
"%PYTHON_EXE%" -c "import sys, shutil, os, glob; lib_bin = os.path.join(sys.base_prefix, 'Library', 'bin'); [shutil.copy(f, target) for target in ['dist/scv-core/_internal', 'dist/scv-core'] if os.path.isdir(target) for f in glob.glob(os.path.join(lib_bin, '*.dll')) if os.path.isdir(lib_bin)]"

echo [3/3] Build complete!
echo Output folder: dist\scv-core\
echo Executable: dist\scv-core\scv-core.exe
echo ========================================================
pause

