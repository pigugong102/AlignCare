/*
 * ===================================================================================
 * [AlignCare] 목 각도 측정, 정밀 영점 보정, 시분할 햅틱 진동 및 배터리 계측 펌웨어
 * 
 * - 대상 하드웨어: XIAO ESP32-C3 또는 일반 ESP32
 * - 센서: Adafruit BNO055 9축 내장 센서 퓨전 (I2C 주소 0x28)
 * 
 * [업데이트된 기능]
 * 1. [영상 동기화 영점 보정] 
 *    - "CALIB" 또는 "TARE" 명령 수신 시
 *    - 1단계: 1.5초간 대기 (사용자가 바른 자세를 잡을 수 있는 준비 시간)
 *    - 2단계: 이후 5초간 100ms마다 각도를 누적 측정하여 평균값 계산 (노이즈 방지 정밀 캘리브레이션)
 *    - 3단계: 완료 시 기준 영점 오프셋(0°) 확정 및 모터 짧은 햅틱 피드백
 * 2. [자세 센싱] BNO055 내장 퓨전 오일러 각(Pitch) 판독 + 5구간 이동평균 필터
 * 3. [자연스러운 시분할(Time-Division) 알람 진동 및 코일 소음/끊김 방지]
 *    - 진동 출력 구간 (700ms) : "징—" (첫 60ms 최대 출력 기동 부스트 + 설정 단계 유지, 센서 Hold)
 *    - 안정화 대기 구간 (350ms): "쉬고" (모터 OFF, 회전 관성 및 잔여 진동 완전 감쇄)
 *    - 센서 샘플링 구간 (즉시) : 모터 OFF 상태에서 다중 클린 샘플 평균 계측 및 전송 (0.0° 글리치 방어)
 *    - 20kHz 비가청 초음파 PWM 적용으로 5kHz 대역 코일 "삐삐" 소음 완전 제거
 * 4. [배터리 보호] Li-Po 분압 계측 + 10% 이하 과방전 보호
 * 5. [양방향 통신] BLE(Notify/Write) 100% 무선 블루투스 연결 (기기명: AlignCare_Neck)
 * 
 * [배선 가이드 (XIAO ESP32-C3 회로 명세 v2.1 기준)]
 * - 전원       : 배터리(+) -> 슬라이드 스위치 -> ① BAT+ 패드, ② 모터(+), ③ R1(100kΩ) 상단
 *                배터리(-) -> BAT- 패드 직결 (공통 GND)
 * - 배터리 ADC : XIAO D1 (GPIO 3) <- 100kΩ + 100kΩ 1:1 분압 노드 (D0 아님 주의)
 * - BNO055 VCC : 3.3V / GND : G
 * - BNO055 SDA : XIAO D4 (GPIO 6)
 * - BNO055 SCL : XIAO D5 (GPIO 7)
 * - BNO055 RST : XIAO D2 (GPIO 4, 센서 멈춤 시 하드웨어 강제 리셋)
 * - 진동 모터  : XIAO D3 (GPIO 5) -> 1kΩ 저항 -> S8050 트랜지스터 B (PWM 제어, 1N4148 역전압 보호)
 * - 외장 안테나: 보드 우측 U.FL 커넥터에 외장 안테나 필수 연결
 * ===================================================================================
 */

#include <Wire.h>
#include <Adafruit_Sensor.h>
#include <Adafruit_BNO055.h>
#include <utility/imumaths.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#if defined(ESP32)
#include <esp_wifi.h>
#endif

// ===================================================================================
// 1. 하드웨어 핀 및 상수 정의
// ===================================================================================
#define SEND_INTERVAL_MS        100   // 평상시 데이터 송신 주기: 100ms (10Hz, 실시간 고반응 각도 전송)
#define VIB_ON_DURATION_MS      700   // 1구간: 진동 출력 구간 (0.7초 "징—", 모터 ON / 센서 Hold)
#define VIB_STABILIZE_MS        350   // 2구간: 안정화 휴지 구간 (0.35초 "쉬고", 모터 OFF / 잔진동 완전 감쇄)
#define VIB_KICKSTART_MS        60    // 초기 기동 부스트 (첫 60ms 동안 최대 출력 255로 모터 정지 마찰력 극복)
#define MAX_VIB_SAFETY_MS       30000 // 비정상 연결 끊김 대비 최대 진동 안전 타이머 (30초)
#define VIB_WATCHDOG_TIMEOUT_MS 2800  // 진동 중 PC 앱 강제 종료/워치독 타임아웃 (2.8초간 VIB:ON 갱신 없으면 즉시 정지)

#define CALIB_PREPARE_MS        1500  // 영점 보정 준비 대기 시간 (1.5초)
#define CALIB_DURATION_MS       5000  // 영점 보정 실제 측정 시간 (5초)

#define PIN_MOTOR_PWM           5     // 진동 모터 PWM 제어 핀: XIAO D3 (GPIO 5, S8050 베이스)
#define PIN_BNO_RST             4     // BNO055 하드웨어 리셋 핀: XIAO D2 (GPIO 4, Active-LOW)
#define HAS_BATTERY_ADC         1     // 회로 v2.1: D1(GPIO 3) 100kΩ+100kΩ 1:1 분압 배터리 계측 활성화
#define PIN_BATTERY_ADC         3     // 배터리 잔량 ADC 측정 핀: XIAO D1 (GPIO 3, D0 아님 주의)
#define BATTERY_DIVIDER_RATIO   2.0f  // R1(100kΩ) + R2(100kΩ) 1:1 분압 (배터리 전압 ÷ 2 입력)
#define BATTERY_MIN_VOLTAGE     3.30f // 3.7V Li-Po 방전 종지 기준 전압 (0%)
#define BATTERY_MAX_VOLTAGE     4.12f // 3.7V Li-Po 완충 안정 전압 기준 (100%, 충전 중 최대 4.20V)
#define BATTERY_SAMPLE_MS       5000  // 배터리 정밀 계측 주기 (5초, 고임피던스 분압 노드 방전 방지)
#define BATTERY_MOTOR_REST_MS   2500  // 진동 종료 후 배터리 전압 회복 대기 시간 (2.5초)
#define BATTERY_DROP_MIN_MS     120000// 방전 중 1% 감소 최소 간격 (2분, 분당 급락 방지 및 실사용 수명 보장)

