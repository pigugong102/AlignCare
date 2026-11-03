/*
 * ===================================================================================
 * [AlignCare] 진동모터 단독 하드웨어 점검용 테스트 스케치 (vibration_motor_test.ino)
 *
 * - 대상 보드: Seeed Studio XIAO ESP32-C3 (Arduino IDE 보드: XIAO_ESP32C3)
 * - 회로 기준:
 *   · 모터 (+) : 슬라이드 스위치 아래 다리 (= XIAO 뒷면 BAT+ 패드)
 *   · 모터 (-) : S8050 트랜지스터 C (컬렉터)
 *   · 트랜지스터 E : GND (XIAO G)
 *   · 트랜지스터 B : 1kΩ 저항 -> XIAO D3 (GPIO 5)
 *   · 보호 다이오드 : 1N4148 (띠 있는 캐소드가 모터 + 쪽)
 *
 * [동작 방식]
 * 1. 보드에 업로드하면 별도 조작 없이 3초마다 자동으로 D3(GPIO 5) 진동 테스트를 반복합니다.
 *    - "징—(0.8초) / 쉬고(0.4초) / 징—(0.8초)" 반복
 * 2. 시리얼 모니터(115200 baud)에 아래 명령어를 입력해 정밀 점검도 가능합니다:
 *    - ON   : D3(GPIO 5) 3.3V 연속 출력 유지 (테스터기 전압 측정용)
 *    - OFF  : 출력 정지 (자동 반복 일시정지)
 *    - PWM  : D3(GPIO 5) 1~5단계 세기별 PWM 순차 테스트
 *    - SCAN : 센서 핀(D2,D4,D5)을 제외한 모든 여유 핀(D3,D1,D0,D6,D7,D8,D9,D10) 순차 출력
 *    - AUTO : 기본 자동 반복 모드 재개
 * ===================================================================================
 */

#define PIN_MOTOR_D3      5     // 회로도 기준 모터 핀: XIAO D3 = GPIO 5
#define PIN_BNO_RST_D2    4     // 센서 리셋 핀(안전 고정): XIAO D2 = GPIO 4

#define PWM_FREQ          5000  // 5kHz PWM
#define PWM_RESOLUTION    8     // 8-bit (0~255)

bool autoLoopMode = true;
unsigned long lastCycleMs = 0;

void pulseDigitalPin(int gpioPin, const char* label, int durationMs) {
    Serial.printf("[TEST] %s -> HIGH (%dms)\n", label, durationMs);
    pinMode(gpioPin, OUTPUT);
    digitalWrite(gpioPin, HIGH);
    delay(durationMs);
    digitalWrite(gpioPin, LOW);
    Serial.printf("[TEST] %s -> LOW (OFF)\n", label);
}

void runPwmStepTest() {
    Serial.println("\n[PWM TEST] D3(GPIO 5) 1~5단계 PWM 세기 테스트 시작");
    const int dutyLevels[5] = {95, 135, 175, 215, 255};
    ledcAttach(PIN_MOTOR_D3, PWM_FREQ, PWM_RESOLUTION);

    for (int i = 0; i < 5; i++) {
        Serial.printf("  -> %d단계 (PWM %d / 255) 0.6초 출력\n", i + 1, dutyLevels[i]);
        ledcWrite(PIN_MOTOR_D3, dutyLevels[i]);
        delay(600);
        ledcWrite(PIN_MOTOR_D3, 0);
        delay(300);
    }

    ledcDetach(PIN_MOTOR_D3);
    pinMode(PIN_MOTOR_D3, OUTPUT);
    digitalWrite(PIN_MOTOR_D3, LOW);
    Serial.println("[PWM TEST] 완료\n");
}

void runAllPinScanTest() {
    // 센서 연결 핀(D2=GPIO4, D4=GPIO6, D5=GPIO7)은 보호하고 나머지 모든 핀을 0.8초씩 테스트
    const int pins[] = {5, 3, 2, 21, 20, 8, 9, 10};
    const char* names[] = {
        "D3 (GPIO 5 - 회로도 정석 모터 핀)",
        "D1 (GPIO 3 - 숫자 3 혼동 가능 핀)",
        "D0 (GPIO 2 - 구버전 코드 핀)",
        "D6 (GPIO 21)",
        "D7 (GPIO 20)",
        "D8 (GPIO 8)",
        "D9 (GPIO 9)",
        "D10 (GPIO 10)"
    };

    Serial.println("\n[PIN SCAN] === 전체 여유 핀 순차 모터 테스트 시작 ===");
    for (int i = 0; i < 8; i++) {
        pulseDigitalPin(pins[i], names[i], 800);
        delay(300);
    }
    Serial.println("[PIN SCAN] === 전체 여유 핀 순차 모터 테스트 종료 ===\n");
}

void setup() {
    Serial.begin(115200);
    delay(500);

    // BNO055 RST 핀(D2)은 센서에 영향 없도록 HIGH 유지
    pinMode(PIN_BNO_RST_D2, OUTPUT);
    digitalWrite(PIN_BNO_RST_D2, HIGH);

    pinMode(PIN_MOTOR_D3, OUTPUT);
    digitalWrite(PIN_MOTOR_D3, LOW);

    Serial.println("\n====================================================");
    Serial.println("[AlignCare] 진동모터 단독 하드웨어 테스트 시작");
    Serial.println("- 기본 동작: 3초마다 D3(GPIO 5) 2회 연속 진동 반복");
    Serial.println("- 시리얼 명령어: ON | OFF | PWM | SCAN | AUTO");
    Serial.println("====================================================");
}

void loop() {
    if (Serial.available()) {
        String cmd = Serial.readStringUntil('\n');
        cmd.trim();
        cmd.toUpperCase();

        if (cmd == "ON") {
            autoLoopMode = false;
            pinMode(PIN_MOTOR_D3, OUTPUT);
            digitalWrite(PIN_MOTOR_D3, HIGH);
            Serial.println("[CMD] D3(GPIO 5) 연속 ON 고정 (3.3V 출력 중 - 테스터기로 D3-GND 전압 측정 가능)");
        } else if (cmd == "OFF") {
            autoLoopMode = false;
            pinMode(PIN_MOTOR_D3, OUTPUT);
            digitalWrite(PIN_MOTOR_D3, LOW);
            Serial.println("[CMD] D3(GPIO 5) OFF (자동 반복 일시정지됨, 재개하려면 AUTO 입력)");
        } else if (cmd == "PWM") {
            bool prevAuto = autoLoopMode;
            autoLoopMode = false;
            runPwmStepTest();
            autoLoopMode = prevAuto;
        } else if (cmd == "SCAN") {
            bool prevAuto = autoLoopMode;
            autoLoopMode = false;
            runAllPinScanTest();
            autoLoopMode = prevAuto;
        } else if (cmd == "AUTO") {
            autoLoopMode = true;
            lastCycleMs = 0;
            Serial.println("[CMD] 3초 주기 자동 진동 반복 모드 재개");
        }
    }

    if (autoLoopMode && (millis() - lastCycleMs >= 3000)) {
        lastCycleMs = millis();
        Serial.println("[AUTO] D3(GPIO 5) 진동 신호 2회 출력 중...");
        pulseDigitalPin(PIN_MOTOR_D3, "D3(GPIO 5)", 800);
        delay(400);
        pulseDigitalPin(PIN_MOTOR_D3, "D3(GPIO 5)", 800);
    }
}
