package com.aiutil.videodownloader.browser

import android.util.Log
import android.webkit.JavascriptInterface
import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.data.DetectionStore
import com.aiutil.videodownloader.download.InlinePlaylistRegistry
import kotlinx.coroutines.CoroutineScope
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
        try {
            if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
            val info = pageInfo()
            val hdrs = headers()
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

    /**
     * JS가 직접 포착한 `#EXTM3U` 본문을 등록한다.
     * `Blob(["#EXTM3U..."])`, `arraybuffer` XHR, `.jpg` 위장 매니페스트, `hls.js` 메모리 복원본 모두 여기로 모인다.
     */
    @JavascriptInterface
    fun onInlineM3u8(m3u8Text: String, baseUrl: String, sourceHint: String) {
        try {
            val info = pageInfo()
            val registeredUrl = InlinePlaylistRegistry.register(
                rawText = m3u8Text,
                rawBaseUrl = baseUrl,
                pageUrl = info.url,
            ) ?: return

            val hdrs = headers()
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

          try {
            if ('scrollRestoration' in history) history.scrollRestoration = 'auto';
          } catch (e) { }

          function absolute(u, base) {
            try { return new URL(u, base || document.baseURI).href; } catch (e) { return u; }
          }

          function usable(u) {
            return !!u && u.indexOf('blob:') !== 0 && u.indexOf('data:') !== 0;
          }

          // 연속 번호가 붙은 개별 세그먼트(_0001.jpg, seg12.ts 등)인지 판별한다.
          var segRe = /(?:[_\/-]\d{3,6}\.(?:ts|m4s|jpg|jpeg|png|gif|aac|mp4)|\.(?:ts|m4s|vtt|key))(?:[?#]|$)/i;
          function looksLikeSegment(u) {
            return !!u && segRe.test(u);
          }

          function looksMediaUrl(u) {
            if (!usable(u) || looksLikeSegment(u)) return false;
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
          var capturedPlaylists = [];
          function reportM3u8Once(txt, base, src, attempt) {
            if (!txt || txt.indexOf('#EXTM3U') < 0) return;
            var finalBase = base || document.baseURI;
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
            capturedPlaylists.push({ txt: txt, base: finalBase, src: inferred ? (src + '+기준추정') : src });
            if (capturedPlaylists.length > 6) capturedPlaylists.shift();
            bridge.onInlineM3u8(txt, finalBase, inferred ? (src + '+기준추정') : src);
          }

          // 1) new Blob(["#EXTM3U..."]) 가로채기 — 암호화된 매니페스트를 JS가 복호화해 넘기는 순간 포착
          try {
            var OrigBlob = window.Blob;
            if (OrigBlob && !OrigBlob.__vdlWrapped) {
              var WrappedBlob = function (parts, options) {
                var instance = (typeof Reflect !== 'undefined' && Reflect.construct)
                  ? Reflect.construct(OrigBlob, arguments, new.target || WrappedBlob)
                  : (options !== undefined ? new OrigBlob(parts, options) : new OrigBlob(parts));
                try {
                  if (parts && parts.length > 0 && instance.size >= 7 && instance.size < 1572864) {
                    var p0 = parts[0];
                    if (typeof p0 === 'string') {
                      if (p0.slice(0, 128).indexOf('#EXTM3U') >= 0) {
                        var joined = '';
                        for (var pi = 0; pi < parts.length; pi++) joined += String(parts[pi]);
                        reportM3u8Once(joined, document.baseURI, 'Blob');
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

          // 2) URL.createObjectURL 감시 (Blob 플레이리스트 보조 포착)
          try {
            if (window.URL && window.URL.createObjectURL && !window.URL.createObjectURL.__vdlWrapped) {
              var origCreateObjUrl = window.URL.createObjectURL;
              var wrappedCreate = function (obj) {
                var outUrl = origCreateObjUrl.apply(this, arguments);
                try {
                  if (obj && typeof obj.size === 'number' && obj.size >= 7 && obj.size < 1572864 && obj.text) {
                    obj.slice(0, 64).text().then(function (head) {
                      if (head && head.indexOf('#EXTM3U') >= 0) {
                        obj.text().then(function (full) {
                          reportM3u8Once(full, document.baseURI, 'ObjectURL');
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

          // 3) XHR 가로채기 — text 및 arraybuffer 모두에서 #EXTM3U 직접 추출(.jpg 위장·POST 포함)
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
                    if (this.__vdlUrl.indexOf('/__k') >= 0 && keyDebugLogged < 8) {
                      keyDebugLogged++;
                      var rb = this.response;
                      var info = '';
                      if (rb && rb.byteLength !== undefined) info = rb.byteLength + 'B hex=' + hex48(rb);
                      else info = String(this.responseText || '').slice(0, 120);
                      bridge.onDebug('키요청(XHR) ' + this.status + ' ' + this.__vdlUrl.slice(-70) + ' · type=' + this.responseType + ' · ' + info);
                    }
                  } catch (e) { }
                });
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
                    } else if (this.responseType === 'arraybuffer' && this.response &&
                               this.response.byteLength >= 7 && this.response.byteLength < 1572864) {
                      if (hasExtM3uBytes(this.response)) {
                        var abTxt = decodeUtf8(this.response);
                        reportM3u8Once(abTxt, usable(finalUrl) ? finalUrl : document.baseURI, 'XHR-AB');
                        return;
                      }
                    }
                    if (usable(finalUrl) && looksMediaUrl(finalUrl)) {
                      bridge.onHookedUrl(finalUrl, 'media');
                    }
                  } catch (e) { }
                });
              } catch (e) { }
              return origOpen.apply(this, arguments);
            };
          } catch (e) { }

          // 4) fetch 가로채기 — 확장자에 상관없이 비-세그먼트 소형 응답에서 #EXTM3U 포착
          var keyDebugLogged = 0;
          function hex48(buf) {
            var u8 = new Uint8Array(buf, 0, Math.min(48, buf.byteLength));
            var hx = '';
            for (var q = 0; q < u8.length; q++) hx += (u8[q] < 16 ? '0' : '') + u8[q].toString(16);
            return hx;
          }
          // 페이지가 직접 암호 키를 만들어 쓰는지 확인하기 위해 WebCrypto 키 가져오기를 기록한다.
          try {
            if (window.crypto && crypto.subtle && crypto.subtle.importKey && !crypto.subtle.importKey.__vdlWrapped) {
              var origImport = crypto.subtle.importKey.bind(crypto.subtle);
              var wrappedImport = function (format, keyData, algo) {
                try {
                  if (keyDebugLogged < 8 && format === 'raw' && keyData) {
                    keyDebugLogged++;
                    var kb = keyData.buffer ? keyData.buffer.slice(keyData.byteOffset, keyData.byteOffset + keyData.byteLength) : keyData;
                    bridge.onDebug('WebCrypto 키가져오기 ' + JSON.stringify(algo && (algo.name || algo)) + ' · ' + kb.byteLength + 'B hex=' + hex48(kb));
                  }
                } catch (e) { }
                return origImport.apply(null, arguments);
              };
              wrappedImport.__vdlWrapped = true;
              crypto.subtle.importKey = wrappedImport;
            }
          } catch (e) { }
          try {
            if (window.fetch) {
              var origFetch = window.fetch;
              window.fetch = function (input, init) {
                var reqUrl = '';
                try {
                  reqUrl = typeof input === 'string' ? absolute(input) : (input && input.url ? input.url : '');
                } catch (e) { }
                var reqBodyHead = '';
                try {
                  var b0 = init && init.body;
                  if (typeof b0 === 'string') reqBodyHead = b0.slice(0, 120);
                  else if (b0) reqBodyHead = '[' + Object.prototype.toString.call(b0) + ']';
                } catch (e) { }
                var reqMethod = (init && init.method) || 'GET';
                return origFetch.apply(this, arguments).then(function (resp) {
                  try {
                    if (reqUrl.indexOf('/__k') >= 0 && keyDebugLogged < 8) {
                      keyDebugLogged++;
                      resp.clone().arrayBuffer().then(function (kab) {
                        var u8 = new Uint8Array(kab, 0, Math.min(48, kab.byteLength));
                        var hx = '';
                        for (var q = 0; q < u8.length; q++) hx += (u8[q] < 16 ? '0' : '') + u8[q].toString(16);
                        var asText = '';
                        try { asText = decodeUtf8(new Uint8Array(kab, 0, Math.min(120, kab.byteLength))); } catch (e2) { }
                        bridge.onDebug('키요청(fetch) ' + reqMethod + ' ' + reqUrl.slice(-70) + ' · 요청본문=' + reqBodyHead +
                          ' · 응답' + resp.status + ' ' + kab.byteLength + 'B hex=' + hx + ' 텍스트=' + asText.replace(/[^\x20-\x7e]/g, '.'));
                      }).catch(function () { });
                    }
                  } catch (e) { }
                  try {
                    var finalUrl = (resp && resp.url) ? resp.url : reqUrl;
                    if (!looksLikeSegment(finalUrl)) {
                      var cl = parseInt(resp.headers && resp.headers.get('content-length') || '0', 10);
                      if (!cl || cl < 1572864) {
                        resp.clone().arrayBuffer().then(function (ab) {
                          if (ab && ab.byteLength >= 7 && ab.byteLength < 1572864 && hasExtM3uBytes(ab)) {
                            reportM3u8Once(decodeUtf8(ab), usable(finalUrl) ? finalUrl : document.baseURI, 'fetch');
                          } else if (usable(finalUrl) && looksMediaUrl(finalUrl)) {
                            bridge.onHookedUrl(finalUrl, 'media');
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
          function rebuildM3u8FromHlsInstance(hls) {
            try {
              if (!hls) return false;
              if (usable(hls.url)) {
                bridge.onHookedUrl(absolute(hls.url), 'probe_any');
              }
              var levels = hls.levels;
              if (!Array.isArray(levels) || levels.length === 0) return false;
              var bestDetails = null;
              var bestBw = -1;
              for (var i = 0; i < levels.length; i++) {
                var lv = levels[i];
                if (lv && lv.details && Array.isArray(lv.details.fragments) && lv.details.fragments.length > 0) {
                  var bw = lv.bitrate || i;
                  if (bw >= bestBw) { bestBw = bw; bestDetails = lv.details; }
                }
                if (lv && Array.isArray(lv.url) && usable(lv.url[0])) {
                  bridge.onHookedUrl(absolute(lv.url[0]), 'probe_any');
                } else if (lv && typeof lv.url === 'string' && usable(lv.url)) {
                  bridge.onHookedUrl(absolute(lv.url), 'probe_any');
                }
              }
              if (!bestDetails) return false;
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
              reportM3u8Once(lines.join('\n'), document.baseURI, 'hls.js-mem');
              return true;
            } catch (e) { return false; }
          }

          function inspectPlayerObjects(win, doc) {
            try {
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
                    bridge.onHookedUrl(absolute(val.options.video.url, doc.baseURI), 'probe_any');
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
                  if (art && usable(art.url)) bridge.onHookedUrl(absolute(art.url, doc.baseURI), 'probe_any');
                  if (art && art.hls) candidates.push(art.hls);
                }
              }
              if (typeof win.jwplayer === 'function') {
                try {
                  var jw = win.jwplayer();
                  var item = jw && jw.getPlaylistItem && jw.getPlaylistItem();
                  if (item && usable(item.file)) bridge.onHookedUrl(absolute(item.file, doc.baseURI), 'probe_any');
                } catch (e) { }
              }
              for (var c = 0; c < candidates.length; c++) {
                rebuildM3u8FromHlsInstance(candidates[c]);
              }
            } catch (e) { }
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
            var vh = window.innerHeight || document.documentElement.clientHeight;
            var vw = window.innerWidth || document.documentElement.clientWidth;
            var top = r.top > 0 ? r.top : 0;
            var left = r.left > 0 ? r.left : 0;
            var bottom = r.bottom < vh ? r.bottom : vh;
            var right = r.right < vw ? r.right : vw;
            if (bottom <= top || right <= left) return 0;
            return ((bottom - top) * (right - left)) / (r.width * r.height);
          }

          var lastKey = '';
          var seq = 0;
          var inspectedBlobVideos = false;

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

          // 페이지 시작부터 기록된 초기 XHR/fetch 요청 중 세그먼트가 아닌 후보를 프로브한다.
          function probeInitialNetworkEntries(docs) {
            for (var d = 0; d < docs.length; d++) {
              var w = docs[d].win;
              if (!w.performance || !w.performance.getEntriesByType) continue;
              var entries = w.performance.getEntriesByType('resource') || [];
              var sent = 0;
              for (var e = 0; e < entries.length && sent < 25; e++) {
                var name = entries[e].name || '';
                if (!usable(name) || looksLikeSegment(name)) continue;
                var initType = (entries[e].initiatorType || '').toLowerCase();
                if (looksMediaUrl(name)) {
                  bridge.onHookedUrl(name, 'media');
                  sent++;
                } else if (initType === 'xmlhttprequest' || initType === 'fetch' ||
                           initType === 'video' || initType === 'audio') {
                  bridge.onHookedUrl(name, 'probe_any');
                  sent++;
                }
              }
            }
          }

          function scan(forceChanged) {
            var all = [];
            var items = [];
            var visibleCount = 0;
            var hasBlobVideo = false;
            var docs = collectDocs();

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

              var extra = curDoc.querySelectorAll(
                'source[type*="video"], source[type*="mpegurl"], a[href*=".mp4"], a[href*=".m3u8"]'
              );
              for (var k = 0; k < extra.length; k++) {
                var u = extra[k].getAttribute('src') || extra[k].getAttribute('href');
                if (usable(u)) all.push(absolute(u, base));
              }
            }

            // blob: 영상이 재생 중인데 일반 URL이 안 잡혔다면 플레이어 객체와 초기 XHR 기록을 자동 탐색한다.
            if (hasBlobVideo && all.length === 0 && (!inspectedBlobVideos || forceChanged)) {
              inspectedBlobVideos = true;
              for (var pd = 0; pd < docs.length; pd++) {
                inspectPlayerObjects(docs[pd].win, docs[pd].doc);
              }
              probeInitialNetworkEntries(docs);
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
          }

          // '새로 스캔' 시 보고 중복 캐시까지 풀고 초기 네트워크·플레이어·스크립트를 전수 재탐색한다.
          window.__vdlForceRescan = function () {
            lastKey = '';
            reportedHashes = {};
            inspectedBlobVideos = false;
            // 이미 잡았던 인라인 플레이리스트(Blob 등)는 페이지가 다시 만들지 않으므로 그대로 다시 올린다.
            try {
              for (var cp = 0; cp < capturedPlaylists.length; cp++) {
                var c = capturedPlaylists[cp];
                bridge.onInlineM3u8(c.txt, c.base, c.src + '+재스캔');
              }
            } catch (e) { }
            try {
              var docs = collectDocs();
              for (var d = 0; d < docs.length; d++) {
                inspectPlayerObjects(docs[d].win, docs[d].doc);
              }
              probeInitialNetworkEntries(docs);

              var scripts = document.querySelectorAll('script');
              var re = /https?:\/\/[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?/gi;
              var found = 0;
              for (var si = 0; si < scripts.length && found < 20; si++) {
                var st = scripts[si].textContent || '';
                if (!st || (st.indexOf('m3u8') < 0 && st.indexOf('mp4') < 0)) continue;
                var norm = st.split('\\/').join('/');
                var matches = norm.match(re) || [];
                for (var x = 0; x < matches.length && found < 20; x++) {
                  bridge.onHookedUrl(matches[x], 'media');
                  found++;
                }
              }
            } catch (err) { }
            scan(true);
          };

          var pending = false;
          function schedule() {
            if (pending) return;
            pending = true;
            setTimeout(function () { pending = false; scan(false); }, 300);
          }

          scan(false);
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
            var segRe = /(?:[_\/-]\d{3,6}\.(?:ts|m4s|jpg|jpeg|png|gif|aac|mp4)|\.(?:ts|m4s|vtt|key))(?:[?#]|$)/i;
            var vids = [];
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
                if (res.length < 12 &&
                    (t === 'video' || t === 'audio' || t === 'xmlhttprequest' || t === 'fetch' ||
                     nl.indexOf('m3u8') >= 0 || nl.indexOf('mp4') >= 0 || nl.indexOf('hls') >= 0 ||
                     nl.indexOf('play') >= 0 || nl.indexOf('stream') >= 0)) {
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