#define I2C_SDA_PIN             6     // BNO055 I2C SDA: XIAO D4 (GPIO 6)
#define I2C_SCL_PIN             7     // BNO055 I2C SCL: XIAO D5 (GPIO 7)
#define I2C_FREQ_HZ             100000// 100kHz 표준 I2C (BNO055 클럭 스트레칭 및 모터 노이즈 글리치 방지)

#define FILTER_WINDOW_SIZE      5     // 이동평균 필터 크기
#define PWM_FREQ                20000 // 20kHz 비가청 초음파 PWM 주파수 (기존 5kHz 가청 "삐삐" 코일 소음 제거)
#define PWM_RESOLUTION          8     // 8비트 해상도 (0~255)

// BLE UUID 정의 (기존 PC 웹앱과 일치)
#define SERVICE_UUID            "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define CHAR_NOTIFY_UUID        "beb5483e-36e1-4688-b7f5-ea07361b26a8" // 송신 (Notify)
#define CHAR_COMMAND_UUID       "beb5483e-36e1-4688-b7f5-ea07361b26a9" // 수신 (Write)

// ===================================================================================
// 2. 전역 변수 및 객체
// ===================================================================================
Adafruit_BNO055 bno = Adafruit_BNO055(55, 0x28, &Wire);

BLEServer* pServer = nullptr;
BLECharacteristic* pNotifyCharacteristic = nullptr;
BLECharacteristic* pCommandCharacteristic = nullptr;
volatile bool deviceConnected = false;
bool oldDeviceConnected = false;

// 각도 필터 및 영점 보정 변수
float pitchBuffer[FILTER_WINDOW_SIZE] = {0};
int filterIndex = 0;
bool bufferFilled = false;
bool hasValidCleanSample = false;
volatile float zeroOffsetAngle = 0.0f;        // 확정된 영점 오프셋 각도
float lastCleanFilteredPitch = 0.0f; // 진동 중 Hold 및 글리치 방어에 사용할 마지막 클린 필터 각도

// 3차원 기준 중력 벡터 (초기 자세 및 TARE 시 자동 영점 캡처)
float refGravityX = 0.0f;
float refGravityY = 0.0f;
float refGravityZ = 0.0f;
volatile bool hasRefGravity = false;
volatile float calibAccumGravX = 0.0f;
volatile float calibAccumGravY = 0.0f;
volatile float calibAccumGravZ = 0.0f;

// 2단계 영점 보정 상태 머신 (1.5초 대기 -> 5초간 평균 측정)
enum CalibPhase {
    CALIB_IDLE,       // 대기 상태 (일반 모니터링)
    CALIB_PREPARING,  // 1.5초 준비 대기 중
    CALIB_MEASURING   // 5초간 측정 평균 계산 중
};

volatile CalibPhase calibPhase = CALIB_IDLE;
volatile unsigned long calibPhaseStartTime = 0;
volatile float calibAccumulatedAngle = 0.0f;
volatile int calibSampleCount = 0;

// 시분할(Time-Division) 진동-센싱 상태 머신
// [700ms 진동 ON ("징—", 센서 Hold)] -> [350ms 모터 OFF ("쉬고", 안정화 대기)] -> [즉시 클린 샘플링 & 전송]
enum VibCyclePhase {
    VIB_CYCLE_IDLE,       // 평상시 (모터 OFF, 100ms 주기 연속 센싱)
    VIB_CYCLE_OUTPUT,     // 진동 출력 구간 (700ms: 모터 ON, IMU 수집 중지/Hold)
    VIB_CYCLE_STABILIZE   // 안정화 대기 구간 (350ms: 모터 OFF, 잔여 진동 완전 감쇄 후 샘플링)
};

volatile VibCyclePhase vibCyclePhase = VIB_CYCLE_IDLE;
volatile unsigned long vibPhaseStartTime = 0;
volatile unsigned long vibrationAlertStartTime = 0;
volatile unsigned long lastVibCommandTime = 0;
unsigned long lastAdvRestartTime = 0;
volatile bool pendingAdvRestart = false;
volatile int currentVibrationLevel = 3;   // 진동 세기 (1~5단계)
volatile bool isVibrating = false;        // 진동 피드백 시퀀스 활성 여부 (PC에서 VIB:ON ~ VIB:OFF 사이)
volatile bool kickstartDone = false;      // 매 진동 펄스 시작 시 60ms 최대 출력 기동 부스트 완료 여부
volatile unsigned long lastSendTime = 0;
volatile int cachedBatteryPercentage = -1;

// 함수 선언
void startVibration(int level);
void stopVibration();
void triggerZeroCalibration();
void sampleAndSendCleanPosture(unsigned long currentMillis);
void restartBleAdvertisingSafely();

// ===================================================================================
// 3. 진동 모터 제어 및 시분할 상태 머신
// ===================================================================================
void initVibrationMotor() {
    pinMode(PIN_MOTOR_PWM, OUTPUT);
    digitalWrite(PIN_MOTOR_PWM, LOW);
    ledcAttach(PIN_MOTOR_PWM, PWM_FREQ, PWM_RESOLUTION);
    ledcWrite(PIN_MOTOR_PWM, 0);
}

void applyMotorPwm(int duty) {
    int clamped = constrain(duty, 0, 255);
    ledcWrite(PIN_MOTOR_PWM, clamped);
}

int getDutyForLevel(int level) {
    int lv = constrain(level, 1, 5);
    // 진동 강도 1~5단계 (사용자 맞춤 설정: 50, 100, 150, 170, 200)
    const int dutyTable[6] = {0, 50, 100, 150, 170, 200};
    return dutyTable[lv];
}

