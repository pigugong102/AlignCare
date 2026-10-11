@echo off
echo ===================================================
echo [AlignCare] Stopping AlignCare Process (Port 18080 / 8080)
echo ===================================================

for /f "tokens=5" %%a in ('netstat -aon ^| findstr ":18080" ^| findstr "LISTENING"') do (
    taskkill /f /pid %%a > nul 2>&1
    echo Terminated process on port 18080 with PID %%a
)

for /f "tokens=5" %%a in ('netstat -aon ^| findstr ":8080" ^| findstr "LISTENING"') do (
    taskkill /f /pid %%a > nul 2>&1
    echo Terminated legacy process on port 8080 with PID %%a
)

echo [AlignCare] All app servers stopped.
pause
