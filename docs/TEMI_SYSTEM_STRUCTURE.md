# temi V3 시스템 구조와 백업 인벤토리

> 작성 기준: 2026-08-19 (Asia/Seoul)  
> 근거: 실제 temi V3의 root ADB 조회 결과와 로컬 백업 파일 검사 결과  
> 목적: SDK 개발, 장애 분석, 파일 탐색, 향후 복구 작업을 위한 구조 안내

## 1. 한눈에 보는 구조

```text
temi V3 하드웨어
└─ Rockchip RK3399 / ARM64
   └─ Android 11 (API 30), Linux 4.19.219
      ├─ 부트·파티션 계층
      │  ├─ boot / dtbo / vbmeta / recovery / uboot / trust
      │  └─ super 동적 파티션
      │     ├─ /system
      │     ├─ /system_ext
      │     ├─ /vendor
      │     ├─ /product
      │     └─ /odm
      ├─ 쓰기 가능한 데이터 계층: /data (F2FS, 파일 기반 암호화)
      │  ├─ /data/app          설치·업데이트 APK
      │  ├─ /data/data         앱 Credential Encrypted 데이터
      │  │   └─ /data/user/0과 같은 사용자 0 데이터 뷰
      │  ├─ /data/user_de      Device Encrypted 앱 데이터
      │  ├─ /data/system*      Android 시스템 설정
      │  ├─ /data/misc*        키스토어·네트워크·프로필 등
      │  └─ /data/media/0      사용자 공유 저장소의 실제 데이터
      ├─ 사용자 공유 저장소
      │  └─ /storage/emulated/0 (FUSE 뷰, /sdcard로도 접근)
      │     └─ temi/            지도·시퀀스·업데이트·SDK 리소스
      └─ 실행 중 가상 파일시스템
         ├─ /proc
         ├─ /sys
         ├─ /dev
         └─ /apex
```

## 2. 기기 및 보안 상태

| 항목 | 실기 확인값 |
|---|---|
| 제조사 / 모델 | `temi` / `rk3399-Android11-temiV3` |
| SoC / 보드 | Rockchip `rk3399` / `rk30sdk` |
| CPU ABI | `arm64-v8a`, `armeabi-v7a`, `armeabi` |
| Android | 11, API 30 |
| 보안 패치 | 2021-08-05 |
| 커널 | Linux 4.19.219, aarch64 |
| 빌드 | `userdebug`, release-keys |
| 빌드 지문 | `temi-V3/rk3399_Android11/rk3399_Android11:11/RQ3A.210705.001/eng.a51sw0.20251208.135331:userdebug/release-keys` |
| ADB 권한 | `uid=0(root)`, SELinux context `u:r:su:s0` |
| SELinux | `Permissive` |
| Verified Boot | `orange` |
| 암호화 | 파일 기반 암호화(FBE), `ro.crypto.state=encrypted` |
| 설치 패키지 | 전체 180개: 시스템 166개, 서드파티 14개 |

주의할 점:

- `userdebug + root + SELinux Permissive + Verified Boot orange` 조합은 개발·분석에는 유리하지만 일반 소비자용 잠금 상태보다 보안 경계가 낮다.
- 이 상태에서 얻은 root 백업에는 앱 설정, 인증 자료, 키스토어 관련 파일이 포함될 수 있으므로 외부 공유나 공개 저장소 업로드를 금지한다.

## 3. 저장장치와 파티션

