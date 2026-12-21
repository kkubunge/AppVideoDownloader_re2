# 02. VideoDownloader 인터페이스 및 프로토콜 명세

## 1. WebView Sniffer · `VideoJsBridge` · 자막 포착 규격
- **JS 브리지 객체명**: `window.AndroidVideoBridge` (`@JavascriptInterface` 9종)
  - `onScan(payload)`(최상위 프레임 전용), `onDebug(msg)`, `onHookedUrl(url, kindHint)`, `onHookedUrlFromFrame(url, kindHint, frameUrl)`, `onInlineM3u8(text, base, hint)`, `onInlineM3u8FromFrame(text, base, hint, frameUrl)`, `onInlineSubtitle(text, url, lang, hint)`, `onSubtitleUrl(url, lang, hint)`, `onSubtitleUrlFromFrame(url, lang, hint, frameUrl)`.
- **크로스-오리진 iframe**: `WebViewCompat.addDocumentStartJavaScript(webView, SCANNER_JS, setOf("*"))` 주입. `SnifferWebViewClient.shouldInterceptRequest`는 실제 요청 헤더 `FORWARDED_HEADERS`(`user-agent`, `referer`, `origin`, `cookie`, `authorization`)를 덮어써 보존.
- **자막 필터 (`InlineSubtitleRegistry`)**: `.vtt/.srt/.ass/.ssa/.smi` 지원. URL 마커(`thumbnail`, `thumbs`, `storyboard`, `sprite`, `preview`, `trickplay`) 또는 상위 10개 cue 절반 이상 `#xywh=`/이미지 확장자 시 차단. 최소 2줄 이상.

## 2. HLS · MP4 · 네트워크 · 브라우저 영속화 규격
- **`Http` (OkHttp)**: 다운로드용 클라이언트 `Dispatcher(maxRequests = 64, maxRequestsPerHost = 12)`, `ConnectionPool(16, 5분)`, connect 20s / read·write 30s. 탐색용 클라이언트 connect·read 6s / call 10s.
- **`FileDownloader` (MP4)**: 새 다운로드에서 서버가 `Accept-Ranges: bytes`를 지원하고 크기 `>= 4MB`(`MIN_MULTIPART_BYTES`)이면 `RandomAccessFile` 기반 `MULTIPART_WORKERS = 4` 병렬 분할 다운로드(`BUFFER_SIZE = 256KB`). 이어받기·미지원·오류 시 256KB 버퍼 단일 연결로 자동 폴백.
- **`HlsDownloader`**: `PREFETCH = 8`, `BufferedOutputStream(256KB)`, 세그먼트 재시도 3회, AES-128(`AES/CBC/PKCS5Padding`, IV 미지정 시 시퀀스 번호, 상대 키 404 폴백), TS `0x47` 188B 동기화 정제, 불연속 광고 구간 자동 제거(총>=60s, 주 시그니처>=75%, 비주 구간<=30s && <=15세그먼트).
- **`Mp4Remuxer` + `AdtsAacUtil`**: 멀티프레임 ADTS 분리 + ISO/IEC 14496-3 2바이트 `csd-0` 재구성 + `TrackTimeline` 1차 `allowVideoReorder=true` → 실패 시 `false` 폴백.
- **`DohResolver` / `LocalSniProxy`**: Cloudflare(`1.1.1.1`) / Google(`8.8.8.8`) JSON DoH (TTL 30~600s, 최대 512건, 시스템 DNS 폴백). `127.0.0.1:0` 루프백 프록시에서 HTTPS `CONNECT` 첫 ClientHello 레코드의 SNI 중앙 분할(조각 간 `15ms`), 평문 HTTP `Host:` 중앙 분할. `ProxyController.setProxyOverride` + OkHttp `ProxySelector` 동시 적용.
- **브라우저 상태 영속화 & 진단**: `TabManager.MAX_TABS = 20`, `TabStateStore`의 `TabSnapshot.history`로 탭당 뒤로가기 기록 최대 30개(`BrowserTab.MAX_BACK_HISTORY`) 영속화(하위 호환 기본값 `emptyList()`), 스크롤 위치 최대 40개(`MAX_SCROLL_MEMORY`). `DebugLog.dumpChunks(maxChars = 3000)`으로 붙여넣기 길이 제한 대응 분할 복사 제공.

