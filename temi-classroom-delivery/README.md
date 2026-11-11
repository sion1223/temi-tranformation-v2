# temi 수업용품 배부 앱

temi V3의 바구니에 수업용품을 싣고, 지도 위 학생 지점을 순서대로 방문해 배부하는 Android 앱입니다. 이 1차 버전은 별도 바구니 센서가 없다는 전제이므로, 각 지점에서 학생이나 교사가 화면의 **수령 확인 · 다음으로** 버튼을 눌러야 다음 지점으로 이동합니다.

버전 0.5.0부터 음성은 temi 내장 ASR을 먼저 거치지 않습니다. 앱이 최대 20초의 원음 WAV를 메모리에 받고, 백엔드의 `gemini-3.8-flash`가 발화를 직접 이해해 **앱 안전 명령 / 기기 음량 / 학교 안내 / 일반 대화** 중 하나를 선택합니다. 일반 대화도 Gemini가 답하고, 앱의 모든 음성 출력은 Gemini TTS가 담당합니다. 기본 물품·교직원 자료는 계속 APK에 포함하며, API 키도 APK에 넣지 않습니다.

## 구현된 동작

버전 0.6.0에는 **사람 찾아 배부** 화면을 추가했습니다. 테미 카메라에서 사람을 탐지·추적하고, 정면의 거리 확인된 한 명을 임시 배부 지점으로 연결합니다. 사용법과 자동 접근 조건은 [사람 탐지 문서](docs/PERSON_DETECTION.md)를 참고하세요. 먼 사람의 영상 탐지와 정확한 지도 좌표 계산은 구분하며, 자동 접근에는 현재 테미의 1.3~2m 거리 확인이 필요합니다.

1. 앱 시작 시 `delivery_route.json`을 읽고 temi 연결 상태와 저장 위치를 확인합니다.
2. 배부 시작 전에 모든 지점과 복귀 위치가 유효한지 검사합니다.
3. 최대 `0.2 m/s`의 저속으로 첫 학생 지점에 이동합니다.
4. 도착 콜백을 받은 뒤 한국어로 수령할 물품과 수량을 안내합니다.
5. 수령 확인 후 다음 지점으로 이동하고, 마지막 지점을 마치면 복귀 위치로 돌아갑니다.
6. 이동 실패 시 자동 재시도하지 않고 `다시 시도`, `건너뛰기`, `지금 복귀` 중 하나를 사람이 선택하게 합니다.
7. 언제든 긴급 정지할 수 있습니다.

앱이 시작되거나 다시 화면에 나타날 때 temi Settings 권한이 있으면 런처의 일반 위치 이동 기본값도 `VERY_SLOW`(약 `0.3 m/s`), 따라가기 기본값은 지원되는 최저 단계인 `SLOW`(약 `0.5 m/s`)로 낮춥니다. 앱이 직접 실행하는 배부·홈베이스·저장 위치 이동에는 이보다 낮은 최대 `0.2 m/s` 제한을 매번 명시합니다.

핵심 로직은 temi SDK와 분리된 `DeliveryStateMachine`에 있습니다. Android/SDK 연결은 `TemiRobotGateway`, 작업 명령 실행은 `DeliveryCoordinator`가 담당합니다.

## AI 물품 설명 및 학교 담당자 찾기

구성은 다음처럼 분리되어 있습니다.

```text
temi 앱
  ├─ APK 내장 승인 자료 ────────────────┐
  │   PC가 없어도 즉시 사용             │
  └─ 선택적 ai-guide-backend            │
      └─ Gemini              │
          연결·생성 실패 ────────────────┘
                    ▼
          확인된 정보만 화면·Gemini TTS 안내

음성 원음(WAV)
  └─ Gemini 음성 라우터
      ├─ 앱 안전 명령 ── 로컬 허용 목록 재검사 ── temi SDK 동작
      ├─ 기기 음량 ───── 명령·범위·권한 검사 ── temi SDK setVolume
      ├─ 학교 안내 ───── 승인된 내장/서버 자료로 답변
      └─ 일반 대화 ───── Gemini 답변 → Gemini TTS
```

- Android 라이브러리: `ai-guide-client/`
- 독립 백엔드: `ai-guide-backend/`
- 공개 기본 설정: `app/src/main/assets/ai_guide_config.json`
- 로컬 디버그 설정: `app/src/debug/assets/ai_guide_config.local.json` (Git 제외)
- 로봇 내장 물품 자료: `app/src/main/assets/offline_supply_items.json`
- 로봇 내장 공개 교직원 자료: `app/src/main/assets/offline_staff_directory.json`
- 교사 입력 예시: `ai-guide-backend/data/items.json`
- 교직원 명단: `ai-guide-backend/data/staff-directory.json`
- 배달 물품 연결 키: `delivery_route.json`의 `guideItemId`

