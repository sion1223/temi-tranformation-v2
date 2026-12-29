/*
 * temi classroom delivery basket controller
 *
 * Arduino IDE / ESP32 Wi-Fi HTTP+JSON MVP.
 * Install ArduinoJson from the Arduino IDE library manager.
 *
 * The lock is a solenoid driven through a relay module. It only opens after
 * the unlock password (TEMI_UNLOCK_PASSWORD) was verified, either in the HTTP
 * UNLOCK command or typed into the serial monitor.
 *
 * This is a LAN prototype. It intentionally fails closed when a sensor is
 * unknown and starts locked after every reboot. Do not expose this HTTP server
 * to the Internet or use the NVIDIA NIM key as DEVICE_TOKEN.
 */

#include <Arduino.h>
#include <ArduinoJson.h>
#include <ArduinoOTA.h>
#include <SoftwareSerial.h>  // EspSoftwareSerial (library manager)
#include <Ticker.h>
#include <WebServer.h>
#include <WiFi.h>
#include <esp_system.h>
#include <esp_wifi.h>
#include "arduino_secrets.h"

// Wi-Fi firmware updates (scripts/upload-esp32-ota.ps1). Without a separate
// TEMI_OTA_PASSWORD the device token doubles as the update password.
#ifndef TEMI_OTA_PASSWORD
#define TEMI_OTA_PASSWORD TEMI_DEVICE_TOKEN
#endif

#ifndef TEMI_UNLOCK_PASSWORD
#error "arduino_secrets.h에 TEMI_UNLOCK_PASSWORD를 정의하세요 (arduino_secrets.example.h 참고)."
#endif

const char* WIFI_SSID = TEMI_WIFI_SSID;
const char* WIFI_PASSWORD = TEMI_WIFI_PASSWORD;
const char* DEVICE_ID = TEMI_DEVICE_ID;
const char* DEVICE_TOKEN = TEMI_DEVICE_TOKEN;
const char* UNLOCK_PASSWORD = TEMI_UNLOCK_PASSWORD;
const char* FIRMWARE_VERSION = "0.5.1";

// Bench-only switch. Keep 0 for any robot or physical basket test.
#ifndef BASKET_TEST_MODE
#define BASKET_TEST_MODE 0
#endif

constexpr int RELAY_PIN = 26;
// 이 바구니의 릴레이(D26, 노란 선)는 HIGH에서 켜집니다. LOW에서 켜지는 모듈이면 true로.
constexpr bool RELAY_LOW_TRIGGER = false;
constexpr unsigned long OPEN_MS = 2000;       // 열림 유지 시간
constexpr unsigned long COOLDOWN_MS = 10000;  // 다음 열기까지 최소 대기
// temi 화면의 "비밀번호로 열기"는 "바구니 잠그기"를 누를 때까지 열어 둡니다.
// 솔레노이드 코일 과열을 막기 위해 이 시간이 지나면 스스로 잠깁니다.
constexpr unsigned long MANUAL_MAX_OPEN_MS = 60000;
constexpr int DOOR_SENSOR_PIN = 19;
constexpr size_t MIN_PASSWORD_LENGTH = 4;
constexpr size_t MAX_PASSWORD_LENGTH = 64;
constexpr int MAX_PASSWORD_FAILURES = 5;
constexpr unsigned long PASSWORD_LOCKOUT_MS = 30000;
constexpr unsigned long SERIAL_IDLE_SUBMIT_MS = 300;
constexpr size_t MAX_BODY_BYTES = 8 * 1024;
constexpr size_t MAX_ID_LENGTH = 64;
constexpr int PROTOCOL_VERSION = 1;

// A02YYUW (DFRobot SEN0311) ultrasonic range sensors: front, left, right.
// Each sensor streams 4-byte UART frames (0xFF, DATA_H, DATA_L, SUM) at 9600 baud
// on its TX wire.
// The ESP32 has only three hardware UARTs and UART0 is the USB serial monitor, so the
// front and left sensors get UART2 and UART1, and the right sensor is read by software
// serial (EspSoftwareSerial). Every sensor has its own receiver: none waits for
// another's turn, so each reading stays fresh enough for the temi app (800 ms limit).
constexpr int SONAR_FRONT_RX_PIN = 16;  // front sensor TX -> GPIO 16 (UART2)
constexpr int SONAR_LEFT_RX_PIN = 32;   // left sensor TX  -> GPIO 32 (UART1)
constexpr int SONAR_RIGHT_RX_PIN = 33;  // right sensor TX -> GPIO 33 (software serial)
// Trigger lines into each sensor's RX. The "UART controlled" A02YYUW measures only
// after a falling edge on RX, so a 0x55 byte is sent whenever a reading is due.
// An idle UART TX stays high, which the "UART auto" version reads as processed-value
// mode, so wiring these is harmless for either version.
constexpr int SONAR_FRONT_TRIG_PIN = 17;  // ESP32 GPIO 17 -> front sensor RX
constexpr int SONAR_LEFT_TRIG_PIN = 25;   // ESP32 GPIO 25 -> left sensor RX
constexpr int SONAR_RIGHT_TRIG_PIN = 27;  // ESP32 GPIO 27 -> right sensor RX
constexpr uint8_t SONAR_TRIGGER_BYTE = 0x55;
// One sensor is triggered every 50 ms in turn, so each measures every 150 ms and
// no two pings leave at the same moment.
constexpr unsigned long SONAR_TRIGGER_STEP_MS = 50;
constexpr uint32_t SONAR_BAUD = 9600;
constexpr int SONAR_MAX_MM = 4500;
// 1 prints the three distances once a second on the serial monitor (bench check).
// 1 reads the sonars in their own FreeRTOS task on core 0; 0 reads them from loop().
#ifndef SONAR_TASK
#define SONAR_TASK 1
#endif
#ifndef SONAR_DEBUG_PRINT
#define SONAR_DEBUG_PRINT 0
#endif

