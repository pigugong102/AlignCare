@echo off
chcp 65001 > nul
echo ===================================================
echo [AlignCare Personal] Single-File (.exe Only) Packaging
echo ===================================================

echo [1/4] Terminating running AlignCare processes...
taskkill /f /im AlignCare.exe > nul 2>&1
taskkill /f /im scv-core.exe > nul 2>&1
ping 127.0.0.1 -n 2 > nul

echo [2/4] Detecting Python runtime...
set "PYTHON_EXE=python"
if exist ".venv\Scripts\python.exe" (
    set "PYTHON_EXE=.venv\Scripts\python.exe"
) else if exist "C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe" (
    set "PYTHON_EXE=C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe"
)

echo [3/4] Building single-file AlignCare.exe (all DLLs and models bundled inside)...
"%PYTHON_EXE%" core\build_personal_onefile.py
if errorlevel 1 (
    echo [ERROR] PyInstaller onefile build failed.
    if not "%1"=="--no-pause" pause
    exit /b 1
)

echo [4/4] Publishing single file release\AlignCare\AlignCare.exe...
if exist "release\AlignCare" (
    rmdir /s /q "release\AlignCare" > nul 2>&1
    ping 127.0.0.1 -n 2 > nul
)
if not exist "release\AlignCare" mkdir "release\AlignCare"
if exist "release\AlignCare\AlignCare.exe" (
    move /y "release\AlignCare\AlignCare.exe" "%TEMP%\AlignCare_old_%RANDOM%.exe" > nul 2>&1
)
copy /y "core\dist\AlignCare.exe" "release\AlignCare\AlignCare.exe" > nul
if errorlevel 1 (
    echo [ERROR] Failed to copy AlignCare.exe to release\AlignCare.
    if not "%1"=="--no-pause" pause
    exit /b 1
)

echo Refreshing Windows Explorer icon cache...
ie4uinit.exe -show > nul 2>&1

echo ===================================================
echo [SUCCESS] 단일 실행 파일 패키징 완료!
echo 실행 파일 위치: release\AlignCare\AlignCare.exe
echo ===================================================
if not "%1"=="--no-pause" pause
exit /b 0