현재 예시 경로의 `과학 실험 키트`는 `science-kit`에 연결되어 있습니다. temi가 학생 지점에 도착하면 **AI 사용법 설명 듣기** 버튼이 나타나고, 생성된 설명을 화면에 표시한 뒤 Gemini TTS로 읽습니다. 설명이 끝나도 로봇은 자동 출발하지 않으며 기존처럼 사람이 **수령 확인 · 다음으로**를 눌러야 합니다.

### PC AI 보강을 선택적으로 연결하기

1. 교사용 PC에서 `ai-guide-backend/README.md`를 따라 서버를 준비합니다.
2. Gemini 키는 `GEMINI_API_KEY`로 `ai-guide-backend/.env`에만 저장합니다.
3. `app/src/main/assets/ai_guide_config.json`을 `app/src/debug/assets/ai_guide_config.local.json`으로 복사하고 `enabled`를 `true`로 바꿉니다.
4. 로컬 설정의 `baseUrl`을 교사용 PC의 실제 LAN 주소로 바꿉니다. 예: `http://192.168.104.50:8787`
5. 백엔드의 필수 `TEMI_CLIENT_TOKEN`과 로컬 설정의 `clientToken`에 같은 긴 임의 값을 넣고 디버그 APK를 다시 빌드합니다. 로컬 설정 파일은 Git에서 제외됩니다. 이 값은 교실망 접근 게이트이며 TLS를 대신하지 않습니다.
6. 같은 Wi-Fi에서 temi가 교사용 PC의 8787 포트에 접근할 수 있는지 확인합니다.

이 절차를 하지 않아도 화면의 로봇 내장 안내는 활성화되지만, 원음을 이해해야 하는 음성 라우팅은 백엔드 연결이 필요합니다. 개발 장비의 Git 제외 로컬 설정에서 `enabled: true`로 설정한 경우에만 앱이 PC의 Gemini 라우터와 선택적 AI 보강을 사용합니다. 설명·담당자 안내는 PC 연결 실패 시 내장 자료로 전환하지만, 음성은 temi ASR로 몰래 되돌아가지 않고 오류를 표시합니다. 디버그 APK만 교실 내부 HTTP 주소를 허용하며, release APK는 HTTPS 서버를 사용해야 합니다. Gemini 키, 관리자 토큰, 학생 이름, 로봇 좌표는 APK의 AI 요청에 포함하지 않습니다.

화면 상단의 **학교 담당자 찾기**에는 “진로 상담은 어떤 선생님을 찾아야 하나요?”처럼 업무·과목·이름을 입력합니다. 앱과 백엔드는 `visibility: public`인 명단을 결정론적으로 검색하고, 일치 항목이 없으면 모델도 임의 답을 만들지 않습니다. 현재 로봇 내장 `offline_staff_directory.json`과 백엔드 `staff-directory.json`은 실제 교직원을 임의로 만들지 않기 위해 비어 있습니다. 승인된 공개 업무·과목·위치 데이터를 두 파일에 반영하고 APK를 다시 빌드해야 PC 없이 실제 담당자를 찾을 수 있습니다. 학생 개인정보, 연락처, `internal` 항목은 로봇 내장 명단에 넣지 않습니다.

PC·API 키·인터넷 연결이 끊겨도 APK 내장 자료를 화면에 표시합니다. Gemini TTS 음성 출력에는 백엔드 연결이 필요합니다. 화면에 `로봇 내장 교직원 명단 안내` 또는 `로봇 내장 승인 자료 안내`라고 표시하므로 모델 응답으로 오인하지 않습니다.

### 말을 마친 뒤 `Failed to connect` 오류가 날 때

녹음은 끝났지만 PC 음성 서버에 접속하지 못한 상태입니다. PC를 다시 켜거나 Wi-Fi에 재접속하면 서버가 꺼져 있거나 DHCP로 PC 주소가 바뀔 수 있습니다.

