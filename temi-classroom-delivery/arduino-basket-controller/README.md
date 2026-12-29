# ESP32 Arduino 바구니 컨트롤러

이 폴더는 temi 앱과 같은 Wi-Fi에 연결된 ESP32가 바구니 잠금장치와 센서의
상태를 HTTP/JSON으로 제공하는 최소 펌웨어입니다. `basket-client` Kotlin
모듈과 아래 프로토콜을 공유합니다.

현재 스케치는 하드웨어가 연결되지 않은 상태에서 안전을 우회하지 않습니다.
문 센서 또는 적재 센서가 `UNKNOWN`이면 `PREPARE_MISSION`과 `UNLOCK`을
거부합니다. 실제 센서를 연결하기 전에는 로봇 주행과 연동하지 마세요.

## Arduino IDE 준비

1. Arduino IDE에 Espressif ESP32 보드 패키지를 설치합니다.
2. 라이브러리 매니저에서 `ArduinoJson`과 `EspSoftwareSerial`을 설치합니다.
3. `arduino_secrets.example.h`를 `arduino_secrets.h`로 복사한 뒤 Wi-Fi
   SSID/비밀번호, 장치 ID, 장치 토큰, 열림 비밀번호(`TEMI_UNLOCK_PASSWORD`,
   4~64자)를 장치별로 입력합니다. 열림 비밀번호가 예시 값 그대로면 잠금장치는
   어떤 경로로도 열리지 않습니다.
   `arduino_secrets.h`는 Git에서 제외되므로 실제 비밀번호와 토큰을 커밋하지
   마세요.
4. `arduino-basket-controller.ino`를 열고 ESP32 보드와 포트를 선택한 뒤
   업로드합니다.

Android APK는 다시 빌드할 필요가 없습니다. 설치 후 우측 상단 **기능 설정**에서
ESP32의 현재 IP 주소, `DEVICE_ID`, 같은 `DEVICE_TOKEN`을 입력하고 Arduino
연동을 켠 뒤 저장합니다. **바구니 상태 확인**이 연결 시험이며, **안전 잠금**은
문 닫힘이 확인된 경우에만 잠금을 요청합니다. 토큰이나 Wi-Fi를 모르는
새 ESP32를 APK만으로 자동 설정할 수는 없으므로 펌웨어 업로드와 같은 네트워크
연결은 먼저 완료해야 합니다.

토큰은 AI API 키와 전혀 다른 장치용 Bearer 토큰입니다. 스케치의
HTTP 서버는 `Authorization: Bearer <device-token>`이 없거나 다르면 401을
반환합니다. 이 MVP는 TLS를 포함하지 않으므로 학교 내부 WPA2 네트워크에서만
시험하고 포트 포워딩하지 않아야 합니다. 운영 전에는 HTTPS/mTLS 또는 인증된
로컬 게이트웨이를 추가해야 합니다.

## 기본 배선

- 솔레노이드 릴레이 IN: GPIO 26 (`RELAY_LOW_TRIGGER`가 `true`면 LOW에서 동작.
  평소에 릴레이 LED가 켜져 있으면 `false`로 바꿉니다.)
- 문 닫힘 리드/리미트 센서: GPIO 19, 닫힘일 때 GND로 연결
- 솔레노이드는 릴레이 접점을 거친 별도 전원으로 구동하고 ESP32와 공통 GND를
  사용합니다. 코일 양단에 플라이백 다이오드를 답니다.
- 실제 잠금 확인에는 릴레이 명령만 사용하지 말고 잠금 위치 피드백 센서를
  추가해야 합니다.

## 초음파 센서 3개 (A02YYUW, DFRobot SEN0311)

temi의 라이다는 바닥 가까이 한 평면만 보기 때문에 책상 상판, 열린 사물함 문,
유리, 바구니 높이의 물체를 놓칠 수 있습니다. 바구니 앞·왼쪽·오른쪽에 A02YYUW를
달면 temi 앱이 goTo 이동 중에 이 거리를 함께 보고 멈췄다가, 길이 열리면 같은
목적지로 다시 출발합니다.

| 센서 | 보드 표시 | UART |
|---|---|---|
| 앞 | D16 (보드에 따라 RX2) | UART2 전용 |
| 왼쪽 | D32 | UART1 전용 |
| 오른쪽 | D33 | 소프트웨어 시리얼 (0.5.0부터) |

