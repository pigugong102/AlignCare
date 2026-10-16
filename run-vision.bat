@echo off
chcp 65001 > nul
echo ========================================================
echo [SCV-CORE] 실시간 AI 자세 분석 및 웹캠 스트리밍 실행
echo - 스트리밍 주소: http://localhost:28080/video_feed
echo - 백엔드 연동: http://127.0.0.1:18080/api/posture/log
echo ========================================================
cd core
if exist "..\.venv\Scripts\python.exe" (
    "..\.venv\Scripts\python.exe" main.py
) else if exist ".venv\Scripts\python.exe" (
    ".venv\Scripts\python.exe" main.py
) else if exist "C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe" (
    "C:\Users\%USERNAME%\anaconda3\envs\py311\python.exe" main.py
) else (
    python main.py
)
pause
