# AlignCare 배포본 (py 최신 패키징)

이 브랜치(elease)는 py 브랜치 최신 버전(2187fd)을 Windows 단독 실행 환경으로 패키징한 배포 파일 전용 브랜치입니다.

## 실행 방법
1. 이 브랜치의 파일 전체를 내려받거나 압축 해제합니다.
2. 별도의 **JDK / Python / MariaDB 설치 없이** AlignCare.exe를 실행하면 바로 사용할 수 있습니다.
   - 첫 실행 시 같은 폴더의 data/ 경로에 로컬 H2 데이터베이스가 자동으로 생성됩니다.

## Firebase 클라우드 동기화 (선택)
- 배포본에는 보안상 Firebase 서비스 계정 키(scv-aligncare-firebase.json)가 포함되어 있지 않습니다.
- 클라우드 동기화/벤치마크 통계 기능이 필요한 경우, 본인의 서비스 계정 키 파일(scv-aligncare-firebase.json)을 AlignCare.exe와 같은 폴더에 배치한 뒤 실행하세요.
- 키 파일 없이 실행해도 로컬 H2 DB 모드로 정상 동작합니다.

## 구성
- AlignCare.exe / untime/ / pp/: Spring Boot 백엔드 및 경량 JRE (scvposture.jar 포함, 키 파일 제외)
- core/: 단독 실행 AI 비전 엔진 (scv-core.exe, MediaPipe FaceMesh + RTMPose-s ONNX 모델 포함)
- sounds/: 음성 알림 리소스
- sensor-threshold.txt: 외부 센서 임계값 설정 파일