| 마운트 | 블록 장치 | 형식/상태 | 크기 | 역할 |
|---|---|---|---:|---|
| `/system` | `/dev/block/dm-0` | ext4, 읽기 전용 | 약 1.1GB | Android 기본 프레임워크·앱·라이브러리 |
| `/vendor` | `/dev/block/dm-1` | ext4, 읽기 전용 | 약 238MB | RK3399 HAL·펌웨어·vendor 설정 |
| `/product` | `/dev/block/dm-2` | ext4, 읽기 전용 | 약 797MB | 제품별 앱·오버레이·미디어 |
| `/odm` | `/dev/block/dm-3` | ext4, 읽기 전용 | 약 588KB | 장치 제조사별 설정 |
| `/system_ext` | `/dev/block/dm-4` | ext4, 읽기 전용 | 약 125MB | 확장 시스템 앱·권한·설정 |
| `/data` | `/dev/block/dm-5` | F2FS, 읽기/쓰기 | 53GB 중 약 2.8GB 사용 | 앱·사용자·시스템 변경 데이터 |
| `/metadata` | `/dev/block/mmcblk2p11` | ext4, 읽기/쓰기 | 약 11MB | 암호화·OTA·부팅 메타데이터 |
| `/storage/emulated/0` | `/dev/fuse` | FUSE | `/data`와 용량 공유 | 사용자에게 보이는 공유 저장소 |

`/dev/block/by-name`에서 확인한 주요 원시 파티션:

- `security`, `uboot`, `trust`, `misc`
- `dtbo`, `vbmeta`, `boot`, `recovery`
- `backup`, `cache`, `metadata`, `baseparameter`
- `super`, `userdata`

현재 백업은 파일 단위의 논리 백업이다. 위 원시 파티션의 `dd` 이미지나 플래시 가능한 펌웨어 이미지는 포함하지 않는다.

### 핵심 경로 별칭

| 경로 | 실제 의미 |
|---|---|
| `/bin` | `/system/bin` 링크 |
| `/etc` | `/system/etc` 링크 |
| `/init` | `/system/bin/init` 링크 |
| `/default.prop` | `/system/etc/prop.default` 링크 |
| `/sdcard` | `/storage/self/primary` 링크, 사용자 0에서는 `/storage/emulated/0` |
| `/data/data` | 사용자 0의 Credential Encrypted 앱 데이터 뷰 |
| `/data/user/0` | `/data/data`와 같은 앱 데이터 집합을 가리키는 사용자별 뷰 |

## 4. temi 소프트웨어 계층

### 4.1 메인 temi 앱

| 항목 | 값 |
|---|---|
| 패키지 | `com.roboteam.teamy.usa` |
| 실행 UID | Android 시스템 UID `1000` |
| 현재 버전 | `19674-usa` (`versionCode=19674`) |
| min/target SDK | 23 / 24 |
| 현재 APK | `/data/app/.../com.roboteam.teamy.usa.../base.apk` |
| 기본 시스템 APK | `/system/app/temi_usa` (`16080-usa`) |
| private data | `/data/user/0/com.roboteam.teamy.usa` |

메인 앱은 시스템 이미지에 기본 APK가 있고, `/data/app`의 더 최신 APK가 이를 업데이트한 “업데이트된 시스템 앱” 구조다. 패키지 조회에서 두 버전 정보가 함께 보이는 이유가 이것이다.

### 4.2 확인된 temi 관련 패키지

역할은 패키지명과 실행 상태를 바탕으로 정리했으며 일부는 추정이다.

| 패키지 | 역할 |
|---|---|
| `com.roboteam.teamy.usa` | 메인 런처·로봇 제어·SDK 서비스 중심 |
| `com.roboteam.teamy.camera.usa` | 카메라 시스템 앱 |
| `com.roboteam.teamy.videodemo.usa` | 튜토리얼/비디오 데모 시스템 앱 |
| `com.robotemi.browser` | temi 전용 브라우저 |
| `com.robotemi.face` | 얼굴 인식 관련 앱 |
| `com.robotemi.launcher.captiveportal` | Wi-Fi captive portal 처리 |
| `com.roboteam.temi.find.usa` | 검색/찾기 기능 |
| `com.roboteam.teamy.newsskill.usa` | 뉴스 스킬 |
| `com.roboteam.teamy.knowledgeskill.usa` | 지식 스킬 |
| `com.roboteam.teamy.iheart.usa` | iHeart 미디어 스킬 |
| `com.roboteam.teamy.weatherskill.usa` | 날씨 스킬 |
| `com.roboteam.teamy.youtubeskill.usa` | 이전 YouTube 스킬 |
| `com.roboteam.teamy.youtubeskill.usa.new` | 현재 YouTube 스킬 |
| `io.firedome.temi` | FireDome 보안/보호 모듈 |
| `com.skt.nugu.temi` | SKT NUGU 음성 기능 |