enum class PasswordCheck { OK, WRONG, LOCKED_OUT, NOT_CONFIGURED };

WebServer server(80);
Ticker solenoidOffTimer;
unsigned long bootMillis = 0;
unsigned long sequenceNumber = 0;
bool commandedLocked = true;
String preparedMissionId;
String preparedStopId;
int preparedQuantity = 0;
String lastRequestId;
String lastResponse;
int lastResponseCode = 0;

volatile bool solenoidActive = false;
volatile bool solenoidHasPulsed = false;
volatile unsigned long solenoidReleasedAt = 0;
// True while the temi app holds the basket open (MANUAL_UNLOCK until MANUAL_LOCK).
volatile bool manualOpen = false;

int passwordFailures = 0;
bool passwordLockedOut = false;
unsigned long passwordLockoutStartedAt = 0;

String serialLine;
bool serialLineOverflow = false;
unsigned long serialLastByteAt = 0;

struct SonarChannel {
  const char* id;
  int rxPin;
  uint8_t window[4];
  uint8_t filled;
  int lastMm;               // -1 until the first valid frame
  unsigned long lastAt;     // millis() of the last valid frame
  unsigned long badFrames;  // header seen but checksum wrong (wiring/noise indicator)
  unsigned long rawBytes;   // every byte received; 0 means nothing reaches the pin at all
};

SonarChannel sonarFront = {"front", SONAR_FRONT_RX_PIN, {0}, 0, -1, 0, 0, 0};
SonarChannel sonarLeft = {"left", SONAR_LEFT_RX_PIN, {0}, 0, -1, 0, 0, 0};
SonarChannel sonarRight = {"right", SONAR_RIGHT_RX_PIN, {0}, 0, -1, 0, 0, 0};
EspSoftwareSerial::UART sonarRightSerial;

// Slides a 4-byte window over the stream so a frame is found even when the
// UART was attached mid-frame. Returns true when a valid frame was stored.
bool feedSonar(SonarChannel& channel, uint8_t value) {
  ++channel.rawBytes;
  if (channel.filled < 4) {
    channel.window[channel.filled++] = value;
  } else {
    channel.window[0] = channel.window[1];
    channel.window[1] = channel.window[2];
    channel.window[2] = channel.window[3];
    channel.window[3] = value;
  }
  if (channel.filled < 4 || channel.window[0] != 0xFF) return false;
  const uint8_t sum = static_cast<uint8_t>(channel.window[0] + channel.window[1] + channel.window[2]);
  if (sum != channel.window[3]) {
    ++channel.badFrames;
    return false;
  }
  const int mm = (channel.window[1] << 8) | channel.window[2];
  channel.filled = 0;
  if (mm > SONAR_MAX_MM) {
    ++channel.badFrames;
    return false;
  }
  channel.lastMm = mm;
  channel.lastAt = millis();
  return true;
}

#if SONAR_TASK
portMUX_TYPE sonarMux = portMUX_INITIALIZER_UNLOCKED;
#define SONAR_LOCK() portENTER_CRITICAL(&sonarMux)
#define SONAR_UNLOCK() portEXIT_CRITICAL(&sonarMux)
#else
#define SONAR_LOCK()
#define SONAR_UNLOCK()
#endif

constexpr size_t SONAR_COUNT = 3;
Stream* const sonarPorts[SONAR_COUNT] = {&Serial2, &Serial1, &sonarRightSerial};
SonarChannel* const sonarChannels[SONAR_COUNT] = {&sonarFront, &sonarLeft, &sonarRight};
size_t sonarNextTrigger = 0;
unsigned long sonarTriggeredAt = 0;

void beginSonars() {
  Serial2.begin(SONAR_BAUD, SERIAL_8N1, SONAR_FRONT_RX_PIN, SONAR_FRONT_TRIG_PIN);
  Serial1.begin(SONAR_BAUD, SERIAL_8N1, SONAR_LEFT_RX_PIN, SONAR_LEFT_TRIG_PIN);
  // Bytes are captured by a pin interrupt, so frames keep arriving while loop() is busy.
  sonarRightSerial.begin(SONAR_BAUD, SWSERIAL_8N1, SONAR_RIGHT_RX_PIN, SONAR_RIGHT_TRIG_PIN,
                         false, 64);
}