// 진동 피드백 시퀀스 시작 (700ms 출력 구간 진입 + 첫 60ms 기동 부스트)
void startVibration(int level) {
    if (cachedBatteryPercentage >= 0 && cachedBatteryPercentage <= 10) {
        stopVibration();
        Serial.println("[배터리] 잔량 부족(10% 이하)으로 진동 시작이 제한됩니다.");
        return;
    }

    currentVibrationLevel = constrain(level, 1, 5);
    unsigned long now = millis();
    lastVibCommandTime = now;

    // 이미 진동 시퀀스가 돌고 있는 경우 리듬과 최대 안전 타이머(30초)는 유지하고 강도/워치독만 갱신
    if (isVibrating) {
        if (vibCyclePhase == VIB_CYCLE_OUTPUT && kickstartDone) {
            applyMotorPwm(getDutyForLevel(currentVibrationLevel));
            if (!isVibrating) {
                applyMotorPwm(0);
            }
        }
        return;
    }

    int targetDuty = getDutyForLevel(currentVibrationLevel);
    vibrationAlertStartTime = now;
    vibCyclePhase = VIB_CYCLE_OUTPUT;
    vibPhaseStartTime = now;
    kickstartDone = (targetDuty >= 150);
    isVibrating = true;

    // 정지 마찰력을 즉시 이겨내도록 첫 60ms 동안 기동 부스트 적용 (저출력 1~2단계는 150, 3단계 이상은 설정 세기 유지)
    applyMotorPwm((targetDuty <= 100) ? 150 : targetDuty);

    Serial.printf("[모터] 알람 진동 시작: %d단계 (출력값 %d) - 0.7초 울림 / 0.35초 멈춤 반복\n", currentVibrationLevel, targetDuty);
}

volatile unsigned long lastMotorOffTime = 0;

// 진동 피드백 즉시 완전 정지 (자세 교정 완료 시)
void stopVibration() {
    applyMotorPwm(0);
    isVibrating = false;
    kickstartDone = false;
    vibCyclePhase = VIB_CYCLE_IDLE;
    vibPhaseStartTime = 0;
    vibrationAlertStartTime = 0;
    lastVibCommandTime = 0;
    lastMotorOffTime = millis();
    lastSendTime = lastMotorOffTime; // 평상시 100ms 센싱 타이머 리셋
    Serial.println("[모터] 진동 정지 -> 평상시 연속 측정 복귀");
}

void checkVibrationSafety() {
    if (!isVibrating) return;
    unsigned long now = millis();
    // 1. 블루투스 연결이 끊어졌거나
    // 2. PC 앱 종료/초기화로 인해 VIB:ON keepalive가 2.8초 이상 끊긴 경우 즉시 진동 차단
    // 3. 최대 안전 타이머(30초) 만료 시 차단
    if (!deviceConnected ||
        (lastVibCommandTime > 0 && (now - lastVibCommandTime >= VIB_WATCHDOG_TIMEOUT_MS)) ||
        (now - vibrationAlertStartTime >= MAX_VIB_SAFETY_MS)) {
        Serial.println("[안전보호] 연결 해제 또는 워치독/안전 타이머 만료로 진동을 즉시 정지합니다.");
        stopVibration();
    }
}

// ===================================================================================
// 4. 배터리 계측 및 이동평균 필터
// ===================================================================================
int bnoZeroFreezeCount = 0;

void resetBno055Hardware() {
    pinMode(PIN_BNO_RST, OUTPUT);
    digitalWrite(PIN_BNO_RST, LOW);
    delay(20);
    digitalWrite(PIN_BNO_RST, HIGH);
    delay(650); // BNO055 Power-On Reset 부팅 대기
}

void recoverBno055IfFrozen() {
    Serial.println("[자세센서] 센서 응답 멈춤 감지 -> D2 리셋 핀으로 강제 재시작 수행");
    resetBno055Hardware();
    if (bno.begin()) {
        bno.setExtCrystalUse(true);
        bno.setMode(OPERATION_MODE_IMUPLUS); // 지자기 센서 OFF 6축 IMU 저전력 모드
        Serial.println("[자세센서] 강제 재시작 및 초기화 완료 (IMU 절전 모드)");
    }
}

bool readValidPitchFromBno(float &outPitch) {
    // [1순위] BNO055 9축 센서 퓨전 중력 가속도 벡터 (Bosch 온보드 DSP 퓨전)
    // 3차원 공간 벡터 내적(Dot Product)을 통해 30도에서 100도로 튀는 축 스위칭 버그를 원천 차단
    imu::Vector<3> grav = bno.getVector(Adafruit_BNO055::VECTOR_GRAVITY);
    float gx = grav.x();
    float gy = grav.y();
    float gz = grav.z();

    if (!isnan(gx) && !isnan(gy) && !isnan(gz) &&
        (abs(gx) > 0.05f || abs(gy) > 0.05f || abs(gz) > 0.05f)) {

        float currentLen = sqrt(gx * gx + gy * gy + gz * gz);
        if (currentLen > 0.1f) {
            float ux = gx / currentLen;
            float uy = gy / currentLen;
            float uz = gz / currentLen;

            // 부팅 시 첫 유효 벡터를 기준 자세 벡터(0.0도 기준점)로 자동 저장
            if (!hasRefGravity) {
                refGravityX = ux;
                refGravityY = uy;
                refGravityZ = uz;
                hasRefGravity = true;
            }

            // [핵심] 3차원 기준 벡터 대비 꺾인 각도 (Space Tilt Angle)
            // - 두 3차원 벡터 사이의 내적을 취하므로, 어느 방향으로 센서를 꺾든
            //   0° -> 10° -> 20° -> 30° -> 45° -> 60° -> 90°까지 절대 튀지 않고 매끄럽게 단조 증가
            float dot = (refGravityX * ux) + (refGravityY * uy) + (refGravityZ * uz);
            dot = constrain(dot, -1.0f, 1.0f);
            float tiltDeg = acos(dot) * (180.0f / M_PI);

            // 전후 방향 판별 부호 (초기/영점 기준 중력 벡터의 지배 축으로 일관 판별, 앞으로 숙임: +, 뒤로 젖힘: -)
            float diffZ = uz - refGravityZ;
            float diffY = uy - refGravityY;
            float sign = 1.0f;
            if (tiltDeg >= 1.5f) {
                if (abs(refGravityZ) >= abs(refGravityY)) {
                    sign = (diffZ >= 0.0f) ? 1.0f : -1.0f;
                } else {
                    sign = (diffY >= 0.0f) ? 1.0f : -1.0f;
                }
            }

            outPitch = tiltDeg * sign;
            return true;
        }
    }

    // [2순위 폴백] 쿼터니언 기반 표준 피치
    imu::Quaternion q = bno.getQuat();
    if (!isnan(q.w()) && !isnan(q.x()) && !isnan(q.y()) && !isnan(q.z()) &&
        (q.w() != 0.0f || q.x() != 0.0f || q.y() != 0.0f || q.z() != 0.0f)) {
        double sinp = 2.0 * (q.w() * q.y() - q.z() * q.x());
        double pitch = (abs(sinp) >= 1.0) ? copysign(90.0, sinp) : asin(sinp) * (180.0 / M_PI);
        outPitch = (float)pitch - zeroOffsetAngle;
        return true;
    }

    return false;
}

