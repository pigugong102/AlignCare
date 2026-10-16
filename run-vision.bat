@echo off
chcp 65001 > nul
echo ========================================================
echo [SCV-CORE] 실시간 AI 자세 분석 및 웹캠 스트리밍 실행
echo - 스트리밍 주소: http://localhost:28080/video_feed
echo - 백엔드 연동: http://127.0.0.1:18080/api/posture/log
echo ========================================================
cd core
python main.py
pause