void pollSonars() {
  // "UART controlled" sensors measure once per trigger byte; "UART auto" ones ignore it.
  if (millis() - sonarTriggeredAt >= SONAR_TRIGGER_STEP_MS) {
    sonarTriggeredAt = millis();
    sonarPorts[sonarNextTrigger]->write(SONAR_TRIGGER_BYTE);
    sonarNextTrigger = (sonarNextTrigger + 1) % SONAR_COUNT;
  }
  for (size_t i = 0; i < SONAR_COUNT; ++i) {
    Stream& port = *sonarPorts[i];
    while (port.available()) {
      const uint8_t value = static_cast<uint8_t>(port.read());
      SONAR_LOCK();
      feedSonar(*sonarChannels[i], value);
      SONAR_UNLOCK();
    }
  }

#if SONAR_DEBUG_PRINT
  static unsigned long printedAt = 0;
  if (millis() - printedAt >= 1000) {
    printedAt = millis();
    const SonarChannel* channels[] = {&sonarFront, &sonarLeft, &sonarRight};
    for (const SonarChannel* channel : channels) {
      Serial.print(channel->id);
      Serial.print('=');
      if (channel->lastMm < 0) {
        Serial.print("--");
      } else {
        Serial.print(channel->lastMm);
        Serial.print("mm(");
        Serial.print(millis() - channel->lastAt);
        Serial.print("ms)");
      }
      // Raw byte count and the line's level: an idle UART line from a powered sensor reads 1.
      Serial.print('[');
      Serial.print(channel->rawBytes);
      Serial.print("B bad");
      Serial.print(channel->badFrames);
      Serial.print(" pin");
      Serial.print(channel->rxPin);
      Serial.print('=');
      Serial.print(digitalRead(channel->rxPin));
      Serial.print(']');
      Serial.print(channel == &sonarRight ? '\n' : ' ');
    }
  }
#endif
}

#if SONAR_TASK
// Sonar runs in its own FreeRTOS task on core 0, apart from loop() on core 1, so a slow
// HTTP client or Wi-Fi recovery never delays reading. The lock guards the channel
// fields the task writes and the HTTP handlers read.
void sonarTask(void*) {
  for (;;) {
    pollSonars();
    vTaskDelay(pdMS_TO_TICKS(5));
  }
}

void startSonarTask() {
  xTaskCreatePinnedToCore(sonarTask, "sonar", 4096, nullptr, 2, nullptr, 0);
}
#endif

void writeSonar(JsonObject ranges, const SonarChannel& live) {
  SONAR_LOCK();
  const SonarChannel channel = live;
  SONAR_UNLOCK();
  JsonObject sample = ranges.createNestedObject(channel.id);
  if (channel.lastMm < 0) {
    sample["mm"] = nullptr;
    sample["ageMs"] = nullptr;
  } else {
    sample["mm"] = channel.lastMm;
    sample["ageMs"] = millis() - channel.lastAt;
  }
  sample["badFrames"] = channel.badFrames;
  sample["rawBytes"] = channel.rawBytes;
}

bool constantTimeEquals(const String& provided, const String& expected) {
  if (provided.length() != expected.length()) return false;
  uint8_t difference = 0;
  for (size_t i = 0; i < expected.length(); ++i) {
    difference |= static_cast<uint8_t>(provided[i] ^ expected[i]);
  }
  return difference == 0;
}

bool secureTokenEquals(const String& provided) {
  if (strlen(DEVICE_TOKEN) == 0 || String(DEVICE_TOKEN) == "REPLACE_WITH_PER_DEVICE_BEARER_TOKEN") return false;
  return constantTimeEquals(provided, String("Bearer ") + DEVICE_TOKEN);
}

void relayOn(bool on) {
  if (on) {
    pinMode(RELAY_PIN, OUTPUT);
    digitalWrite(RELAY_PIN, RELAY_LOW_TRIGGER ? LOW : HIGH);
  } else {
    // Drive the off level instead of floating the pin: a high-trigger module can
    // pick up a floating input as HIGH and energise the coil.
    pinMode(RELAY_PIN, OUTPUT);
    digitalWrite(RELAY_PIN, RELAY_LOW_TRIGGER ? HIGH : LOW);
  }
}

// Runs from the timer task, so a stalled HTTP client cannot keep the coil energised.
void finishSolenoidPulse() {
  relayOn(false);
  manualOpen = false;
  if (solenoidActive) {
    solenoidActive = false;
    solenoidHasPulsed = true;
    solenoidReleasedAt = millis();
  }
}

void releaseSolenoid() {
  solenoidOffTimer.detach();
  finishSolenoidPulse();
}

bool solenoidCoolingDown() {
  if (solenoidActive) return true;
  return solenoidHasPulsed && millis() - solenoidReleasedAt < COOLDOWN_MS;
}

void pulseSolenoid() {
  solenoidActive = true;
  relayOn(true);
  solenoidOffTimer.once_ms(OPEN_MS, finishSolenoidPulse);
}

void holdSolenoidOpen() {
  manualOpen = true;
  solenoidActive = true;
  relayOn(true);
  solenoidOffTimer.once_ms(MANUAL_MAX_OPEN_MS, finishSolenoidPulse);
}

