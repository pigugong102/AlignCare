/*
 * ===================================================================================
 * [AlignCare] XIAO ESP32-C3 / ESP32 펌웨어 소스 코드
 * 
 * [SRS 요구사항 반영 항목]
 * - SRS 1.0.1: BNO055 센서 고속 I2C(400kHz) 연결 및 칩 ID(0xA0) 초기화 검증
 * - SRS 1.0.2: 센서 퓨전 오일러 각(Pitch, Roll) 추출 (루프 판독 2ms 이하 최적화)
 * - SRS 1.0.3: 100ms(10Hz) 고정 샘플링 주기 유지 (millis 타이머 기반)
 * - SRS 1.0.4: 배터리 전압 및 잔량(%) 모니터링
 * - SRS 1.0.5: 불량 자세 햅틱 진동 모터 제어 (0.2초 이내 즉각 반응, 1~5단계 강도)
 * - SRS 1.0.6: 정지 상태 각도 드리프트 억제 (BNO055 내장 센서 퓨전 알고리즘 활용)
 * - SRS 3.0.7: IMU 각도 데이터 이동평균 필터링(Moving Average Filter) 적용
 * - SRS 4.0.1: XIAO ESP32C3 BLE Notify 무선 송수신 (20 Bytes 이하 패킷 지원)
 * 
 * [필요 아두이노 라이브러리 설치 (Arduino IDE -> 라이브러리 관리자)]
 * 1. "Adafruit BNO055" by Adafruit
 * 2. "Adafruit Unified Sensor" by Adafruit
 * 
 * [하드웨어 핀 배선 가이드 (Seeed Studio XIAO ESP32-C3 기준)]
 * - BNO055 SDA : GPIO 6 (D4)
 * - BNO055 SCL : GPIO 7 (D5)
 * - BNO055 VIN : 3.3V / GND : GND
 * - 진동 모터  : GPIO 2 (D0) (NPN 트랜지스터 또는 모터 드라이버 제어)
 * - 배터리 ADC : GPIO 0 (D2) (분압 저항 연결 핀)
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

// -----------------------------------------------------------------------------------
// 1. 하드웨어 핀 및 설정 상수
// -----------------------------------------------------------------------------------
#define PIN_MOTOR_PWM     2      // 진동 모터 제어 핀 (XIAO ESP32C3 D0)
#define PIN_BATTERY_ADC   0      // 배터리 전압 측정 ADC 핀 (XIAO ESP32C3 D2)

#define I2C_SDA_PIN       6      // I2C SDA (XIAO ESP32C3 D4)
#define I2C_SCL_PIN       7      // I2C SCL (XIAO ESP32C3 D5)
#define I2C_FREQ_HZ       400000 // 고속 I2C (400kHz - SRS 1.0.1)

#define SAMPLING_PERIOD_MS 100   // 100ms 샘플링 주기 (10Hz - SRS 1.0.3)
#define FILTER_WINDOW_SIZE 5     // 이동평균 필터 윈도우 크기 (SRS 3.0.7)

// PWM 설정 (ESP32 LEDC)
#define PWM_CHANNEL       0
#define PWM_FREQ          5000
#define PWM_RESOLUTION    8      // 8비트 해상도 (0 ~ 255)

// BLE UUID 정의 (AlignCare 전용 서비스 및 특성)
#define SERVICE_UUID        "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define CHAR_NOTIFY_UUID    "beb5483e-36e1-4688-b7f5-ea07361b26a8" // 센서 데이터 송신 (Notify)
#define CHAR_COMMAND_UUID   "beb5483e-36e1-4688-b7f5-ea07361b26a9" // 진동/설정 수신 (Write)

// -----------------------------------------------------------------------------------
// 2. 전역 객체 및 변수
// -----------------------------------------------------------------------------------
Adafruit_BNO055 bno = Adafruit_BNO055(55, 0x28, &Wire);

BLEServer* pServer = nullptr;
BLECharacteristic* pNotifyCharacteristic = nullptr;
BLECharacteristic* pCommandCharacteristic = nullptr;
bool deviceConnected = false;
bool oldDeviceConnected = false;

// 이동평균 필터 버퍼
float pitchBuffer[FILTER_WINDOW_SIZE] = {0};
int filterIndex = 0;
bool bufferFilled = false;

// 기기 상태 변수
int currentVibrationLevel = 3;   // 진동 세기 (1~5단계, SRS 5.0.6)
bool isVibrating = false;
unsigned long lastSampleTime = 0;

// -----------------------------------------------------------------------------------
// 3. BLE 콜백 함수 정의
// -----------------------------------------------------------------------------------
class MyServerCallbacks: public BLEServerCallbacks {
    void onConnect(BLEServer* pServer) {
        deviceConnected = true;
        Serial.println("[BLE] 클라이언트 앱 연결됨 (Connected)");
    }

    void onDisconnect(BLEServer* pServer) {
        deviceConnected = false;
        Serial.println("[BLE] 클라이언트 연결 끊김 (Disconnected)");
        // 연결 끊김 시 안전 제어: 진동 즉시 차단 (SRS 4.0.2)
        stopVibration();
    }
};

// PC 앱으로부터 진동 구동/차단/세기 제어 명령 수신 (SRS 1.0.5, 5.0.6)
class CommandCallbacks: public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *pCharacteristic) {
        String rxValue = pCharacteristic->getValue().c_str();
        if (rxValue.length() > 0) {
            Serial.printf("[BLE RX Command] %s\n", rxValue.c_str());
            
            // 명령 형식 예시: "VIB:ON:3" (3단계 진동 켬), "VIB:OFF" (진동 끔), "SET:LVL:4" (세기 변경)
            if (rxValue.startsWith("VIB:ON")) {
                int level = currentVibrationLevel;
                if (rxValue.length() >= 8) {
                    level = rxValue.substring(7).toInt();
                }
                startVibration(level);
            } else if (rxValue.startsWith("VIB:OFF")) {
                stopVibration();
            } else if (rxValue.startsWith("SET:LVL:")) {
                currentVibrationLevel = constrain(rxValue.substring(8).toInt(), 1, 5);
                Serial.printf("[CONFIG] 진동 세기 설정 변경: %d단계\n", currentVibrationLevel);
            }
        }
    }
};

// -----------------------------------------------------------------------------------
// 4. 진동 모터 제어 함수 (SRS 1.0.5, SRS 5.0.6)
// -----------------------------------------------------------------------------------
void initVibrationMotor() {
    ledcAttach(PIN_MOTOR_PWM, PWM_FREQ, PWM_RESOLUTION);
    ledcWrite(PIN_MOTOR_PWM, 0); // 초기 상태 끔
}

void startVibration(int level) {
    currentVibrationLevel = constrain(level, 1, 5);
    // 1단계(약 20%) ~ 5단계(100%) PWM Duty 매핑 (0 ~ 255)
    int dutyTable[6] = {0, 60, 105, 155, 205, 255};
    int duty = dutyTable[currentVibrationLevel];
    
    ledcWrite(PIN_MOTOR_PWM, duty);
    isVibrating = true;
    Serial.printf("[MOTOR] 진동 시작 (Level: %d, PWM: %d)\n", currentVibrationLevel, duty);
}

void stopVibration() {
    ledcWrite(PIN_MOTOR_PWM, 0);
    isVibrating = false;
    Serial.println("[MOTOR] 진동 즉시 중단");
}

// -----------------------------------------------------------------------------------
// 5. 배터리 잔량(%) 계산 함수 (SRS 1.0.4, SRS 5.0.1)
// -----------------------------------------------------------------------------------
int readBatteryPercentage() {
    // 3.7V Li-Po 배터리 기준 분압 저항 측정 (가정: 1:1 분압 저항 연결)
    int raw = analogRead(PIN_BATTERY_ADC);
    float measuredVoltage = (raw / 4095.0) * 3.3 * 2.0; // 분압비 2배 계산
    
    // 3.3V(0%) ~ 4.2V(100%) 범위 매핑
    int percentage = (int)(((measuredVoltage - 3.3) / (4.2 - 3.3)) * 100.0);
    return constrain(percentage, 0, 100);
}

// -----------------------------------------------------------------------------------
// 6. 센서 노이즈 필터링 (SRS 3.0.7: 이동평균 필터)
// -----------------------------------------------------------------------------------
float applyMovingAverageFilter(float newPitch) {
    pitchBuffer[filterIndex] = newPitch;
    filterIndex = (filterIndex + 1) % FILTER_WINDOW_SIZE;
    if (filterIndex == 0) bufferFilled = true;

    int count = bufferFilled ? FILTER_WINDOW_SIZE : filterIndex;
    float sum = 0.0;
    for (int i = 0; i < count; i++) {
        sum += pitchBuffer[i];
    }
    return (sum / count);
}

// -----------------------------------------------------------------------------------
// 7. setup() 초기화 루틴
// -----------------------------------------------------------------------------------
void setup() {
    Serial.begin(115200);
    delay(500);
    Serial.println("\n==============================================");
    Serial.println("[AlignCare] XIAO ESP32-C3 Firmware Starting...");
    Serial.println("==============================================");

    // [1] I2C 고속 모드(400kHz) 초기화 (SRS 1.0.1)
    Wire.begin(I2C_SDA_PIN, I2C_SCL_PIN);
    Wire.setClock(I2C_FREQ_HZ);

    // [2] BNO055 센서 인식 및 칩 ID(0xA0) 확인 (SRS 1.0.1)
    Serial.print("[BNO055] 센서 초기화 및 고유 칩 ID 확인 중... ");
    if (!bno.begin()) {
        Serial.println("\n[ERROR] BNO055 센서 인식 실패! I2C 배선 및 0x28 주소를 확인하세요.");
        while (1) {
            delay(1000); // 멈춤
        }
    }
    Serial.println("성공! (Chip ID: 0xA0 확인 완료)");

    // 외부 크리스탈 설정 (더 정밀한 클럭 및 드리프트 최소화 - SRS 1.0.6)
    bno.setExtCrystalUse(true);

    // [3] 진동 모터 초기화
    initVibrationMotor();

    // [4] BLE 통신 서버 초기화 (SRS 4.0.1)
    BLEDevice::init("ESP32_Posture");
    pServer = BLEDevice::createServer();
    pServer->setCallbacks(new MyServerCallbacks());

    BLEService *pService = pServer->createService(SERVICE_UUID);

    // 센서 데이터 송신용 특성 (Notify)
    pNotifyCharacteristic = pService->createCharacteristic(
        CHAR_NOTIFY_UUID,
        BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY
    );
    pNotifyCharacteristic->addDescriptor(new BLE2902());

    // PC 제어 명령 수신용 특성 (Write)
    pCommandCharacteristic = pService->createCharacteristic(
        CHAR_COMMAND_UUID,
        BLECharacteristic::PROPERTY_WRITE
    );
    pCommandCharacteristic->setCallbacks(new CommandCallbacks());

    pService->start();

    // BLE 어드버타이징 시작
    BLEAdvertising *pAdvertising = BLEDevice::getAdvertising();
    pAdvertising->addServiceUUID(SERVICE_UUID);
    pAdvertising->setScanResponse(true);
    pAdvertising->setMinPreferred(0x06); // 아이폰/PC 연결 호환성
    BLEDevice::startAdvertising();

    Serial.println("[BLE] 'ESP32_Posture' BLE Advertising 시작됨. PC 페어링 준비 완료.");
    lastSampleTime = millis();
}

// -----------------------------------------------------------------------------------
// 8. loop() 주기적 실행 루틴 (100ms 정밀 주기 - SRS 1.0.3)
// -----------------------------------------------------------------------------------
void loop() {
    unsigned long currentMillis = millis();

    // 100ms 샘플링 주기 검사
    if (currentMillis - lastSampleTime >= SAMPLING_PERIOD_MS) {
        lastSampleTime = currentMillis;

        // [SRS 1.0.2] 센서 퓨전 데이터 읽기 속도 측정 (목표: 2ms 이하)
        unsigned long tStart = micros();
        sensors_event_t orientationData;
        bno.getEvent(&orientationData, Adafruit_BNO055::VECTOR_EULER);
        unsigned long readDurationUs = micros() - tStart;

        // 오일러 각 추출 (Pitch: 앞뒤 기울기, Roll: 좌우 기울기)
        // BNO055 설치 방향에 따라 Y축(Pitch) 각도 활용
        float rawPitch = orientationData.orientation.y;

        // [SRS 3.0.7] 노이즈 필터링 (이동평균 필터)
        float filteredPitch = applyMovingAverageFilter(rawPitch);

        // 배터리 잔량 측정 (SRS 1.0.4)
        int batteryPercent = readBatteryPercentage();

        // ---------------------------------------------------------------------------
        // [SRS 4.0.1] BLE Notify 패킷 송신 (20 Bytes 이하 경량 포맷)
        // 포맷: {"p":14.2,"v":0,"b":95} (Pitch, Vibration, Battery)
        // ---------------------------------------------------------------------------
        char blePacket[32];
        snprintf(blePacket, sizeof(blePacket), "{\"p\":%.1f,\"v\":%d,\"b\":%d}",
                 filteredPitch, isVibrating ? 1 : 0, batteryPercent);

        if (deviceConnected && pNotifyCharacteristic != nullptr) {
            pNotifyCharacteristic->setValue((uint8_t*)blePacket, strlen(blePacket));
            pNotifyCharacteristic->notify();
        }

        // ---------------------------------------------------------------------------
        // USB 시리얼 출력 (PC AlignCare 웹앱 호환용 JSON 및 디버그 로그)
        // 줄바꿈(\n) 포함
        // ---------------------------------------------------------------------------
        Serial.printf("{\"sensorAngle\": %.1f, \"vibrationTriggered\": %s, \"battery\": %d}\n",
                      filteredPitch, isVibrating ? "true" : "false", batteryPercent);

        // 2ms 초과 시 시리얼 경고 (SRS 1.0.2 검증용)
        if (readDurationUs > 2000) {
            // Serial.printf("[WARN] Sensor read took %lu us (>2ms)\n", readDurationUs);
        }
    }

    // BLE 연결 끊김 시 재광고(Advertising) 자동 처리 (SRS 4.0.2)
    if (!deviceConnected && oldDeviceConnected) {
        delay(500);
        pServer->startAdvertising();
        Serial.println("[BLE] 연결 해제됨 -> 재연결 광고 재시작");
        oldDeviceConnected = deviceConnected;
    }
    if (deviceConnected && !oldDeviceConnected) {
        oldDeviceConnected = deviceConnected;
    }

    // USB 시리얼을 통한 수동 테스트 명령 수신 (시리얼 모니터 테스트 지원)
    if (Serial.available()) {
        String cmd = Serial.readStringUntil('\n');
        cmd.trim();
        if (cmd == "VIB_ON") {
            startVibration(currentVibrationLevel);
        } else if (cmd == "VIB_OFF") {
            stopVibration();
        }
    }
}