float smoothedBatteryVoltage = 0.0f;
float baselineDischargeVoltage = 0.0f;
float lastBatteryVoltage = 0.0f;
bool batteryFilterInitialized = false;
bool batteryAdcConnected = true;
unsigned long lastBatterySampleTime = 0;
unsigned long lastBatteryDropTime = 0;

// 1S 3.7V Li-Po 실부하 방전 곡선(Loaded OCV) 정밀 변환 테이블 (실제 전류 부하 하강 반영)
int voltageToLipoPercentage(float v) {
    struct LipoPoint { float volt; int pct; };
    static const LipoPoint table[] = {
        {4.12f, 100},
        {4.02f, 90},
        {3.92f, 80},
        {3.85f, 70},
        {3.78f, 60},
        {3.72f, 50},
        {3.67f, 40},
        {3.62f, 30},
        {3.57f, 20},
        {3.50f, 10},
        {3.40f, 5},
        {3.30f, 0}
    };
    const int n = sizeof(table) / sizeof(table[0]);
    if (v >= table[0].volt) return 100;
    if (v <= table[n - 1].volt) return 0;

    for (int i = 0; i < n - 1; i++) {
        if (v <= table[i].volt && v >= table[i + 1].volt) {
            float ratio = (v - table[i + 1].volt) / (table[i].volt - table[i + 1].volt);
            float interp = table[i + 1].pct + ratio * (table[i].pct - table[i + 1].pct);
            return constrain((int)roundf(interp), 0, 100);
        }
    }
    return 0;
}

// 100kΩ + 100kΩ 고임피던스(50kΩ) 분압 노드 안정화 샘플링 (정렬 후 상·하위 이상치 제거 절사평균)
float sampleSettledBatteryVoltage() {
    (void)analogReadMilliVolts(PIN_BATTERY_ADC);
    delayMicroseconds(400);

    const int N = 9;
    uint32_t samples[N];
    for (int i = 0; i < N; i++) {
        samples[i] = analogReadMilliVolts(PIN_BATTERY_ADC);
        if (i < N - 1) delayMicroseconds(300);
    }

    // 삽입 정렬 후 상·하위 각 2개(BLE 송신 스파이크 노이즈)를 제외한 중앙 5개 평균 계산
    for (int i = 1; i < N; i++) {
        uint32_t key = samples[i];
        int j = i - 1;
        while (j >= 0 && samples[j] > key) {
            samples[j + 1] = samples[j];
            j--;
        }
        samples[j + 1] = key;
    }

    uint32_t trimmedSumMv = 0;
    for (int i = 2; i < N - 2; i++) {
        trimmedSumMv += samples[i];
    }
    float pinVoltage = (trimmedSumMv / 5.0f) / 1000.0f;
    return pinVoltage * BATTERY_DIVIDER_RATIO;
}

void initBatteryAdc() {
#if HAS_BATTERY_ADC
    analogReadResolution(12);
    analogSetPinAttenuation(PIN_BATTERY_ADC, ADC_11db);

    // 부팅 시 1회 플로팅(미배선) 핀 감지: 미연결 핀의 기생 커패시턴스가 ADC 샘플링마다 1%/초씩 방전되는 현상 차단
    pinMode(PIN_BATTERY_ADC, INPUT_PULLDOWN);
    delay(4);
    (void)analogReadMilliVolts(PIN_BATTERY_ADC);
    uint32_t mvPd = (analogReadMilliVolts(PIN_BATTERY_ADC) + analogReadMilliVolts(PIN_BATTERY_ADC)) / 2;

    pinMode(PIN_BATTERY_ADC, INPUT_PULLUP);
    delay(4);
    (void)analogReadMilliVolts(PIN_BATTERY_ADC);
    uint32_t mvPu = (analogReadMilliVolts(PIN_BATTERY_ADC) + analogReadMilliVolts(PIN_BATTERY_ADC)) / 2;

    // 디지털 입력 버퍼 누설 전류 방지를 위해 순수 아날로그 고임피던스 모드로 복원
    #ifdef ANALOG
    pinMode(PIN_BATTERY_ADC, ANALOG);
    #else
    pinMode(PIN_BATTERY_ADC, INPUT);
    #endif
    analogSetPinAttenuation(PIN_BATTERY_ADC, ADC_11db);
    delay(80); // 분압 노드 및 필터 커패시터 정상 전압 완전 회복 대기

    // 실제 100k+100k 분압 회로는 풀다운 시 ~780~1000mV를 유지하며, 미배선 플로팅 핀은 0mV로 떨어지고 풀업 시 3300mV로 뜀
    if (mvPd < 80 && mvPu > 2900) {
        batteryAdcConnected = false;
        cachedBatteryPercentage = -1;
        Serial.println("[배터리] D1(GPIO 3) 분압 회로 미연결(플로팅) 감지 -> 배터리 ADC 비활성화");
        return;
    }

    float initVolt = sampleSettledBatteryVoltage();
    if (initVolt < 2.50f || initVolt > 4.50f) {
        batteryAdcConnected = false;
        lastBatteryVoltage = initVolt;
        cachedBatteryPercentage = -1;
        return;
    }

    batteryAdcConnected = true;
    smoothedBatteryVoltage = initVolt;
    baselineDischargeVoltage = initVolt;
    lastBatteryVoltage = initVolt;
    cachedBatteryPercentage = voltageToLipoPercentage(initVolt);
    batteryFilterInitialized = true;
    lastBatterySampleTime = millis();
    lastBatteryDropTime = lastBatterySampleTime;
    Serial.printf("[배터리] 초기 전압 계측 완료: %.2fV (%d%%)\n", initVolt, cachedBatteryPercentage);
#endif
}