bool unlockPasswordConfigured() {
  return strlen(UNLOCK_PASSWORD) >= MIN_PASSWORD_LENGTH &&
      strlen(UNLOCK_PASSWORD) <= MAX_PASSWORD_LENGTH &&
      String(UNLOCK_PASSWORD) != "REPLACE_WITH_UNLOCK_PASSWORD";
}

// Shared by HTTP and serial so repeated guesses on either path hit one lockout.
PasswordCheck checkUnlockPassword(const String& provided) {
  if (!unlockPasswordConfigured()) return PasswordCheck::NOT_CONFIGURED;
  if (passwordLockedOut) {
    if (millis() - passwordLockoutStartedAt < PASSWORD_LOCKOUT_MS) return PasswordCheck::LOCKED_OUT;
    passwordLockedOut = false;
    passwordFailures = 0;
  }
  if (constantTimeEquals(provided, String(UNLOCK_PASSWORD))) {
    passwordFailures = 0;
    return PasswordCheck::OK;
  }
  if (++passwordFailures >= MAX_PASSWORD_FAILURES) {
    passwordLockedOut = true;
    passwordLockoutStartedAt = millis();
  }
  return PasswordCheck::WRONG;
}

// Start at boot: association can succeed even when the first request never arrives.
uint32_t lastClientAt = 0;
bool clientRadioReset = false;
RTC_NOINIT_ATTR uint32_t recoveryMarker;
constexpr uint32_t RECOVERY_MARKER = 0x57494649;
bool recoveryBoot = false;

bool authorized() {
  if (!server.hasHeader("Authorization")) return false;
  if (!secureTokenEquals(server.header("Authorization"))) return false;
  lastClientAt = millis();
  clientRadioReset = false;
  recoveryMarker = 0;
  return true;
}

String doorState() {
  // INPUT_PULLUP + closed reed switch to GND means CLOSED.
  if (DOOR_SENSOR_PIN < 0) return "UNKNOWN";
  return digitalRead(DOOR_SENSOR_PIN) == LOW ? "CLOSED" : "OPEN";
}

String sensorState() {
  return doorState() == "UNKNOWN" ? "UNKNOWN" : "OK";
}

String loadState() {
#if BASKET_TEST_MODE
  return "OK";
#else
  // HX711/로드셀 판독을 실제로 연결한 뒤 이 함수를 구현합니다.
  return "UNKNOWN";
#endif
}

// The solenoid is spring-latched: UNLOCKED means "released for this pickup".
// The coil is only energised for OPEN_MS and the bolt re-latches by itself.
void setLocked(bool locked) {
  commandedLocked = locked;
  if (locked) {
    releaseSolenoid();
  } else {
    pulseSolenoid();
  }
  ++sequenceNumber;
}

void writeStatus(JsonObject status) {
  status["protocolVersion"] = PROTOCOL_VERSION;
  status["deviceId"] = DEVICE_ID;
  status["firmwareVersion"] = FIRMWARE_VERSION;
  status["sequence"] = sequenceNumber;
  status["uptimeMs"] = millis() - bootMillis;
  status["door"] = doorState();
  status["lock"] = (commandedLocked && !manualOpen) ? "LOCKED" : "UNLOCKED";
  status["sensor"] = sensorState();
#if BASKET_TEST_MODE
  status["weightGrams"] = 0;
#else
  status["weightGrams"] = nullptr;
#endif
  status["loadState"] = loadState();
}

String statusEnvelope() {
  StaticJsonDocument<1024> document;
  document["success"] = true;
  JsonObject data = document.createNestedObject("data");
  JsonObject status = data.createNestedObject("status");
  writeStatus(status);
  String response;
  serializeJson(document, response);
  return response;
}

void sendJson(int statusCode, const String& body) {
  server.send(statusCode, "application/json; charset=utf-8", body);
}

void sendError(int statusCode, const char* code, const char* message, const String& requestId = String()) {
  StaticJsonDocument<512> document;
  document["success"] = false;
  JsonObject error = document.createNestedObject("error");
  error["code"] = code;
  error["message"] = message;
  String response;
  serializeJson(document, response);
  if (requestId.length() > 0) {
    lastRequestId = requestId;
    lastResponse = response;
    lastResponseCode = statusCode;
  }
  sendJson(statusCode, response);
}

bool textField(JsonObject body, const char* field, String& output) {
  if (!body[field].is<const char*>()) return false;
  output = body[field].as<String>();
  output.trim();
  return output.length() > 0 && output.length() <= MAX_ID_LENGTH;
}

bool missionMatches(const String& missionId, const String& stopId) {
  return preparedMissionId == missionId && preparedStopId == stopId &&
      preparedMissionId.length() > 0;
}

bool safeForPreparation() {
  return doorState() == "CLOSED" && commandedLocked && sensorState() == "OK" &&
      loadState() == "OK";
}

bool safeForUnlock() {
  return safeForPreparation() && preparedMissionId.length() > 0;
}

