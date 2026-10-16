@echo off
chcp 65001 > nul
echo ========================================================
echo [SCV-CORE] Windows Standalone Executable (scv-core.exe) Build
echo ========================================================

echo [1/3] Checking PyInstaller...
python -m pip install --upgrade pyinstaller requests mediapipe opencv-python numpy flask
if errorlevel 1 (
    echo [ERROR] Failed to install/verify Python packages.
    pause
    exit /b 1
)

echo [2/3] Building scv-core.exe with PyInstaller...
python -m PyInstaller --noconfirm --onedir --windowed --name "scv-core" --collect-all mediapipe --collect-all cv2 --collect-all flask main.py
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
