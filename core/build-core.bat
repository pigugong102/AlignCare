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
"%PYTHON_EXE%" -m pip install --upgrade pyinstaller requests "mediapipe==0.10.14" opencv-python numpy flask
if errorlevel 1 (
    echo [ERROR] Failed to install/verify Python packages.
    pause
    exit /b 1
)

echo [2/3] Building scv-core.exe with PyInstaller...
"%PYTHON_EXE%" -m PyInstaller --noconfirm --onedir --windowed --name "scv-core" --collect-all mediapipe --collect-all cv2 --collect-all flask main.py
if errorlevel 1 (
    echo [ERROR] PyInstaller build failed.
    pause
    exit /b 1
)

echo [3/3] Build complete!
echo Output folder: dist\scv-core\
echo Executable: dist\scv-core\scv-core.exe
echo ========================================================
pause