void successfulCommandResponse(const String& requestId) {
  StaticJsonDocument<1024> document;
  document["success"] = true;
  JsonObject data = document.createNestedObject("data");
  data["requestId"] = requestId;
  JsonObject status = data.createNestedObject("status");
  writeStatus(status);
  String response;
  serializeJson(document, response);
  lastRequestId = requestId;
  lastResponse = response;
  lastResponseCode = 200;
  sendJson(200, response);
}

void handleStatus() {
  Serial.println();
  Serial.println("========== HTTP STATUS ==========");
  Serial.println("GET /api/v1/basket/status");

  if (!server.hasHeader("Authorization")) {
    Serial.println("AUTH: MISSING");
    sendError(401, "unauthorized", "바구니 장치 토큰이 올바르지 않습니다.");
    return;
  }

  Serial.println("AUTH: HEADER RECEIVED");
  if (!authorized()) {
    Serial.println("AUTH: FAILED");
    sendError(401, "unauthorized", "바구니 장치 토큰이 올바르지 않습니다.");
    return;
  }

  Serial.println("AUTH: OK");
  Serial.println("STATUS: 200 OK");
  sendJson(200, statusEnvelope());
}

// Polled several times a second by temi while it drives, so it logs nothing.
void handleRanges() {
  if (!authorized()) {
    sendError(401, "unauthorized", "바구니 장치 토큰이 올바르지 않습니다.");
    return;
  }
  StaticJsonDocument<512> document;
  document["success"] = true;
  JsonObject data = document.createNestedObject("data");
  data["protocolVersion"] = PROTOCOL_VERSION;
  data["deviceId"] = DEVICE_ID;
  data["uptimeMs"] = millis() - bootMillis;
  JsonObject ranges = data.createNestedObject("ranges");
  writeSonar(ranges, sonarFront);
  writeSonar(ranges, sonarLeft);
  writeSonar(ranges, sonarRight);
  String response;
  serializeJson(document, response);
  sendJson(200, response);
}

