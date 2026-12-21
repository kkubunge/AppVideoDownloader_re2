# 03. VideoDownloader 의사결정 기록(ADR) 및 함정/제약 (Do Not Touch)

## 1. 기술적 의사결정 (ADR)

### ADR-1. DoH + 로컬 루프백 SNI/Host 분할 프록시 내장 (`bd9cd60`)
- 외부 VPN 앱 없이 WebView(`ProxyController`)와 OkHttp(`ProxySelector`)에 동시 적용하는 경량 `127.0.0.1` 프록시로 접속 차단 대응(종단간 TLS 미복호화, 설정 ON/OFF).

### ADR-2. 온디바이스 무료 AI 자막 (`Silero VAD + SenseVoice int8`)
- 장시간 영상도 API 과금 없이 처리하기 위해 `sherpa-onnx-2.0.3.aar` 온디바이스 전사 + 3단 하이브리드 번역 + HLS 분리 오디오 동시 처리 구현.

### ADR-3. 고정 `app/debug.keystore` + CI `sherpa-onnx` AAR 캐시
- 서명 일치 덮어쓰기 업데이트 및 대용량 AAR 자동 다운로드/캐싱.

### ADR-4. 다운로드 속도 최적화 (`53ac94d`)
- HLS 세그먼트 선취(`PREFETCH = 8`), OkHttp `Dispatcher(64/12)` + `ConnectionPool(16, 5분)`, MP4 `>=4MB` 4분할 병렬 Range(`RandomAccessFile`) + `256KB` 버퍼 적용(서버 미지원/이어받기 시 단일 연결 안전 폴백).

### ADR-5. 콘텐츠 보호(DRM / 커스텀 ECDH+HKDF 키 교환) 비우회 원칙 (`d621497`)
- `yaskorea01.tv`(`jkyuilkgjh88788.com`)는 세그먼트(`.jpg` 위장 TS)는 200 응답이나 `#EXT-X-KEY`의 `/__k/<ID>`는 404이며, 실제 키는 페이지 JS가 `/__kx/`로 ECDH+HKDF 교환 후 WebCrypto 메모리에서만 복호화하는 보호 구조임.
- DRM 성격의 키 탈취·우회는 정책상 구현하지 않고 미완성 키 추출 코드를 제거했으며, 해당 사이트 받기 시도 시 명시적 차단 안내 `AlertDialog`를 표시함.

## 2. 건드리면 안 되는 제약 (Do Not Touch)

1. **Kotlin 2.0 인라인 람다 내부 `continue`/`break` 금지** (`ci-logs/last-build-errors.md`, 커밋 `9be58e3`):
   - `takeIf { ... } ?: continue` 금지. 일반 `when`/`if` 블록 사용 필수.
2. **`app/build.gradle.kts` 1행 `import java.net.URI` 필수** (커밋 `3352aeb`): 제거 시 AAR 다운로드 블록 컴파일 실패.
3. **SPA 해시 라우팅(`#!/`, `#/`) 보존 (`DownloadHistoryStore.normalizePageKey`, 커밋 `af852c3`)**:
   - `#` 뒤를 무조건 자르면 모든 영상이 루트 URL로 합쳐져 중복 다운로드로 오인함.
4. **크로스-오리진 `iframe` Referer/Origin 보존 및 하위 프레임 `onScan` 금지** (커밋 `ca1ad69`):
   - `shouldInterceptRequest` 실제 요청 헤더 덮어쓰기 유지, `buildHeadersForFrame`으로 `frameUrl` 기준 교체, 하위 프레임에서 `bridge.onScan` 호출 금지.
5. **WebView 재부착·렌더러 복구·물리 픽셀 스크롤** (커밋 `6b6f023`):
   - `onRenderProcessGone`에서 `recoverFromRendererCrash()` 호출 후 반드시 `return true` (`false`면 앱 크래시).
   - 스크롤 복원은 `webView.scrollTo`(물리 픽셀)만 사용(`window.scrollTo`는 CSS 픽셀로 3~4배 과스크롤).
   - 빈 탭(`url.isBlank()`)일 때는 WebView를 붙이지 않고 `StartPage`만 렌더링.
