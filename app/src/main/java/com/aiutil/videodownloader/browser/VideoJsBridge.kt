package com.aiutil.videodownloader.browser

import android.util.Log
import android.webkit.JavascriptInterface
import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.core.Http
import com.aiutil.videodownloader.data.DetectionStore
import com.aiutil.videodownloader.download.InlinePlaylistRegistry
import com.aiutil.videodownloader.download.InlineSubtitleRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 페이지 안에서 돌아가는 스캐너가 보내는 결과를 받는 창구.
 *
 * 확장자 위장(.jpg 등), 일회용 토큰, 암호화 후 JS에서 `new Blob(["#EXTM3U..."])`로 복호화해
 * 재생하는 사이트까지 잡아내기 위해 DOM 스캐너·Blob/XHR/fetch 본문 포착기·플레이어 메모리 추출기를
 * 함께 운용한다.
 */
class VideoJsBridge(
    private val scope: CoroutineScope,
    private val detections: DetectionStore,
    private val pageInfo: () -> PageInfo,
    private val headers: () -> Map<String, String>,
) {
    data class PageInfo(val url: String, val title: String)

    @JavascriptInterface
    fun onScan(payload: String) {
        try {
            val info = pageInfo()
            val hdrs = headers()
            val json = JSONObject(payload)

            toList(json.optJSONArray("all")).forEach { url ->
                VideoSniffer.offerFromDom(scope, detections, url, hdrs, info.url, info.title)
            }

            detections.setOnScreen(
                items = parseItems(json.optJSONArray("items")),
                count = json.optInt("visibleCount", 0),
                changed = json.optBoolean("changed", false),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "화면 스캔 결과 처리 실패", t)
        }
    }

    @JavascriptInterface
    fun onDebug(message: String) {
        DebugLog.log("브라우저", message.take(400))
    }

    @JavascriptInterface
    fun onHookedUrl(url: String, kindHint: String) {
        onHookedUrlFromFrame(url, kindHint, "")
    }

    /**
     * 크로스-오리진 `<iframe>` 내부 플레이어(JWPlayer, hls.js 등)에서 포착한 영상 주소를 등록한다.
     * iframe 자체 주소([frameUrl])를 Referer/Origin으로 우선 설정해 핫링크 차단을 방지한다.
     */
    @JavascriptInterface
    fun onHookedUrlFromFrame(url: String, kindHint: String, frameUrl: String) {
        try {
            if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
            val info = pageInfo()
            val hdrs = buildHeadersForFrame(frameUrl)
            when (kindHint) {
                "extm3u" -> VideoSniffer.offerConfirmedHls(
                    store = detections,
                    url = url,
                    headers = hdrs,
                    pageUrl = info.url,
                    pageTitle = info.title,
                    sourceTag = "JS#EXTM3U",
                )

                "probe_any" -> VideoSniffer.offerFromDom(
                    scope = scope,
                    store = detections,
                    url = url,
                    headers = hdrs,
                    pageUrl = info.url,
                    pageTitle = info.title,
                    isLikelyMediaFetch = true,
                    bypassStaticFilter = true,
                )

                else -> VideoSniffer.offerFromDom(
                    scope = scope,
                    store = detections,
                    url = url,
                    headers = hdrs,
                    pageUrl = info.url,
                    pageTitle = info.title,
                    isLikelyMediaFetch = true,
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "JS 후킹 주소 처리 실패", t)
        }
    }

    private fun buildHeadersForFrame(frameUrl: String): Map<String, String> {
        val base = LinkedHashMap(headers())
        if (frameUrl.startsWith("http://", true) || frameUrl.startsWith("https://", true)) {
            val pageHost = runCatching { java.net.URL(pageInfo().url).host }.getOrNull()
            val frameParsed = runCatching { java.net.URL(frameUrl) }.getOrNull()
            if (frameParsed != null && !frameParsed.host.equals(pageHost, ignoreCase = true)) {
                base.keys.removeAll { it.equals("Referer", ignoreCase = true) || it.equals("Origin", ignoreCase = true) }
                base["Referer"] = frameUrl
                val port = if (frameParsed.port > 0 && frameParsed.port != frameParsed.defaultPort) ":${frameParsed.port}" else ""
                base["Origin"] = "${frameParsed.protocol}://${frameParsed.host}$port"
            }
        }
        return base
    }

    /**
     * JS가 직접 포착한 `#EXTM3U` 본문을 등록한다.
     * `Blob(["#EXTM3U..."])`, `arraybuffer` XHR, `.jpg` 위장 매니페스트, `hls.js` 메모리 복원본 모두 여기로 모인다.
     */
    @JavascriptInterface
    fun onInlineM3u8(m3u8Text: String, baseUrl: String, sourceHint: String) {
        onInlineM3u8FromFrame(m3u8Text, baseUrl, sourceHint, "")
    }

    @JavascriptInterface
    fun onInlineM3u8FromFrame(m3u8Text: String, baseUrl: String, sourceHint: String, frameUrl: String) {
        try {
            val info = pageInfo()
            val registeredUrl = InlinePlaylistRegistry.register(
                rawText = m3u8Text,
                rawBaseUrl = baseUrl,
                pageUrl = info.url,
            ) ?: return

            val hdrs = buildHeadersForFrame(frameUrl)
            DebugLog.log("감지", "인라인 HLS 포착($sourceHint) · ${registeredUrl.take(100)}")
            val firstLine = m3u8Text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            val keyLine = m3u8Text.lineSequence().firstOrNull { it.startsWith("#EXT-X-KEY") }
            DebugLog.log("감지", "인라인 기준주소=${baseUrl.take(110)} · 첫조각줄=${firstLine?.take(110)} · 키줄=${keyLine?.take(160)}")
            VideoSniffer.offerConfirmedHls(
                store = detections,
                url = registeredUrl,
                headers = hdrs,
                pageUrl = info.url,
                pageTitle = info.title,
                sourceTag = "인라인($sourceHint)",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "인라인 M3U8 처리 실패 ($sourceHint)", t)
        }
    }

    /**
     * 웹 플레이어가 불러온 자막 본문(VTT/SRT/ASS/SMI 또는 video.textTracks)을 등록한다.
     */
    @JavascriptInterface
    fun onInlineSubtitle(rawText: String, sourceUrl: String, langHint: String, sourceHint: String) {
        try {
            val info = pageInfo()
            val saved = InlineSubtitleRegistry.registerText(
                rawText = rawText,
                rawSourceUrl = sourceUrl,
                pageUrl = info.url,
                langHint = langHint,
                sourceHint = sourceHint,
            ) ?: return
            val langLabel = if (saved.isKorean) "한국어" else (saved.langHint ?: "미상")
            DebugLog.log("자막감지", "웹 자막 포착($sourceHint · $langLabel · ${saved.cueCount}줄) · ${saved.url.take(110)}")
        } catch (t: Throwable) {
            Log.w(TAG, "인라인 자막 처리 실패 ($sourceHint)", t)
        }
    }

    /**
     * `<track src>` 또는 네트워크 리소스에서 발견된 자막 URL을 등록하고 백그라운드에서 본문을 미리 받아 둔다.
     */
    @JavascriptInterface
    fun onSubtitleUrl(url: String, langHint: String, sourceHint: String) {
        onSubtitleUrlFromFrame(url, langHint, sourceHint, "")
    }

    @JavascriptInterface
    fun onSubtitleUrlFromFrame(url: String, langHint: String, sourceHint: String, frameUrl: String) {
        try {
            if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
            val info = pageInfo()
            val hdrs = buildHeadersForFrame(frameUrl)
            val existing = InlineSubtitleRegistry.get(url)
            if (existing != null && existing.cueCount > 0) return

            InlineSubtitleRegistry.registerUrlCandidate(
                subtitleUrl = url,
                pageUrl = info.url,
                langHint = langHint,
                sourceHint = sourceHint,
            )
            scope.launch(Dispatchers.IO) {
                fetchAndRegisterSubtitle(url, hdrs, info.url, langHint, sourceHint)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "자막 URL 처리 실패 ($sourceHint)", t)
        }
    }

    private fun fetchAndRegisterSubtitle(
        url: String,
        hdrs: Map<String, String>,
        pageUrl: String,
        langHint: String?,
        sourceHint: String,
    ) {
        val text = runCatching {
            val req = Http.requestBuilder(url, hdrs).get().build()
            Http.probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val len = resp.body?.contentLength() ?: -1L
                if (len > 4 * 1024 * 1024L) return@use null
                resp.body?.string()
            }
        }.getOrNull() ?: return

        val saved = InlineSubtitleRegistry.registerText(
            rawText = text,
            rawSourceUrl = url,
            pageUrl = pageUrl,
            langHint = langHint,
            sourceHint = sourceHint,
        ) ?: return
        val langLabel = if (saved.isKorean) "한국어" else (saved.langHint ?: "미상")
        DebugLog.log("자막감지", "웹 자막 확보($sourceHint · $langLabel · ${saved.cueCount}줄) · ${saved.url.take(110)}")
    }

    /** 화면에 보이는 영상 하나하나를, 많이 보이는 순서 그대로. */
    private fun parseItems(array: JSONArray?): List<DetectionStore.ScreenItem> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            DetectionStore.ScreenItem(
                urls = toList(item.optJSONArray("s")),
                posterUrl = item.optString("p").takeIf { it.isNotBlank() },
                link = item.optString("l").takeIf { it.isNotBlank() },
            )
        }
    }

    private fun toList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            array.optString(i).takeIf { it.isNotBlank() }?.let(out::add)
        }
        return out
    }

    companion object {
        const val NAME = "AndroidVideoBridge"
        private const val TAG = "VideoJsBridge"

        /** 영상이 이만큼 이상 보이면 "화면에 있다"고 본다. */
        private const val VISIBLE_RATIO = "0.5"

        /**
         * 페이지 시작(onPageStarted)·커밋·완료 시점에 주입한다.
         *
         * 1) Blob 생성자 및 createObjectURL 감시로 암호화 복호화 후 메모리에서 생성되는 M3U8 포착
         * 2) XHR(text + arraybuffer) 및 fetch 응답 본문 앞머리의 #EXTM3U 직접 포착
         * 3) 이미 재생 중인 hls.js / 주요 플레이어 인스턴스 메모리에서 세그먼트 목록 복원
         */
        val SCANNER_JS = """
        (function () {
          if (window.__vdlScannerInstalled) return;
          window.__vdlScannerInstalled = true;

          var bridge = window.${NAME};
          if (!bridge) return;

          var isTopFrame = (function () {
            try { return window === window.top; } catch (e) { return false; }
          })();

          function isAdOrCaptchaHost(h) {
            if (!h) return false;
            var s = String(h).toLowerCase();
            return s.indexOf('doubleclick') >= 0 || s.indexOf('googlesyndication') >= 0 ||
              s.indexOf('googleadservices') >= 0 || s.indexOf('googleads') >= 0 ||
              s.indexOf('adnxs') >= 0 || s.indexOf('yandex') >= 0 ||
              s.indexOf('clarity.ms') >= 0 || s.indexOf('recaptcha') >= 0 ||
              s.indexOf('hcaptcha') >= 0 || s.indexOf('challenges.cloudflare.com') >= 0;
          }

          if (!isTopFrame && isAdOrCaptchaHost(window.location && window.location.hostname)) return;

          try {
            if (isTopFrame && 'scrollRestoration' in history) history.scrollRestoration = 'auto';
          } catch (e) { }

          function absolute(u, base) {
            try { return new URL(u, base || document.baseURI).href; } catch (e) { return u; }
          }

          function usable(u) {
            return !!u && u.indexOf('blob:') !== 0 && u.indexOf('data:') !== 0;
          }

          // 연속 번호가 붙은 개별 세그먼트(_0001.jpg, seg12.ts 등)인지 판별한다.
          // 단, 웹 자막(.vtt/.srt/.ass/.ssa/.smi)은 세그먼트로 버리지 않고 별도로 포착한다.
          var segRe = /(?:[_\/-]\d{3,6}\.(?:ts|m4s|jpg|jpeg|png|gif|aac|mp4)|\.(?:ts|m4s|key))(?:[?#]|$)/i;
          var subUrlRe = /\.(?:vtt|srt|ass|ssa|smi)(?:[?#]|$)/i;
          var subTimeRe = /\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3}\s*-->\s*\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3}/;
          var subJsonUrlRe = /https?:\/\/[^"'\s<>\\]+\.(?:vtt|srt|ass|ssa|smi)(?:\?[^"'\s<>\\]*)?/gi;

          function looksSubtitleUrl(u) {
            return !!u && usable(u) && subUrlRe.test(u);
          }

          function looksLikeSegment(u) {
            return !!u && !looksSubtitleUrl(u) && segRe.test(u);
          }

          function looksSubtitleText(txt) {
            if (!txt || txt.length < 16) return false;
            var head = txt.replace(/^\uFEFF/, '').slice(0, 4096);
            if (/^\s*WEBVTT\b/i.test(head)) return true;
            if (subTimeRe.test(head)) return true;
            if (/\[Script Info\]/i.test(head) || /(?:^|\n)Dialogue:/i.test(head)) return true;
            if (/<SAMI\b/i.test(head) || /<SYNC\b[^>]*Start\s*=/i.test(head)) return true;
            return false;
          }

          function looksMediaUrl(u) {
            if (!usable(u) || looksLikeSegment(u) || looksSubtitleUrl(u)) return false;
            var s = u.toLowerCase();
            return s.indexOf('.m3u8') > 0 || s.indexOf('.mp4') > 0 || s.indexOf('.m4v') > 0 ||
              s.indexOf('.webm') > 0 || s.indexOf('/hls/') > 0 || s.indexOf('/vod/') > 0 ||
              s.indexOf('manifest') > 0 || s.indexOf('playlist') > 0 || s.indexOf('mime=video') > 0;
          }

          // 바이트 배열 앞 64바이트 안에 "#EXTM3U" (23 45 58 54 4D 33 55) 시그니처가 있는지 확인한다.
          function hasExtM3uBytes(buf) {
            try {
              var u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf, 0, Math.min(64, buf.byteLength));
              var len = Math.min(64, u8.length);
              for (var i = 0; i + 6 < len; i++) {
                if (u8[i] === 0x23 && u8[i + 1] === 0x45 && u8[i + 2] === 0x58 &&
                    u8[i + 3] === 0x54 && u8[i + 4] === 0x4D && u8[i + 5] === 0x33 &&
                    u8[i + 6] === 0x55) {
                  return true;
                }
              }
            } catch (e) { }
            return false;
          }

          function decodeUtf8(buf) {
            try {
              return new TextDecoder('utf-8').decode(buf);
            } catch (e) { return ''; }
          }

          // 플레이리스트의 첫 조각 줄(주석이 아닌 첫 줄).
          function firstEntryLine(txt) {
            var ls = txt.split(/\r?\n/);
            for (var i = 0; i < ls.length; i++) {
              var l = ls[i].trim();
              if (l && l.charAt(0) !== '#') return l;
            }
            return '';
          }

          // Blob 본문에는 조각 이름만 있고 실제 주소는 페이지가 따로 아는 경우가 많다.
          // 이미 요청된 네트워크 기록에서 같은 이름의 조각을 찾아 그 폴더를 기준 주소로 삼는다.
          function inferBaseFromNetwork(txt) {
            try {
              var line = firstEntryLine(txt);
              if (!line || /^[a-z][a-z0-9+.-]*:/i.test(line)) return '';
              var name = line.split('?')[0].split('#')[0];
              var rel = name.indexOf('/') >= 0;
              var entries = (window.performance && performance.getEntriesByType)
                ? (performance.getEntriesByType('resource') || []) : [];
              var fallback = '';
              for (var i = entries.length - 1; i >= 0; i--) {
                var n = entries[i].name || '';
                if (!usable(n)) continue;
                var clean = n.split('?')[0].split('#')[0];
                if (clean.slice(-(name.length + 1)) === '/' + name.replace(/^\.?\//, '')) {
                  return clean.slice(0, clean.length - name.replace(/^\.?\//, '').length);
                }
                if (!fallback && looksLikeSegment(n) && !rel) {
                  var t = (entries[i].initiatorType || '').toLowerCase();
                  if (t === 'xmlhttprequest' || t === 'fetch') {
                    fallback = clean.slice(0, clean.lastIndexOf('/') + 1);
                  }
                }
              }
              return fallback;
            } catch (e) { return ''; }
          }

          function needsBaseInference(txt, base) {
            var line = firstEntryLine(txt);
            if (!line || /^[a-z][a-z0-9+.-]*:/i.test(line)) return false;
            return !base || base === document.baseURI;
          }

          var reportedHashes = {};
          var reportedSubHashes = {};
          var reportedSubUrls = {};
          var reportedMediaUrls = {};
          var capturedPlaylists = [];
          var capturedSubtitles = [];

          function currentFrameUrl(base) {
            return base || (document && document.baseURI) || (window.location && window.location.href) || '';
          }

          function reportMediaUrl(u, kind, base) {
            if (!usable(u)) return false;
            var abs = absolute(u, base);
            if (!usable(abs)) return false;
            var k = (kind || 'media') + ':' + abs;
            if (reportedMediaUrls[k]) return true;
            reportedMediaUrls[k] = 1;
            var frameUrl = currentFrameUrl(base);
            if (bridge.onHookedUrlFromFrame) {
              bridge.onHookedUrlFromFrame(abs, kind || 'media', frameUrl);
            } else {
              bridge.onHookedUrl(abs, kind || 'media');
            }
            return true;
          }

          function reportSubtitleOnce(txt, srcUrl, lang, srcHint) {
            if (!txt || txt.length < 16 || txt.length > 3145728) return;
            if (!looksSubtitleText(txt)) return;
            var cleanSrc = usable(srcUrl) ? srcUrl : currentFrameUrl('');
            var sig = txt.length + ':' + txt.slice(0, 100) + ':' + txt.slice(-80);
            if (reportedSubHashes[sig]) return;
            reportedSubHashes[sig] = 1;
            capturedSubtitles.push({ txt: txt, url: cleanSrc, lang: lang || '', src: srcHint });
            if (capturedSubtitles.length > 6) capturedSubtitles.shift();
            bridge.onInlineSubtitle(txt, cleanSrc, lang || '', srcHint);
          }

          function reportSubtitleUrlOnce(url, lang, srcHint, base) {
            if (!looksSubtitleUrl(url)) return;
            if (reportedSubUrls[url]) return;
            reportedSubUrls[url] = 1;
            var frameUrl = currentFrameUrl(base);
            if (bridge.onSubtitleUrlFromFrame) {
              bridge.onSubtitleUrlFromFrame(url, lang || '', srcHint, frameUrl);
            } else {
              bridge.onSubtitleUrl(url, lang || '', srcHint);
            }
          }

          function inspectResponseForSubtitles(txt, finalUrl, srcHint) {
            if (!txt || txt.length < 16 || txt.length > 3145728) return;
            if (looksSubtitleText(txt)) {
              reportSubtitleOnce(txt, finalUrl, '', srcHint);
              return;
            }
            if (looksSubtitleUrl(finalUrl)) {
              reportSubtitleUrlOnce(finalUrl, '', srcHint);
              return;
            }
            // JSON 응답 안에 자막 URL이나 자막 원문이 문자열로 들어 있는 경우까지 포착한다.
            var trimmed = txt.trimStart();
            if (trimmed.charAt(0) === '{' || trimmed.charAt(0) === '[') {
              if (txt.indexOf('.vtt') >= 0 || txt.indexOf('.srt') >= 0 ||
                  txt.indexOf('.ass') >= 0 || txt.indexOf('.smi') >= 0) {
                var norm = txt.split('\\/').join('/');
                var matches = norm.match(subJsonUrlRe) || [];
                for (var mi = 0; mi < matches.length && mi < 6; mi++) {
                  reportSubtitleUrlOnce(matches[mi], '', srcHint + '-json');
                }
              }
              if (txt.indexOf('WEBVTT') >= 0 || txt.indexOf('Dialogue:') >= 0 || txt.indexOf('<SAMI') >= 0) {
                try {
                  var parsed = JSON.parse(txt);
                  var stack = [parsed];
                  var steps = 0;
                  while (stack.length > 0 && steps < 80) {
                    steps++;
                    var cur = stack.pop();
                    if (!cur) continue;
                    if (typeof cur === 'string') {
                      if (looksSubtitleText(cur)) reportSubtitleOnce(cur, finalUrl, '', srcHint + '-json');
                    } else if (Array.isArray(cur)) {
                      for (var ai = 0; ai < cur.length && ai < 20; ai++) stack.push(cur[ai]);
                    } else if (typeof cur === 'object') {
                      var ks = Object.keys(cur);
                      for (var ki = 0; ki < ks.length && ki < 30; ki++) stack.push(cur[ks[ki]]);
                    }
                  }
                } catch (e) { }
              }
            }
          }

          function reportM3u8Once(txt, base, src, attempt) {
            if (!txt || txt.indexOf('#EXTM3U') < 0) return;
            var frameUrl = currentFrameUrl('');
            var finalBase = base || frameUrl;
            var inferred = false;
            if (needsBaseInference(txt, finalBase)) {
              var guess = inferBaseFromNetwork(txt);
              if (guess) {
                finalBase = guess;
                inferred = true;
              } else if ((attempt || 0) < 6) {
                // 조각 요청이 아직 일어나지 않았을 수 있어 잠시 뒤 다시 찾아본다.
                setTimeout(function () { reportM3u8Once(txt, base, src, (attempt || 0) + 1); }, 1000);
                return;
              }
            }
            var sig = txt.length + ':' + txt.slice(0, 120) + ':' + txt.slice(-80) + '@' + finalBase;
            if (reportedHashes[sig]) return;
            reportedHashes[sig] = 1;
            // 새로 스캔 때 목록이 비워져도 다시 올릴 수 있도록, 이 페이지에서 잡은 본문을 보관한다.
            var finalHint = inferred ? (src + '+기준추정') : src;
            capturedPlaylists.push({ txt: txt, base: finalBase, src: finalHint, frameUrl: frameUrl });
            if (capturedPlaylists.length > 6) capturedPlaylists.shift();
            if (bridge.onInlineM3u8FromFrame) {
              bridge.onInlineM3u8FromFrame(txt, finalBase, finalHint, frameUrl);
            } else {
              bridge.onInlineM3u8(txt, finalBase, finalHint);
            }
          }

          // 1) new Blob(["#EXTM3U..." | "WEBVTT..."]) 가로채기 — 메모리 생성 매니페스트·자막 포착
          try {
            var OrigBlob = window.Blob;
            if (OrigBlob && !OrigBlob.__vdlWrapped) {
              var WrappedBlob = function (parts, options) {
                var instance = (typeof Reflect !== 'undefined' && Reflect.construct)
                  ? Reflect.construct(OrigBlob, arguments, new.target || WrappedBlob)
                  : (options !== undefined ? new OrigBlob(parts, options) : new OrigBlob(parts));
                try {
                  if (parts && parts.length > 0 && instance.size >= 7 && instance.size < 3145728) {
                    var p0 = parts[0];
                    if (typeof p0 === 'string') {
                      if (p0.slice(0, 128).indexOf('#EXTM3U') >= 0) {
                        var joined = '';
                        for (var pi = 0; pi < parts.length; pi++) joined += String(parts[pi]);
                        reportM3u8Once(joined, document.baseURI, 'Blob');
                      } else if (looksSubtitleText(p0)) {
                        var subJoined = '';
                        for (var si = 0; si < parts.length; si++) subJoined += String(parts[si]);
                        reportSubtitleOnce(subJoined, document.baseURI, '', 'Blob');
                      }
                    } else if (p0 instanceof ArrayBuffer && hasExtM3uBytes(p0)) {
                      reportM3u8Once(decodeUtf8(p0), document.baseURI, 'Blob-AB');
                    } else if (ArrayBuffer.isView && ArrayBuffer.isView(p0)) {
                      var view = new Uint8Array(p0.buffer, p0.byteOffset, Math.min(64, p0.byteLength));
                      if (hasExtM3uBytes(view)) {
                        var fullView = new Uint8Array(p0.buffer, p0.byteOffset, p0.byteLength);
                        reportM3u8Once(decodeUtf8(fullView), document.baseURI, 'Blob-U8');
                      }
                    }
                  }
                } catch (e) { }
                return instance;
              };
              WrappedBlob.prototype = OrigBlob.prototype;
              WrappedBlob.__vdlWrapped = true;
              window.Blob = WrappedBlob;
            }
          } catch (e) { }

          // 2) URL.createObjectURL 감시 (Blob 플레이리스트·자막 보조 포착)
          try {
            if (window.URL && window.URL.createObjectURL && !window.URL.createObjectURL.__vdlWrapped) {
              var origCreateObjUrl = window.URL.createObjectURL;
              var wrappedCreate = function (obj) {
                var outUrl = origCreateObjUrl.apply(this, arguments);
                try {
                  if (obj && typeof obj.size === 'number' && obj.size >= 7 && obj.size < 3145728 && obj.text) {
                    obj.slice(0, 512).text().then(function (head) {
                      if (!head) return;
                      if (head.indexOf('#EXTM3U') >= 0) {
                        obj.text().then(function (full) {
                          reportM3u8Once(full, document.baseURI, 'ObjectURL');
                        }).catch(function () { });
                      } else if (looksSubtitleText(head)) {
                        obj.text().then(function (full) {
                          reportSubtitleOnce(full, document.baseURI, '', 'ObjectURL');
                        }).catch(function () { });
                      }
                    }).catch(function () { });
                  }
                } catch (e) { }
                return outUrl;
              };
              wrappedCreate.__vdlWrapped = true;
              window.URL.createObjectURL = wrappedCreate;
            }
          } catch (e) { }

          // 3) XHR 가로채기 — text 및 arraybuffer 모두에서 #EXTM3U 및 웹 자막 직접 추출
          try {
            var origOpen = XMLHttpRequest.prototype.open;
            var origSetHeader = XMLHttpRequest.prototype.setRequestHeader;
            XMLHttpRequest.prototype.setRequestHeader = function (k, v) {
              try {
                if (!this.__vdlHdrs) this.__vdlHdrs = [];
                this.__vdlHdrs.push(String(k) + '=' + String(v).slice(0, 24));
              } catch (e) { }
              return origSetHeader.apply(this, arguments);
            };
            var segDebugLogged = 0;
            XMLHttpRequest.prototype.open = function (method, url) {
              try {
                this.__vdlUrl = absolute(String(url || ''));
                this.addEventListener('load', function () {
                  try {
                    // 조각 요청을 브라우저가 어떻게 보냈는지(추가 헤더·자격증명·응답)를 3건만 기록한다.
                    if (segDebugLogged < 3 && looksLikeSegment(this.__vdlUrl)) {
                      segDebugLogged++;
                      bridge.onDebug('브라우저조각요청 ' + this.status + ' · withCred=' + this.withCredentials +
                        ' · 추가헤더=[' + (this.__vdlHdrs || []).join(',') + '] · ' + this.__vdlUrl.slice(-60));
                    }
                  } catch (e) { }
                });
                this.addEventListener('load', function () {
                  try {
                    var finalUrl = this.responseURL || this.__vdlUrl || '';
                    if (this.responseType === '' || this.responseType === 'text') {
                      var txt = this.responseText;
                      if (txt && txt.slice(0, 128).indexOf('#EXTM3U') >= 0) {
                        reportM3u8Once(txt, usable(finalUrl) ? finalUrl : document.baseURI, 'XHR');
                        return;
                      }
                      if (txt && txt.length >= 16 && txt.length < 3145728) {
                        inspectResponseForSubtitles(txt, finalUrl, 'XHR');
                      }
                    } else if (this.responseType === 'arraybuffer' && this.response &&
                               this.response.byteLength >= 7 && this.response.byteLength < 3145728) {
                      if (hasExtM3uBytes(this.response)) {
                        var abTxt = decodeUtf8(this.response);
                        reportM3u8Once(abTxt, usable(finalUrl) ? finalUrl : document.baseURI, 'XHR-AB');
                        return;
                      }
                      if (looksSubtitleUrl(finalUrl)) {
                        var subAb = decodeUtf8(this.response);
                        if (looksSubtitleText(subAb)) {
                          reportSubtitleOnce(subAb, finalUrl, '', 'XHR-AB');
                        }
                      }
                    }
                    if (usable(finalUrl) && looksMediaUrl(finalUrl)) {
                      reportMediaUrl(finalUrl, 'media');
                    }
                  } catch (e) { }
                });
              } catch (e) { }
              return origOpen.apply(this, arguments);
            };
          } catch (e) { }

          // 4) fetch 가로채기 — 확장자에 상관없이 비-세그먼트 소형 응답에서 #EXTM3U 및 자막 포착
          try {
            if (window.fetch) {
              var origFetch = window.fetch;
              window.fetch = function (input, init) {
                var reqUrl = '';
                try {
                  reqUrl = typeof input === 'string' ? absolute(input) : (input && input.url ? input.url : '');
                } catch (e) { }
                return origFetch.apply(this, arguments).then(function (resp) {
                  try {
                    var finalUrl = (resp && resp.url) ? resp.url : reqUrl;
                    if (!looksLikeSegment(finalUrl)) {
                      var cl = parseInt(resp.headers && resp.headers.get('content-length') || '0', 10);
                      if (!cl || cl < 3145728) {
                        resp.clone().arrayBuffer().then(function (ab) {
                          if (!ab || ab.byteLength < 7 || ab.byteLength >= 3145728) return;
                          if (hasExtM3uBytes(ab)) {
                            reportM3u8Once(decodeUtf8(ab), usable(finalUrl) ? finalUrl : document.baseURI, 'fetch');
                          } else {
                            var ct = (resp.headers && resp.headers.get('content-type') || '').toLowerCase();
                            var mayBeText = looksSubtitleUrl(finalUrl) ||
                              ct.indexOf('text/') >= 0 || ct.indexOf('json') >= 0 ||
                              ct.indexOf('vtt') >= 0 || ct.indexOf('subrip') >= 0 ||
                              ct.indexOf('octet-stream') >= 0 || ct === '';
                            if (mayBeText) {
                              inspectResponseForSubtitles(decodeUtf8(ab), finalUrl, 'fetch');
                            }
                            if (usable(finalUrl) && looksMediaUrl(finalUrl)) {
                              reportMediaUrl(finalUrl, 'media');
                            }
                          }
                        }).catch(function () { });
                      }
                    }
                  } catch (e) { }
                  return resp;
                });
              };
            }
          } catch (e) { }

          // 5) 이미 초기화된 hls.js / DPlayer / Artplayer / Video.js / JWPlayer 메모리에서 복원
          function rebuildM3u8FromHlsInstance(hls, base) {
            try {
              if (!hls) return false;
              var foundAny = false;
              if (usable(hls.url)) {
                if (reportMediaUrl(hls.url, 'probe_any', base)) foundAny = true;
              }
              var levels = hls.levels;
              if (!Array.isArray(levels) || levels.length === 0) return foundAny;
              var bestDetails = null;
              var bestBw = -1;
              for (var i = 0; i < levels.length; i++) {
                var lv = levels[i];
                if (lv && lv.details && Array.isArray(lv.details.fragments) && lv.details.fragments.length > 0) {
                  var bw = lv.bitrate || i;
                  if (bw >= bestBw) { bestBw = bw; bestDetails = lv.details; }
                }
                if (lv && Array.isArray(lv.url) && usable(lv.url[0])) {
                  if (reportMediaUrl(lv.url[0], 'probe_any', base)) foundAny = true;
                } else if (lv && typeof lv.url === 'string' && usable(lv.url)) {
                  if (reportMediaUrl(lv.url, 'probe_any', base)) foundAny = true;
                }
              }
              if (!bestDetails) return foundAny;
              var frags = bestDetails.fragments;
              var lines = ['#EXTM3U', '#EXT-X-VERSION:3'];
              var targetDur = Math.ceil(bestDetails.targetduration || 10);
              lines.push('#EXT-X-TARGETDURATION:' + targetDur);
              lines.push('#EXT-X-MEDIA-SEQUENCE:' + (frags[0].sn || 0));
              var lastKeyLine = '';
              var initAdded = false;
              for (var f = 0; f < frags.length; f++) {
                var fg = frags[f];
                if (!fg || !fg.url) continue;
                if (!initAdded && fg.initSegment && fg.initSegment.url) {
                  lines.push('#EXT-X-MAP:URI="' + fg.initSegment.url + '"');
                  initAdded = true;
                }
                if (fg.decryptdata && fg.decryptdata.method && fg.decryptdata.uri) {
                  var kl = '#EXT-X-KEY:METHOD=' + fg.decryptdata.method + ',URI="' + fg.decryptdata.uri + '"';
                  if (fg.decryptdata.iv) {
                    var ivArr = fg.decryptdata.iv;
                    var hex = '0x';
                    for (var b = 0; b < ivArr.length; b++) {
                      var hv = (ivArr[b] & 0xFF).toString(16);
                      hex += hv.length < 2 ? '0' + hv : hv;
                    }
                    kl += ',IV=' + hex;
                  }
                  if (kl !== lastKeyLine) { lines.push(kl); lastKeyLine = kl; }
                }
                if (fg.cc > 0 && f > 0 && fg.cc !== frags[f - 1].cc) {
                  lines.push('#EXT-X-DISCONTINUITY');
                }
                lines.push('#EXTINF:' + (fg.duration || 5).toFixed(3) + ',');
                lines.push(fg.url);
              }
              if (!bestDetails.live) lines.push('#EXT-X-ENDLIST');
              reportM3u8Once(lines.join('\n'), base || document.baseURI, 'hls.js-mem');
              return true;
            } catch (e) { return false; }
          }

          function hasKnownPlayer(win) {
            try {
              if (typeof win.jwplayer === 'function') return true;
              if (win.Artplayer && Array.isArray(win.Artplayer.instances) && win.Artplayer.instances.length > 0) return true;
              if (typeof win.videojs === 'function') return true;
              if (win.Hls || win.DPlayer || win.Plyr || win.Clappr) return true;
            } catch (e) { }
            return false;
          }

          function inspectPlayerObjects(win, doc) {
            var foundAny = false;
            try {
              var base = (doc && doc.baseURI) || document.baseURI || '';
              var candidates = [];
              var keys = Object.getOwnPropertyNames(win);
              for (var i = 0; i < keys.length && candidates.length < 12; i++) {
                var k = keys[i];
                if (k === 'webkitStorageInfo' || k === 'Infinity' || k === 'NaN') continue;
                try {
                  var val = win[k];
                  if (!val || typeof val !== 'object') continue;
                  if (Array.isArray(val.levels) && typeof val.loadSource === 'function') {
                    candidates.push(val);
                  } else if (val.hls && Array.isArray(val.hls.levels)) {
                    candidates.push(val.hls);
                  } else if (val.plugins && val.plugins.hls && Array.isArray(val.plugins.hls.levels)) {
                    candidates.push(val.plugins.hls);
                  } else if (val.options && val.options.video && usable(val.options.video.url)) {
                    if (reportMediaUrl(val.options.video.url, 'probe_any', base)) foundAny = true;
                  }
                } catch (e) { }
              }
              var vids = doc.querySelectorAll('video');
              for (var v = 0; v < vids.length; v++) {
                var ve = vids[v];
                var vkeys = Object.getOwnPropertyNames(ve);
                for (var vk = 0; vk < vkeys.length; vk++) {
                  try {
                    var prop = ve[vkeys[vk]];
                    if (prop && typeof prop === 'object') {
                      if (Array.isArray(prop.levels) && typeof prop.loadSource === 'function') {
                        candidates.push(prop);
                      } else if (prop.hls && Array.isArray(prop.hls.levels)) {
                        candidates.push(prop.hls);
                      }
                    }
                  } catch (e) { }
                }
              }
              if (win.Artplayer && Array.isArray(win.Artplayer.instances)) {
                for (var a = 0; a < win.Artplayer.instances.length; a++) {
                  var art = win.Artplayer.instances[a];
                  if (art && usable(art.url)) {
                    if (reportMediaUrl(art.url, 'probe_any', base)) foundAny = true;
                  }
                  if (art && art.hls) candidates.push(art.hls);
                }
              }
              if (typeof win.videojs === 'function' && win.videojs.getAllPlayers) {
                try {
                  var vjsPlayers = win.videojs.getAllPlayers() || [];
                  for (var vp = 0; vp < vjsPlayers.length; vp++) {
                    var p = vjsPlayers[vp];
                    if (p && p.currentSrc && usable(p.currentSrc())) {
                      if (reportMediaUrl(p.currentSrc(), 'probe_any', base)) foundAny = true;
                    }
                    if (p && p.src && typeof p.src() === 'string' && usable(p.src())) {
                      if (reportMediaUrl(p.src(), 'probe_any', base)) foundAny = true;
                    }
                  }
                } catch (e) { }
              }
              if (typeof win.jwplayer === 'function') {
                try {
                  var jw = win.jwplayer();
                  if (!jw || (!jw.getPlaylistItem && !jw.getConfig)) {
                    try { jw = win.jwplayer(0); } catch (e2) { }
                  }
                  var jwItems = [];
                  if (jw && jw.getPlaylistItem) {
                    var curItem = jw.getPlaylistItem();
                    if (curItem) jwItems.push(curItem);
                  }
                  if (jw && jw.getPlaylist) {
                    var pl = jw.getPlaylist();
                    if (Array.isArray(pl)) {
                      for (var jp = 0; jp < pl.length && jp < 5; jp++) jwItems.push(pl[jp]);
                    }
                  }
                  if (jw && jw.getConfig) {
                    var cfg = jw.getConfig();
                    if (cfg && usable(cfg.file)) {
                      if (reportMediaUrl(cfg.file, 'probe_any', base)) foundAny = true;
                    }
                  }
                  for (var ji = 0; ji < jwItems.length; ji++) {
                    var item = jwItems[ji];
                    if (!item) continue;
                    if (usable(item.file)) {
                      if (reportMediaUrl(item.file, 'probe_any', base)) foundAny = true;
                    }
                    if (Array.isArray(item.sources)) {
                      for (var js = 0; js < item.sources.length; js++) {
                        var sfile = item.sources[js] && item.sources[js].file;
                        if (usable(sfile)) {
                          if (reportMediaUrl(sfile, 'probe_any', base)) foundAny = true;
                        }
                      }
                    }
                    if (Array.isArray(item.tracks)) {
                      for (var jt = 0; jt < item.tracks.length; jt++) {
                        var trk = item.tracks[jt];
                        var trkFile = trk && trk.file;
                        var trkKind = (trk && trk.kind || '').toLowerCase();
                        if (usable(trkFile) && (trkKind === '' || trkKind === 'captions' || trkKind === 'subtitles')) {
                          reportSubtitleUrlOnce(absolute(trkFile, base), trk.label || '', 'jwplayer', base);
                        }
                      }
                    }
                  }
                } catch (e) { }
              }
              for (var c = 0; c < candidates.length; c++) {
                if (rebuildM3u8FromHlsInstance(candidates[c], base)) foundAny = true;
              }
            } catch (e) { }
            return foundAny;
          }

          function srcsOf(v, base) {
            var out = [];
            if (usable(v.currentSrc)) out.push(absolute(v.currentSrc, base));
            var attrs = ['src', 'data-src', 'data-video', 'data-mp4', 'data-hls', 'data-url'];
            for (var a = 0; a < attrs.length; a++) {
              var val = v.getAttribute(attrs[a]);
              if (usable(val)) out.push(absolute(val, base));
            }
            var sources = v.querySelectorAll('source');
            for (var i = 0; i < sources.length; i++) {
              var s = sources[i].getAttribute('src') || sources[i].getAttribute('data-src');
              if (usable(s)) out.push(absolute(s, base));
            }
            return out;
          }

          function thumbnailLike(src) {
            if (!src) return false;
            var s = src.toLowerCase();
            if (s.indexOf('video_thumb') >= 0) return true;
            if (s.indexOf('vid_thumb') >= 0) return true;
            if (s.indexOf('poster') >= 0) return true;
            return s.indexOf('thumb') >= 0 && s.indexOf('video') >= 0;
          }

          function nearestLink(el) {
            var node = el;
            for (var depth = 0; node && depth < 8; depth++) {
              if (node.tagName === 'A') {
                var own = node.getAttribute('href');
                if (own && own.indexOf('#') !== 0) return absolute(own);
              }
              if (node.querySelectorAll) {
                var links = node.querySelectorAll('a[href*="/status/"], a[href*="/p/"], a[href*="/watch"]');
                if (links.length === 1) {
                  var h = links[0].getAttribute('href');
                  if (h && h.indexOf('#') !== 0) return absolute(h);
                }
              }
              node = node.parentElement;
            }
            return '';
          }

          function visibleRatio(el) {
            var r = el.getBoundingClientRect();
            if (r.width <= 0 || r.height <= 0) return 0;
            var de = document.documentElement;
            var vh = window.innerHeight || (de ? de.clientHeight : 0);
            var vw = window.innerWidth || (de ? de.clientWidth : 0);
            if (vh <= 0 || vw <= 0) return 0;
            var top = r.top > 0 ? r.top : 0;
            var left = r.left > 0 ? r.left : 0;
            var bottom = r.bottom < vh ? r.bottom : vh;
            var right = r.right < vw ? r.right : vw;
            if (bottom <= top || right <= left) return 0;
            return ((bottom - top) * (right - left)) / (r.width * r.height);
          }

          var lastKey = '';
          var seq = 0;
          var playerFound = false;
          var playerInspectTries = 0;
          var scriptScannedSubFrame = false;
          var perfProbed = false;

          function collectDocs() {
            var docs = [{ doc: document, win: window, frameEl: null }];
            var frames = document.querySelectorAll('iframe');
            for (var f = 0; f < frames.length; f++) {
              try {
                if (frames[f].contentDocument && frames[f].contentWindow) {
                  docs.push({ doc: frames[f].contentDocument, win: frames[f].contentWindow, frameEl: frames[f] });
                }
              } catch (e) { }
            }
            return docs;
          }

          function fmtVttTime(sec) {
            if (!isFinite(sec) || sec < 0) sec = 0;
            var totalMs = Math.round(sec * 1000);
            var h = Math.floor(totalMs / 3600000);
            var m = Math.floor((totalMs % 3600000) / 60000);
            var s = Math.floor((totalMs % 60000) / 1000);
            var ms = totalMs % 1000;
            function p2(n) { return n < 10 ? '0' + n : '' + n; }
            function p3(n) { return n < 10 ? '00' + n : (n < 100 ? '0' + n : '' + n); }
            return p2(h) + ':' + p2(m) + ':' + p2(s) + '.' + p3(ms);
          }

          // <video> 안의 <track src> 및 메모리에 올라온 video.textTracks.cues를 포착한다.
          function scanSubtitlesInDocs(docs) {
            for (var d = 0; d < docs.length; d++) {
              try {
                var curDoc = docs[d].doc;
                var base = curDoc.baseURI || document.baseURI;
                var trackEls = curDoc.querySelectorAll('track');
                for (var ti = 0; ti < trackEls.length; ti++) {
                  var tr = trackEls[ti];
                  var kind = (tr.getAttribute('kind') || '').toLowerCase();
                  if (kind && kind !== 'subtitles' && kind !== 'captions') continue;
                  var tsrc = tr.getAttribute('src') || tr.src || '';
                  var tlang = tr.getAttribute('srclang') || tr.getAttribute('label') || '';
                  if (usable(tsrc)) {
                    reportSubtitleUrlOnce(absolute(tsrc, base), tlang, 'track', base);
                  }
                }
                var vids = curDoc.querySelectorAll('video');
                for (var vi = 0; vi < vids.length; vi++) {
                  var tt = vids[vi].textTracks;
                  if (!tt) continue;
                  for (var k = 0; k < tt.length; k++) {
                    var track = tt[k];
                    if (!track) continue;
                    var tk = (track.kind || '').toLowerCase();
                    if (tk && tk !== 'subtitles' && tk !== 'captions') continue;
                    var cues = track.cues;
                    if (!cues || cues.length < 2) continue;
                    var out = ['WEBVTT', ''];
                    for (var ci = 0; ci < cues.length; ci++) {
                      var c = cues[ci];
                      if (!c) continue;
                      var txt = (typeof c.text === 'string' && c.text) ? c.text : '';
                      if (!txt && c.getCueAsHTML) {
                        try { txt = (c.getCueAsHTML().textContent || '').trim(); } catch (e) { }
                      }
                      if (!txt) continue;
                      out.push(fmtVttTime(c.startTime) + ' --> ' + fmtVttTime(c.endTime));
                      out.push(txt);
                      out.push('');
                    }
                    if (out.length > 4) {
                      reportSubtitleOnce(out.join('\n'), base, track.language || track.label || '', 'textTracks');
                    }
                  }
                }
              } catch (e) { }
            }
          }

          // 페이지 시작부터 기록된 초기 XHR/fetch 요청 중 세그먼트가 아닌 후보를 프로브한다.
          function probeInitialNetworkEntries(docs) {
            for (var d = 0; d < docs.length; d++) {
              var w = docs[d].win;
              var base = (docs[d].doc && docs[d].doc.baseURI) || document.baseURI || '';
              if (!w.performance || !w.performance.getEntriesByType) continue;
              var entries = w.performance.getEntriesByType('resource') || [];
              var sent = 0;
              for (var e = 0; e < entries.length && sent < 30; e++) {
                var name = entries[e].name || '';
                if (!usable(name)) continue;
                if (looksSubtitleUrl(name)) {
                  reportSubtitleUrlOnce(name, '', 'perf', base);
                  continue;
                }
                if (looksLikeSegment(name)) continue;
                var initType = (entries[e].initiatorType || '').toLowerCase();
                if (looksMediaUrl(name)) {
                  reportMediaUrl(name, 'media', base);
                  sent++;
                } else if (initType === 'xmlhttprequest' || initType === 'fetch' ||
                           initType === 'video' || initType === 'audio') {
                  reportMediaUrl(name, 'probe_any', base);
                  sent++;
                }
              }
            }
          }

          function scanInlineScripts(doc) {
            var found = 0;
            try {
              var base = (doc && doc.baseURI) || document.baseURI || '';
              var scripts = doc.querySelectorAll('script');
              var re = /https?:\/\/[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?/gi;
              var subFound = 0;
              for (var si = 0; si < scripts.length && found < 20; si++) {
                var st = scripts[si].textContent || '';
                if (!st) continue;
                var norm = st.split('\\/').join('/');
                if (st.indexOf('m3u8') >= 0 || st.indexOf('mp4') >= 0) {
                  var matches = norm.match(re) || [];
                  for (var x = 0; x < matches.length && found < 20; x++) {
                    if (reportMediaUrl(matches[x], 'media', base)) found++;
                  }
                }
                if (subFound < 10 && (st.indexOf('.vtt') >= 0 || st.indexOf('.srt') >= 0 ||
                    st.indexOf('.ass') >= 0 || st.indexOf('.smi') >= 0)) {
                  var subMatches = norm.match(subJsonUrlRe) || [];
                  for (var sx = 0; sx < subMatches.length && subFound < 10; sx++) {
                    reportSubtitleUrlOnce(subMatches[sx], '', 'script', base);
                    subFound++;
                  }
                }
              }
            } catch (e) { }
            return found > 0;
          }

          function scan(forceChanged) {
            try {
              if (!document || !document.documentElement) return;
              var all = [];
              var items = [];
              var visibleCount = 0;
              var hasBlobVideo = false;
              var docs = collectDocs();

              scanSubtitlesInDocs(docs);

              for (var d = 0; d < docs.length; d++) {
                var curDoc = docs[d].doc;
                var frameEl = docs[d].frameEl;
                var base = curDoc.baseURI || document.baseURI;
                var videos = curDoc.querySelectorAll('video');

                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  if (!v.__vdlId) { seq++; v.__vdlId = 'v' + seq; }
                  if ((v.currentSrc || '').indexOf('blob:') === 0) hasBlobVideo = true;

                  var srcs = srcsOf(v, base);
                  for (var j = 0; j < srcs.length; j++) all.push(srcs[j]);

                  if (isTopFrame) {
                    var ratio = frameEl ? visibleRatio(frameEl) : visibleRatio(v);
                    if (ratio >= ${VISIBLE_RATIO}) {
                      visibleCount++;
                      items.push({
                        id: v.__vdlId,
                        r: ratio,
                        s: srcs,
                        p: usable(v.poster) ? absolute(v.poster, base) : '',
                        l: frameEl ? nearestLink(frameEl) : nearestLink(v)
                      });
                    }
                  }
                }

                var extra = curDoc.querySelectorAll(
                  'source[type*="video"], source[type*="mpegurl"], a[href*=".mp4"], a[href*=".m3u8"]'
                );
                for (var k = 0; k < extra.length; k++) {
                  var u = extra[k].getAttribute('src') || extra[k].getAttribute('href');
                  if (usable(u)) all.push(absolute(u, base));
                }
              }

              // blob: 영상이거나 autostart:false 외부 플레이어(JWPlayer/Video.js 등)에서
              // 재생 전에도 플레이어 객체·인라인 스크립트·초기 네트워크 기록을 탐색한다.
              if (all.length === 0) {
                var shouldInspectPlayer = forceChanged ||
                  (!playerFound && playerInspectTries < 15 &&
                    (hasBlobVideo || !isTopFrame || hasKnownPlayer(window)));
                if (shouldInspectPlayer) {
                  playerInspectTries++;
                  for (var pd = 0; pd < docs.length; pd++) {
                    if (inspectPlayerObjects(docs[pd].win, docs[pd].doc)) playerFound = true;
                  }
                }
                if (!isTopFrame && document.readyState !== 'loading' && (!scriptScannedSubFrame || forceChanged)) {
                  scriptScannedSubFrame = true;
                  if (scanInlineScripts(document)) playerFound = true;
                }
                if ((hasBlobVideo || !isTopFrame) && (!perfProbed || forceChanged)) {
                  if (hasBlobVideo || document.readyState === 'complete') perfProbed = true;
                  probeInitialNetworkEntries(docs);
                }
              }

              // 크로스-오리진 하위 프레임은 발견한 주소만 프레임 Referer와 함께 보고하고,
              // 최상위 페이지의 onScreenCount를 덮어쓰지 않도록 bridge.onScan은 호출하지 않는다.
              if (!isTopFrame) {
                for (var sa = 0; sa < all.length; sa++) {
                  reportMediaUrl(all[sa], 'media', document.baseURI);
                }
                return;
              }

              var images = document.querySelectorAll('img');
              for (var t = 0; t < images.length; t++) {
                var im = images[t];
                if (im.naturalWidth < 150 || im.naturalHeight < 150) continue;

                var isrc = im.currentSrc || im.getAttribute('src');
                if (!thumbnailLike(isrc)) continue;

                if (!im.__vdlId) { seq++; im.__vdlId = 'i' + seq; }
                var iratio = visibleRatio(im);
                if (iratio >= ${VISIBLE_RATIO}) {
                  visibleCount++;
                  items.push({
                    id: im.__vdlId,
                    r: iratio,
                    s: [],
                    p: absolute(isrc),
                    l: nearestLink(im)
                  });
                }
              }

              // 본문에 <video>가 없고 외부 iframe 플레이어(예: video9494.com)가 화면에 크게 보이면
              // 해당 iframe을 화면 내 플레이어로 집계해 DetectionStore가 즉시 1탭 다운로드로 연결하게 한다.
              if (visibleCount === 0) {
                var iframes = document.querySelectorAll('iframe');
                for (var fi = 0; fi < iframes.length; fi++) {
                  var ifr = iframes[fi];
                  var fsrc = ifr.getAttribute('src') || '';
                  if (!fsrc || (fsrc.indexOf('http://') !== 0 && fsrc.indexOf('https://') !== 0 && fsrc.indexOf('//') !== 0)) continue;
                  var absFsrc = absolute(fsrc);
                  if (isAdOrCaptchaHost(absFsrc)) continue;
                  var fr = ifr.getBoundingClientRect();
                  if (fr.width < 200 || fr.height < 120) continue;
                  var fratio = visibleRatio(ifr);
                  if (fratio >= ${VISIBLE_RATIO}) {
                    visibleCount++;
                    items.push({
                      id: 'f:' + absFsrc.slice(0, 140),
                      r: fratio,
                      s: [],
                      p: '',
                      l: nearestLink(ifr)
                    });
                  }
                }
              }

              items.sort(function (a, b) { return b.r - a.r; });

              var payload = [];
              var key = '';
              for (var n = 0; n < items.length; n++) {
                payload.push({ s: items[n].s, p: items[n].p, l: items[n].l });
                key += items[n].id + '|';
              }

              var metas = document.querySelectorAll(
                'meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"]'
              );
              for (var m = 0; m < metas.length; m++) {
                var mu = metas[m].getAttribute('content');
                if (usable(mu)) all.push(absolute(mu));
              }

              var changed = !!forceChanged || (key !== lastKey);
              lastKey = key;

              bridge.onScan(JSON.stringify({
                all: all,
                items: payload,
                visibleCount: visibleCount,
                changed: changed
              }));
            } catch (e) { }
          }

          // '새로 스캔' 시 보고 중복 캐시까지 풀고 초기 네트워크·플레이어·스크립트를 전수 재탐색한다.
          window.__vdlForceRescan = function () {
            lastKey = '';
            reportedHashes = {};
            reportedSubHashes = {};
            reportedSubUrls = {};
            reportedMediaUrls = {};
            playerFound = false;
            playerInspectTries = 0;
            scriptScannedSubFrame = false;
            perfProbed = false;
            // 이미 잡았던 인라인 플레이리스트·자막은 페이지가 다시 만들지 않으므로 그대로 다시 올린다.
            try {
              for (var cp = 0; cp < capturedPlaylists.length; cp++) {
                var c = capturedPlaylists[cp];
                if (bridge.onInlineM3u8FromFrame) {
                  bridge.onInlineM3u8FromFrame(c.txt, c.base, c.src + '+재스캔', c.frameUrl || '');
                } else {
                  bridge.onInlineM3u8(c.txt, c.base, c.src + '+재스캔');
                }
              }
              for (var cs = 0; cs < capturedSubtitles.length; cs++) {
                var sc = capturedSubtitles[cs];
                bridge.onInlineSubtitle(sc.txt, sc.url, sc.lang, sc.src + '+재스캔');
              }
            } catch (e) { }
            try {
              var docs = collectDocs();
              scanSubtitlesInDocs(docs);
              for (var d = 0; d < docs.length; d++) {
                inspectPlayerObjects(docs[d].win, docs[d].doc);
              }
              probeInitialNetworkEntries(docs);
              scanInlineScripts(document);
              if (isTopFrame) {
                var childFrames = document.querySelectorAll('iframe');
                for (var cf = 0; cf < childFrames.length; cf++) {
                  try {
                    if (childFrames[cf].contentWindow) {
                      childFrames[cf].contentWindow.postMessage('__vdl_rescan__', '*');
                    }
                  } catch (e) { }
                }
              }
            } catch (err) { }
            scan(true);
          };

          window.addEventListener('message', function (ev) {
            try {
              if (ev && ev.data === '__vdl_rescan__' && window.__vdlForceRescan) {
                window.__vdlForceRescan();
              }
            } catch (e) { }
          });

          var pending = false;
          function schedule() {
            if (pending) return;
            pending = true;
            setTimeout(function () { pending = false; scan(false); }, 300);
          }

          scan(false);
          document.addEventListener('DOMContentLoaded', schedule, true);
          window.addEventListener('load', schedule, true);
          window.addEventListener('scroll', schedule, true);
          window.addEventListener('resize', schedule, true);
          document.addEventListener('play', schedule, true);
          document.addEventListener('loadedmetadata', schedule, true);
          setInterval(function () { scan(false); }, 2000);
        })();
        """.trimIndent()

        /** 목록을 초기화한 직후 강제 재탐색을 실행한다. */
        val FORCE_RESCAN_JS = """
        (function () {
          if (window.__vdlForceRescan) {
            window.__vdlForceRescan();
          }
        })();
        """.trimIndent()

        /**
         * 현재 페이지의 DOM·iframe·DRM·초기 XHR 요청·세그먼트 요약을 진단용 JSON으로 뽑아낸다.
         * 반복되는 세그먼트 요청에 가려 초기 매니페스트 요청이 안 보이던 문제를 막기 위해
         * 초기 비-세그먼트 요청과 세그먼트 요약을 분리해 수집한다.
         */
        val DIAGNOSE_PAGE_JS = """
        (function () {
          try {
            var segRe = /(?:[_\/-]\d{3,6}\.(?:ts|m4s|jpg|jpeg|png|gif|aac|mp4)|\.(?:ts|m4s|key))(?:[?#]|$)/i;
            var vids = [];
            var tracks = [];
            var vNodes = document.querySelectorAll('video');
            for (var i = 0; i < vNodes.length && i < 10; i++) {
              var v = vNodes[i];
              vids.push({
                src: (v.currentSrc || v.getAttribute('src') || '').slice(0, 180),
                size: (v.videoWidth || 0) + 'x' + (v.videoHeight || 0),
                dur: isFinite(v.duration) ? Math.round(v.duration) : -1,
                drm: !!v.mediaKeys,
                err: v.error ? v.error.code : 0
              });
              if (v.textTracks) {
                for (var ti = 0; ti < v.textTracks.length && tracks.length < 10; ti++) {
                  var tt = v.textTracks[ti];
                  tracks.push('textTrack[' + (tt.kind || '?') + '/' + (tt.language || tt.label || '?') + '/' +
                    (tt.mode || '?') + '] cues=' + (tt.cues ? tt.cues.length : 0));
                }
              }
            }
            var tNodes = document.querySelectorAll('track');
            for (var tn = 0; tn < tNodes.length && tracks.length < 12; tn++) {
              var tsrc = tNodes[tn].getAttribute('src') || '';
              if (tsrc) tracks.push('<track src=' + tsrc.slice(0, 140) + '>');
            }
            var frames = [];
            var fNodes = document.querySelectorAll('iframe');
            for (var f = 0; f < fNodes.length && f < 10; f++) {
              var fsrc = fNodes[f].getAttribute('src') || '';
              if (fsrc) frames.push(fsrc.slice(0, 160));
            }
            var res = [];
            var segCount = 0;
            var lastSegSample = '';
            if (window.performance && window.performance.getEntriesByType) {
              var entries = window.performance.getEntriesByType('resource') || [];
              for (var e = 0; e < entries.length; e++) {
                var n = entries[e].name || '';
                var t = (entries[e].initiatorType || '').toLowerCase();
                if (segRe.test(n)) {
                  segCount++;
                  lastSegSample = t + ': ' + n.slice(0, 150);
                  continue;
                }
                var nl = n.toLowerCase();
                if (res.length < 14 &&
                    (t === 'video' || t === 'audio' || t === 'xmlhttprequest' || t === 'fetch' ||
                     nl.indexOf('m3u8') >= 0 || nl.indexOf('mp4') >= 0 || nl.indexOf('hls') >= 0 ||
                     nl.indexOf('play') >= 0 || nl.indexOf('stream') >= 0 ||
                     nl.indexOf('.vtt') >= 0 || nl.indexOf('.srt') >= 0 || nl.indexOf('.ass') >= 0 ||
                     nl.indexOf('.smi') >= 0 || nl.indexOf('sub') >= 0)) {
                  res.push(t + ': ' + n.slice(0, 150));
                }
              }
            }
            if (segCount > 0) {
              res.push('세그먼트요약(' + segCount + '건): ' + lastSegSample);
            }
            var players = [];
            if (window.Hls) players.push('Hls.js');
            if (window.DPlayer) players.push('DPlayer');
            if (window.Artplayer) players.push('Artplayer');
            if (window.videojs) players.push('Video.js');
            if (window.jwplayer) players.push('JWPlayer');
            return JSON.stringify({
              readyState: document.readyState || '',
              players: players.join(',') || '기본/번들',
              videos: vids,
              tracks: tracks,
              iframes: frames,
              resources: res
            });
          } catch (err) {
            return JSON.stringify({ error: String(err) });
          }
        })();
        """.trimIndent()
    }
}