void handleCommand() {
  if (!authorized()) {
    sendError(401, "unauthorized", "바구니 장치 토큰이 올바르지 않습니다.");
    return;
  }
  if (server.arg("plain").length() > MAX_BODY_BYTES) {
    sendError(413, "request_too_large", "요청 본문이 너무 큽니다.");
    return;
  }

  StaticJsonDocument<1536> body;
  DeserializationError parseError = deserializeJson(body, server.arg("plain"));
  if (parseError) {
    sendError(400, "invalid_json", "올바른 JSON 객체를 보내 주세요.");
    return;
  }
  JsonObject input = body.as<JsonObject>();
  String requestId;
  if (!textField(input, "requestId", requestId)) {
    sendError(400, "invalid_request_id", "requestId가 필요합니다.");
    return;
  }
  if (requestId == lastRequestId && lastResponseCode != 0) {
    // Same requestId means the same side effect must not be executed again.
    sendJson(lastResponseCode, lastResponse);
    return;
  }
  if (input["protocolVersion"] != PROTOCOL_VERSION) {
    sendError(400, "unsupported_protocol", "지원하지 않는 프로토콜 버전입니다.", requestId);
    return;
  }
  String command = input["command"] | "";

  // Screen-driven open/close that needs no delivery or sensors (replaces serial "u"/BOOT).
  if (command == "MANUAL_UNLOCK") {
    if (!input["password"].is<const char*>()) {
      sendError(400, "password_required", "바구니를 열려면 비밀번호가 필요합니다.", requestId);
      return;
    }
    const String password = input["password"].as<String>();
    if (password.length() == 0 || password.length() > MAX_PASSWORD_LENGTH) {
      sendError(400, "password_required", "바구니를 열려면 비밀번호가 필요합니다.", requestId);
      return;
    }
    switch (checkUnlockPassword(password)) {
      case PasswordCheck::OK:
        break;
      case PasswordCheck::NOT_CONFIGURED:
        sendError(503, "password_not_configured", "바구니에 열림 비밀번호가 설정되지 않았습니다.", requestId);
        return;
      case PasswordCheck::LOCKED_OUT:
        sendError(429, "password_locked_out", "비밀번호를 여러 번 틀렸습니다. 30초 뒤에 다시 시도해 주세요.", requestId);
        return;
      case PasswordCheck::WRONG:
        sendError(403, "invalid_password", "비밀번호가 올바르지 않습니다.", requestId);
        return;
    }
    if (!manualOpen) {
      if (solenoidCoolingDown()) {
        sendError(409, "cooldown", "잠금장치가 식는 중입니다. 잠시 후 다시 시도해 주세요.", requestId);
        return;
      }
      holdSolenoidOpen();
      ++sequenceNumber;
      Serial.println("열림 (temi 앱)");
    }
    successfulCommandResponse(requestId);
    return;
  }

  if (command == "MANUAL_LOCK") {
    const bool wasOpen = manualOpen || solenoidActive;
    releaseSolenoid();  // De-energising is always safe, so no door check is needed.
    ++sequenceNumber;
    if (wasOpen) Serial.println("잠김 (temi 앱)");
    successfulCommandResponse(requestId);
    return;
  }

  String missionId;
  String stopId;
  if (command != "SAFE_STATE") {
    if (!textField(input, "missionId", missionId) || !textField(input, "stopId", stopId)) {
      sendError(400, "invalid_mission", "missionId와 stopId가 필요합니다.", requestId);
      return;
    }
  }

  if (command == "PREPARE_MISSION") {
    int quantity = input["expectedQuantity"] | 0;
    if (quantity <= 0 || quantity > 100) {
      sendError(400, "invalid_quantity", "expectedQuantity는 1~100이어야 합니다.", requestId);
      return;
    }
    if (!safeForPreparation()) {
      sendError(409, "unsafe_state", "바구니가 준비 가능한 안전 상태가 아닙니다.", requestId);
      return;
    }
    preparedMissionId = missionId;
    preparedStopId = stopId;
    preparedQuantity = quantity;
    ++sequenceNumber;
    successfulCommandResponse(requestId);
    return;
  }

  if (command == "UNLOCK") {
    int quantity = input["expectedQuantity"] | 0;
    if (!input["password"].is<const char*>()) {
      sendError(400, "password_required", "바구니를 열려면 비밀번호가 필요합니다.", requestId);
      return;
    }
    const String password = input["password"].as<String>();
    if (password.length() == 0 || password.length() > MAX_PASSWORD_LENGTH) {
      sendError(400, "password_required", "바구니를 열려면 비밀번호가 필요합니다.", requestId);
      return;
    }
    switch (checkUnlockPassword(password)) {
      case PasswordCheck::OK:
        break;
      case PasswordCheck::NOT_CONFIGURED:
        sendError(503, "password_not_configured", "바구니에 열림 비밀번호가 설정되지 않았습니다.", requestId);
        return;
      case PasswordCheck::LOCKED_OUT:
        sendError(429, "password_locked_out", "비밀번호를 여러 번 틀렸습니다. 30초 뒤에 다시 시도해 주세요.", requestId);
        return;
      case PasswordCheck::WRONG:
        sendError(403, "invalid_password", "비밀번호가 올바르지 않습니다.", requestId);
        return;
    }
    if (quantity <= 0 || quantity != preparedQuantity || !missionMatches(missionId, stopId) || !safeForUnlock()) {
      sendError(409, "unsafe_state", "준비된 작업과 안전 상태를 확인할 수 없어 열지 않습니다.", requestId);
      return;
    }
    if (solenoidCoolingDown()) {
      sendError(409, "cooldown", "잠금장치가 식는 중입니다. 잠시 후 다시 시도해 주세요.", requestId);
      return;
    }
    setLocked(false);
    successfulCommandResponse(requestId);
    return;
  }

  if (command == "LOCK") {
    if (!missionMatches(missionId, stopId)) {
      sendError(409, "mission_mismatch", "준비된 배부 작업과 일치하지 않습니다.", requestId);
      return;
    }
    if (doorState() != "CLOSED") {
      sendError(409, "door_open", "문이 열려 있어 잠글 수 없습니다.", requestId);
      return;
    }
    setLocked(true);
    preparedMissionId = "";
    preparedStopId = "";
    preparedQuantity = 0;
    successfulCommandResponse(requestId);
    return;
  }

  if (command == "SAFE_STATE") {
    if (doorState() != "CLOSED") {
      sendError(409, "door_open", "문이 열려 있어 안전 잠금을 확인할 수 없습니다.", requestId);
      return;
    }
    setLocked(true);
    preparedMissionId = "";
    preparedStopId = "";
    preparedQuantity = 0;
    successfulCommandResponse(requestId);
    return;
  }

  sendError(400, "invalid_command", "허용되지 않은 바구니 명령입니다.", requestId);
}

// Bench path: type the password into the serial monitor to pulse the solenoid.
// It needs USB access and does not change the mission state seen by the app.
void handleSerialUnlock(const String& attempt) {
  switch (checkUnlockPassword(attempt)) {
    case PasswordCheck::NOT_CONFIGURED:
      Serial.println("arduino_secrets.h의 TEMI_UNLOCK_PASSWORD를 4자 이상으로 설정하세요");
      return;
    case PasswordCheck::LOCKED_OUT:
      Serial.println("여러 번 틀렸습니다. 30초 뒤에 다시 시도");
      return;
    case PasswordCheck::WRONG:
      Serial.println("비밀번호가 틀렸습니다");
      return;
    case PasswordCheck::OK:
      break;
  }
  if (solenoidCoolingDown()) {
    Serial.println("잠시 후 다시 시도");
    return;
  }
  Serial.println("열림");
  pulseSolenoid();
}

void pollSerial() {
  bool submit = false;
  while (Serial.available()) {
    const char c = static_cast<char>(Serial.read());
    serialLastByteAt = millis();
    if (c == '\n' || c == '\r') {
      submit = true;
      break;
    }
    if (serialLine.length() < MAX_PASSWORD_LENGTH) {
      serialLine += c;
    } else {
      serialLineOverflow = true;
    }
  }
  // Also submit after a short pause so it works with "No line ending".
  const bool pending = serialLine.length() > 0 || serialLineOverflow;
  if (!submit && pending && millis() - serialLastByteAt >= SERIAL_IDLE_SUBMIT_MS) submit = true;
  if (!submit || !pending) return;

  const String attempt = serialLineOverflow ? String() : serialLine;
  serialLine = "";
  serialLineOverflow = false;
  handleSerialUnlock(attempt);
}