6. **썸네일 스프라이트 VTT 필터링 (`InlineSubtitleRegistry`)**: URL 마커 + `#xywh=`/이미지 확장자 50% 이상 차단 유지.
7. **ADTS 분리 + `TrackTimeline` B-프레임 1차/단조 2차 폴백**: ADTS 미분리 시 무음 파일 생성, `muxer.stop()`은 반드시 `try` 내부에서 호출.
8. **AI 안정화 필수 가드**: `PARTIAL_WAKE_LOCK`(번역 2h/모델 30m), `StreamingAudioDecoder` `MediaCodecList` 폴백, **박스 평균 로우패스 다운샘플링**, **음량 정규화+160ms 패딩**, **ML Kit 언어쌍별 `Mutex` 직렬화**, **문자 분포 우선 언어 판별**.
9. **보호 사이트 차단 및 보안 원칙 유지 (`d621497`)**:
   - `yaskorea`, `jkyuilkgjh88788.com` 명시적 차단 안내 유지(ECDH+HKDF/WebCrypto 키 탈취·DRM 우회 구현 금지).
   - 시크릿 평문(`token.txt`, `.env` 등) 코드·문서·커밋 기록 금지 및 SSL 인증서 검증 우회 금지.
10. **`shouldInterceptRequest` 비-UI 스레드 블로킹 금지**: `@Volatile` 스냅샷 사용 및 IO 코루틴 위임.
11. **브라우저 뒤로가기 복원 & 탭 네비게이션 유지 (`ff03172`)**:
    - `TabStateStore.history`(`MAX_BACK_HISTORY = 30`) + `BrowserTab.restoredBackStack`으로 앱 재실행 후에도 실제 뒤로가기 동작 유지.
    - `AppRoot`의 `BackHandler(enabled = selected != Tab.BROWSER.ordinal)`로 보관함·다운로드·설정 탭에서 뒤로가기 시 앱 종료 대신 브라우저 탭 복귀 유지.
12. **삭제된 영상의 AI 자막 대기열 즉시 정리 (`3e7dd4d`)**:
    - `DownloadTranslateManager.isCanceledOrRemoved()` 체크 유지(삭제된 영상이 보관함에 'AI 자막 대기 중' 유령 항목으로 남는 현상 방지).

## 3. 해결된 트러블슈팅 이력

| 증상 | 원인 | 해결책 |
| :--- | :--- | :--- |
| 다른 영상을 중복 다운로드로 오인 (`af852c3`) | SPA `#/#!/` 해시 라우트 제거 | 해시 라우트 보존 및 안정 미디어 URL 비교 추가 |
| 브라우저 복귀 시 빈 화면 (`6b6f023`) | WebView 미재부착·렌더러 크래시 | `removeView`/`addView`/`onResume` + `recoverFromRendererCrash` |
| 삭제된 영상이 'AI 자막 대기 중' 잔류 (`3e7dd4d`) | 보관함 삭제 시 번역 큐 미취소 | `isCanceledOrRemoved` 가드 및 대기/진행 작업 즉시 취소 |
| 뒤로가기 시 페이지 맨 밑으로 스크롤 (`e99bb02`) | CSS 픽셀 `window.scrollTo` 과스크롤 | 물리 픽셀 `webView.scrollTo` 복원 + 맨 위로 버튼 추가 |
| 앱 재실행 후 뒤로가기 시 즉시 종료 (`ff03172`) | WebView 세션 히스토리 미복원 | `TabStateStore.history`(30개) + `restoredBackStack` 도입 |
| `yaskorea01.tv` 키 404 실패 (`d621497`) | `/__kx/` ECDH+HKDF + WebCrypto 보호 | 키 탈취 거절, 미완성 코드 정리 및 지원 불가 안내 팝업 추가 |
| HLS 무음·끊김 (`5c50c4f`, `dc04c70`) | ADTS 미분리, B-프레임 PTS 강제 덮어쓰기 | `AdtsAacUtil` 분리 + `TrackTimeline` 1차 B-프레임 보존 |
| `DownloadTranslateManager` CI 실패 (`9be58e3`) | 인라인 람다 내 `continue` | 일반 분기문으로 교체 |
| 진단 로그 메신저/채팅 붙여넣기 잘림 (`2fb8757`) | 3300자 이상 붙여넣기 길이 제한 | `DebugLog.dumpChunks(3000)` 분할 복사 버튼 추가 |
