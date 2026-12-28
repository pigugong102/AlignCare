@echo off
chcp 65001 > nul
echo ===================================================
echo [AlignCare] Windows Standalone App (.exe) Packaging
echo ===================================================

:: [0/5] Detecting and configuring JAVA_HOME
if not defined JAVA_HOME (
    if exist "%USERPROFILE%\.jdks\ms-21.0.11" (
        set "JAVA_HOME=%USERPROFILE%\.jdks\ms-21.0.11"
    ) else if exist "%USERPROFILE%\.jdks\openjdk-26.0.1" (
        set "JAVA_HOME=%USERPROFILE%\.jdks\openjdk-26.0.1"
    ) else if exist "C:\Program Files\Java\jdk-22" (
        set "JAVA_HOME=C:\Program Files\Java\jdk-22"
    ) else if exist "C:\Program Files\Java\jdk-21" (
        set "JAVA_HOME=C:\Program Files\Java\jdk-21"
    ) else if exist "C:\Program Files\Java\jdk-17" (
        set "JAVA_HOME=C:\Program Files\Java\jdk-17"
    )
)

if defined JAVA_HOME (
    set "PATH=%JAVA_HOME%\bin;%PATH%"
    set "JDK_BIN=%JAVA_HOME%\bin"
)

echo [1/5] Terminating running AlignCare and background processes...
taskkill /f /im AlignCare.exe > nul 2>&1
taskkill /f /im scv-core.exe > nul 2>&1
taskkill /f /im python.exe > nul 2>&1
for /f "tokens=5" %%a in ('netstat -aon ^| findstr ":1808[0-9]" ^| findstr "LISTENING"') do taskkill /f /pid %%a > nul 2>&1
for /f "tokens=5" %%a in ('netstat -aon ^| findstr ":28080" ^| findstr "LISTENING"') do taskkill /f /pid %%a > nul 2>&1
ping 127.0.0.1 -n 2 > nul

echo [2/5] Clearing browser application cache...
if exist "%TEMP%\aligncare-app-profile" rmdir /s /q "%TEMP%\aligncare-app-profile" > nul 2>&1

echo [3/5] Cleaning and Building Spring Boot JAR...
call gradlew.bat clean bootJar
if errorlevel 1 (
    echo [ERROR] Gradle build failed.
    pause
    exit /b 1
)

echo [4/5] Building lightweight JRE runtime via jlink (stripping debug, headers, docs with zip compression)...
if not defined JDK_BIN (
    if exist "%JAVA_HOME%\bin\jlink.exe" set "JDK_BIN=%JAVA_HOME%\bin"
    if not defined JDK_BIN if exist "C:\Program Files\Java\jdk-22\bin" set "JDK_BIN=C:\Program Files\Java\jdk-22\bin"
)

if exist "build\custom-runtime" rmdir /s /q "build\custom-runtime" > nul 2>&1
"%JDK_BIN%\jlink.exe" --add-modules java.base,java.logging,java.desktop,java.instrument,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.sql.rowset,java.transaction.xa,java.xml,java.xml.crypto,jdk.unsupported,jdk.crypto.mscapi,jdk.crypto.cryptoki,jdk.management,jdk.management.agent,jdk.charsets,jdk.localedata,jdk.zipfs --strip-debug --no-header-files --no-man-pages --strip-native-commands --compress zip-9 --output "build\custom-runtime"
if errorlevel 1 (
    if exist "build\custom-runtime" rmdir /s /q "build\custom-runtime" > nul 2>&1
    "%JDK_BIN%\jlink.exe" --add-modules java.base,java.logging,java.desktop,java.instrument,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.sql.rowset,java.transaction.xa,java.xml,java.xml.crypto,jdk.unsupported,jdk.crypto.mscapi,jdk.crypto.cryptoki,jdk.management,jdk.management.agent,jdk.charsets,jdk.localedata,jdk.zipfs --strip-debug --no-header-files --no-man-pages --strip-native-commands --compress=2 --output "build\custom-runtime"
)
if errorlevel 1 (
    echo [ERROR] jlink lightweight JRE creation failed.
    if not "%1"=="--no-pause" pause
    exit /b 1
)

echo [5/5] Cleaning previous release folder and packaging AlignCare.exe...
if exist "release\AlignCare\data\posture.mv.db" (
    echo [AlignCare] Backing up latest local database from release\AlignCare\data to data...
    if not exist "data" mkdir "data"
    if exist "data\posture.lock.db" del /f /q "data\posture.lock.db" > nul 2>&1
    if exist "data\posture.trace.db" del /f /q "data\posture.trace.db" > nul 2>&1
    copy /y "release\AlignCare\data\posture.mv.db" "data\posture.mv.db" > nul
    if exist "release\AlignCare\data\window-state.properties" copy /y "release\AlignCare\data\window-state.properties" "data\window-state.properties" > nul
)
if exist "release\AlignCare" (
    rmdir /s /q "release\AlignCare" > nul 2>&1
    ping 127.0.0.1 -n 2 > nul
    if exist "release\AlignCare" (
        echo [경고] release\AlignCare 폴더가 다른 프로그램이나 탐색기에서 열려 있어 삭제되지 않았습니다.
        echo 해당 폴더를 열고 있는 탐색기 창을 닫고 다시 시도해주세요.
    )
)

