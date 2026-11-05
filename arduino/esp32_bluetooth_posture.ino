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
 *    - 워치독 안전 보호 (2.8초): 앱 종료/초기화/단선 시 진동 상태가 유지되지 않고 즉시 모터 정지
 * 4. [배터리 보호] Li-Po 분압 계측 + 10% 이하 과방전 보호
 * 5. [양방향 통신 및 무중단 재검색] BLE(Notify/Write) 100% 무선 블루투스 연결 (기기명: AlignCare_Neck)
 *    - 시스템 초기화/종료 후 보드 리셋 버튼을 누르지 않아도 즉시 BLE 재검색(Advertising) 복구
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

// ===================================================================================
// 1. 하드웨어 핀 및 상수 정의
// ===================================================================================
#define SEND_INTERVAL_MS        100   // 평상시 데이터 송신 주기: 100ms (10Hz)
#define VIB_ON_DURATION_MS      700   // 1구간: 진동 출력 구간 (0.7초 "징—", 모터 ON / 센서 Hold)
#define VIB_STABILIZE_MS        350   // 2구간: 안정화 휴지 구간 (0.35초 "쉬고", 모터 OFF / 잔진동 완전 감쇄)
#define VIB_KICKSTART_MS        60    // 초기 기동 부스트 (첫 60ms 동안 최대 출력 255로 모터 정지 마찰력 극복)
#define MAX_VIB_SAFETY_MS       30000 // 최대 진동 안전 타이머 (30초)
#define VIB_WATCHDOG_TIMEOUT_MS 2800  // 웹앱 종료/단선 시 진동 유지 방지를 위한 명령 워치독 타이머 (2.8초)

#define CALIB_PREPARE_MS        1500  // 영점 보정 준비 대기 시간 (1.5초)
#define CALIB_DURATION_MS       5000  // 영점 보정 실제 측정 시간 (5초)

#define PIN_MOTOR_PWM           5     // 진동 모터 PWM 제어 핀: XIAO D3 (GPIO 5, S8050 베이스)
#define PIN_BNO_RST             4     // BNO055 하드웨어 리셋 핀: XIAO D2 (GPIO 4, Active-LOW)
#define HAS_BATTERY_ADC         1     // 회로 v2.1: D1(GPIO 3) 100kΩ+100kΩ 1:1 분압 배터리 계측 활성화
#define PIN_BATTERY_ADC         3     // 배터리 잔량 ADC 측정 핀: XIAO D1 (GPIO 3, D0 아님 주의)
#define BATTERY_DIVIDER_RATIO   2.0f  // R1(100kΩ) + R2(100kΩ) 1:1 분압 (배터리 전압 ÷ 2 입력)
#define BATTERY_MIN_VOLTAGE     3.30f // 3.7V Li-Po 방전 종지 기준 전압 (0%)
#define BATTERY_MAX_VOLTAGE     4.15f // 3.7V Li-Po 완충 안정 전압 기준 (100%, 충전 중 최대 4.20V)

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
bool deviceConnected = false;
bool oldDeviceConnected = false;
unsigned long lastAdvRestartTime = 0;

// 각도 필터 및 영점 보정 변수
float pitchBuffer[FILTER_WINDOW_SIZE] = {0};
int filterIndex = 0;
bool bufferFilled = false;
bool hasValidCleanSample = false;
float zeroOffsetAngle = 0.0f;        // 확정된 영점 오프셋 각도
float lastCleanFilteredPitch = 0.0f; // 진동 중 Hold 및 글리치 방어에 사용할 마지막 클린 필터 각도

// 2단계 영점 보정 상태 머신 (1.5초 대기 -> 5초간 평균 측정)
enum CalibPhase {
    CALIB_IDLE,       // 대기 상태 (일반 모니터링)
    CALIB_PREPARING,  // 1.5초 준비 대기 중
    CALIB_MEASURING   // 5초간 측정 평균 계산 중
};

CalibPhase calibPhase = CALIB_IDLE;
unsigned long calibPhaseStartTime = 0;
float calibAccumulatedAngle = 0.0f;
int calibSampleCount = 0;

