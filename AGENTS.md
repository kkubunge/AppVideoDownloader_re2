# VideoDownloader (꺼벙이 다운로더) 에이전트 개발 규칙

## 1. 작업 전 필수 선독
코드 수정·기능 추가 전에 반드시 아래 인수인계 문서 4종을 먼저 읽고 설계 의도와 제약을 확인하세요.
- `docs/handoff/01_ARCHITECTURE.md` — 브라우저/프록시/HLS/AI 파이프라인 및 파일 매핑
- `docs/handoff/02_INTERFACE_SPEC.md` — Sniffer/HLS/DoH·SNI 및 **VideoPlayer 연동 Intent 프로토콜**
- `docs/handoff/03_DECISIONS_AND_GOTCHAS.md` — ADR 및 **Do Not Touch** 제약
- `docs/handoff/04_HANDOFF_STATUS.md` — 완료 기능, 미지원 항목, 45개 단위 테스트 및 다음 작업

## 2. 핵심 Do Not Touch 제약
- **Kotlin 2.0 인라인 람다 내 `continue`/`break` 금지**, **`app/build.gradle.kts` `import java.net.URI` 필수**.
- **SPA 해시 라우팅(`#!/`) 보존**, **크로스-오리진 iframe `Referer`/`Origin` 보존 및 하위 프레임 `onScan` 금지**.
- **WebView 물리 픽셀 스크롤(`webView.scrollTo`)**, **`onRenderProcessGone` `return true`**, **썸네일 VTT 필터링 유지**.
- **ADTS 분리 + `TrackTimeline` B-프레임 우선**, **AI `WakeLock`/로우패스 다운샘플링/ML Kit 직렬화/문자 우선 판별 유지**.
- **VideoPlayer 연동 계약**: `com.aiutil.videoplayer.action.PRE_TRANSLATE` 및 Extras(`video_uri`, `display_path`, `file_name`) 변경 시 양쪽 동시 수정.

## 3. 작업 후 문서 현행화 및 Git 규칙
- 기능 변경·버그 수정 완료 후 `docs/handoff/` 문서도 함께 업데이트할 것.
- 문서 전용 커밋에는 반드시 `[skip ci]`를 포함할 것.

## 4. 시크릿 보안 규칙
- 실제 Gemini API 키 및 `..\token.txt`의 키/토큰 평문을 코드·문서·커밋에 절대 포함하지 말 것.