echo Packaging AlignCare.exe with optimized custom runtime and JVM parameters...
"%JDK_BIN%\jpackage.exe" --name "AlignCare" --icon "icon.ico" --input "build\libs" --main-jar "scvposture.jar" --type app-image --dest "release" --runtime-image "build\custom-runtime" --java-options "-Dspring.profiles.active=prod -Dapp.launch-window.enabled=true -Djava.awt.headless=false -Xms128m -Xmx384m -XX:+UseParallelGC"
if errorlevel 1 (
    echo [ERROR] jpackage packaging failed.
    pause
    exit /b 1
)


echo [6/6] Bundling Vision AI module (core) into release...
set "NEED_CORE_BUILD=0"
if not exist "core\dist\scv-core\scv-core.exe" (
    set "NEED_CORE_BUILD=1"
) else if not exist "core\dist\scv-core\_internal\ffi-8.dll" (
    set "NEED_CORE_BUILD=1"
) else if not exist "core\dist\scv-core\_internal\models\pose_landmarker_full.task" (
    set "NEED_CORE_BUILD=1"
) else if not exist "core\dist\scv-core\_internal\models\rtmpose_s_halpe26_256x192.onnx" (
    set "NEED_CORE_BUILD=1"
) else (
    powershell -NoProfile -Command "$exe = (Get-Item 'core\dist\scv-core\scv-core.exe').LastWriteTime; $src = Get-ChildItem 'core\main.py','core\src\*.py','core\models\*.task','core\models\*.onnx' | Where-Object { $_.LastWriteTime -gt $exe }; if ($src) { exit 1 } else { exit 0 }"
    if errorlevel 1 set "NEED_CORE_BUILD=1"
)

set "CORE_PY="
if exist "%CD%\.venv\Scripts\python.exe" (
    set "CORE_PY=%CD%\.venv\Scripts\python.exe"
) else if exist "%CD%\core\.venv\Scripts\python.exe" (
    set "CORE_PY=%CD%\core\.venv\Scripts\python.exe"
) else if exist "C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe" (
    set "CORE_PY=C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe"
)

if "%NEED_CORE_BUILD%"=="1" (
    if not defined CORE_PY (
        echo [AlignCare] No Python venv found. Creating .venv and installing dependencies...
        py -3.11 -m venv .venv > nul 2>&1
        if errorlevel 1 python -m venv .venv
        if not exist "%CD%\.venv\Scripts\python.exe" (
            echo [ERROR] Failed to create .venv. Please install Python 3.11 and retry.
            if not "%1"=="--no-pause" pause
            exit /b 1
        )
        set "CORE_PY=%CD%\.venv\Scripts\python.exe"
        "%CD%\.venv\Scripts\python.exe" -m pip install -r core\requirements.txt pyinstaller
        if errorlevel 1 (
            echo [ERROR] Failed to install Python dependencies from core\requirements.txt.
            if not "%1"=="--no-pause" pause
            exit /b 1
        )
    )
    "%CORE_PY%" -c "import PyInstaller" > nul 2>&1
    if errorlevel 1 (
        echo [AlignCare] Installing PyInstaller in %CORE_PY%...
        "%CORE_PY%" -m pip install -q pyinstaller
        if errorlevel 1 (
            echo [ERROR] Failed to install PyInstaller.
            if not "%1"=="--no-pause" pause
            exit /b 1
        )
    )
    echo [AlignCare] Building standalone scv-core.exe for portable multi-PC deployment...
    pushd core
    "%CORE_PY%" -m PyInstaller --noconfirm --clean --onedir --windowed --disable-windowed-traceback --log-level ERROR --name "scv-core" --paths "." --add-data "models;models" --hidden-import src.config --hidden-import src.tracker --hidden-import src.analyzer --hidden-import src.renderer --hidden-import src.sender --hidden-import src.streamer --hidden-import src.buffer --hidden-import src.scorer --hidden-import src.filter --hidden-import src.posture_cross_verifier --hidden-import src.sensor_interface --hidden-import requests --hidden-import onnxruntime --exclude-module matplotlib --exclude-module jax --exclude-module jaxlib --exclude-module scipy --exclude-module sounddevice --exclude-module tkinter --exclude-module tcl --exclude-module tk --exclude-module IPython --exclude-module pytest --exclude-module torch --exclude-module tensorflow --exclude-module pandas --exclude-module sympy --collect-all mediapipe --collect-all cv2 --collect-all flask --collect-all onnxruntime main.py
    if errorlevel 1 (
        echo [ERROR] PyInstaller build for scv-core.exe failed.
        popd
        if not "%1"=="--no-pause" pause
        exit /b 1
    )
    popd
    if not exist "core\dist\scv-core\scv-core.exe" (
        echo [ERROR] scv-core.exe was not generated after PyInstaller build.
        if not "%1"=="--no-pause" pause
        exit /b 1
    )
)