// 시분할(Time-Division) 진동-센싱 상태 머신
enum VibCyclePhase {
    VIB_CYCLE_IDLE,       // 평상시 (모터 OFF, 100ms 주기 연속 센싱)
    VIB_CYCLE_OUTPUT,     // 진동 출력 구간 (700ms: 모터 ON, IMU 수집 중지/Hold)
    VIB_CYCLE_STABILIZE   // 안정화 대기 구간 (350ms: 모터 OFF, 잔여 진동 완전 감쇄 후 샘플링)
};

VibCyclePhase vibCyclePhase = VIB_CYCLE_IDLE;
unsigned long vibPhaseStartTime = 0;
unsigned long vibrationAlertStartTime = 0;
unsigned long lastVibCommandTime = 0; // PC 웹앱으로부터 마지막 VIB:ON 명령을 수신한 시각
int currentVibrationLevel = 3;        // 진동 세기 (1~5단계)
bool isVibrating = false;             // 진동 피드백 시퀀스 활성 여부 (PC에서 VIB:ON ~ VIB:OFF 사이)
bool kickstartDone = false;           // 매 진동 펄스 시작 시 60ms 최대 출력 기동 부스트 완료 여부
unsigned long lastSendTime = 0;

// 함수 선언
void startVibration(int level);
void stopVibration();
void triggerZeroCalibration();
void sampleAndSendCleanPosture(unsigned long currentMillis);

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
    const int dutyTable[6] = {0, 160, 185, 210, 235, 255};
    return dutyTable[lv];
}

// 진동 피드백 시퀀스 시작 (700ms 출력 구간 진입 + 첫 60ms 기동 부스트)
void startVibration(int level) {
    currentVibrationLevel = constrain(level, 1, 5);
    unsigned long now = millis();
    lastVibCommandTime = now;

    // 이미 진동 시퀀스가 돌고 있는 경우 리듬이 끊기지 않도록 단계와 워치독 타이머만 갱신
    if (isVibrating) {
        if (vibCyclePhase == VIB_CYCLE_OUTPUT && kickstartDone) {
            applyMotorPwm(getDutyForLevel(currentVibrationLevel));
        }
        return;
    }

    int targetDuty = getDutyForLevel(currentVibrationLevel);
    isVibrating = true;
    vibCyclePhase = VIB_CYCLE_OUTPUT;
    vibPhaseStartTime = now;
    vibrationAlertStartTime = now;

    // 정지 마찰력을 즉시 이겨내도록 첫 60ms 동안 최대 출력(255)으로 기동 부스트 시작
    kickstartDone = (targetDuty >= 255);
    applyMotorPwm(255);

    Serial.printf("[모터] 알람 진동 시작: %d단계 (출력값 %d) - 0.7초 울림 / 0.35초 멈춤 반복\n", currentVibrationLevel, targetDuty);
}

// 진동 피드백 즉시 완전 정지 (자세 교정 완료, 초기화, 또는 연결 종료 시)
void stopVibration() {
    applyMotorPwm(0);
    digitalWrite(PIN_MOTOR_PWM, LOW);
    isVibrating = false;
    kickstartDone = false;
    vibCyclePhase = VIB_CYCLE_IDLE;
    vibPhaseStartTime = 0;
    vibrationAlertStartTime = 0;
    lastVibCommandTime = 0;
    lastSendTime = millis(); // 평상시 100ms 센싱 타이머 리셋
    Serial.println("[모터] 진동 정지 -> 평상시 연속 측정 복귀");
}

void checkVibrationSafety() {
    if (!isVibrating) return;
    unsigned long now = millis();
    // 1. 연결 해제 시 즉시 차단
    if (!deviceConnected && lastVibCommandTime > 0 && (now - lastVibCommandTime >= 1500)) {
        Serial.println("[안전보호] 블루투스 연결 해제로 진동을 즉시 종료합니다.");
        stopVibration();
        return;
    }
    // 2. 웹앱 종료/초기화 시 워치독 타이머(2.8초) 만료로 즉시 차단 (진동 상태에서 종료 시 계속 울리는 현상 방지)
    if (lastVibCommandTime > 0 && (now - lastVibCommandTime >= VIB_WATCHDOG_TIMEOUT_MS)) {
        Serial.println("[안전보호] 진동 유지 명령 수신 중단(앱 종료/초기화) 감지 -> 진동을 즉시 정지합니다.");
        stopVibration();
        return;
    }
    // 3. 최대 연속 진동 안전 타이머 (30초)
    if (now - vibrationAlertStartTime >= MAX_VIB_SAFETY_MS) {
        Serial.println("[안전보호] 진동 최대 안전 타이머(30초) 만료로 자동 차단되었습니다.");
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
        Serial.println("[자세센서] 강제 재시작 및 초기화 완료");
    }
}