## 3. 온디바이스 AI 자막 · 번역 파이프라인
- **우선순위**: (1) HLS 분리 오디오 동시 작업 → (2) 웹/HLS 원본 자막(한국어면 그대로 `.ko.srt`, `ja/zh/en`이면 번역, 기타 `.<lang>.srt`) → (3) 온디바이스 오디오(`Silero VAD` threshold `0.25f` → peak `0.01..0.35` 음량정규화 최대 4x + 앞뒤 `160ms` 패딩 → `SenseVoice int8` → 12개 배치 번역 → 10줄 또는 20초마다 `.ko.srt` 점진 저장).
- **허용 언어 (`LanguageFilter`)**: `ja`, `zh`, `en` (문자 분포 우선 판별, 4글자+ 유효 발화 8샘플에 허용 언어 0개면 조기 스킵).
- **3단 번역 (`HybridTextTranslator`)**: Gemini(30줄 배치, 403/404 10분 스킵, 429 60초 쿨다운) → Google 웹 번역(12줄 `\n§§§\n`) → ML Kit(`Semaphore(4)` + 언어쌍별 `Mutex` 직렬화).

## 4. ★ 두 앱 간 연동 프로토콜 (`VideoDownloader` → `VideoPlayer`) ★

| 항목 | 규격 (발신: `PreTranslateTrigger.kt` ↔ 수신: `PreTranslateService.kt`) |
| :--- | :--- |
| **호출 조건** | `autoPreTranslate == false && subtitleUrl.isNullOrBlank()`일 때 `VideoPlayer` 호출 (기본 `autoPreTranslate == true`는 다운로더 자체 AI 엔진 실행) |
| **패키지 탐색 (`<queries>`)** | `com.aiutil.videoplayer.debug` (우선) → `com.aiutil.videoplayer` |
| **Intent Action** | `com.aiutil.videoplayer.action.PRE_TRANSLATE` |
| **Target Component** | `ComponentName(targetPackage, "com.aiutil.videoplayer.ai.PreTranslateService")` (`android:exported="true"`, `foregroundServiceType="dataSync"`) |
| **Intent Data / Flags** | `data = saved.uri`, `FLAG_GRANT_READ_URI_PERMISSION`, `ContextCompat.startForegroundService(...)` |
| **Intent Extras** | `video_uri` (String: `content://` or `file://`), `display_path` (String: 예 `Movies/꺼벙이 다운로더/foo.mp4`), `file_name` (String: 예 `foo.mp4`) |
| **동반 자막 파일명 규칙** | `Movies/꺼벙이 다운로더/<영상기본명>.ko.srt` (비번역 기타 웹자막 `.<lang|orig>.srt`) — VideoPlayer `VideoScanner.findCompanionSubtitles`에서 `.ko.*` 최우선 탐색 |
| **공유 재생 Intent** | `ACTION_VIEW` + `video/*` + `FLAG_GRANT_READ_URI_PERMISSION` (API <=28 `file://`는 `FileProvider` 래핑) |
| **AI 모델 공유 경로** | 읽기 탐색: `Movies/꺼벙이 다운로더/.ai_models` → `filesDir/ai_models` (쓰기는 Scoped Storage로 앱 내부 `filesDir/ai_models`) |
| **Android 12+ 제약** | `VideoPlayer`가 완전 종료 + 배터리 최적화 상태일 때 `startForegroundService()`가 `ForegroundServiceStartNotAllowedException`으로 차단될 수 있음(배터리 "제한 없음" 권장, 필요 시 `WorkManager` + `BroadcastReceiver` 전환) |

## 5. 필요 API 키 · 토큰 · 시크릿 참조표 (보안 원칙: 평문 금지)

| 항목 | 용도 | 저장 위치 | 공통 참고 |
| :--- | :--- | :--- | :--- |
| `geminiApiKey` (선택) | `HybridTextTranslator` 1순위 Gemini 번역 | `SharedPreferences("settings")` | `GoogleAI_PJT\token.txt` (`Gemini API`) |
| `app/debug.keystore` | 고정 디버그 서명 키 | 저장소 커밋 (`!debug.keystore`) | 교체 금지 |

> **보안 원칙**: 실제 API 키·토큰 평문(`token.txt`, `.env` 등)은 코드·문서·Git 커밋에 절대 기록하지 않으며, SSL/인증서 검증 우회나 DRM/커스텀 암호화 키 탈취 코드는 작성하지 않는다.

## 6. 타 프로젝트 이식 및 재사용 가이드
- **`DohResolver` + `TlsClientHelloFragmenter` + `LocalSniProxy` + `SiteAccessManager`**: 독립 모듈로 추출해 타 브라우저/다운로더 앱에 이식 가능.
- **`AdtsAacUtil` + `Mp4Remuxer` + `M3u8Parser`**: Android `MediaExtractor`/`MediaMuxer` 기반 무손실 HLS→MP4 리먹서.
- **`LanguageFilter` + `SubtitleUtil` + `HybridTextTranslator`**: 자막 파싱 및 3단 무료/하이브리드 번역 엔진.