실기에서 확인된 주요 실행 프로세스:

- `com.roboteam.teamy.usa`
- `com.robotemi.browser`
- `com.roboteam.teamy.videodemo.usa`
- `com.robotemi.face`
- `com.roboteam.teamy.youtubeskill.usa.new`
- `com.skt.nugu.temi`
- Android `surfaceflinger`, `cameraserver`, camera provider, media/audio 서비스

## 5. 데이터 경로

### 5.1 공유 temi 데이터: `/storage/emulated/0/temi`

| 폴더 | 확인 용량 | 용도 |
|---|---:|---|
| `anr/` | 약 3.1MB | 메인 앱 ANR/크래시 진단 자료 |
| `diagnostics/` | 약 7.5KB | 런처 등 진단 로그 |
| `map/` | 약 1.6MB | 지도 본체와 journal |
| `marketplace/` | 거의 비어 있음 | 마켓플레이스 작업 영역 |
| `sdk/` | 약 151KB | SDK 리소스, 현재 `tts/` 포함 |
| `sequence/` | 약 146MB | 동작·콘텐츠 시퀀스 파일과 journal |
| `tmp/` | 거의 비어 있음 | 임시 작업 영역 |
| `updates/` | 약 159MB | 다운로드된 업데이트 자료 |
| `wakeupResponse/` | 거의 비어 있음 | 웨이크업 응답 리소스 영역 |
| `wallpapers/` | 약 2.9MB | 사용자/제품 배경 이미지 |

SDK 개발에서 자주 볼 경로는 `temi/sdk`, `temi/map`, `temi/sequence`다. `map`과 `sequence`의 `journal`은 실행 중 변경될 수 있으므로 편집하거나 로봇으로 되돌려 쓰면 안 된다.

### 5.2 메인 앱 private data

실기 경로: `/data/data/com.roboteam.teamy.usa`  
동일 사용자 뷰: `/data/user/0/com.roboteam.teamy.usa`

| 폴더 | 실기 용량 | 백업 처리 |
|---|---:|---|
| `files/` | 약 69MB | 일반 root TAR에는 로그 이름 항목 제외, 콜드 TAR에는 전체 포함 |
| `shared_prefs/` | 약 52KB | 두 root TAR 모두 포함 |
| `no_backup/` | 약 548KB | 콜드 TAR에는 DB/WAL/SHM까지 포함 |
| `databases/` | 약 860KB | 일반 root TAR에서는 제외, 콜드 TAR에는 포함 |
| `cache/` | 약 1.9MB | 콜드 TAR에는 DB·로그 이름 항목까지 포함 |
| `code_cache/` | 거의 비어 있음 | 콜드 TAR에는 포함되지만 일반적으로 재생성 가능 |

### 5.3 Android 공통 데이터

| 경로 | 역할 |
|---|---|
| `/data/app` | 설치되거나 업데이트된 APK와 split APK |
| `/data/data` | 사용자 잠금 해제 후 사용하는 앱 private data |
| `/data/user_de` | 부팅 직후에도 접근 가능한 Device Encrypted 앱 데이터 |
| `/data/system`, `/data/system_ce`, `/data/system_de` | 패키지·권한·사용자·Android 시스템 설정 |
| `/data/misc*` | 키스토어, 프로필, 네트워크 및 시스템 구성 자료 |
| `/data/vendor*` | vendor 계층의 변경 가능 데이터 |
| `/metadata` | 암호화·OTA·부팅 메타데이터 |

## 6. 로컬 백업 구성

백업 루트:

```text
C:\Users\sions\temi_robot_backup_192_168_104_230_20260819_193915
```