bool readValidPitchFromBno(float &outPitch) {
    sensors_event_t event;
    bno.getEvent(&event, Adafruit_BNO055::VECTOR_EULER);
    // BNO055 오일러 각: x=Heading, y=Roll, z=Pitch
    float rawX = event.orientation.x;
    float rawY = event.orientation.y;
    float rawZ = event.orientation.z;

    if (isnan(rawX) || isnan(rawY) || isnan(rawZ) ||
        (rawX == 0.0f && rawY == 0.0f && rawZ == 0.0f)) {
        return false;
    }

    outPitch = (abs(rawZ) > abs(rawY)) ? rawZ : rawY;
    return true;
}

float smoothedBatteryVoltage = 0.0f;
bool batteryFilterInitialized = false;
float lastBatteryVoltage = 0.0f;

void initBatteryAdc() {
#if HAS_BATTERY_ADC
    pinMode(PIN_BATTERY_ADC, INPUT);
    analogReadResolution(12);
    analogSetAttenuation(ADC_11db); // ESP32-C3 0~2500mV eFuse 보정 영역 (완충 4.2V ÷ 2 = 2.1V 수용)
    (void)analogReadMilliVolts(PIN_BATTERY_ADC); // 초기 샘플앤홀드 커패시터 안정화
#endif
}

int readBatteryPercentage() {
#if HAS_BATTERY_ADC
    (void)analogReadMilliVolts(PIN_BATTERY_ADC);
    uint32_t sumMv = 0;
    const int sampleCount = 8;
    for (int i = 0; i < sampleCount; i++) {
        sumMv += analogReadMilliVolts(PIN_BATTERY_ADC);
    }

    float pinVoltage = (sumMv / (float)sampleCount) / 1000.0f;
    float batVoltage = pinVoltage * BATTERY_DIVIDER_RATIO;

    if (batVoltage < 1.0f) {
        lastBatteryVoltage = batVoltage;
        return -1;
    }

    if (!batteryFilterInitialized) {
        smoothedBatteryVoltage = batVoltage;
        batteryFilterInitialized = true;
    } else {
        smoothedBatteryVoltage = (0.15f * batVoltage) + (0.85f * smoothedBatteryVoltage);
    }
    lastBatteryVoltage = smoothedBatteryVoltage;

    int percentage = (int)roundf(((smoothedBatteryVoltage - BATTERY_MIN_VOLTAGE) /
                                  (BATTERY_MAX_VOLTAGE - BATTERY_MIN_VOLTAGE)) * 100.0f);
    return constrain(percentage, 0, 100);
#else
    return -1;
#endif
}

float applyMovingAverageFilter(float newPitch) {
    pitchBuffer[filterIndex] = newPitch;
    filterIndex = (filterIndex + 1) % FILTER_WINDOW_SIZE;
    if (filterIndex == 0) bufferFilled = true;

    int count = bufferFilled ? FILTER_WINDOW_SIZE : filterIndex;
    float sum = 0.0f;
    for (int i = 0; i < count; i++) {
        sum += pitchBuffer[i];
    }
    return (sum / count);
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
    Serial.println("\n[영점보정] 요청 수신: 1.5초간 바른 자세를 준비하세요...");
}

// ===================================================================================
// 5. BLE 통신 콜백 및 명령 처리 (보드 리셋 없이도 언제든 재탐색 가능하도록 개선)
// ===================================================================================
void restartBleAdvertisingSafely() {
    BLEAdvertising *pAdv = BLEDevice::getAdvertising();
    if (pAdv != nullptr) {
        pAdv->start();
    }
    BLEDevice::startAdvertising();
    lastAdvRestartTime = millis();
}

