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
 *    - 3단계: 완료 시 기준 영점 오프셋(0°) 확정 및 모터 0.15초 살짝 울림 피드백
 * 2. [자세 센싱] BNO055 내장 퓨전 오일러 각(Pitch) 판독 + 5구간 이동평균 필터
 * 3. [시분할(Time-Division) 진동 제어 및 진동 노이즈 차단]
 *    - 진동 출력 구간 (300ms) : 모터 ON, 센서(IMU) 수집 중지 (Pause/Hold) -> 촉각 경고 전달 및 노이즈 유입 차단
 *    - 안정화 대기 구간 (100ms): 모터 OFF, 센서(IMU) 대기 (Stabilizing) -> 모터 차단 직후 기계적 잔여 진동 감쇄
 *    - 센서 샘플링 구간 (즉시) : 모터 OFF 상태에서 노이즈 없는 클린 데이터 1회 샘플링 및 전송 (자세 교정 판정)
 * 4. [배터리 보호] Li-Po 분압 계측 + 10% 이하 과방전 보호
 * 5. [양방향 통신] BLE(Notify/Write) 100% 무선 블루투스 연결 (기기명: AlignCare_Neck)
 * 
 * [배선 가이드 (XIAO ESP32-C3 기준)]
 * - BNO055 SDA : GPIO 6 (일반 ESP32: GPIO 21)
 * - BNO055 SCL : GPIO 7 (일반 ESP32: GPIO 22)
 * - BNO055 VIN : 3.3V / GND : GND
 * - 진동 모터  : GPIO 2 (일반 ESP32: GPIO 2)
 * - 배터리 ADC : GPIO 0 (1:1 분압 저항 측정)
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
#define VIB_ON_DURATION_MS      300   // 1구간: 진동 출력 구간 (300ms, 모터 ON / 센서 Hold)
#define VIB_STABILIZE_MS        100   // 2구간: 안정화 대기 구간 (100ms, 모터 OFF / 잔진동 감쇄)
#define MAX_VIB_SAFETY_MS       30000 // 비정상 연결 끊김 대비 최대 진동 안전 타이머 (30초)

#define CALIB_PREPARE_MS        1500  // 영점 보정 준비 대기 시간 (1.5초)
#define CALIB_DURATION_MS       5000  // 영점 보정 실제 측정 시간 (5초)

#define PIN_MOTOR_PWM           2     // 진동 모터 제어 핀 (XIAO: D0)
#define PIN_BATTERY_ADC         0     // 배터리 ADC 측정 핀 (XIAO: D2)

#define I2C_SDA_PIN             6     // I2C SDA
#define I2C_SCL_PIN             7     // I2C SCL
#define I2C_FREQ_HZ             400000// 400kHz 고속 I2C

#define FILTER_WINDOW_SIZE      5     // 이동평균 필터 크기
#define PWM_FREQ                5000  // 모터 PWM 주파수 (5kHz)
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

// 각도 필터 및 영점 보정 변수
float pitchBuffer[FILTER_WINDOW_SIZE] = {0};
int filterIndex = 0;
bool bufferFilled = false;
float zeroOffsetAngle = 0.0f;      // 확정된 영점 오프셋 각도
float lastCleanFilteredPitch = 0.0f; // 진동 중 Hold할 마지막 클린 필터 각도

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
// [300ms 진동 ON (센서 Hold)] -> [100ms 모터 OFF (안정화 대기)] -> [즉시 클린 1회 샘플링 & 전송]
enum VibCyclePhase {
    VIB_CYCLE_IDLE,       // 평상시 (모터 OFF, 100ms 주기 연속 센싱)
    VIB_CYCLE_OUTPUT,     // 진동 출력 구간 (300ms: 모터 ON, IMU 수집 중지/Hold)
    VIB_CYCLE_STABILIZE   // 안정화 대기 구간 (100ms: 모터 OFF, 잔여 진동 감쇄 후 즉시 샘플링)
};