if defined CORE_PY if exist "core\dist\scv-core\_internal" (
    "%CORE_PY%" -c "import sys, shutil, os, glob; lib_bin = os.path.join(sys.base_prefix, 'Library', 'bin'); dlls_dir = os.path.join(sys.base_prefix, 'DLLs'); internal = 'core/dist/scv-core/_internal'; root = 'core/dist/scv-core'; [shutil.copy2(f, target) for src_d in (lib_bin, dlls_dir) if os.path.isdir(src_d) for f in glob.glob(os.path.join(src_d, '*.dll')) for target in (internal, root) if os.path.isdir(target)]; [shutil.copy2(f, root) for f in glob.glob(os.path.join(internal, '*.dll')) if os.path.isdir(internal)]; ffi_src = next((os.path.join(internal, n) for n in ('ffi-8.dll', 'libffi-8.dll', 'ffi.dll', 'ffi-7.dll', 'libffi-7.dll') if os.path.isfile(os.path.join(internal, n))), None); [shutil.copy2(ffi_src, os.path.join(d, name)) for d in (internal, root) if ffi_src and os.path.isdir(d) for name in ('ffi.dll', 'ffi-8.dll', 'ffi-7.dll', 'libffi-8.dll', 'libffi-7.dll') if os.path.abspath(ffi_src) != os.path.abspath(os.path.join(d, name))]"
)

if exist "core\dist\scv-core\scv-core.exe" (
    echo [AlignCare] Bundling compiled standalone scv-core.exe into release\AlignCare\core...
    if not exist "release\AlignCare\core" mkdir "release\AlignCare\core"
    xcopy /e /i /y "core\dist\scv-core" "release\AlignCare\core\" > nul
) else if exist "core\main.py" (
    echo [AlignCare] Bundling core python scripts into release\AlignCare\core...
    if not exist "release\AlignCare\core" mkdir "release\AlignCare\core"
    xcopy /e /i /y "core\src" "release\AlignCare\core\src\" > nul
    if exist "core\models" (
        if not exist "release\AlignCare\core\models" mkdir "release\AlignCare\core\models"
        xcopy /e /i /y "core\models" "release\AlignCare\core\models\" > nul
    )
    copy /y "core\main.py" "release\AlignCare\core\" > nul
)

if exist "firebase-service-account.json" (
    echo [AlignCare] Bundling Firebase Service Account Key into release\AlignCare...
    copy /y "firebase-service-account.json" "release\AlignCare\" > nul
)

if exist "data" (
    echo [AlignCare] Preserving local database into release\AlignCare\data...
    if not exist "release\AlignCare\data" mkdir "release\AlignCare\data"
    if exist "data\posture.mv.db" copy /y "data\posture.mv.db" "release\AlignCare\data\" > nul
    if exist "data\window-state.properties" copy /y "data\window-state.properties" "release\AlignCare\data\" > nul
    if exist "release\AlignCare\data\posture.lock.db" del /f /q "release\AlignCare\data\posture.lock.db" > nul 2>&1
    if exist "release\AlignCare\data\posture.trace.db" del /f /q "release\AlignCare\data\posture.trace.db" > nul 2>&1
)

if exist "sounds" (
    echo [AlignCare] Bundling voice alert sounds folder into release\AlignCare\sounds...
    if not exist "release\AlignCare\sounds" mkdir "release\AlignCare\sounds"
    xcopy /e /i /y "sounds" "release\AlignCare\sounds\" > nul
)

if exist "sensor-threshold.txt" (
    echo [AlignCare] Bundling sensor-threshold.txt into release\AlignCare...
    copy /y "sensor-threshold.txt" "release\AlignCare\sensor-threshold.txt" > nul
)

echo Refreshing Windows Explorer icon cache...
ie4uinit.exe -show > nul 2>&1

echo ===================================================
echo [SUCCESS] 새 버전 패키징 완료!
echo 실행 파일 위치: release\AlignCare\AlignCare.exe
echo ===================================================
echo [안내] package-app.bat은 새 버전 '설치/빌드' 스크립트입니다.
echo 변경된 화면을 보려면 release\AlignCare\AlignCare.exe 를 실행해주세요!
echo ===================================================
if not "%1"=="--no-pause" pause
exit /b 0