class ServerCallbacks: public BLEServerCallbacks {
    void onConnect(BLEServer* pServer) override {
        deviceConnected = true;
        // 윈도우 OS에서 이전 탭의 유령 GATT 핸들을 잡고 있는 상태에서도 새 탭에서 검색 가능하도록 광고 유지
        restartBleAdvertisingSafely();
        Serial.println("[블루투스] PC 앱과 무선 연결 성공!");
    }
    void onDisconnect(BLEServer* pServer) override {
        deviceConnected = false;
        // 연결 해제 즉시 진동 모터를 끄고 즉시 BLE 광고(Advertising)를 재시작하여 리셋 버튼 없이 재탐색 보장
        stopVibration();
        restartBleAdvertisingSafely();
        Serial.println("[블루투스] 무선 연결 해제 감지 -> 모터 즉시 정지 및 재검색 광고 시작");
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
    } else if (cmd == "RESET" || cmd.startsWith("RESET")) {
        stopVibration();
        calibPhase = CALIB_IDLE;
        zeroOffsetAngle = 0.0f;
        restartBleAdvertisingSafely();
        Serial.println("[시스템초기화] 진동 정지, 영점 초기화 및 BLE 광고 갱신 완료");
    } else if (cmd.startsWith("SET:LVL:")) {
        currentVibrationLevel = constrain(cmd.substring(8).toInt(), 1, 5);
        if (isVibrating && vibCyclePhase == VIB_CYCLE_OUTPUT && kickstartDone) {
            applyMotorPwm(getDutyForLevel(currentVibrationLevel));
        }
        Serial.printf("[설정] 진동 세기 변경: %d단계\n", currentVibrationLevel);
    } else if (cmd == "TARE" || cmd == "CALIB" || cmd.startsWith("CALIB")) {
        triggerZeroCalibration(); // 1.5초 대기 후 5초간 영점 잡기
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
            for (int i = 0; i < FILTER_WINDOW_SIZE; i++) {
                pitchBuffer[i] = avgCleanPitch;
            }
            filterIndex = 0;
            bufferFilled = true;
            hasValidCleanSample = true;
            filteredPitch = avgCleanPitch;
            lastCleanFilteredPitch = filteredPitch;
        } else {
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

        unsigned long elapsed = currentMillis - calibPhaseStartTime;
        if (elapsed >= CALIB_DURATION_MS) {
            if (calibSampleCount > 0) {
                zeroOffsetAngle = calibAccumulatedAngle / calibSampleCount;
            } else {
                zeroOffsetAngle = filteredPitch;
            }
            calibPhase = CALIB_IDLE;
            calibStatusStr = "DONE";
            Serial.printf("[영점보정] ★ 영점 보정 완료! 기준 각도: %.1f도 (총 %d회 측정 평균)\n",
                          zeroOffsetAngle, calibSampleCount);

            // 보정 완료 햅틱 피드백: 기동 부스트 포함 짧은 진동 알림
            applyMotorPwm(255);
            delay(60);
            applyMotorPwm(getDutyForLevel(3));
            delay(120);
            applyMotorPwm(0);
        }
    }

    // 센서 측정 각도 (영점 보정은 웹 클라이언트에서 단일 일관 적용)
    float calibratedPitch = filteredPitch;

    int battery = readBatteryPercentage();

    // 저전압 보호 (단, ADC 미연결/개발 테스트 환경으로 0%가 찍힐 때는 진동 차단 해제)
    if (battery > 0 && battery <= 10 && isVibrating) {
        stopVibration();
        Serial.println("[배터리] 잔량 부족(10% 이하)으로 진동이 제한됩니다.");
    }

    // 무선 BLE 송신용 경량 패킷 구성 (JSON)
    char packet[100];
    snprintf(packet, sizeof(packet),
             "{\"sensorAngle\":%.1f,\"rawAngle\":%.1f,\"battery\":%d,\"vibrating\":%s,\"calib\":\"%s\"}",
             calibratedPitch, filteredPitch, battery, isVibrating ? "true" : "false", calibStatusStr.c_str());

    if (deviceConnected && pNotifyCharacteristic != nullptr) {
        pNotifyCharacteristic->setValue((uint8_t*)packet, strlen(packet));
        pNotifyCharacteristic->notify();
    }

