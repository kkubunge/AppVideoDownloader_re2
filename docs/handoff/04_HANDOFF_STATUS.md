# 04. VideoDownloader 작업 인계서 (기준일: 2026-12-21)

## 1. 완료된 기능 범위
- 크롬 스타일 내장 브라우저(최대 20탭, 탭/뒤로가기/스크롤 영속화, 즐겨찾기, 공유 수신, 렌더러 자동 복구).
- DoH(`1.1.1.1`/`8.8.8.8`) + 로컬 SNI/HTTP Host 분할 프록시(WebView + OkHttp).
- 3단계 영상 감지 + 크로스-오리진 iframe JS 후킹 + 웹 자막(VTT/SRT/ASS/SMI) 자동 포착 + 사이트 종합 진단.
- 단일 MP4 4분할 병렬/이어받기 + HLS(8-prefetch, AES-128, 광고 제외, TS 정제, 무손실 MP4 리먹싱).
- 무료 온디바이스 AI 자막(`Silero VAD + SenseVoice int8` + 3단 하이브리드 번역, HLS 분리 오디오 동시 처리, 점진 `.ko.srt` 저장).
- `VideoPlayer` `PreTranslateService` 연동 + GitHub `latest` 인앱 업데이터.

## 2. 미완성 / 알려진 한계 / TODO
- DASH(`.mpd`) 미구현, DRM / SAMPLE-AES / 라이브 스트림 / YouTube / 특정 암호화 보호 사이트(`yaskorea` 등) 미지원.
- `gradle-wrapper.jar`/`gradlew` 미포함.
- `README.md` 현행화 필요(실제 코드는 최대 20탭, 4탭 Scaffold, `PREFETCH=8`, DoH/SNI, 온디바이스 AI 반영됨).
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
