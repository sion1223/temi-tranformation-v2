# temi AI 안내 백엔드

temi 앱의 음성 처리, 학교·물품 안내, 음성 출력을 맡는 선택적 PC 서버입니다. `.env`의 키에 따라 제공자가 정해지며, 둘 다 있으면 BAZE가 우선합니다.

| 키 | 음성 받아쓰기 | 분류·답변 | 음성 출력 |
| --- | --- | --- | --- |
| `BAZE_API_KEY` | Soniox `stt-async-v6` | `gemini-3.8-flash` | `gemini-3.1-flash-tts-preview` |
| `GEMINI_API_KEY` | `gemini-3.8-flash`가 원음을 직접 처리 | `gemini-3.8-flash` | `gemini-3.8-flash-lite-tts` |

실패 시 물품·교직원 안내는 등록 자료로 대체하며, 다른 AI 제공자나 temi TTS로 전환하지 않습니다.

`BAZE_API_KEY`를 넣고 빌드한 디버그 APK는 이 서버 없이 BAZE에 직접 연결합니다. 이때 앱은 이 서버를 사용하지 않습니다.

## 실행

Node.js 22 이상이 필요합니다.

```powershell
cd .\ai-guide-backend
Copy-Item .env.example .env
npm install
npm test
npm start
```

API 키는 이 서버의 `.env` 또는 운영 secret manager에 저장합니다. `ai_guide_config.json`, JSON 응답, 로그, Git 파일에는 키를 넣지 않습니다.

> **주의:** Android 디버그 빌드는 이 폴더의 `.env`에서 `BAZE_API_KEY`를 읽어 APK에 넣습니다. 그 APK를 공유하면 키도 함께 넘어갑니다. release APK에는 들어가지 않습니다.

공유 문서에 노출된 키는 폐기하고 새 키를 발급해야 합니다.

로컬 개발에서는 추적되지 않는 `.env.local`로 `.env` 값을 덮어쓸 수 있습니다. 이 프로젝트가 OneDrive 같은 동기화 폴더 안에 있다면 키 파일은 동기화되지 않는 서버 전용 경로 또는 secret manager로 옮기세요.

주요 환경변수는 [.env.example](.env.example)을 참고하세요. 기존 OpenAI/NIM 키는 실행 경로에서 사용하지 않습니다.

받아쓰기 모델(BAZE 전용): SONIOX_STT_MODEL, 음성 분류 모델: GEMINI_VOICE_ROUTER_MODEL, 안내 모델: GEMINI_MODEL, 출력 모델/목소리: GEMINI_TTS_MODEL / GEMINI_TTS_VOICE (기본 Kore).

## 물품 안내 API

- `GET /api/v1/items`
- `GET /api/v1/items/{id}`
- `PUT /api/v1/admin/items/{id}`
- `DELETE /api/v1/admin/items/{id}`
- `POST /api/v1/guides`

관리 API는 `Authorization: Bearer <ADMIN_TOKEN>`, temi API는 필수 `TEMI_CLIENT_TOKEN`을 사용합니다. 토큰이 비어 있으면 서버는 temi 읽기 API를 `503 temi_client_not_configured`로 닫고, 정상 실행 진입도 거부합니다.

```json
{
  "itemId": "science-kit",
  "question": "처음에는 무엇을 해야 해요?"
}
```

## 교직원 디렉터리

초기 데이터는 `data/staff-directory.json`에 넣습니다. 공개 질의에는 `visibility: "public"`인 항목만 사용됩니다. `internal` 항목은 관리자 조회·저장만 가능하고 temi/LLM 응답에 노출되지 않습니다.

교직원 한 명의 형식은 다음과 같습니다.

```json
{
  "id": "kim-minji",
  "name": "김민지",
  "title": "과학 교사",
  "subjects": ["과학"],
  "responsibilities": ["과학실 안전 관리", "실험 준비"],
  "department": "과학부",
  "location": "본관 2층 과학실",
  "aliases": ["민지쌤"],
  "visibility": "public"
}
```

관리자 API:

- `GET /api/v1/admin/directory`: 전체 디렉터리 확인
- `PUT /api/v1/admin/directory`: `{ "schemaVersion": 1, "staff": [...] }` 전체 JSON 교체
- `PUT /api/v1/admin/directory/teachers/{id}`: 한 명 upsert

temi 질의 API:

- `POST /api/v1/school/answers`

```json
{
  "question": "과학실 안전을 담당하는 선생님은 누구예요?"
}
```

응답은 다음 data 계약을 사용합니다.

```json
{
  "answer": "...",
  "source": "gemini",
  "model": "gemini-3.8-flash",
  "warning": null,
  "matches": [
    {
      "id": "kim-minji",
      "name": "김민지",
      "title": "과학 교사",
      "department": "과학부",
      "location": "본관 2층 과학실",
      "responsibilities": ["과학실 안전 관리", "실험 준비"]
    }
  ]
}
```

질문은 서버 내부에서 역할·업무·과목·이름·별칭을 결정론적으로 검색합니다. 학생이 입력한 원문 질문은 외부 모델로 보내지 않고, 검색된 공개 교직원 정보와 고정 안내문만 전달합니다. 일치하는 사람이 없으면 모델을 호출하지 않고 “선생님께 확인해 주세요”라는 fallback을 반환해 추측을 막습니다. 모델이 모두 unavailable이면 검색된 교직원 정보만 조합한 deterministic 답변을 반환합니다.

디렉터리 schema는 허용된 교직원 필드만 받으며, 알 수 없는 필드, API 키·비밀번호·토큰, 이메일·전화번호 형식의 값은 거부합니다. 학생 개인정보를 디렉터리에 입력하지 마세요.

