# 01. VideoDownloader (꺼벙이 다운로더) 시스템 아키텍처

## 1. 프로젝트 개요
- **목적**: 내장 크롬 스타일 브라우저(최대 20탭), 로컬 DoH/SNI 분할 프록시, 크로스-오리진 iframe 영상/웹 자막 포착, 단일 MP4 병렬 다운로드·HLS 복호화/무손실 MP4 리먹싱, 무료 온디바이스 AI 자막 생성(Silero VAD + SenseVoice int8 + 3단 하이브리드 번역)을 통합 제공하는 Android 앱.
- **패키지 / Application ID**: `com.aiutil.videodownloader` (debug: `com.aiutil.videodownloader.debug`)
- **GitHub 저장소**: `https://github.com/kkubunge/AppVideoDownloader_re2.git` (기본 브랜치: `master`, 릴리스 APK: `VideoDownloader-debug.apk`)
- **연동 동반 앱**: `VideoPlayer` (`꺼벙이플레이어`, `com.aiutil.videoplayer` / `.debug`)

## 2. 실행 및 빌드 환경

| 항목 | 버전 / 구성 |
| :--- | :--- |
| AGP / Gradle | `8.7.3` / `8.9` (`gradlew` 미포함) |
| Kotlin / JVM | `2.0.21` (`compose`, `serialization`) / Java `17` |
| Android SDK / ABI | `compileSdk = 35`, `targetSdk = 35`, `minSdk = 24` / `arm64-v8a`, `armeabi-v7a` |
| UI / WebView | Compose BOM `2024.12.01`, `androidx.webkit:webkit:1.12.1` |
| 네트워크 | `OkHttp 4.12.0` (커스텀 `ProxySelector` + 로컬 DoH/SNI 분할 프록시) |
| 온디바이스 AI | `sherpa-onnx-2.0.3.aar`, `mlkit:translate:17.0.3`, `mlkit:language-id:17.0.6`, `commons-compress:1.27.1` |
| 테스트 | `junit:4.13.2`, `kotlinx-coroutines-test:1.9.0` (8파일 45건) |

### AAR 자동 확보 및 CI/CD (`.github/workflows/android-build.yml`)
- `app/libs/sherpa-onnx-2.0.3.aar`가 없거나 1MB 미만이면 빌드 평가 시 `java.net.URI.create(...)`로 자동 다운로드(CI는 `actions/cache@v4` 캐싱).
- 고정 `app/debug.keystore`, `VERSION_CODE = 100 + GITHUB_RUN_NUMBER`, `BUILD_ID = short sha`.
- 성공 시 `app-debug-apk`(30일) + `latest` 릴리스(`VideoDownloader-debug.apk` + `version.json`). 실패 시 `ci-logs/last-build-errors.md` 자동 커밋(`[skip ci]`).

## 3. 디렉터리 트리
```text
VideoDownloader/app/src/main/java/com/aiutil/videodownloader/
├── App.kt                          # 전역 싱글턴 컨테이너
├── model/Models.kt                 # DownloadItem, DetectedVideo, HlsVariant 등
├── core/                           # Http, DohResolver, TlsClientHelloFragmenter, LocalSniProxy, SiteAccessManager, DebugLog
├── data/                           # JsonListStore, DownloadStore, DownloadHistoryStore, BookmarkStore, TabStateStore, SettingsStore, DetectionStore
├── browser/                        # VideoSniffer, SnifferWebViewClient, VideoJsBridge(1430줄), BrowserTab, TabManager(20탭), SiteDiagnostics
├── download/                       # DownloadManagerCore, DownloadService, FileDownloader, HlsDownloader, M3u8Parser, Mp4Remuxer,
│                                   # AdtsAacUtil, InlinePlaylistRegistry, InlineSubtitleRegistry, MediaStoreSaver, Notifications, PreTranslateTrigger
├── ai/                             # DownloadTranslateManager, HybridTextTranslator, LanguageFilter, OnDeviceModelManager, StreamingAudioDecoder, SubtitleUtil
├── update/AppUpdater.kt            # GitHub latest 인앱 업데이터
├── ui/                             # MainActivity, ShareReceiverActivity, AppRoot(4탭), browser/*, downloads/*, library/*, settings/*
└── util/                           # Names, Format, MediaIntents, Clip
```

## 4. 핵심 데이터 흐름

```mermaid
flowchart TD
  WEB["WebView (20탭) + LocalSniProxy (DoH + SNI 분할)"] --> SNF["SnifferWebViewClient + VideoJsBridge (크로스-오리진 iframe)"]
  SNF --> DET["VideoSniffer / InlinePlaylistRegistry / InlineSubtitleRegistry"]
  DET --> DM["DownloadManagerCore (Semaphore 3) + DownloadService"]
  DM --> MP4["FileDownloader (4분할 병렬 Range)"]
  DM --> HLS["HlsDownloader (8-prefetch, AES-128, TS정제) -> Mp4Remuxer"]
  MP4 --> SAVE["MediaStoreSaver (Movies/꺼벙이 다운로더)"]
  HLS --> SAVE
  SAVE --> AI{"autoPreTranslate or 웹 자막 존재?"}
  AI -- "예" --> TRAN["DownloadTranslateManager (Silero VAD + SenseVoice + 3단 번역) -> .ko.srt"]
  AI -- "아니오" --> TRIG["PreTranslateTrigger -> VideoPlayer PreTranslateService Intent"]
```