S·V·G 핀이 줄지어 있는 ESP32 확장 보드(쉴드)라면, 위 표의 D 번호 줄에 센서 하나씩 꽂습니다.

| 센서 선 색 | 확장 보드 | 뜻 |
|---|---|---|
| 초록 (TX) | **S** | 신호. 센서가 거리값을 보내는 선 |
| 빨강 (VCC) | **V** | 전원 + |
| 검정 (GND) | **G** | 전원 − (그라운드) |
| 파랑 (RX) | 아래 GPIO의 **S** | 측정 신호. ESP32가 센서로 보내는 선 |

| 센서 | 파랑(RX) 선을 꽂을 핀 |
|---|---|
| 앞 | D17 (보드에 따라 TX2) |
| 왼쪽 | D25 |
| 오른쪽 | D27 |

확장 보드의 V 줄 전압은 보드의 점퍼(3.3V/5V 선택)나 DC 전원 잭에서 옵니다. 점퍼가
없거나 DC 잭 전원이 필요한 보드는 USB만 꽂으면 V 줄에 전기가 오지 않아 센서가 꺼진
채로 있습니다. 점퍼는 **3.3V** 쪽에 둡니다.

- VCC는 **ESP32 3.3V**, GND는 공통 GND에 연결합니다. 센서는 3.3~5V에서 동작하고
  평균 8mA 이하라 3.3V로 충분합니다. 5V로 공급하면 TX 출력이 5V일 수 있으니
  그때는 TX 선에 분압 저항(예: 1kΩ/2kΩ)을 넣으세요. ESP32 핀은 5V를 견디지 못합니다.
- 센서 RX 선은 위 표의 핀에 연결합니다. 펌웨어가 50ms마다 센서 하나씩 측정 신호(0x55)를
  보내므로 각 센서는 150ms마다 측정합니다. A02YYUW의 'UART controlled' 버전은 이 신호가
  없으면 측정하지 않습니다. 스스로 측정하는 'UART auto' 버전은 연결해도 문제없습니다.
- 선 색은 제품 라벨 기준으로 확인하세요. 핀 순서는 VCC, GND, RX, TX입니다.
- UART0은 USB 시리얼 모니터(비밀번호 입력)용이라 비워 둡니다. ESP32의 하드웨어
  UART는 3개뿐이라 오른쪽 센서는 소프트웨어 시리얼(라이브러리 매니저의
  `EspSoftwareSerial`)로 받습니다. 0.5.0부터 세 센서가 각자 수신선을 가지므로
  번갈아 읽지 않고, 값이 약 0.1~0.3초마다 갱신됩니다(앱 허용 한도 0.8초).
  0.4.x는 좌우가 UART1을 번갈아 써서 0.7초 넘게 늦어지는 일이 잦았습니다.
- 측정 범위는 3~450cm, 감지각은 약 60°입니다. 세 센서가 같은 40kHz를 쓰므로
  앞 센서와 측면 센서는 서로 정면으로 마주 보지 않게 바깥쪽으로 향하게 답니다.
- 설치 높이는 라이다가 못 보는 높이(바구니 앞 끝, 책상 상판 높이 근처)로 잡고,
  바구니나 temi 몸체가 빔 안에 들어오지 않게 합니다.
- 앞 센서를 temi 화면(모니터) 위에 달았다면 **기능 설정 → 앞 초음파 센서가 화면에
  달림**을 켭니다. 화면이 기울면 빔이 바닥이나 천장을 보기 때문에, 이 설정을 켜면
  goTo 이동 중에는 앱이 화면을 0°로 붙잡아 둡니다. 화면이 0°±5° 안에 들어오기 전까지는
  출발하지 않고("화면 각도를 맞춘 뒤 출발할게요."), 이동 중에 화면이 기울면 바로
  멈춥니다. 화면을 테이프나 브래킷으로 묶지 마세요. 모터가 계속 돌리려고 하다가
  고장 날 수 있습니다. 이 고정은 temi Settings 권한이 필요하고, Launcher 19627 미만에서는
  달리는 동안 각도를 바꿀 수 없어 멈춘 상태에서만 맞춥니다.