int readBatteryPercentage() {
#if HAS_BATTERY_ADC
    if (!batteryAdcConnected) {
        return -1;
    }

    unsigned long now = millis();

    // 1. 모터 진동 중이거나 진동 정지 후 2.5초 이내에는 일시적 전압 강하(IR Drop)를 무시하고 직전 안정 잔량 유지
    if (isVibrating || (lastMotorOffTime > 0 && (now - lastMotorOffTime < BATTERY_MOTOR_REST_MS))) {
        return cachedBatteryPercentage;
    }

    // 2. 100ms마다 ADC를 과도하게 읽어 분압 노드가 방전되는 현상을 막기 위해 5초 주기로만 정밀 계측
    //    (부팅 직후 4초 이내 RC 안정화 구간에서는 fast-track 갱신 허용)
    if (now >= 4000 && batteryFilterInitialized && (now - lastBatterySampleTime < BATTERY_SAMPLE_MS)) {
        return cachedBatteryPercentage;
    }

    lastBatterySampleTime = now;
    float batVoltage = sampleSettledBatteryVoltage();

    // 비정상 전압 범위 방어
    if (batVoltage < 2.50f || batVoltage > 4.50f) {
        return cachedBatteryPercentage;
    }

    if (!batteryFilterInitialized) {
        smoothedBatteryVoltage = batVoltage;
        baselineDischargeVoltage = batVoltage;
        lastBatteryVoltage = batVoltage;
        cachedBatteryPercentage = voltageToLipoPercentage(batVoltage);
        batteryFilterInitialized = true;
        lastBatteryDropTime = now;
        return cachedBatteryPercentage;
    }

    // 부팅 직후 4초 이내 RC 충전 안정화 구간은 즉시 추종, 이후에는 완만한 EMA 필터 적용
    if (now < 4000) {
        smoothedBatteryVoltage = batVoltage;
        baselineDischargeVoltage = batVoltage;
        lastBatteryVoltage = batVoltage;
        cachedBatteryPercentage = voltageToLipoPercentage(batVoltage);
        lastBatteryDropTime = now;
        return cachedBatteryPercentage;
    }

    smoothedBatteryVoltage = (0.25f * batVoltage) + (0.75f * smoothedBatteryVoltage);
    lastBatteryVoltage = smoothedBatteryVoltage;
    int targetPct = voltageToLipoPercentage(smoothedBatteryVoltage);

    // 3. 충전 상승 및 방전 하강 비대칭 슬루율 필터
    if (targetPct > cachedBatteryPercentage) {
        // 충전 시: 자연스럽게 목표 잔량으로 상승
        cachedBatteryPercentage = min(100, cachedBatteryPercentage + 1);
        lastBatteryDropTime = now;
    } else if (targetPct < cachedBatteryPercentage) {
        // 방전 시: 최소 2분당 최대 1%씩만 감쇄 (완전 방전 직전 3.40V 미만에서만 30초 허용)
        unsigned long minDropInterval = (smoothedBatteryVoltage < 3.40f) ? 30000UL : BATTERY_DROP_MIN_MS;
        if (now - lastBatteryDropTime >= minDropInterval) {
            cachedBatteryPercentage = max(0, cachedBatteryPercentage - 1);
            lastBatteryDropTime = now;
        }
    }

    return cachedBatteryPercentage;
#else
    return -1; // 배터리 ADC 분압 회로 미사용
#endif
}

float emaFilteredPitch = 0.0f;
bool emaFilterInitialized = false;

float applyAdaptivePitchFilter(float newPitch) {
    if (!emaFilterInitialized) {
        emaFilteredPitch = newPitch;
        emaFilterInitialized = true;
        for (int i = 0; i < FILTER_WINDOW_SIZE; i++) pitchBuffer[i] = newPitch;
        return emaFilteredPitch;
    }

    float diff = abs(newPitch - emaFilteredPitch);
    // [적응형 동적 가중치 - 지연 없는 즉각 반응]
    // - 빠르게 센서를 꺾을 때 (diff >= 3.0°): alpha = 0.85로 0.1초 만에 즉각 90도까지 추종
    // - 정지 상태/미세 움직임 (diff < 1.5°): alpha = 0.30으로 잔류 진동/I2C 노이즈 매끄럽게 흡수
    float alpha = (diff >= 3.5f) ? 0.85f : ((diff >= 1.5f) ? 0.55f : 0.30f);
    emaFilteredPitch = (alpha * newPitch) + ((1.0f - alpha) * emaFilteredPitch);

    pitchBuffer[filterIndex] = emaFilteredPitch;
    filterIndex = (filterIndex + 1) % FILTER_WINDOW_SIZE;
    if (filterIndex == 0) bufferFilled = true;

    return emaFilteredPitch;
}

float applyMovingAverageFilter(float newPitch) {
    return applyAdaptivePitchFilter(newPitch);
}

// 1.5초 대기 후 5초간 영점 보정 시작 트리거
void triggerZeroCalibration() {
    if (isVibrating) {
        stopVibration();
    }
    calibPhase = CALIB_PREPARING;
    calibPhaseStartTime = millis();
    calibAccumulatedAngle = 0.0f;
    calibSampleCount = 0;
    calibAccumGravX = 0.0f;
    calibAccumGravY = 0.0f;
    calibAccumGravZ = 0.0f;
    Serial.println("\n[영점보정] 요청 수신: 1.5초간 바른 자세를 준비하세요...");
}

// ===================================================================================
// 5. BLE 통신 콜백 및 명령 처리
// ===================================================================================
void restartBleAdvertisingSafely() {
    BLEAdvertising *pAdv = BLEDevice::getAdvertising();
    if (pAdv != nullptr) {
        pAdv->stop();
        pAdv->start();
    }
    if (pServer != nullptr) {
        pServer->startAdvertising();
    }
    lastAdvRestartTime = millis();
}

class ServerCallbacks: public BLEServerCallbacks {
    void onConnect(BLEServer* pServer) override {
        deviceConnected = true;
        Serial.println("[블루투스] PC 앱과 무선 연결 성공!");
        // 윈도우 OS가 백그라운드 GATT 핸들을 점유한 상태에서도 브라우저 재탐색이 가능하도록 loop()에서 광고 재개
        pendingAdvRestart = true;
    }
    void onDisconnect(BLEServer* pServer) override {
        deviceConnected = false;
        // 연결 해제 즉시 진동 정지 및 영점 측정 상태 초기화
        stopVibration();
        calibPhase = CALIB_IDLE;
        Serial.println("[블루투스] 무선 연결 해제 감지 -> 진동 즉시 정지 및 재탐색 광고 예약");
        pendingAdvRestart = true;
    }
};