1. `ai-guide-backend`에서 `npm run build` 후 `npm start`로 서버를 실행하고, PC의 `http://127.0.0.1:8787/health` 응답을 확인합니다.
2. PC의 현재 Wi-Fi IPv4 주소와 `app/src/debug/assets/ai_guide_config.local.json`의 `baseUrl`을 맞춥니다. 이 설정은 APK 안에 포함되므로 파일 수정 후에는 APK를 다시 빌드하고 `adb install -r`로 설치해야 합니다.
3. 테미와 PC가 같은 Wi-Fi에 연결되어 있고 테미에서 PC의 TCP 8787 포트에 접근할 수 있는지 확인합니다. `adb mdns services`로 테미의 현재 ADB 주소를 찾을 수 있습니다.

원음 LLM 기능을 사용하는 동안 PC와 백엔드를 계속 켜 두어야 합니다. 반복적인 PC 주소 변경은 공유기의 DHCP 주소 예약으로 방지할 수 있습니다.

## 음성 질문과 MVP 기능 설정

학교 담당자 질문은 키보드 외에 다음 세 방식 중 하나를 앱의 **기능 설정**에서 선택할 수 있습니다.

- 버튼을 한 번 눌러 원음 녹음 시작·다시 눌러 종료
- 버튼을 누르고 있는 동안 원음 녹음
- “Hey temi” 호출 또는 버튼으로 원음 녹음 시작

세 방식 모두 Android 마이크에서 16 kHz 모노 16-bit PCM을 메모리에만 녹음합니다. 말이 끝난 뒤 1.5초간 무음이면 자동 종료하고, 인증된 `POST /api/v1/voice/route`로 WAV를 보냅니다. temi Kiosk에는 `OVERRIDE_STT=true`를 선언하므로 호출어 뒤 temi ASR이 선행하지 않으며, `WakeupWordListener`는 녹음 시작 신호로만 사용합니다. 백엔드는 WAV 형식·길이·크기를 재검사하고 원음이나 전사문을 파일·로그에 저장하지 않습니다.

Gemini는 원음에서 전사문과 목적지를 한 번에 반환합니다. 다만 물리 동작은 LLM 결과만 믿지 않고 앱 내부의 결정론적 명령 해석기를 다시 통과합니다. 다음 명령만 temi SDK 동작으로 실행합니다.

- `홈베이스로 가`, `홈베이스로`, `충전기로 가`, `충전하러 가` → `goTo("home base")`
- `<저장 위치>로 가` (예: `교탁으로 가`) → temi 지도에 실제 저장된 이름을 확인한 뒤 `goTo(location)`
- `나를 따라와` → `beWithMe(SLOW)`
- `멈춰`, `정지해` → `stopMovement()`

주행 명령은 **배부·주행 제어 기능**이 켜져 있고 temi SDK 연결이 준비된 경우에만 실행합니다. 단, 정지 명령은 안전을 위해 해당 설정이 꺼져 있어도 동작합니다. 등록되지 않은 위치는 추측하거나 AI로 넘기지 않습니다. 배부 중 홈베이스·저장 위치·따라가기 명령을 받으면 현재 미션을 먼저 정지·취소한 뒤 새 명령을 보내며, 긴급 정지 상태에서는 화면에서 안전 확인 및 재설정 전까지 음성으로 이동을 재개할 수 없습니다. 배부 및 홈베이스·저장 위치 이동은 최대 `0.2 m/s`로 제한합니다. 따라가기는 temi SDK가 사용자 지정 속도와 `VERY_SLOW`를 지원하지 않으므로 지원되는 최저 단계인 `SLOW`(약 `0.5 m/s`)를 사용합니다.

라우터가 `robot_command`를 반환했어도 허용 문장과 일치하지 않으면 실행하지 않습니다. `school_assistant`는 승인된 학교 자료로 보내고, `assistant`는 Gemini의 일반 답변을 화면과 Gemini TTS로 출력합니다. 어떤 경로로 분류됐든 로컬 해석기가 정확한 정지·이동 명령을 찾으면 안전 정책이 우선합니다. 실제 기기에서 관측된 `홈베이스 → 본베이스` 보정은 남아 있지만 Gemini 전사 경로에서는 일반적으로 필요하지 않습니다.

`소리 좀 키워 줘`, `음량 내려 줘`, `볼륨 5로 설정`, `음소거`는 Gemini의 구조화 `device_command`로 처리합니다. 서버와 앱이 올림·내림·0~10 단계 설정만 허용하고, temi 연결과 SETTINGS 권한을 확인한 뒤 SDK로 직접 요청합니다. 내장 NLU는 사용하지 않으며 주행 기능이 꺼져 있어도 음량은 조절할 수 있습니다. 백분율은 가장 가까운 0~10 단계로 변환합니다. 음소거 해제는 원하는 단계 지정이나 음량 올림으로 할 수 있습니다.