```text
temi_robot_backup_.../
├─ TEMI_SYSTEM_STRUCTURE.md                이 구조 문서
├─ Android/, DCIM/, Documents/, Download/, Movies/, Music/, Pictures/ ...
├─ temi/                                  공유 temi 데이터
├─ com.roboteam.teamy.usa/                공유 영역에 있던 앱 자료
├─ type-c_test_dest.mp4, usb_test_dest.mp4
├─ temi_root_data_no_db_logs_20260819.tar root 전용 변경 데이터
├─ temi_root_data_complete_cold_20260819.tar  temi 중지 상태의 전체 변경 데이터
└─ temi_system_files_20260819.tar         읽기 전용 OS 파일
```

| 백업 | 크기 | 항목 수 | SHA-256 |
|---|---:|---:|---|
| 공유 저장소 파일 | 583,844,513바이트 | 121개 파일 | 파일별 직접 복사·크기 대조 |
| `temi_root_data_no_db_logs_20260819.tar` | 2,326,456,320바이트 | 7,979개 TAR 항목 | `82b82ebd2b340d391b964a883de79c32018310889aa8a00ab652d4708fa4dcaf` |
| `temi_root_data_complete_cold_20260819.tar` | 2,435,238,400바이트 | 11,903개 TAR 항목 | `2e3aac7355ebfbf638280745febd41c8804981f09051df0ecd2a39b1ad14c696` |
| `temi_system_files_20260819.tar` | 2,405,628,928바이트 | 6,019개 TAR 항목 | `d9196a342b47e0ac9790c495a888b75467c21e5189bc7a7ae073fc88ed8e2545` |
| 전체 데이터 payload | 7,751,168,161바이트 | 124개 실제 파일 | 구조 문서와 임시 파일은 집계에서 제외 |

### root 데이터 TAR 두 종류

- `temi_root_data_no_db_logs_20260819.tar`: 로봇을 중지하지 않고 만든 분석용 사본이다. 실행 중 변하는 DB·WAL·SHM·journal·로그 이름 항목을 필터링했다.
- `temi_root_data_complete_cold_20260819.tar`: temi 관련 패키지 15개를 중지한 상태에서 `/data`와 `/metadata`를 고정 스냅샷 디렉터리에 먼저 복사했다. 스냅샷을 만든 직후 메인 temi와 주요 지원 프로세스를 재가동했고, TAR 생성과 PC 전송은 재가동 후 진행했다.
- 콜드 TAR에는 DB·SQLite·WAL·SHM·journal·로그·cache·code_cache·ANR·tombstone을 포함한다. 이름 기준 DB/로그 일치 항목은 3,850개다.

### root 데이터 TAR에 포함된 주요 계층

- `data/app`: 설치·업데이트 APK
- `data/data`: 앱 private data
- `data/user_de`: Device Encrypted 앱 데이터
- `data/misc*`, `data/system*`, `data/vendor*`
- `data/backup`, `data/property`, `data/firedome` 등
- `metadata`

### 시스템 TAR에 포함된 주요 계층

- `system`, `system_ext`, `vendor`, `product`, `odm`
- 루트의 `bin`, `etc`, `init`, `default.prop`
- `lib`, `res`, `oem`, `init.environ.rc`

## 7. 의도적으로 제외한 것

- 일반 root TAR에서는 실행 중이던 DB, SQLite, WAL, SHM, journal, 로그 이름 항목을 제외했다. 콜드 TAR에는 이 항목들이 포함되어 있다.
- 파일로 영속화할 수 없는 Unix 실행 소켓과 FIFO 파이프 5개
- `/proc`, `/sys`, `/dev`, 실행 중 `/apex` 같은 가상/런타임 파일시스템
- `boot`, `vbmeta`, `dtbo`, `super`, `userdata` 등의 원시 파티션 이미지
- 이미 별도로 복사한 `/data/media`와 같은 내용의 `/storage/emulated/0`, 그리고 `/data/data`와 중복되는 `/data/user` 뷰
- 비어 있는 여유 공간과 삭제된 파일 영역