벤치 점검: 스케치 위쪽 `SONAR_DEBUG_PRINT`를 1로 바꿔 업로드하면 시리얼 모니터에
1초마다 `front=823mm(40ms) left=... right=...`가 찍힙니다. 아무것도 없는 복도에서
값이 450cm 근처나 큰 값으로 나오는지, 손을 대면 줄어드는지 확인한 뒤 0으로
되돌리세요. `--`는 그 센서에서 아직 정상 프레임을 한 번도 받지 못했다는 뜻입니다.

temi 앱은 **기능 설정 → 초음파 센서로 장애물 감지**를 켜야 사용합니다(바구니
연동이 켜져 있어야 함). 설정 화면 아래에 세 거리값이 실시간으로 표시됩니다.
앱 동작은 다음과 같습니다.

- 앞: 속도에 따라 멈춤 거리 결정 (0.2m/s → 42cm, 0.5m/s → 60cm, 0.7m/s → 72cm)
- 좌·우: 12cm 이하이면 멈춤
- 멈춘 뒤에는 모든 센서가 멈춤 거리보다 15cm 더 멀어진 상태가 1.5초 유지되면 다시 출발
- 30초 동안 길이 열리지 않으면 이동 실패(ABORT)로 보고 → 배부는 '다시 시도/건너뛰기',
  순찰은 다음 지점으로 넘어감
- 켜져 있는 동안 센서 값이 1초 넘게 안 오거나 한 센서라도 값이 없으면 출발하지
  않고 멈춥니다(안전 우선). 센서 없이 움직이려면 설정에서 끄세요.
- 사람에게 다가가는 좌표 이동은 목표 60cm 안에서 앞 센서를 무시합니다.
- 따라가기(beWithMe)는 앞 30cm, 좌·우 12cm 이하이면 멈추고 따라가기를 끝냅니다. 앞 센서는
  정면을 향할 때만 봅니다. 길이 열려도 자동으로 다시 따라가지 않습니다.

## 잠금 동작과 비밀번호

솔레노이드는 배부용 열림 명령(`UNLOCK`) 한 번에 `OPEN_MS`(2초) 동안만 통전되고 스스로 다시
걸립니다. 통전 종료는 타이머가 강제로 수행하며, 다음 열기까지 `COOLDOWN_MS`
(10초)를 기다려야 합니다. 상태의 `lock: UNLOCKED`는 "이번 수령을 위해 풀어 준
상태"라는 뜻이고 `LOCK`/`SAFE_STATE`를 받으면 `LOCKED`로 돌아갑니다.

열 수 있는 경로는 세 가지이며 모두 비밀번호가 맞아야 합니다.

- temi 앱: 수령 지점에 도착하면 화면에서 비밀번호를 입력받아 `UNLOCK` 명령의
  `password` 필드로 보냅니다. 앱은 비밀번호를 저장하지 않고 펌웨어가 검증합니다.
- temi 앱의 수동 열기: 배부와 관계없이 `MANUAL_UNLOCK`으로 엽니다. 수동 잠금을 누르거나
  60초가 지날 때까지 솔레노이드가 계속 통전됩니다. 문·적재 센서는 확인하지 않습니다.
- 시리얼 모니터(115200 baud): 비밀번호를 입력해 전송하면 솔레노이드만 한 번
  동작합니다. 벤치 시험용이며 앱의 배부 상태는 바뀌지 않습니다.

5번 연속 틀리면 모든 경로를 30초 동안 거부합니다.

적재 센서(HX711/로드셀)는 현재 인터페이스만 예약돼 있습니다. 스케치의
`BASKET_TEST_MODE`는 센서가 연결되지 않은 벤치 테스트에서만 사용할 수 있고,
temi 실기 주행에서는 반드시 0으로 두고 실제 센서 판독을 구현해야 합니다.

## API

### 상태 조회

```text
GET /api/v1/basket/status
Authorization: Bearer <device-token>
```

응답 예시:

```json
{
  "success": true,
  "data": {
    "status": {
      "protocolVersion": 1,
      "deviceId": "basket-01",
      "firmwareVersion": "0.5.1",
      "sequence": 42,
      "uptimeMs": 1234567,
      "door": "CLOSED",
      "lock": "LOCKED",
      "sensor": "OK",
      "weightGrams": null,
      "loadState": "UNKNOWN"
    }
  }
}
```