음악 재생·정지·곡 선택은 현재 지원되는 직접 연결이 없습니다. SDK 1.138.0의 미디어바 API는 지원 종료 상태여서 기존 NLU 음악 기능을 대체할 수 없습니다. 사용할 음악 앱의 제어 인터페이스 또는 허가된 음원 소스가 정해져야 복구할 수 있습니다. 자세한 API 근거는 [음성 백엔드 문서](ai-guide-backend/README.md)를 참고하세요.

**기능 설정**에서는 AI 안내, Gemini 음성 출력, 음성 명령·질문, 화면 계속 켜기, immersive 화면, 뒤로가기 차단, 배부·주행 제어, Arduino 바구니 연동을 각각 켜고 끌 수 있습니다. Kiosk 앱 선택과 부팅 자동 실행은 안전상 앱 토글이 아니라 temi Settings의 Kiosk 설정이 계속 담당합니다.

## 머리 각도 유지와 사람 추적

메인 화면의 **머리 각도 · 사람 추적**에서 −30°~+50°의 정수 각도를 입력하고 **이 각도로 유지**를 누릅니다. 0°는 정면, 음수는 아래, 양수는 위입니다. **현재 각도 가져오기**는 입력값만 바꾸며, 적용 버튼을 눌러야 움직입니다. **각도 유지 해제**는 이후의 각도 보정을 해제합니다.

**사람 추적 켜기 / 끄기**는 temi의 Track User(자동으로 사람을 바라보는 기능)를 제어합니다. 걸어서 따라오는 `나를 따라와` 명령과는 별개입니다. 각도를 유지하면 Track User와 사람 감지를 끄며, 사람 추적을 켜면 각도 유지를 해제합니다. 최초 실행에는 기존 추적 설정을 유지하고, 사용자가 선택한 이후에는 그 설정을 저장합니다. 유지 해제만으로 사람 추적을 켜지는 않습니다. 추적 끄기는 주행용 장애물 센서 설정을 변경하지 않습니다.

temi Settings 권한이 필요합니다. 메인 화면의 **Kiosk 1회 설정 시작**으로 기존 권한 설정을 이용합니다. 버튼은 요청 여부가 아니라 SDK에서 읽은 현재 추적 상태를 표시합니다. 인사 모드에서는 SDK가 추적 설정을 무시하므로, 각도 유지·사람 추적 적용 시 기본 모드로 전환한 뒤 설정합니다. 비동기 모드 전환은 최대 5초까지 기다리며, 실패하면 상태 메시지를 표시하고 머리 보정을 강행하지 않습니다. Launcher가 모드 전환 중 이 앱의 기존 Kiosk 선택을 해제하면 SDK의 공식 복원 요청을 보내므로 시스템의 Kiosk 허용 화면이 한 번 나타날 수 있습니다. 원래 Kiosk 앱이 아니었다면 이를 새로 요청하지 않습니다. Privacy 모드는 자동 변경하지 않습니다. 제어 중 외부에서 인사 모드로 바꾸면 다시 적용하기 전까지 각도 보정을 쉽니다.

앱이 보이는 동안 1초마다 실제 각도를 확인하고 오차가 2°를 넘을 때만 3초 이상의 간격으로 속도 0.25의 `tiltAngle` 명령을 보냅니다. 연속 4회에도 목표에 도달하지 못하면 보정을 중단하고 재적용을 기다립니다. 정지 명령·긴급 정지 후에는 자동 보정이 정지를 취소하지 않도록 다시 적용하기 전까지 중단합니다. 긴급 정지 중에는 재설정도 필요합니다. 따라가기·로봇 들기·끌기·홈베이스 복귀·충전 중과 앱이 보이지 않을 때에는 보정을 쉬며, 구형 Launcher(19627 미만)는 일반 이동 중에도 쉽니다.

이 기능은 SDK를 통한 각도 복원이며 전체 시스템의 모터 잠금이 아닙니다. 다른 앱·시퀀스·시스템 동작이 머리를 먼저 움직일 수 있고, 앱 종료 중에는 보정하지 않습니다. 저장된 목표 각도는 앱을 다시 열면 사용하지만, 사람 추적은 마지막으로 선택한 설정이 유지됩니다. 적용 직후 표시되는 `이동 중`과 SDK 피드백으로 확인한 `유지 중`을 구분합니다.