공유 저장소는 최초 요청에 따라 전체 복사했으므로 `temi/anr`, `temi/diagnostics` 같은 진단 로그가 남아 있다. 콜드 TAR에서 `/data/media`를 생략한 것은 데이터 제외가 아니라 이 공유 저장소 사본과의 중복 제거다.

## 8. 백업의 복구 한계

- TAR들은 파일 분석·선택 복구용 논리 백업이며 그대로 플래시할 수 있는 펌웨어 이미지가 아니다.
- 숫자 UID/GID, Unix 모드, 타임스탬프와 심볼릭 링크는 TAR에 보존했지만 SELinux 확장 속성까지 완전한 원시 이미지 수준으로 보장하지 않는다.
- 콜드 TAR는 temi 관련 앱을 중지하고 스냅샷했으므로 해당 앱의 DB/WAL을 실행 중 복사한 경우보다 일관되게 보존한다. 다만 Android 프레임워크와 다른 시스템 서비스까지 전부 종료한 것은 아니므로 장치 전체의 원자적 스냅샷으로 보장할 수는 없다.
- 일반 root TAR는 DB를 제외했으므로 설정·APK·일반 파일 분석용이다. 같은 시점의 앱 상태 복구가 필요하면 콜드 TAR를 우선 사용한다.
- 실행 중인 로봇에 TAR를 직접 풀거나 `/system`, `/data`를 덮어쓰지 않는다.
- 충실한 압축 해제와 권한 확인은 Windows 탐색기보다 Linux/WSL 환경을 권장한다.

## 9. 안전한 확인 명령

PowerShell에서 TAR 목록만 확인:

```powershell
$backup = 'C:\Users\sions\temi_robot_backup_192_168_104_230_20260819_193915'
tar -tf "$backup\temi_root_data_no_db_logs_20260819.tar" | Select-Object -First 100
tar -tf "$backup\temi_root_data_complete_cold_20260819.tar" | Select-Object -First 100
tar -tf "$backup\temi_system_files_20260819.tar" | Select-Object -First 100
```

해시 재검증:

```powershell
Get-FileHash -Algorithm SHA256 "$backup\temi_root_data_no_db_logs_20260819.tar"
Get-FileHash -Algorithm SHA256 "$backup\temi_root_data_complete_cold_20260819.tar"
Get-FileHash -Algorithm SHA256 "$backup\temi_system_files_20260819.tar"
```

현재 기기 구조를 읽기 전용으로 확인:

```powershell
$adb = 'C:\Users\sions\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb -s '192.168.104.230:5555' shell id
& $adb -s '192.168.104.230:5555' shell 'df -h /data /system /vendor /product'
& $adb -s '192.168.104.230:5555' shell 'pm list packages | grep -Ei "roboteam|robotemi|temi"'
```

## 10. 이 프로젝트 안의 SDK 자료 연결

| 로컬 경로 | 활용 |
|---|---|
| `robotemi_official/sdk` | temi Android SDK와 샘플 앱 |
| `robotemi_official/sdk-wiki` | 이동, 지도, 음성, 권한, 얼굴 인식 등 기능 안내 |
| `robotemi_official/temi-Go` | 공식 temi-Go 예제 프로젝트 |
| `robotemi_official/TemiGoProSDK` | Go Pro 연동 예제 |
| `robotemi_official/Proxy-Launcher` | 프록시 런처 예제 |
| `robotemi_official/sample-app-media` | 미디어·카메라 샘플 |

개발 시 권장 흐름:

1. `sdk-wiki`에서 필요한 API와 권한을 확인한다.
2. `sdk/sample` 또는 해당 공식 샘플에서 구현 패턴을 확인한다.
3. 별도 앱으로 빌드·설치해 SDK/Binder 인터페이스를 통해 temi 기능을 호출한다.
4. 메인 시스템 앱의 private data나 `/system` 파일은 직접 수정하지 않는다.
5. 실기 변경 전에는 이 문서의 해시로 백업 무결성을 다시 확인한다.