constexpr unsigned long WIFI_RETRY_MS = 10000;
constexpr uint32_t WIFI_RESET_MS = 60000;
constexpr uint32_t WIFI_REBOOT_MS = 180000;
// temi normally polls every 30 s. Allow time for address discovery.
constexpr uint32_t CLIENT_RESET_MS = 180000;
constexpr uint32_t CLIENT_REBOOT_MS = 360000;
uint32_t offlineSince = 0;
uint32_t lastRadioResetAt = 0;
uint32_t radioResets = 0;
bool offlineRadioReset = false;
bool routesRegistered = false;
bool serverStarted = false;
bool wifiWasConnected = false;
unsigned long wifiAttemptAt = 0;
unsigned long wifiReconnects = 0;
bool otaStarted = false;

const char* resetReasonName(esp_reset_reason_t reason) {
  switch (reason) {
    case ESP_RST_POWERON: return "POWERON";
    case ESP_RST_SW: return "SOFTWARE";
    case ESP_RST_PANIC: return "PANIC";
    case ESP_RST_INT_WDT: return "INT_WATCHDOG";
    case ESP_RST_TASK_WDT: return "TASK_WATCHDOG";
    case ESP_RST_WDT: return "WATCHDOG";
    case ESP_RST_DEEPSLEEP: return "DEEPSLEEP";
    case ESP_RST_BROWNOUT: return "BROWNOUT";  // supply too weak (charger, cable)
    case ESP_RST_EXT: return "EXTERNAL";
    default: return "UNKNOWN";
  }
}

// What a USB serial monitor used to be needed for, readable over Wi-Fi:
// signal strength, why the board last restarted and whether the sensors talk.
void handleDiagnostics() {
  if (!authorized()) {
    sendError(401, "unauthorized", "바구니 장치 토큰이 올바르지 않습니다.");
    return;
  }
  StaticJsonDocument<768> document;
  document["success"] = true;
  JsonObject data = document.createNestedObject("data");
  data["deviceId"] = DEVICE_ID;
  data["firmwareVersion"] = FIRMWARE_VERSION;
  data["uptimeMs"] = millis() - bootMillis;
  data["resetReason"] = resetReasonName(esp_reset_reason());
  data["rssiDbm"] = WiFi.RSSI();
  data["ip"] = WiFi.localIP().toString();
  data["wifiReconnects"] = wifiReconnects;
  data["radioResets"] = radioResets;
  data["recoveryBoot"] = recoveryBoot;
  data["freeHeapBytes"] = ESP.getFreeHeap();
  data["otaReady"] = otaStarted;
  JsonObject ranges = data.createNestedObject("ranges");
  writeSonar(ranges, sonarFront);
  writeSonar(ranges, sonarLeft);
  writeSonar(ranges, sonarRight);
  String body;
  serializeJson(document, body);
  sendJson(200, body);
}

void beginOtaOnce() {
  if (otaStarted) return;
  ArduinoOTA.setHostname(DEVICE_ID);
  ArduinoOTA.setPassword(TEMI_OTA_PASSWORD);
  // An update restarts the board: lock first so the coil is never left energised.
  ArduinoOTA.onStart([]() {
    releaseSolenoid();
    commandedLocked = true;
    Serial.println("OTA update started; basket locked.");
  });
  ArduinoOTA.onEnd([]() { Serial.println("OTA update done; restarting."); });
  ArduinoOTA.onError([](ota_error_t error) {
    Serial.print("OTA update failed: ");
    Serial.println(static_cast<int>(error));
  });
  ArduinoOTA.begin();
  otaStarted = true;
}

const char* wifiStatusName(wl_status_t status) {
  switch (status) {
    case WL_NO_SSID_AVAIL: return "SSID not found (5GHz-only or out of range?)";
    case WL_CONNECT_FAILED: return "connect failed (wrong password?)";
    case WL_CONNECTION_LOST: return "connection lost";
    case WL_DISCONNECTED: return "disconnected";
    case WL_IDLE_STATUS: return "idle";
    default: return "other";
  }
}

void printWifiFailure() {
  const wl_status_t status = WiFi.status();
  Serial.print("Wi-Fi unavailable (status ");
  Serial.print(static_cast<int>(status));
  Serial.print(": ");
  Serial.print(wifiStatusName(status));
  Serial.println("); retrying every 10 s.");
}

void registerRoutesOnce() {
  if (routesRegistered) return;
  const char* headerKeys[] = {"Authorization"};
  server.collectHeaders(headerKeys, 1);
  server.on("/api/v1/basket/status", HTTP_GET, handleStatus);
  server.on("/api/v1/basket/commands", HTTP_POST, handleCommand);
  server.on("/api/v1/ranges", HTTP_GET, handleRanges);
  server.on("/api/v1/diagnostics", HTTP_GET, handleDiagnostics);
  server.onNotFound([]() { sendError(404, "not_found", "요청한 바구니 API가 없습니다."); });
  routesRegistered = true;
}