    // USB 시리얼 한글 로그 출력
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

// ===================================================================================
// 7. Setup 초기화
// ===================================================================================
void setup() {
    Serial.begin(115200);
    delay(500);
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

    // 3. BLE 초기화 (윈도우 GATT 핸드셰이크 및 MTU 확장, 최대 송신 출력 설정)
    BLEDevice::init("AlignCare_Neck");
    BLEDevice::setMTU(247);
    #ifdef ESP_PWR_LVL_P9
    BLEDevice::setPower(ESP_PWR_LVL_P9);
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

    // BLE 기본 광고 패킷 31바이트 초과 및 ESP32 Core 3.x 비동기 광고 버그 방지
    BLEAdvertising *pAdv = BLEDevice::getAdvertising();
    pAdv->addServiceUUID(SERVICE_UUID);
    pAdv->setScanResponse(true);
    pAdv->setMinPreferred(0x06);
    pAdv->setMaxPreferred(0x12);
    restartBleAdvertisingSafely();

    Serial.println("[블루투스] 'AlignCare_Neck' 무선 연결 대기 중...");
    lastSendTime = millis();
}

// ==========================================
// 8. Loop 실행 루틴
// ==========================================
void loop() {
    unsigned long currentMillis = millis();

    // 1. 진동 모터 안전 타이머 및 워치독 검사
    checkVibrationSafety();

    // 2. 시분할(Time-Division) 진동-센싱 제어 루틴 ("징— 0.7초 / 쉬고 0.35초")
    if (isVibrating) {
        if (vibCyclePhase == VIB_CYCLE_OUTPUT) {
            unsigned long phaseElapsed = currentMillis - vibPhaseStartTime;

            // 첫 60ms 기동 부스트 완료 후 설정된 진동 세기(1~5단계) 출력으로 전환
            if (!kickstartDone && phaseElapsed >= VIB_KICKSTART_MS) {
                kickstartDone = true;
                applyMotorPwm(getDutyForLevel(currentVibrationLevel));
            }

            // [구간 1] 진동 출력 구간 (700ms): 모터 ON, 센서(IMU) 수집 중지 (Pause/Hold)
            if (phaseElapsed >= VIB_ON_DURATION_MS) {
                applyMotorPwm(0);
                vibCyclePhase = VIB_CYCLE_STABILIZE;
                vibPhaseStartTime = currentMillis;
            }
        } else if (vibCyclePhase == VIB_CYCLE_STABILIZE) {
            // [구간 2] 안정화 대기 구간 (350ms): 모터 OFF, 잔여 기계적 진동 완전 감쇄 대기
            if (currentMillis - vibPhaseStartTime >= VIB_STABILIZE_MS) {
                // [구간 3] 센서 샘플링 구간 (즉시): 노이즈 없는 클린 데이터 다중 계측 및 전송
                sampleAndSendCleanPosture(currentMillis);

                if (isVibrating) {
                    int targetDuty = getDutyForLevel(currentVibrationLevel);
                    kickstartDone = (targetDuty >= 255);
                    applyMotorPwm(255);
                    vibCyclePhase = VIB_CYCLE_OUTPUT;
                    vibPhaseStartTime = millis();
                }
            }
        }
    } else {
        // 평상시 (모터 OFF): 100ms 정주기 연속 센싱 및 송신
        if (currentMillis - lastSendTime >= SEND_INTERVAL_MS) {
            lastSendTime = currentMillis;
            sampleAndSendCleanPosture(currentMillis);
        }
    }

    // 3. BLE 재연결 및 광고 유지 관리 (보드 리셋 없이도 언제든 블루투스 재탐색 가능하도록 주기적 광고 보장)
    if (!deviceConnected && oldDeviceConnected) {
        if (isVibrating) {
            stopVibration();
        }
        delay(80);
        restartBleAdvertisingSafely();
        Serial.println("[블루투스] 연결 해제 -> 무선 검색 대기 재시작");
        oldDeviceConnected = deviceConnected;
    }
    if (deviceConnected && !oldDeviceConnected) {
        oldDeviceConnected = deviceConnected;
    }
    // 미연결 상태에서 광고가 중단되는 경우를 방지하기 위해 3초마다 광고 상태 보강
    if (!deviceConnected && (currentMillis - lastAdvRestartTime >= 3000)) {
        restartBleAdvertisingSafely();
    }

    // 4. USB 시리얼 수동 테스트 (VIB:ON, VIB:OFF, RESET, TARE, CALIB)
    if (Serial.available()) {
        String cmd = Serial.readStringUntil('\n');
        parseCommand(cmd);
    }
}
