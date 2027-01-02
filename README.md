# Shyni VR (PICO 4 / PICO 4 Ultra)

**Shyni 영상 전용 PICO VR 클라이언트**입니다.  
단일 APK(`minSdk 29` / `targetSdk 35` / `arm64-v8a`)로 **PICO 4 (Android 10)** 와 **PICO 4 Ultra (Android 14)** 둘 다 동작합니다.  
음악 · 오디오북 · 전자책 기능은 제외하고 **영상 탐색 + 2D 창 재생 + OpenXR VR 극장**에만 집중했습니다.

## 구조

| 화면 | 기술 | 역할 |
|---|---|---|
| **2D 플로팅 창** (`MainActivity`) | Kotlin + Jetpack Compose | 서버 연결/2FA(TOTP), 홈, 영화·시리즈 라이브러리, 검색, 상세/에피소드, VR 기본 설정, 직접 URL 테스트 |
| **2D 창 재생기** (`Player2DActivity`) | Media3 / ExoPlayer | 가벼운 일반 2D 창 재생, 자막, 이어보기, 원탭 `VR 극장으로 전환` |
| **VR 전용 극장** (`VrPlayerActivity`) | C++ OpenXR (`openxr_loader_for_android:1.1.67`) + GLES 3.0 + Media3 `SurfaceTexture` | 양안 스테레오, 6DoF 헤드 트래킹, PICO 컨트롤러 레이 포인터, **VR 전용 플로팅 컨트롤 패널**, 깊이 배치 자막 |

## VR 극장 지원 기능

- **투영 모드:** `평면` · `커브드` · `180°` · `360°` · `피시 180°`(VR180 피시시아이)
- **입체(3D) 모드:** `2D` · `SBS 좌우` · `OU 상하` · `SBS 반전` · `OU 반전` (Half/Full 자동 종횡비 보정)
- **파일명 자동 감지:** `SBS`, `HSBS`, `FSBS`, `OU`, `TB`, `FISHEYE`, `180`, `360`, `좌우`, `상하`, `피시아이` 등 태그 기반 자동 선택
- **시청 조절 (VR 패널):** 크기 / 거리 / 높이 / 곡률 실시간 조절, 시크바 드래그 스크럽, 정면 재설정(리센터), `화면 고정`(평면·커브드 화면을 머리에 고정)
- **시청 조절 (앱 설정):** 화면 기울기(±30°), 색감 채도(0~1.5), 색온도(차갑게~따뜻하게), 자막 크기·하단 여백
- **배경 모드:** 시네마 돔/스테이지 또는 `패스스루`(런타임이 `ALPHA_BLEND`를 지원하면 화면만 띄우고 주변은 실제 공간 표시)
- **세션 연동:** 헤드셋을 벗거나 시스템 메뉴로 전환되면 재생 일시정지, 돌아오면 자동 재개, 일시정지/종료 시 시청 위치 전송
- **컨트롤러 조작 (PICO 4 / 4 Ultra / OpenXR 표준 폴백):**
  - 레이저 포인터 + 트리거: VR 플로팅 컨트롤 바 & 시크바 클릭
  - 썸스틱 좌/우: ±15초 이동 (홀드 시 0.2초 간격 연속 스크럽)
  - `A` / `X`: 재생 / 일시정지
  - `B` / `Y`: VR 패널 표시/숨김 (숨김 상태에서 트리거 클릭 시 다시 표시)
  - 그립(Squeeze): 정면 재설정(리센터)

## 4XVR 대비 구현 현황

| 기능 | 상태 |
|---|---|
| 180/360/평면/커브드 투영 | 구현 |
| VR180 피시아이 | 구현 (파일명 `FISHEYE`/`피시아이` 자동 감지 포함) |
| SBS / OU / 반전 (Half·Full) | 구현 |
| 파일명 기반 자동 감지 | 구현 (한/영 태그) |
| MP4 메타데이터(st3d/sv3d/proj) 기반 자동 감지 | 미구현 (Media3 1.5 extractor가 구면 메타데이터를 노출하지 않아 별도 박스 파서 필요) |
| 화면 고정 / 기울기 / 색감 / 자막 위치·크기 | 구현 |
| 패스스루 배경 | 구현 (런타임이 `XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND` 지원 시. 미지원 시 자동으로 시네마 배경 유지) |
| 시네마 환경(조명 단계) | 구현 (VR 패널 `조명` 버튼) |
| EAC (Equi-Angular Cubemap) | 미구현 |
| MVC 3D / MV-HEVC / Dolby Vision | 미구현 (Media3 ExoPlayer 한계) |
| ISO / DVD, SMB / DLNA / FTP / WebDAV | 미구현 (현재 Shyni 서버 스트림 + 직접 URL만 지원) |
| 2D→3D 변환 | 미구현 |

## 서버 API 연동

`chinh1/Shyniamp`와 동일한 인증/스트림 규격(`/auth/login`, `/auth/login/totp`, `/libraries`, `/libraries/federated`, `/home/sections`, `/stream-ticket/{partId}`, `/playback/progress`)을 사용하며, 영상 엔드포인트(`/libraries/{id}/movies`, `/shows`, `/seasons`, `/episodes`, `/subtitles/{partId}`)를 연동합니다.

**PIN 잠금(스포일러) 서버:** 공식 Shyni Windows 클라이언트와 동일한 `spoiler/client/servers`, `spoiler/client/servers/{id}/token`, `spoiler/client/status`, `spoiler/client/unlock`(`{pin}`), `spoiler/client/libraries`, `spoiler/client/refresh`, `spoiler/client/lock` 프로토콜과 `X-Shyni-Spoiler` 헤더를 사용합니다. 라이브러리 탭에서 PIN 서버의 잠금을 해제하면 해당 서버의 비공개 라이브러리가 일반 라이브러리와 함께 표시되고, 목록·상세·재생·자막·포스터·시청 위치 전송까지 같은 세션으로 동작합니다.

## 빌드 방법 (GitHub Actions)

이 저장소를 GitHub(`main` 브랜치)에 푸시하면 `.github/workflows/android.yml`이 자동으로:
1. Java 17 + Gradle 8.11.1 + Android NDK `27.2.12479018` + CMake `3.22.1` 설치
2. `ShyniVR-<version>.apk` Release 빌드 (`arm64-v8a` + `libopenxr_loader.so` + `libshynivr_xr.so`)
3. Artifact 업로드 및 GitHub Releases 자동 배포

Windows에서 한글 경로 아래에서 로컬 빌드할 때를 위해 `gradle.properties`에 `android.overridePathCheck=true`가 설정되어 있습니다. (AGP/CMake가 비ASCII 경로를 거부하는 문제 회피)

*(선택)* 업데이트 시 기존 앱 덮어쓰기 서명을 유지하려면 GitHub Secrets에 `SHYNI_KEYSTORE_B64`, `SHYNI_KEYSTORE_PASSWORD`를 등록하세요. 미등록 시에도 자동으로 debug 키로 서명된 설치 가능한 APK가 생성됩니다.