VibCyclePhase vibCyclePhase = VIB_CYCLE_IDLE;
unsigned long vibPhaseStartTime = 0;
unsigned long vibrationAlertStartTime = 0;
int currentVibrationLevel = 3;   // 진동 세기 (1~5단계)
bool isVibrating = false;        // 진동 피드백 시퀀스 활성 여부 (PC에서 VIB:ON ~ VIB:OFF 사이)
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
    #if ESP_ARDUINO_VERSION >= ESP_ARDUINO_VERSION_VAL(3, 0, 0)
        ledcAttach(PIN_MOTOR_PWM, PWM_FREQ, PWM_RESOLUTION);
        ledcWrite(PIN_MOTOR_PWM, 0);
    #else
        ledcSetup(0, PWM_FREQ, PWM_RESOLUTION);
        ledcAttachPin(PIN_MOTOR_PWM, 0);
        ledcWrite(0, 0);
    #endif
}

void applyMotorPwm(int duty) {
    #if ESP_ARDUINO_VERSION >= ESP_ARDUINO_VERSION_VAL(3, 0, 0)
        ledcWrite(PIN_MOTOR_PWM, duty);
    #else
        ledcWrite(0, duty);
    #endif
}

int getDutyForLevel(int level) {
    int lv = constrain(level, 1, 5);
    const int dutyTable[6] = {0, 65, 110, 160, 210, 255};
    return dutyTable[lv];
}

// 진동 피드백 시퀀스 시작 (300ms 출력 구간 진입)
void startVibration(int level) {
    currentVibrationLevel = constrain(level, 1, 5);
    int duty = getDutyForLevel(currentVibrationLevel);

    applyMotorPwm(duty);
    isVibrating = true;
    vibCyclePhase = VIB_CYCLE_OUTPUT;
    unsigned long now = millis();
    vibPhaseStartTime = now;
    vibrationAlertStartTime = now;

    Serial.printf("[MOTOR] 시분할 진동 시작: %d단계 (PWM %d) - 300ms ON (센서 Hold)\n", currentVibrationLevel, duty);
}

// 진동 피드백 즉시 완전 정지 (자세 교정 완료 시)
void stopVibration() {
    applyMotorPwm(0);
    isVibrating = false;
    vibCyclePhase = VIB_CYCLE_IDLE;
    vibPhaseStartTime = 0;
    vibrationAlertStartTime = 0;
    lastSendTime = millis(); // 평상시 100ms 센싱 타이머 리셋
    Serial.println("[MOTOR] 진동 정지 -> 평상시 연속 센싱 복귀");
}

void checkVibrationSafety() {
    if (isVibrating && (millis() - vibrationAlertStartTime >= MAX_VIB_SAFETY_MS)) {
        Serial.println("[SAFETY] 진동 최대 안전 타이머(30초) 만료로 자동 차단되었습니다.");
        stopVibration();
    }
}

// ===================================================================================
// 4. 배터리 계측 및 이동평균 필터
// ===================================================================================
int readBatteryPercentage() {
    int raw = analogRead(PIN_BATTERY_ADC);
    float voltage = (raw / 4095.0f) * 3.3f * 2.0f;
    int percentage = (int)(((voltage - 3.3f) / (4.2f - 3.3f)) * 100.0f);
    return constrain(percentage, 0, 100);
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
    Serial.println("\n[CALIB] 영점 보정 요청 수신: 1.5초간 바른 자세를 준비하세요...");
}

// ===================================================================================
// 5. BLE 통신 콜백 및 명령 처리
// ===================================================================================
class ServerCallbacks: public BLEServerCallbacks {
    void onConnect(BLEServer* pServer) {
        deviceConnected = true;
        Serial.println("[BLE] PC 앱과 연결됨");
    }
    void onDisconnect(BLEServer* pServer) {
        deviceConnected = false;
        Serial.println("[BLE] 연결 해제됨 -> 진동 즉시 차단");
        stopVibration();
    }
};