void startServerOnce() {
  if (serverStarted) return;
  registerRoutesOnce();
  server.begin();
  serverStarted = true;
  beginOtaOnce();
}

void announceAddress() {
  wifiWasConnected = true;
  Serial.print("Basket controller ready at http://");
  Serial.print(WiFi.localIP());
  Serial.print("  (RSSI ");
  Serial.print(WiFi.RSSI());
  Serial.println(" dBm)");
}

void beginStation() {
  WiFi.mode(WIFI_STA);
  // ESP32 core 3.x (ESP-IDF 5) defaults to country "01": channels 1-11 only. The school AP
  // (AI_05) sits on 2.4 GHz channel 13, so without Korea's 1-13 the ESP32 never finds it.
  esp_wifi_set_country_code("KR", true);
  WiFi.setSleep(false);
  WiFi.setAutoReconnect(true);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  wifiAttemptAt = millis();
}

void resetRadio() {
  if (serverStarted) server.stop();
  if (otaStarted) ArduinoOTA.end();
  serverStarted = otaStarted = wifiWasConnected = false;
  WiFi.mode(WIFI_OFF);
  delay(100);
  beginStation();
  lastRadioResetAt = wifiAttemptAt;
  ++radioResets;
}

void maintainWifi() {
  const uint32_t now = millis();
  const bool online = WiFi.status() == WL_CONNECTED && uint32_t(WiFi.localIP()) != 0;
  if (online) {
    if (!wifiWasConnected) {
      // After a long outage let the first poll reach the newly started server.
      if (offlineRadioReset && !clientRadioReset) lastClientAt = now;
      offlineRadioReset = false;
      startServerOnce();
      announceAddress();  // DHCP may hand out a different address after a reconnect.
    }
  } else if (wifiWasConnected) {
    wifiWasConnected = false;
    offlineSince = now;
    ++wifiReconnects;
    Serial.println("Wi-Fi disconnected; reconnecting...");
  }
  const uint32_t offlineMs = now - offlineSince;
  const uint32_t quietMs = now - lastClientAt;
  const bool lostWifi = !online && offlineMs >= WIFI_RESET_MS;
  const bool lostClient = quietMs >= CLIENT_RESET_MS;
  if ((lostWifi && !offlineRadioReset) || (lostClient && !clientRadioReset && online)) {
    if (solenoidActive) return;
    Serial.println(lostWifi ? "Recovery: Wi-Fi offline, cycling radio" :
                              "Recovery: no authenticated traffic, cycling radio");
    if (online) offlineSince = now;
    offlineRadioReset = true;
    clientRadioReset = lostClient;
    resetRadio();
    return;
  }

  const bool rebootDue = (!online && offlineRadioReset && offlineMs >= WIFI_REBOOT_MS) ||
                         (clientRadioReset && quietMs >= CLIENT_REBOOT_MS);
  // Do not reboot repeatedly during a long outage. A verified request re-arms it.
  if (rebootDue && recoveryMarker != RECOVERY_MARKER && !solenoidActive &&
      now - lastRadioResetAt >= WIFI_RESET_MS) {
    Serial.println("Recovery: restarting ESP32 after radio reset failed");
    recoveryMarker = RECOVERY_MARKER;
    releaseSolenoid();
    Serial.flush();
    ESP.restart();
    return;
  }
  if (online || now - wifiAttemptAt < WIFI_RETRY_MS) return;
  wifiAttemptAt = now;
  printWifiFailure();
  WiFi.disconnect();
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
}

void setup() {
  // Reboot is always a safe locked state: release the relay before anything else.
  relayOn(false);
  Serial.begin(115200);
  bootMillis = millis();
  pinMode(DOOR_SENSOR_PIN, INPUT_PULLUP);
  beginSonars();
#if SONAR_TASK
  startSonarTask();
#endif
  preparedMissionId = "";
  preparedStopId = "";
  preparedQuantity = 0;
  Serial.println("비밀번호 입력 = 열기");

  recoveryBoot = esp_reset_reason() == ESP_RST_SW && recoveryMarker == RECOVERY_MARKER;
  if (!recoveryBoot) recoveryMarker = 0;
  else Serial.println("Recovery: boot after connectivity failure");
  offlineSince = millis();
  lastClientAt = offlineSince;
  beginStation();
  Serial.print("Connecting to Wi-Fi ");
  Serial.print(WIFI_SSID);
  const unsigned long deadline = millis() + 20'000;
  while (WiFi.status() != WL_CONNECTED && millis() < deadline) {
    delay(250);
    Serial.print('.');
  }
  Serial.println();
  if (WiFi.status() != WL_CONNECTED) {
    printWifiFailure();
    return;  // loop() keeps retrying; the actuator stays locked meanwhile.
  }
  startServerOnce();
  announceAddress();
}

void loop() {
  static bool wasActive = false;
  const bool active = solenoidActive;
  if (wasActive && !active) Serial.println("잠김");
  wasActive = active;

  pollSerial();
#if !SONAR_TASK
  pollSonars();
#endif
  maintainWifi();
  if (serverStarted) server.handleClient();
  if (otaStarted) ArduinoOTA.handle();
}