적재 센서가 아직 없어 `weightGrams`는 `null`, `loadState`는 `UNKNOWN`입니다. `BASKET_TEST_MODE=1`이면
각각 `0`과 `OK`를 보냅니다.

`door`는 `OPEN/CLOSED/UNKNOWN`, `lock`은 `LOCKED/UNLOCKED/UNKNOWN`,
`sensor`와 `loadState`는 `OK/OVERLOAD/UNBALANCED/SENSOR_FAULT/UNKNOWN` 중
하나입니다. 앱은 `UNKNOWN`, 과적, 불균형, 센서 오류를 안전하지 않은 상태로
취급해야 합니다.

### USB 없이 펌웨어 업데이트 (0.4.0부터)

펌웨어 0.4.0부터는 Wi-Fi로 업데이트할 수 있습니다(ArduinoOTA, UDP 3232). 0.4.0을 처음
올릴 때만 USB가 필요합니다. 프로젝트 폴더에서 다음을 실행하면, 스크립트가 바구니 ESP32를
찾아 빌드하고 Wi-Fi로 올립니다. 업데이트가 시작되면 바구니를 잠근 뒤 재시작합니다.

```powershell
.\scripts\upload-esp32-ota.ps1
```

업데이트 비밀번호는 `arduino_secrets.h`의 `TEMI_OTA_PASSWORD`이고, 따로 정하지 않으면
`TEMI_DEVICE_TOKEN`을 씁니다. `-DebugSonar`를 붙이면 센서 진단 출력이 켜진 펌웨어를 올립니다.

### 진단 조회 (USB 시리얼 모니터 대신)

```text
GET /api/v1/diagnostics
Authorization: Bearer <device-token>
```

`firmwareVersion`, `rssiDbm`(Wi-Fi 신호, -70보다 낮으면 약함), `resetReason`(마지막 재시작
원인. `BROWNOUT`이면 전원 부족), `wifiReconnects`, `freeHeapBytes`, `otaReady`, 그리고 센서별
`mm`·`badFrames`·`rawBytes`(받은 바이트 수, 0이면 센서 신호가 핀에 오지 않음)를 돌려줍니다.

### 통신 자동 복구 (0.4.1부터)

| 감지한 상태 | Wi-Fi 모듈 초기화 | ESP32 재시작 |
| --- | --- | --- |
| Wi-Fi 연결 또는 IP 주소 없음 | 1분 후 | 3분 후 |
| 인증 요청 없음 | 마지막 인증 요청에서 3분 후 | 마지막 인증 요청에서 6분 후 |

0.4.2부터는 첫 인증 요청이 오기 전에도 부팅 시점부터 시간을 잽니다.
Wi-Fi 연결이 끊기면 10초마다 재접속합니다. 모듈을 초기화한 뒤에는
최소 1분 동안 재연결을 기다립니다. 잠금장치가 작동하는 동안에는
초기화와 재시작을 미룹니다. 자동 재시작 후 첫 인증 요청이 성공할 때까지
다시 자동 재시작하지 않습니다.

테미 앱을 종료하거나 연동을 끈 경우에도 요청이 끊겨 한 번 재시작할 수 있습니다.
재시작하면 메모리에 저장한 배송 준비 정보가 초기화되므로 진행 중인 배송은
다시 준비해야 할 수 있습니다. 진단 API의 `radioResets`는 이번 부팅 이후 모듈
초기화 횟수이고, `recoveryBoot`는 통신 장애로 자동 재시작했는지를 나타냅니다.

### 초음파 거리 조회

```text
GET /api/v1/ranges
Authorization: Bearer <device-token>
```

```json
{
  "success": true,
  "data": {
    "protocolVersion": 1,
    "deviceId": "basket-01",
    "uptimeMs": 1234567,
    "ranges": {
      "front": { "mm": 823, "ageMs": 40, "badFrames": 0 },
      "left": { "mm": 1500, "ageMs": 210, "badFrames": 0 },
      "right": { "mm": null, "ageMs": null, "badFrames": 3 }
    }
  }
}
```