void parseCommand(String cmd) {
    cmd.trim();
    if (cmd.length() == 0) return;

    Serial.printf("[COMMAND] 수신된 명령: %s\n", cmd.c_str());

    if (cmd.startsWith("VIB:ON")) {
        int level = currentVibrationLevel;
        if (cmd.length() >= 8) level = cmd.substring(7).toInt();
        startVibration(level);
    } else if (cmd.startsWith("VIB:OFF")) {
        stopVibration();
    } else if (cmd.startsWith("SET:LVL:")) {
        currentVibrationLevel = constrain(cmd.substring(8).toInt(), 1, 5);
        Serial.printf("[CONFIG] 진동 세기 설정: %d단계\n", currentVibrationLevel);
    } else if (cmd == "TARE" || cmd == "CALIB" || cmd.startsWith("CALIB")) {
        triggerZeroCalibration(); // 1.5초 대기 후 5초간 영점 잡기
    }
}

class CommandCallbacks: public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *pCharacteristic) {
        String rx = pCharacteristic->getValue().c_str();
        parseCommand(rx);
    }
};

// ===================================================================================
// 6. 클린 센서 샘플링 및 패킷 송신 함수
// ===================================================================================
void sampleAndSendCleanPosture(unsigned long currentMillis) {
    sensors_event_t event;
    bno.getEvent(&event, Adafruit_BNO055::VECTOR_EULER);
    float rawPitch = event.orientation.y;

    float filteredPitch;
    if (isVibrating) {
        // [구간 3] 시분할 클린 1회 샘플링 시: 이전 주기의 불량 각도 잔상이 남지 않도록 즉시 현재 클린 각도로 버퍼 동기화
        for (int i = 0; i < FILTER_WINDOW_SIZE; i++) {
            pitchBuffer[i] = rawPitch;
        }
        filterIndex = 0;
        bufferFilled = true;
        filteredPitch = rawPitch;
    } else {
        // 평상시 연속 센싱 시: 5구간 이동평균 필터 적용
        filteredPitch = applyMovingAverageFilter(rawPitch);
    }
    lastCleanFilteredPitch = filteredPitch;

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
            Serial.println("[CALIB] >>> 1.5초 준비 완료! 5초간 영점 각도 측정 시작 (바른 자세 유지)");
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
            Serial.printf("[CALIB] ★ 영점 보정 완료! 기준 각도: %.1f° (총 %d회 샘플 평균)\n",
                          zeroOffsetAngle, calibSampleCount);

            // 보정 완료 햅틱 피드백: 0.15초 진동 알림
            applyMotorPwm(getDutyForLevel(2));
            delay(150);
            applyMotorPwm(0);
        }
    }

    // 상대 각도 계산 (영점 기준)
    float calibratedPitch = filteredPitch - zeroOffsetAngle;

    int battery = readBatteryPercentage();

    // 저전압 보호 (10% 이하 시 진동 차단)
    if (battery <= 10 && isVibrating) {
        stopVibration();
        Serial.println("[BATTERY] 배터리 부족(<=10%)으로 진동이 제한됩니다.");
    }

    // 패킷 구성 (JSON)
    char packet[100];
    snprintf(packet, sizeof(packet),
             "{\"sensorAngle\":%.1f,\"rawAngle\":%.1f,\"battery\":%d,\"vibrating\":%s,\"calib\":\"%s\"}",
             calibratedPitch, filteredPitch, battery, isVibrating ? "true" : "false", calibStatusStr.c_str());

    // 무선 BLE Notify 송신
    if (deviceConnected && pNotifyCharacteristic != nullptr) {
        pNotifyCharacteristic->setValue((uint8_t*)packet, strlen(packet));
        pNotifyCharacteristic->notify();
    }

    // USB 시리얼 출력
    Serial.println(packet);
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

    // 1. I2C 및 BNO055 초기화
    Wire.begin(I2C_SDA_PIN, I2C_SCL_PIN);
    Wire.setClock(I2C_FREQ_HZ);

    Serial.print("[BNO055] 센서 연결 확인 중... ");
    if (!bno.begin()) {
        Serial.println("실패! 배선과 I2C 주소를 확인하세요.");
        while (1) { delay(1000); }
    }
    Serial.println("성공! (Chip ID: 0xA0)");
    bno.setExtCrystalUse(true);

    // 2. 모터 초기화
    initVibrationMotor();

    // 3. BLE 초기화 (JSON 패킷 잘림 방지를 위해 MTU 185바이트 확장)
    BLEDevice::init("AlignCare_Neck");
    BLEDevice::setMTU(185);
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

    BLEAdvertising *pAdv = BLEDevice::getAdvertising();
    pAdv->addServiceUUID(SERVICE_UUID);
    pAdv->setScanResponse(true);

    // 광고 패킷에 기기 이름(AlignCare_Neck)을 확실하게 포함
    BLEAdvertisementData oAdvertisementData;
    oAdvertisementData.setName("AlignCare_Neck");
    oAdvertisementData.setPartialServices(BLEUUID(SERVICE_UUID));
    pAdv->setAdvertisementData(oAdvertisementData);

    BLEAdvertisementData oScanResponseData;
    oScanResponseData.setName("AlignCare_Neck");
    pAdv->setScanResponseData(oScanResponseData);

    pAdv->setMinPreferred(0x06);
    BLEDevice::startAdvertising();

    Serial.println("[BLE] 'AlignCare_Neck' 무선 검색 대기 중...");
    lastSendTime = millis();
}