void parseCommand(String cmd) {
    cmd.trim();
    if (cmd.length() == 0) return;

    Serial.printf("[명령수신] 수신된 명령: %s\n", cmd.c_str());

    if (cmd.startsWith("VIB:ON")) {
        int level = currentVibrationLevel;
        if (cmd.length() >= 8) level = cmd.substring(7).toInt();
        startVibration(level);
    } else if (cmd.startsWith("VIB:OFF")) {
        stopVibration();
    } else if (cmd.startsWith("SET:LVL:")) {
        currentVibrationLevel = constrain(cmd.substring(8).toInt(), 1, 5);
        if (isVibrating && vibCyclePhase == VIB_CYCLE_OUTPUT && kickstartDone) {
            applyMotorPwm(getDutyForLevel(currentVibrationLevel));
            if (!isVibrating) {
                applyMotorPwm(0);
            }
        }
        Serial.printf("[설정] 진동 세기 변경: %d단계\n", currentVibrationLevel);
    } else if (cmd == "TARE" || cmd == "CALIB" || cmd.startsWith("CALIB")) {
        triggerZeroCalibration(); // 1.5초 대기 후 5초간 영점 잡기
    } else if (cmd == "RESET" || cmd.startsWith("RESET")) {
        stopVibration();
        calibPhase = CALIB_IDLE;
        calibAccumulatedAngle = 0.0f;
        calibSampleCount = 0;
        calibAccumGravX = 0.0f;
        calibAccumGravY = 0.0f;
        calibAccumGravZ = 0.0f;
        hasRefGravity = false; // 새로운 자세 기준 벡터 자동 재캡처
        zeroOffsetAngle = 0.0f;
        pendingAdvRestart = true;
        Serial.println("[영점초기화] 측정 중지 및 영점 초기화 완료 (진동 즉시 정지 및 BLE 광고 갱신 예약)");
    }
}

class CommandCallbacks: public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *pCharacteristic) override {
        String rx = pCharacteristic->getValue();
        parseCommand(rx);
    }
};