## 원음 LLM 라우팅 API

`POST /api/v1/voice/route`는 temi client Bearer 인증이 필요하며 `Content-Type: audio/wav`의 16 kHz, 모노, 16-bit PCM만 받습니다. BAZE를 쓰면 Soniox가 받아쓴 글을 Gemini가 분류하고, Google 키를 쓰면 `gemini-3.8-flash`가 원음을 직접 듣습니다. 두 경우 모두 다음 계약을 반환합니다. BAZE의 `model` 값은 `stt-async-v6+gemini-3.8-flash`처럼 두 모델을 함께 표시합니다.

```json
{
  "success": true,
  "data": {
    "transcript": "오늘 날씨 알려 줘",
    "destination": "assistant",
    "answer": "현재 날씨를 직접 확인할 수 없습니다.",
    "model": "gemini-3.8-flash",
    "durationMs": 2100,
    "warning": null
  }
}
```

`destination`은 `robot_command`, `device_command`, `school_assistant`, `assistant`입니다. 일반 대화는 `answer`를 함께 반환합니다. 물리 동작은 앱의 로컬 명령 해석기를 거칩니다. 로봇 직접 연결과 달리 이 서버는 구조화된 `robotCommand`를 반환하지 않습니다.

음량 요청은 `device_command`와 `deviceCommand`를 반환합니다. 예: `{ "action": "volume_set", "level": 5 }`. 허용 명령은 `volume_up`, `volume_down`(level은 null), `volume_set`(level은 0~10 정수)입니다. 음소거는 0단계이며 백분율은 가장 가까운 0~10 단계로 변환합니다. 서버·앱이 명령 이름, 필드, 숫자 범위와 경로를 검증하고, 앱이 연결 상태와 SETTINGS 권한을 확인한 뒤 `Robot.getVolume()`/`setVolume(int, boolean)`을 직접 사용합니다. 상대 조절은 한 단계이며 0·10에서 멈춥니다. SDK가 성공 여부를 반환하지 않으므로 화면에는 변경 **요청**으로 표시합니다.

음악 재생·일시정지·선곡은 아직 연결되지 않았습니다. 현재 SDK 1.138.0의 공개 `Robot` API에는 지원되는 곡 재생·선택 API가 없고, `setMediaButtonListener`/`updateMediaBar`/`pauseMediaBar`/`setMediaPlaying`은 지원 종료된 미디어바 API입니다. 기존 내장 NLU의 음악 기능을 유지하려면 사용할 음악 앱의 지원되는 재생 제어 인터페이스 또는 앱 자체의 허가된 음원 소스가 필요합니다. 내장 NLU로 우회하거나 로봇 이동도 포함할 수 있는 sequence/tour API를 음악용으로 사용하지 않습니다.

## 레거시 음성 전사 API

이전 클라이언트 호환용 `POST /api/v1/transcriptions`는 남아 있지만 0.5.0 Android 앱에서는 호출하지 않습니다. 최대 길이는 기본 20초이고, 요청 크기와 WAV 청크를 서버에서 검사합니다.

## 응답 출처

`source` 값은 `gemini`, `teacher_fallback` 중 하나입니다. 모델 호출은 실제 provider 대신 local mock server 테스트로 검증하며, 실운영 전에는 새로 발급한 키로 짧은 smoke test를 수행합니다.

## Gemini 음성 출력

`POST /api/v1/speech`는 기존 temi Bearer 인증과 JSON `{ "text": "읽을 문장" }`을 받습니다. 1~2400자를 허용하고 `audio/wav`(24 kHz, 모노, PCM16)를 반환합니다. 앱은 메모리에서 파싱·재생하며 새 발화, 녹음 시작, 정지, 화면 종료에서 취소합니다. 실패하면 화면 안내를 유지하고 오류를 알립니다.

현재 방식은 최대 20초 발화 단위 요청/응답입니다. Live API 상시 양방향 스트리밍은 사용하지 않습니다. 레거시 전사 API는 BAZE에서는 Soniox, Google 키에서는 같은 Gemini 원음 처리기를 사용합니다. 옛 제공자 어댑터는 기존 테스트 호환용으로만 남아 있습니다.

아래는 `GEMINI_API_KEY`로 Google에 직접 연결할 때의 계약입니다. 공식 계약 확인일: 2026-10-03. [gemini-3.8-flash](https://ai.google.dev/gemini-api/docs/models/gemini-3.8-flash)는 음성 입력·텍스트 출력·구조화 JSON을 지원하며 음성 생성과 Live API는 지원하지 않습니다. [gemini-3.8-flash-lite-tts](https://ai.google.dev/gemini-api/docs/models/gemini-3.8-flash-lite-tts)는 한국어를 포함한 텍스트→음성 모델이고 Live API는 지원하지 않습니다. `POST https://generativelanguage.googleapis.com/v1beta/interactions`를 사용하며 [구조화 출력](https://ai.google.dev/gemini-api/docs/structured-output)의 `response_format`은 `{ "type": "text", "mime_type": "application/json", "schema": { ... } }` 형식입니다. [TTS](https://ai.google.dev/gemini-api/docs/speech-generation)는 `{ "type": "audio", "mime_type": "audio/wav", "sample_rate": 24000 }`을 요청합니다. [temi 음량 API](https://github.com/robotemi/sdk/wiki/Utils#setvolume)는 0~10 범위와 SETTINGS 권한을 명시합니다. 외부 AI 호출 없이 모의 REST 응답으로 테스트합니다. 실제 한국어 인식·목소리·지연은 기기 검증이 필요합니다.