`mm`은 마지막 정상 프레임의 거리, `ageMs`는 그 값이 측정된 뒤 지난 시간입니다.
아직 한 번도 못 받은 센서는 둘 다 `null`입니다. `badFrames`가 계속 늘면 배선이나
잡음을 확인하세요. temi가 주행 중에는 0.15초마다 호출하므로 시리얼에 로그를 남기지
않습니다.

### 명령

```text
POST /api/v1/basket/commands
Authorization: Bearer <device-token>
Content-Type: application/json
```

공통 필드:

```json
{
  "protocolVersion": 1,
  "requestId": "uuid",
  "command": "PREPARE_MISSION"
}
```

허용 명령과 추가 필드는 다음과 같습니다.

| 명령 | 추가 필드 | 조건 |
|---|---|---|
| `PREPARE_MISSION` | `missionId`, `stopId`, `expectedQuantity` | 문 닫힘, 잠김, 센서 정상, 적재 정상 |
| `UNLOCK` | `missionId`, `stopId`, `expectedQuantity`, `password` | 비밀번호 일치, 동일한 준비 작업, 문 닫힘, 잠김, 센서 정상 |
| `LOCK` | `missionId`, `stopId` | 문 닫힘, 동일한 준비 작업 |
| `SAFE_STATE` | `reason` | 문 닫힘 확인 후 준비 작업 해제 및 잠금 |
| `MANUAL_UNLOCK` | `password` | 비밀번호 일치, 쿨다운 아님. 최대 60초 열림 |
| `MANUAL_LOCK` | 없음 | 항상 허용. 솔레노이드 통전을 끊음 |

`UNLOCK`과 `MANUAL_UNLOCK`의 비밀번호 오류는 `400 password_required`(누락),
`403 invalid_password`(불일치), `429 password_locked_out`(연속 실패 제한),
`503 password_not_configured`(펌웨어 미설정)로, 쿨다운 중이면 `409 cooldown`으로
응답합니다.

성공 응답은 요청의 `requestId`를 그대로 반환합니다.

```json
{
  "success": true,
  "data": {
    "requestId": "uuid",
    "status": { "protocolVersion": 1, "deviceId": "basket-01" }
  }
}
```

`requestId`가 같은 명령은 펌웨어가 마지막 응답을 재사용하고 솔레노이드를 다시
움직이지 않습니다. Android 클라이언트는 부작용 명령의 HTTP timeout을
자동 재시도하지 않습니다. 응답을 잃은 경우 먼저 status를 조회해야 합니다.

ESP32 재부팅 시 릴레이는 꺼지고 명령 상태는 항상 잠금으로 초기화됩니다. 마지막 명령의
idempotency 기록은 재부팅 후 복구하지 않으므로, 재부팅 전의 `UNLOCK`을
그대로 재생할 수 없습니다.

## PC 시뮬레이터

실제 ESP32 없이 앱 HTTP 클라이언트를 시험하려면 Python 3.10+ 표준 라이브러리만
사용하는 시뮬레이터를 실행합니다.

PowerShell:

```powershell
$env:BASKET_DEVICE_TOKEN = 'local-device-token'
$env:BASKET_UNLOCK_PASSWORD = 'local-unlock-password'
python .\simulator\basket_simulator.py --port 8788 --device-id basket-01
```

`basket-client` 설정의 `baseUrl`을 `http://127.0.0.1:8788`로 지정합니다.
시뮬레이터도 실제 펌웨어처럼 기본 잠금, Bearer 인증, 미리 준비된 작업과
문 닫힘 조건, 중복 `requestId` 처리를 적용합니다. `MANUAL_UNLOCK`과 `MANUAL_LOCK`은
지원하지 않습니다.

## 센서 확장 순서

1. 문 센서와 잠금 위치 센서를 먼저 추가합니다.
2. HX711 + 로드셀 1개로 총 무게와 수령 감지를 보정합니다.
3. 무게중심까지 필요하면 바구니 네 모서리에 로드셀 4개를 배치합니다.
4. 센서 단선·드리프트·과적·불균형은 모두 `UNKNOWN`/오류로 보고 출발을
   차단합니다.

LLM은 잠금 해제에 사용하지 않습니다. 음성 이동 명령은 LLM이 고르지만, temi 앱이 안전
조건과 저장 위치를 확인한 뒤에만 실행합니다.
