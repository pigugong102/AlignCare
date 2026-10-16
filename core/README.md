# SCV-CORE 실시간 자세 교정 모니터링 시스템

웹캠을 통해 사용자의 상체 자세(거북목, 라운드숄더, 화면 밀착, 어깨 비대칭)를 실시간 추적하고 100점 만점 기준 점수와 경고를 제공하는 시스템입니다.

---

## 🚀 빠른 시작 가이드 (팀원 실행 방법)

### 1. 레포지토리 클론 및 이동
```bash
git clone https://github.com/pigugong102/SCV-CORE.git
cd SCV-CORE
git checkout develop
```

### 2. 가상환경 생성 및 활성화
> **권장 파이썬 버전**: Python 3.10 ~ 3.11

**Windows (PowerShell / CMD)**:
```powershell
python -m venv .venv
.\.venv\Scripts\activate
```

**macOS / Linux**:
```bash
python3 -m venv .venv
source .venv/bin/activate
```

### 3. 필수 패키지 설치
```bash
pip install -r requirements.txt
```

### 4. 프로그램 실행
```bash
python main.py
```

---

## 🎮 키보드 조작 단축키

| 키 | 기능 | 설명 |
| :---: | :--- | :--- |
| **`c`** | **영점 캘리브레이션** | 준비 3초 후 5초간 바른 자세 영점 수집 (최초 실행 시 필수) |
| **`s`** | **관절 포인트 On / Off** | 얼굴/어깨 스켈레톤 선 및 점 표시 토글 |
| **`1`** | **민감도 [강 (High)]** | 미세한 자세 흐트러짐도 엄격하게 감지 |
| **`2`** | **민감도 [중 (Medium)]** | 기본 권장 모드 |
| **`3`** | **민감도 [약 (Low)]** | 확실한 불량 자세만 감지 |
| **`q`** | **프로그램 종료** | 웹캠 및 모니터 창 안전 종료 |

---

## ⚠️ 문제 해결 (Troubleshooting)

1. **`ModuleNotFoundError: No module named 'cv2'` 또는 `'mediapipe'` 오류 발생 시**:
   - 가상환경이 활성화되지 않은 상태에서 글로벌 파이썬으로 실행했거나, 패키지가 설치되지 않은 경우입니다.
   - 위의 `3. 필수 패키지 설치` (`pip install -r requirements.txt`)를 진행해 주세요.
2. **PyCharm / VSCode 사용 시**:
   - 프로젝트 인터프리터를 새로 생성한 `.venv` 가상환경(`python.exe`)으로 지정해 주시면 됩니다.