// ===================================================================================
// 6. 클린 센서 샘플링 및 패킷 송신 함수
// ===================================================================================
void sampleAndSendCleanPosture(unsigned long currentMillis) {
    float filteredPitch = lastCleanFilteredPitch;

    if (isVibrating) {
        // [구간 3] 350ms 진동 휴지 직후 다중 클린 샘플링 (단일 I2C 0.0° 글리치로 인한 진동 끊김 방어)
        float validSum = 0.0f;
        int validCount = 0;
        for (int attempt = 0; attempt < 3; attempt++) {
            float samplePitch = 0.0f;
            if (readValidPitchFromBno(samplePitch)) {
                validSum += samplePitch;
                validCount++;
            }
            if (attempt < 2) delay(4);
        }

        if (validCount > 0) {
            bnoZeroFreezeCount = 0;
            float avgCleanPitch = validSum / validCount;
            emaFilteredPitch = avgCleanPitch;
            for (int i = 0; i < FILTER_WINDOW_SIZE; i++) {
                pitchBuffer[i] = avgCleanPitch;
            }
            filterIndex = 0;
            bufferFilled = true;
            hasValidCleanSample = true;
            filteredPitch = avgCleanPitch;
            lastCleanFilteredPitch = filteredPitch;
        } else {
            // 일시적 I2C 글리치 발생 시 0.0°를 잘못 보내 진동이 꺼지지 않도록 직전 유효 각도 유지
            bnoZeroFreezeCount++;
            if (bnoZeroFreezeCount >= 10) {
                bnoZeroFreezeCount = 0;
                recoverBno055IfFrozen();
            }
        }
    } else {
        // 평상시 연속 센싱 시: 유효성 검사 후 5구간 이동평균 필터 적용
        float rawPitch = 0.0f;
        if (readValidPitchFromBno(rawPitch)) {
            bnoZeroFreezeCount = 0;
            filteredPitch = applyMovingAverageFilter(rawPitch);
            hasValidCleanSample = true;
            lastCleanFilteredPitch = filteredPitch;
        } else {
            bnoZeroFreezeCount++;
            if (bnoZeroFreezeCount >= 30) {
                bnoZeroFreezeCount = 0;
                recoverBno055IfFrozen();
                if (readValidPitchFromBno(rawPitch)) {
                    filteredPitch = applyMovingAverageFilter(rawPitch);
                    hasValidCleanSample = true;
                    lastCleanFilteredPitch = filteredPitch;
                }
            } else if (hasValidCleanSample) {
                filteredPitch = lastCleanFilteredPitch;
            }
        }
    }

    // ---------------------------------------------------------------------------
    // [영점 보정 상태 머신: 1.5초 대기 ➔ 5초간 평균 측정]
    // ---------------------------------------------------------------------------
    String calibStatusStr = "IDLE";

    if (calibPhase == CALIB_PREPARING) {
        calibStatusStr = "WAITING";
        unsigned long elapsed = currentMillis - calibPhaseStartTime;
        if (elapsed >= CALIB_PREPARE_MS) {
            calibPhase = CALIB_MEASURING;
            calibPhaseStartTime = currentMillis;
            calibAccumulatedAngle = 0.0f;
            calibSampleCount = 0;
            Serial.println("[영점보정] >>> 1.5초 준비 완료! 5초간 영점 각도 측정 시작 (바른 자세 유지)");
        }
    } else if (calibPhase == CALIB_MEASURING) {
        calibStatusStr = "MEASURING";
        calibAccumulatedAngle += filteredPitch;
        calibSampleCount++;

        // 5초 영점 측정 구간 중력 벡터 누적 (정밀 3D 기준 영점 산출)
        imu::Vector<3> grav = bno.getVector(Adafruit_BNO055::VECTOR_GRAVITY);
        if (!isnan(grav.x()) && !isnan(grav.y()) && !isnan(grav.z())) {
            calibAccumGravX += grav.x();
            calibAccumGravY += grav.y();
            calibAccumGravZ += grav.z();
        }

        unsigned long elapsed = currentMillis - calibPhaseStartTime;
        if (elapsed >= CALIB_DURATION_MS) {
            if (calibSampleCount > 0) {
                zeroOffsetAngle = calibAccumulatedAngle / calibSampleCount;
                float gLen = sqrt(calibAccumGravX * calibAccumGravX + calibAccumGravY * calibAccumGravY + calibAccumGravZ * calibAccumGravZ);
                if (gLen > 0.1f) {
                    refGravityX = calibAccumGravX / gLen;
                    refGravityY = calibAccumGravY / gLen;
                    refGravityZ = calibAccumGravZ / gLen;
                    hasRefGravity = true;
                }
            } else {
                zeroOffsetAngle = filteredPitch;
            }
            // 필터 버퍼 및 현재 각도 즉시 0.0도로 재설정 (직전 측정 각도 잔류 및 웹 타이밍 지연 방어)
            filteredPitch = 0.0f;
            lastCleanFilteredPitch = 0.0f;
            emaFilteredPitch = 0.0f;
            for (int i = 0; i < FILTER_WINDOW_SIZE; i++) {
                pitchBuffer[i] = 0.0f;
            }
            filterIndex = 0;
            bufferFilled = true;
            calibPhase = CALIB_IDLE;
            calibStatusStr = "DONE";
            Serial.printf("[영점보정] ★ 영점 보정 완료! 3D 기준 자세 0.0° 확정 (총 %d회 측정 평균)\n",
                          calibSampleCount);

            // 보정 완료 햅틱 피드백: 기동 부스트 포함 짧은 진동 알림
            applyMotorPwm(255);
            delay(60);
            applyMotorPwm(getDutyForLevel(currentVibrationLevel));
            delay(120);
            applyMotorPwm(0);
            lastMotorOffTime = millis();
        }
    }

    // 센서 측정 각도 (영점 보정은 웹 클라이언트에서 단일 일관 적용)
    float calibratedPitch = filteredPitch;

    int battery = readBatteryPercentage();

    // 저전압 보호 (배터리 ADC 연결 시 0% ~ 10% 이하 과방전 구간에서 진동 차단, -1은 ADC 미연결)
    if (battery >= 0 && battery <= 10 && isVibrating) {
        stopVibration();
        Serial.println("[배터리] 잔량 부족(10% 이하)으로 진동이 제한됩니다.");
    }

    // 무선 BLE 송신용 경량 패킷 구성 (JSON)
    char packet[128];
    snprintf(packet, sizeof(packet),
             "{\"sensorAngle\":%.1f,\"rawAngle\":%.1f,\"battery\":%d,\"volt\":%.2f,\"vibrating\":%s,\"calib\":\"%s\"}",
             calibratedPitch, filteredPitch, battery, lastBatteryVoltage, isVibrating ? "true" : "false", calibStatusStr.c_str());

    if (deviceConnected && pNotifyCharacteristic != nullptr) {
        pNotifyCharacteristic->setValue((uint8_t*)packet, strlen(packet));
        pNotifyCharacteristic->notify();
    }

    // USB 시리얼 한글 로그 출력 (PC 시리얼 연결 시에만 1초 주기 절전 로깅, 배터리 단독 사용 시 CPU 낭비 방지)
    static unsigned long lastSerialPrintTime = 0;
    if (Serial && (currentMillis - lastSerialPrintTime >= 1000)) {
        lastSerialPrintTime = currentMillis;
        const char* calibKor = "대기중";
        if (calibStatusStr == "WAITING") calibKor = "준비중";
        else if (calibStatusStr == "MEASURING") calibKor = "측정중";
        else if (calibStatusStr == "DONE") calibKor = "완료";

        const char* vibKor = isVibrating ? "작동중" : "꺼짐";

        if (battery < 0) {
            Serial.printf("[센서] 측정각도: %.1f° | 원본각도: %.1f° | 배터리: 연결됨 | 진동: %s | 영점상태: %s\n",
                          calibratedPitch, filteredPitch, vibKor, calibKor);
        } else {
            Serial.printf("[센서] 측정각도: %.1f° | 원본각도: %.1f° | 배터리: %d%% (%.2fV) | 진동: %s | 영점상태: %s\n",
                          calibratedPitch, filteredPitch, battery, lastBatteryVoltage, vibKor, calibKor);
        }
    }
}

// ===================================================================================
// 7. Setup 초기화
// ===================================================================================
void setup() {
    #if defined(ESP32)
    setCpuFrequencyMhz(80); // 80MHz 저전력 클럭 설정 (BLE 100% 호환, CPU 소비 전류 ~45% 대폭 절감)
    // 미사용 Wi-Fi 하드웨어 및 클럭 완전 차단 (불필요한 12~15mA 대기 전력 완전 제거)
    esp_wifi_stop();
    esp_wifi_deinit();
    #endif

    Serial.begin(115200);
    delay(300);
    Serial.println("\n==============================================");
    Serial.println("[AlignCare] 스마트 목 자세 교정기 펌웨어 가동");
    Serial.println("==============================================");

    // 1. 모터 안전 초기화 및 D1(GPIO 3) 배터리 ADC 초기화
    initVibrationMotor();
    initBatteryAdc();

    // 2. D2(GPIO 4) 하드웨어 리셋 핀 초기화 및 BNO055 안정 부팅
    resetBno055Hardware();
    Wire.begin(I2C_SDA_PIN, I2C_SCL_PIN);
    Wire.setClock(I2C_FREQ_HZ);

    Serial.print("[자세센서] 센서 연결 확인 중... ");
    if (!bno.begin()) {
        Serial.print("1차 응답 없음 -> D2 하드웨어 리셋 재시도... ");
        resetBno055Hardware();
        if (!bno.begin()) {
            Serial.println("실패! 배선(SDA=D4, SCL=D5, RST=D2)과 전원을 확인하세요.");
            while (1) { delay(1000); }
        }
    }
    Serial.println("성공!");
    bno.setExtCrystalUse(true);
    bno.setMode(OPERATION_MODE_IMUPLUS); // 지자기 센서 OFF 6축 IMU 모드 (센서 전류 30% 감축)

    // 3. BLE 초기화 (충전 케이블 노이즈 극복 및 안정적 무선 연결을 위해 최대 송신 파워 적용)
    BLEDevice::init("AlignCare_Neck");
    BLEDevice::setMTU(247);
    #if defined(ESP_PWR_LVL_P9)
    BLEDevice::setPower(ESP_PWR_LVL_P9); // +9dBm: 충전 중 USB 전자기 노이즈 차폐 및 즉각 연결 보장
    #endif
    pServer = BLEDevice::createServer();
    pServer->setCallbacks(new ServerCallbacks());

    BLEService *pService = pServer->createService(SERVICE_UUID);

    pNotifyCharacteristic = pService->createCharacteristic(
        CHAR_NOTIFY_UUID,
        BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY
    );
    pNotifyCharacteristic->addDescriptor(new BLE2902());

    pCommandCharacteristic = pService->createCharacteristic(
        CHAR_COMMAND_UUID,
        BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR
    );
    pCommandCharacteristic->setCallbacks(new CommandCallbacks());

    pService->start();

    // BLE 광고 설정 (윈도우 및 크롬 브라우저 초고속 무선 페어링 응답 보장)
    BLEAdvertising *pAdv = BLEDevice::getAdvertising();
    pAdv->addServiceUUID(SERVICE_UUID);
    pAdv->setScanResponse(true);
    pAdv->setMinPreferred(0x06); // 7.5ms
    pAdv->setMaxPreferred(0x12); // 22.5ms
    BLEDevice::startAdvertising();

    Serial.println("[블루투스] 'AlignCare_Neck' 무선 연결 대기 중...");
    lastSendTime = millis();
}