근거: [공식 Movement 문서](https://github.com/robotemi/sdk/wiki/Movement), [Detection & Interaction](https://github.com/robotemi/sdk/wiki/Detection-%26-Interaction), [SDK 1.138.0 릴리스](https://github.com/robotemi/sdk/releases/tag/v1.138.0).

## 상시구동과 즉시 종료

Manifest에는 temi Kiosk metadata와 temi 전용 부팅 receiver가 들어 있습니다. 최초 설치 후 한 번만 temi **Settings > Apps > Kiosk**에서 이 앱을 홈 앱으로 선택하고 Kiosk를 켜야 합니다. 이후 부팅·홈 복귀 시 temi Launcher가 앱을 다시 표시합니다. 앱은 화면 켜짐과 immersive 모드를 유지하고 Kiosk 중에는 Back을 소비합니다.

우측 상단의 **앱 즉시 종료** 버튼은 확인창 없이 한 번의 탭으로 동작합니다. 버튼을 누르면 temi 정지와 Kiosk 해제를 각각 최선 시도한 뒤, 성공 여부와 관계없이 Android 작업을 제거하고 앱 프로세스를 즉시 종료합니다. Kiosk 해제 권한이 없거나 temi SDK가 준비되지 않은 상태에서는 프로세스 종료 후 temi Launcher가 앱을 다시 열 수 있으므로, 최초 1회 **Kiosk 설정 시작**에서 Settings 권한을 허용해야 완전히 빠져나갈 수 있습니다. 프로세스가 비정상 재시작되면 SDK가 준비된 최초 1회에 남아 있을 수 있는 이전 이동을 안전 정지합니다. 배터리 방전, OTA, 앱 crash, ADB `force-stop`까지 앱 코드가 절대적인 상시구동을 보장할 수는 없습니다.

## ESP32/Arduino 바구니 준비

- Android 연결 모듈: `basket-client/`
- Arduino IDE 펌웨어·배선·프로토콜: `arduino-basket-controller/`
- APK 실행 후: 우측 상단 **기능 설정**에서 Arduino 주소·장치 ID·장치 토큰 입력
- 기본값 템플릿: `app/src/main/assets/basket_config.json`

현재 기본 주소와 장치 ID는 각각 `http://192.168.105.177`, `basket-01`입니다. 실제 장치 토큰은 소스나 APK 기본값에 넣지 않고, APK 설치 후 기능 설정에서 ESP32의 `DEVICE_TOKEN`과 같은 값을 입력합니다. 기본 연동 스위치는 비활성이라 토큰을 설정하기 전에는 잠금장치를 움직이지 않습니다.

연동을 켠 배부는 `STATUS → PREPARE_MISSION → 이동 → STATUS → UNLOCK → 수령 → LOCK` 순서로 진행합니다. `LOCK` 응답을 확인하기 전에는 다음 지점으로 출발하지 않으며, 다음 지점이 있으면 잠금 직후 그 지점의 `PREPARE_MISSION`까지 확인합니다. 도착 시 자동 잠금 해제가 실패하면 원인을 표시하고 **바구니 열기 · 재시도**를 제공하며, 잠금 해제가 확인되기 전에는 **수령 확인 · 다음으로**를 누를 수 없습니다. 취소·긴급 정지·즉시 복귀 시에는 `SAFE_STATE` 안전 잠금을 요청합니다.

현재 펌웨어는 로드셀 구현 전 `BASKET_TEST_MODE=0`에서 `loadState=UNKNOWN`을 반환하므로 `PREPARE_MISSION`을 의도적으로 거부합니다. 서보 벤치 시험에서만 `BASKET_TEST_MODE=1`을 사용하고, 로봇 실주행 전에는 실제 적재 센서를 구현해 다시 0으로 두어야 합니다. Gemini는 바구니 액추에이터나 temi 주행을 제어하지 않으며, 주행 음성 명령은 앱 내부 허용 목록만 사용합니다.

## 가장 안전한 좌표 설정: 저장 위치

실제 운용에서는 원시 좌표보다 temi 지도에 위치를 저장하고 이름으로 이동하는 방식을 권장합니다.

1. temi의 지도/위치 관리 화면에서 로봇을 각 배부 지점에 놓습니다.
2. 기본 설정과 정확히 같은 이름으로 `배부1`, `배부2`, `배부3`, `교탁`을 저장합니다. temi Center의 위치 이름에는 하이픈을 넣지 않습니다. 2026-09-10 실기 시험에서 `배부-1`은 저장 버튼이 비활성화되고 `배부1`은 저장되는 것을 확인했습니다.
3. 앱 화면의 `로봇 정보 새로고침`을 눌러 네 위치가 모두 표시되는지 확인합니다.
4. 사람이 없는 교실에서 빈 바구니로 먼저 시험합니다.

경로, 학생 이름, 물품, 수량은 [delivery_route.json](app/src/main/assets/delivery_route.json)에서 수정합니다.

## 원시 x/y/yaw 좌표 사용

저장 위치 대신 SDK의 `goToPosition()`을 사용하려면 목적지를 아래처럼 바꿉니다. x/y는 현재 지도 좌표, yaw는 라디안이며 `999`는 도착 후 회전하지 않는다는 뜻입니다.

```json
"destination": {
  "type": "coordinate",
  "x": 1.25,
  "y": -0.80,
  "yaw": 1.57,
  "label": "1모둠"
}
```

앱의 `로봇 정보 새로고침`은 현재 x/y/yaw를 화면에 표시합니다. 로봇을 원하는 지점과 방향에 수동으로 놓고 이 값을 기록할 수 있습니다. 좌표는 현재 로드된 지도에 종속되므로 지도를 재생성하거나 바꾸면 다시 측정해야 합니다.

## 빌드

Android Studio에서 이 폴더를 프로젝트로 열거나 PowerShell에서 실행합니다.

```powershell
cd .\temi-classroom-delivery
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17'
.\gradlew.bat -PasciiBuild test --no-daemon
.\gradlew.bat :app:assembleDebug --no-daemon
```

생성 APK:

```text
app/build/outputs/apk/debug/app-debug.apk
```

사용한 주요 버전은 Android Gradle Plugin 9.2.0, temi SDK 1.138.0, minSdk 23, targetSdk 30입니다. SDK 1.138.0은 temi 138 Launcher(최소 launcher build 19627)용이며, 이 저장소에서 확인한 실기 launcher build 19674와 호환됩니다.

현재 작업공간의 상위 경로에 한글이 있어 Windows Gradle 테스트 워커가 클래스를 못 읽는 문제를 피하도록 테스트 명령에만 `-PasciiBuild`를 사용합니다. 이 옵션의 결과는 `%USERPROFILE%\.gradle\temi-classroom-delivery` 아래에 생성됩니다. 최종 APK는 반드시 이 옵션 없이 두 번째 명령으로 다시 빌드해야 프로젝트의 `app/build/outputs/apk/debug/app-debug.apk`에 생성됩니다.

## temi에 설치

로봇과 PC를 같은 네트워크에 연결하고 ADB가 활성화된 상태에서 다음처럼 설치할 수 있습니다. 주소는 실제 로봇 주소로 바꿉니다.

```powershell
$adb = 'C:\Users\sions\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb connect '192.168.104.254:5555'
& $adb -s '192.168.104.254:5555' install -r '.\app\build\outputs\apk\debug\app-debug.apk'
```

이 기능에 사용하는 `locations`, `goTo`, `goToPosition`, `getPosition`, `stopMovement`, TTS는 별도 temi 런타임 권한이 필요하지 않습니다. 런처의 일반 이동·따라가기 기본 속도를 낮추는 `goToSpeed`, `setFollowSpeed`에는 기존 Kiosk 설정 과정에서 허용하는 temi `SETTINGS` 권한이 필요합니다. 권한이 없어도 앱이 직접 실행하는 이동의 `0.2 m/s` 제한은 적용됩니다. 지도 파일을 읽거나 편집하는 기능을 추가할 때는 `MAP` 권한을 별도로 선언하고 요청해야 합니다.

## 실기 시험 체크리스트

- 바구니와 적재물이 temi의 센서, 화면, 비상 버튼을 가리지 않는지 확인합니다.
- 적재물이 주행 중 떨어지지 않게 고정하고 로봇의 허용 하중을 확인합니다.
- 책상·가방·학생이 없는 상태에서 각 지점과 복귀 경로를 먼저 시험합니다.
- 첫 시험은 기본 제한 속도인 `0.2 m/s`를 유지하고, 사람이 항상 긴급 정지 버튼에 접근할 수 있게 합니다.
- 도착 방향이 부정확하면 저장 위치의 방향을 다시 저장하거나 `highAccuracyArrival`을 확인합니다.
- 장애물로 이동이 중단되어도 자동 재시도하지 않습니다. 주변을 확인한 뒤 사람이 재시도를 선택합니다.