## 5. 핵심 파일 · 클래스 · 함수 1줄 매핑표

| 파일 | 핵심 심볼 | 1줄 역할 |
| :--- | :--- | :--- |
| `core/Http.kt` | `Http` | 다운로드용(`Dispatcher 64/12`, `ConnectionPool 16/5m`)·탐색용 OkHttp 2종 |
| `core/DebugLog.kt` | `DebugLog.dumpChunks()` | 진단 로그 버퍼 및 3000자 단위 분할 복사(`2fb8757`) |
| `core/SiteAccessManager.kt` | `SiteAccessManager`, `LocalSniProxy`, `DohResolver`, `TlsClientHelloFragmenter` | DoH(1.1.1.1/8.8.8.8) + 루프백 SNI/Host 분할 프록시(WebView/OkHttp 동시 적용) |
| `browser/VideoJsBridge.kt` | `VideoJsBridge`, `SCANNER_JS` | `@JavascriptInterface` 9종, Blob/XHR/fetch/플레이어 메모리/자막 포착 |
| `browser/BrowserTab.kt` | `BrowserTab`, `TabManager` | 최대 20탭, `restoredBackStack`(30개)·스크롤(40개) 영속화, 렌더러 자동 복구 |
| `browser/SnifferWebViewClient.kt` | `shouldInterceptRequest` | 비-UI 스레드 관찰, 실제 요청 헤더 덮어쓰기(iframe Referer 보존) |
| `browser/VideoSniffer.kt` | `VideoSniffer` | 3단계(확장자 → HEAD/32B Range 매직바이트 → `#EXTM3U`) 영상 판정 |
| `download/FileDownloader.kt` | `FileDownloader`, `downloadMultipart` | `>=4MB` & `Accept-Ranges: bytes` 시 4분할 병렬 Range(`256KB` 버퍼), 단일 폴백 |
| `download/HlsDownloader.kt` | `HlsDownloader`, `M3u8Parser` | 8-prefetch, AES-128, 광고 불연속 제거, 이미지 위장 TS 정제, 분리 오디오 선행 |
| `download/Mp4Remuxer.kt` | `Mp4Remuxer`, `AdtsAacUtil`, `TrackTimeline` | ADTS 분리 + `csd-0` 재구성 + B-프레임 1차/단조 2차 무손실 리먹싱 |
| `download/MediaStoreSaver.kt` | `MediaStoreSaver` | 캐시(`.part`) 완료 후 `Movies/꺼벙이 다운로더` 이동, `.ko.srt` 점진 저장, 동반 자막 삭제 |
| `download/PreTranslateTrigger.kt` | `PreTranslateTrigger.enqueue()` | VideoPlayer `PreTranslateService` Intent 발사기 |
| `data/DownloadHistoryStore.kt` | `findMatches`, `normalizePageKey` | SPA 해시 라우팅(`#!/`) 보존 중복 다운로드 판별 |
| `ai/DownloadTranslateManager.kt` | `DownloadTranslateManager` | HLS 분리 오디오 동시 처리 + 웹 자막 우선 + 온디바이스 STT·점진 저장·삭제 정리 |
| `ai/HybridTextTranslator.kt` | `HybridTextTranslator` | Gemini(30줄 배치) → Google 웹(`§§§` 12줄) → ML Kit(`Mutex` 직렬화) |
| `ai/OnDeviceModelManager.kt` | `OnDeviceModelManager` | Silero VAD + SenseVoice int8(~158MB) 이어받기 및 공유 캐시 탐색 |
| `ui/AppRoot.kt` | `AppRoot` | 4탭 Scaffold(브라우저·다운로드·보관함·설정), 비-브라우저 탭 뒤로가기→브라우저 복귀 |
| `update/AppUpdater.kt` | `AppUpdater` | GitHub `latest` `version.json` 기반 원터치 인앱 업데이터 |

## 6. 핵심 설계 원칙 및 의도적 미지원 범위 (README 기준)
- **임시 캐시 후 공용 저장소 이동**: 다운로드 중에는 `cacheDir/downloads/<id>.part`에 기록하고 완료 시점에만 `Movies/꺼벙이 다운로더`로 이동(중단 파일 갤러리 노출 방지 및 이어받기 단순화).
- **의도적 미지원 대상**: YouTube(약관/정책), DRM(Widevine/FairPlay), `SAMPLE-AES` HLS, 커스텀 ECDH+HKDF 암호화 보호 사이트(`yaskorea01.tv` / `jkyuilkgjh88788.com`), DASH(`.mpd`, 미구현), 라이브 스트림, `blob:` URL 직접 다운로드(네트워크/메모리 단계에서 실제 스트림 추출).