// ==========================================
// 8. Loop 실행 루틴
// ==========================================
void loop() {
    unsigned long currentMillis = millis();

    // 1. 진동 모터 안전 타이머 검사
    checkVibrationSafety();

    // 2. 시분할(Time-Division) 진동-센싱 제어 루틴 ("징— 0.7초 / 쉬고 0.35초")
    if (isVibrating) {
        if (vibCyclePhase == VIB_CYCLE_OUTPUT) {
            unsigned long phaseElapsed = currentMillis - vibPhaseStartTime;

            // 첫 60ms 기동 부스트 완료 후 설정된 진동 세기(1~5단계) 출력으로 전환
            if (!kickstartDone && phaseElapsed >= VIB_KICKSTART_MS) {
                kickstartDone = true;
                applyMotorPwm(getDutyForLevel(currentVibrationLevel));
                if (!isVibrating) {
                    applyMotorPwm(0);
                }
            }

            // [구간 1] 진동 출력 구간 (700ms): 모터 ON, 센서(IMU) 수집 중지 (Pause/Hold)
            if (phaseElapsed >= VIB_ON_DURATION_MS) {
                // 700ms 경과 -> 모터 즉시 차단 후 안정화 대기 구간(350ms) 진입
                applyMotorPwm(0);
                vibCyclePhase = VIB_CYCLE_STABILIZE;
                vibPhaseStartTime = currentMillis;
            }
        } else if (vibCyclePhase == VIB_CYCLE_STABILIZE) {
            // [구간 2] 안정화 대기 구간 (350ms): 모터 OFF, 잔여 기계적 진동 완전 감쇄 대기
            if (currentMillis - vibPhaseStartTime >= VIB_STABILIZE_MS) {
                // [구간 3] 센서 샘플링 구간 (즉시): 노이즈 없는 클린 데이터 다중 계측 및 전송
                sampleAndSendCleanPosture(currentMillis);

                // 샘플링 직후 아직 진동 상태가 유지 중이면 다시 700ms 진동 출력 구간 시작 (첫 60ms 기동 부스트 포함)
                // (만약 자세가 고쳐졌다면 PC에서 패킷 수신 즉시 VIB:OFF를 보내 stopVibration()이 호출됨)
                if (isVibrating) {
                    int targetDuty = getDutyForLevel(currentVibrationLevel);
                    kickstartDone = (targetDuty >= 255);
                    applyMotorPwm((targetDuty <= 100) ? 180 : 255);
                    if (!isVibrating) {
                        applyMotorPwm(0);
                    } else {
                        vibCyclePhase = VIB_CYCLE_OUTPUT;
                        vibPhaseStartTime = millis();
                    }
                }
            }
        }
    } else {
        // 평상시 (모터 OFF): BLE 연결 시 200ms(5Hz) 정주기 전송, 미연결 대기 시 500ms(2Hz) 절전 센싱
        unsigned long interval = deviceConnected ? SEND_INTERVAL_MS : 500;
        if (currentMillis - lastSendTime >= interval) {
            lastSendTime = currentMillis;
            sampleAndSendCleanPosture(currentMillis);
        }
    }

    // 3. BLE 재연결 및 지연된 광고 재개 처리 (BLE 콜백 태스크가 아닌 loop 컨텍스트에서 안전 수행)
    if (pendingAdvRestart) {
        pendingAdvRestart = false;
        restartBleAdvertisingSafely();
    }
    if (!deviceConnected && oldDeviceConnected) {
        if (isVibrating) {
            stopVibration();
        }
        delay(60);
        restartBleAdvertisingSafely();
        Serial.println("[블루투스] 연결 해제 -> 무선 검색 대기 재시작");
        oldDeviceConnected = deviceConnected;
    }
    if (deviceConnected && !oldDeviceConnected) {
        oldDeviceConnected = deviceConnected;
    }
    // 미연결 상태에서 광고가 중단되지 않도록 3초마다 주기적 광고 갱신 (리셋 버튼 없이 상시 검색 보장)
    if (!deviceConnected && (currentMillis - lastAdvRestartTime >= 3000)) {
        restartBleAdvertisingSafely();
    }

    // 4. USB 시리얼 수동 테스트 (VIB:ON, VIB:OFF, TARE, CALIB)
    if (Serial.available()) {
        String cmd = Serial.readStringUntil('\n');
        parseCommand(cmd);
    }

    // 5. FreeRTOS 유휴 태스크 양보 및 CPU 동적 전력 절감 (5ms: 100ms 센싱에 영향 없이 100% CPU 스핀락 제거)
    delay(5);
}
