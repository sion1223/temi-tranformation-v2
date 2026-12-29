# temi 노트북 조종기

노트북과 temi가 같은 Wi-Fi에 있을 때 ADB로 temi를 조종하는 창입니다.

## 실행

`실행.bat`을 더블클릭하거나:

```powershell
python tools/temi-pc-control/temi_control.py
```

필요한 것: Python 3, Pillow(화면 보기용), Android SDK platform-tools의 adb.
켜면 지난번 주소(`scripts/.temi-last-ip`)로 자동 연결을 시도하고, 안 되면 **temi 찾기**가
노트북의 /24와 192.168.100~107 대역에서 5555 포트를 찾아 제조사가 `temi`인 기기에만 붙습니다.

## 기능 (오른쪽 탭)

| 탭 | 할 수 있는 것 |
| --- | --- |
| 주행 | 누르는 동안 주행(WASD/방향키), 제자리 90°/180° 회전, 나 따라오기, 머리 각도, 저장 위치·충전기로 이동, temi 기본 음성으로 말하기 |
| 모드 | 지금 모드(대기·순찰·배부·듣는 중·충전·멈춤) 표시, 순찰 시작/끄기, 배부 시작, 듣기 시작, 충전기로, 따라가기, 모드 화면 멈춤/재개, 순찰 잠시 멈춤/재개, 지도 다시 읽기, 모드 화면·관리자 화면 열기 |
| 배부 | 진행 상태와 지점 목록, 시작·수령 확인·다시 시도·건너뛰기·복귀·취소·초기화·경로 다시 읽기·물품 AI 설명·긴급 정지 |
| 음성·AI | 듣기 시작/취소, 말 멈추기, 학교 AI에게 질문, AI 목소리로 말하기, 들은 말·답 표시 |
| 바구니 | 상태, 새로고침, 비밀번호로 열기, 잠그기, 안전 잠금 |
| 설정 | temi 관리자 화면의 설정 전부(순찰, 따라가기, 배부, AI, 음성 입력, 호출어, 음성 출력, 머리 추적/고정, 화면 켜두기, 몰입 모드, 뒤로 막기, 바구니 연동·주소·ID·토큰, 초음파 정지) |
| 시스템 | 음성 볼륨, 앱 실행/재시작, APK 설치(설치 후 자동 실행), 음성 기록 받기, 키오스크 설정, 키오스크 상태 |

왼쪽은 temi 화면 보기(클릭하면 탭)·홈·뒤로·스크린샷, 오른쪽 위 **■ 전부 정지**는 바퀴·배부(긴급 정지)·순찰·말을 한 번에 멈춥니다.
앱 기능 명령은 temi 화면의 같은 버튼과 똑같은 코드를 거치므로 바구니 잠금 확인 같은 앱의 안전 검사는 그대로 적용됩니다.

주행·머리·이동·말하기·상태는 **PcControlReceiver가 들어간 APK**를 temi에 설치해야 동작합니다
(없으면 상태줄에 "temi 앱에 PC 제어 기능이 없습니다"가 뜹니다). 창의 **APK 설치** 버튼으로
`app/build/outputs/apk/debug/app-debug.apk`를 설치하면 됩니다.

## 안전장치

- 주행은 "0.7초 동안만 움직여"를 0.3초마다 다시 보내는 방식입니다. Wi-Fi가 끊기거나 창이 멈추면
  temi는 최대 0.7초 뒤 스스로 멈춥니다(앱 쪽 상한 1.5초).
- 창이 포커스를 잃거나 닫히면 정지 명령을 보냅니다.
- 수신기는 `android.permission.DUMP`로 막혀 있어 adb shell(과 시스템)만 부를 수 있습니다.
- 저장 위치 이동은 temi에 저장된 위치 이름만 받습니다.

## 직접 호출

```powershell
adb shell "am broadcast -n kr.hs.gwangyang.temidelivery/.PcControlReceiver -a kr.hs.gwangyang.temidelivery.PC_CONTROL --es cmd status"
```

로봇 명령(앱 화면이 없어도 됨): `status`, `stop`, `drive`(`--ef x`, `--ef y`, `--ei ms`), `turn`(`--ei deg`),
`tilt`(`--ei deg`), `goto`(`--es location`), `speak`(`--es text`).

앱 명령(앱 화면이 열려 있어야 함, `PcAppCommands.kt`): `state`, `set`(`--es key`, `--es value`), `mode_stop`,
`show_mode_screen`, `show_admin`, `roam_on`, `roam_off`, `roam_halt`, `roam_resume`, `roam_reload`,
`delivery_start`, `pickup`, `retry`, `skip`, `return`, `cancel`, `estop`, `reset`, `reload_route`, `supply_guide`,
`voice_start`, `voice_cancel`, `ask`(`--es text`), `say`(`--es text`), `speech_stop`, `follow`,
`basket_refresh`, `basket_unlock`(`--es password`), `basket_lock`, `basket_safe_lock`, `kiosk_setup`, `refresh_robot`.
응답은 결과 data의 JSON입니다.
