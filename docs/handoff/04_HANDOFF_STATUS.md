# 04. VideoDownloader 작업 인계서 (기준일: 2026-12-21)

## 1. 완료된 기능 범위
- 크롬 스타일 내장 브라우저(4탭 Scaffold, 최대 20탭, 앱 재실행 후 뒤로가기 히스토리 30개·스크롤 40개 영속화, 비-브라우저 탭 뒤로가기→브라우저 복귀, 즐겨찾기, 공유 수신, 렌더러 자동 복구).
- DoH(`1.1.1.1`/`8.8.8.8`) + 로컬 SNI/HTTP Host 분할 프록시(WebView + OkHttp).
- 3단계 영상 감지 + 크로스-오리진 iframe JS 후킹 + 웹 자막(VTT/SRT/ASS/SMI) 자동 포착 + 사이트 종합 진단 및 3000자 분할 복사(`DebugLog.dumpChunks`).
- 단일 MP4 4분할 병렬/이어받기(`>=4MB`, `256KB` 버퍼) + HLS(8-prefetch, OkHttp `64/12` 풀, AES-128, 광고 제외, TS 정제, 무손실 MP4 리먹싱) + Wi-Fi 전용 모드 + 중복 이력 확인.
- 무료 온디바이스 AI 자막(`Silero VAD + SenseVoice int8` + 3단 하이브리드 번역, HLS 분리 오디오 동시 처리, 점진 `.ko.srt` 저장, 삭제 영상 대기열 즉시 정리).
- `VideoPlayer` `PreTranslateService` 연동 + GitHub `latest` 인앱 업데이터.

## 2. 미완성 / 알려진 한계 / TODO
- DASH(`.mpd`) 미구현, DRM / SAMPLE-AES / 라이브 스트림 / YouTube / 커스텀 ECDH+HKDF 암호화 보호 사이트(`yaskorea01.tv` 등) 미지원.
- **Android 12~15(삼성 One UI 포함) 백그라운드 연동 제약**: `VideoPlayer`가 완전 종료 + 배터리 최적화 상태일 때 `PreTranslateTrigger`의 `startForegroundService()` 직접 호출이 `ForegroundServiceStartNotAllowedException`으로 차단될 수 있음(배터리 "제한 없음" 설정 권장 또는 `WorkManager` + `BroadcastReceiver` 전환 검토).
- **운영/환경 제약 (`README.md` 기준)**: HLS는 세그먼트 경계 단위 이어받기, 로그인 필요 사이트는 브라우저 탭 로그인 후 다운로드 필요(쿠키 승계), 비정상 종료 시 진행 항목은 `일시정지`로 복구. 로컬 PC에 JDK/Android SDK 미설치로 CI(`android-build.yml`)에서 빌드·테스트 수행(Git은 SourceTree 내장 git 사용).
- `gradle-wrapper.jar`/`gradlew` 미포함.
- `README.md` 현행화 필요(실제 코드는 최대 20탭, 4탭 Scaffold, `PREFETCH=8`, MP4 4분할, DoH/SNI, 온디바이스 AI, 인앱 업데이트 반영됨).
- Scoped Storage 제약으로 모델 쓰기 경로가 `filesDir/ai_models`여서 두 앱 별도 다운로드 시 중복 저장 가능.
- Release 빌드 `sherpa-onnx` ProGuard keep 규칙 검증 필요.

## 3. 테스트 검증 방법
```powershell
cd d:\99_MyPJT\GoogleAI_PJT\VideoDownloader
gradle testDebugUnitTest assembleDebug --stacktrace --no-daemon
```
- **단위 테스트 파일 8종 (총 45건 `@Test`)**:
  1. `ai/LanguageFilterTest.kt` (5건)
  2. `ai/SubtitleUtilTest.kt` (6건)
  3. `core/TlsClientHelloFragmenterTest.kt` (7건)
  4. `data/DetectionStoreTest.kt` (3건)
  5. `data/DownloadHistoryStoreTest.kt` (8건)
  6. `download/AdtsAndTimelineTest.kt` (7건)
  7. `download/M3u8ParserTest.kt` (6건)
  8. `update/AppUpdaterTest.kt` (3건)
- **기대 출력**: 45/45 PASS 및 `app-debug.apk` 생성.

## 4. 다음 개발 시작점 (Next Steps)
1. `README.md`를 최신 기능(4탭, 20탭, DoH/SNI, AI 자막, 인앱 업데이트) 기준으로 현행화.
2. 필요 시 DASH(`.mpd`) 파서/다운로더를 `M3u8Parser`/`HlsDownloader` 병렬 구조로 확장.
3. Release 서명 설정 및 `sherpa-onnx` JNI ProGuard keep 규칙 검증.