// ==========================================
// 8. Loop 실행 루틴
// ==========================================
void loop() {
    unsigned long currentMillis = millis();

    // 1. 진동 모터 안전 타이머 검사
    checkVibrationSafety();

    // 2. 시분할(Time-Division) 진동-센싱 제어 루틴
    if (isVibrating) {
        if (vibCyclePhase == VIB_CYCLE_OUTPUT) {
            // [구간 1] 진동 출력 구간 (300ms): 모터 ON, 센서(IMU) 수집 중지 (Pause/Hold)
            if (currentMillis - vibPhaseStartTime >= VIB_ON_DURATION_MS) {
                // 300ms 경과 -> 모터 즉시 차단 후 안정화 대기 구간(100ms) 진입
                applyMotorPwm(0);
                vibCyclePhase = VIB_CYCLE_STABILIZE;
                vibPhaseStartTime = currentMillis;
            }
        } else if (vibCyclePhase == VIB_CYCLE_STABILIZE) {
            // [구간 2] 안정화 대기 구간 (100ms): 모터 OFF, 잔여 기계적 진동 감쇄 대기
            if (currentMillis - vibPhaseStartTime >= VIB_STABILIZE_MS) {
                // [구간 3] 센서 샘플링 구간 (즉시): 노이즈 없는 클린 데이터 1회 계측 및 전송
                sampleAndSendCleanPosture(currentMillis);

                // 샘플링 직후 아직 진동 상태가 유지 중이면 다시 300ms 진동 출력 구간 시작
                // (만약 자세가 고쳐졌다면 PC에서 패킷 수신 즉시 VIB:OFF를 보내 stopVibration()이 호출됨)
                if (isVibrating) {
                    applyMotorPwm(getDutyForLevel(currentVibrationLevel));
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

    // 3. BLE 재연결 관리
    if (!deviceConnected && oldDeviceConnected) {
        delay(300);
        pServer->startAdvertising();
        Serial.println("[BLE] 연결 해제 -> 재광고 시작");
        oldDeviceConnected = deviceConnected;
    }
    if (deviceConnected && !oldDeviceConnected) {
        oldDeviceConnected = deviceConnected;
    }

    // 4. USB 시리얼 수동 테스트 (VIB:ON, VIB:OFF, TARE, CALIB)
    if (Serial.available()) {
        String cmd = Serial.readStringUntil('\n');
        parseCommand(cmd);
    }
}
