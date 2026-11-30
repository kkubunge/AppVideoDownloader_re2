package com.aiutil.videodownloader.browser

import android.util.Log
import android.webkit.JavascriptInterface
import com.aiutil.videodownloader.data.DetectionStore
import kotlinx.coroutines.CoroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * 페이지 안에서 돌아가는 스캐너가 보내는 결과를 받는 창구.
 *
 * 네트워크 가로채기만으로는 "지금 화면에 보이는 영상"을 알 수 없고, 확장자 없이 XHR/fetch로만
 * 불려 오는 위장 플레이리스트도 놓칠 수 있다. DOM 스캐너와 fetch/XHR 관찰기를 함께 돌린다.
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
    fun onHookedUrl(url: String, kindHint: String) {
        try {
            if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
            val info = pageInfo()
            val hdrs = headers()
            if (kindHint == "extm3u") {
                VideoSniffer.offerConfirmedHls(detections, url, hdrs, info.url, info.title)
            } else {
                VideoSniffer.offerFromDom(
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
         * 페이지 로드가 시작/완료되면 주입한다.
         *
         * 스크롤·재생·크기 변경 때마다 다시 훑고, XHR/fetch로 오가는 위장 플레이리스트(#EXTM3U)도
         * 본문 앞머리로 직접 잡아낸다.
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

          function looksMediaUrl(u) {
            if (!usable(u)) return false;
            var s = u.toLowerCase();
            if (s.indexOf('.ts') > 0 || s.indexOf('.m4s') > 0 || s.indexOf('.vtt') > 0) return false;
            return s.indexOf('.m3u8') > 0 || s.indexOf('.mp4') > 0 || s.indexOf('.m4v') > 0 ||
              s.indexOf('.webm') > 0 || s.indexOf('/hls/') > 0 || s.indexOf('/vod/') > 0 ||
              s.indexOf('manifest') > 0 || s.indexOf('playlist') > 0 || s.indexOf('mime=video') > 0;
          }

          // XHR / fetch에서 확장자 없이 내려오는 #EXTM3U 플레이리스트를 직접 포착한다.
          try {
            var origOpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function (method, url) {
              try {
                this.__vdlUrl = absolute(String(url || ''));
                this.addEventListener('load', function () {
                  try {
                    var finalUrl = this.responseURL || this.__vdlUrl || '';
                    if (!usable(finalUrl)) return;
                    if (this.responseType === '' || this.responseType === 'text') {
                      var txt = this.responseText;
                      if (txt && txt.slice(0, 64).indexOf('#EXTM3U') >= 0) {
                        bridge.onHookedUrl(finalUrl, 'extm3u');
                        return;
                      }
                    }
                    if (looksMediaUrl(finalUrl)) bridge.onHookedUrl(finalUrl, 'media');
                  } catch (e) { }
                });
              } catch (e) { }
              return origOpen.apply(this, arguments);
            };
          } catch (e) { }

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
                    if (usable(finalUrl)) {
                      var ct = (resp.headers && resp.headers.get('content-type') || '').toLowerCase();
                      if (ct.indexOf('mpegurl') >= 0) {
                        bridge.onHookedUrl(finalUrl, 'extm3u');
                      } else if (looksMediaUrl(finalUrl)) {
                        bridge.onHookedUrl(finalUrl, 'media');
                      } else if (ct.indexOf('text/') >= 0 || ct.indexOf('octet-stream') >= 0 || ct === '') {
                        var cl = parseInt(resp.headers && resp.headers.get('content-length') || '0', 10);
                        if (!cl || cl < 524288) {
                          resp.clone().text().then(function (t) {
                            if (t && t.slice(0, 64).indexOf('#EXTM3U') >= 0) {
                              bridge.onHookedUrl(finalUrl, 'extm3u');
                            }
                          }).catch(function () { });
                        }
                      }
                    }
                  } catch (e) { }
                  return resp;
                });
              };
            }
          } catch (e) { }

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

          function scan(forceChanged) {
            var all = [];
            var items = [];
            var visibleCount = 0;
            var docs = collectDocs();

            for (var d = 0; d < docs.length; d++) {
              var curDoc = docs[d].doc;
              var frameEl = docs[d].frameEl;
              var base = curDoc.baseURI || document.baseURI;
              var videos = curDoc.querySelectorAll('video');

              for (var i = 0; i < videos.length; i++) {
                var v = videos[i];
                if (!v.__vdlId) { seq++; v.__vdlId = 'v' + seq; }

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

          // 목록을 지운 뒤에도 이미 로드된 HLS/MP4 네트워크 엔트리와 인라인 스크립트를 다시 건져 올린다.
          window.__vdlForceRescan = function () {
            lastKey = '';
            try {
              var docs = collectDocs();
              for (var d = 0; d < docs.length; d++) {
                var w = docs[d].win;
                if (w.performance && w.performance.getEntriesByType) {
                  var entries = w.performance.getEntriesByType('resource') || [];
                  for (var e = entries.length - 1; e >= 0; e--) {
                    var name = entries[e].name || '';
                    var initType = (entries[e].initiatorType || '').toLowerCase();
                    if (looksMediaUrl(name) || initType === 'video' || initType === 'audio') {
                      bridge.onHookedUrl(name, 'media');
                    }
                  }
                }
              }
              // 인라인 스크립트 안에 박힌 m3u8 / mp4 URL도 추출한다.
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

        /** 현재 페이지의 DOM·iframe·DRM·네트워크 미디어 상태를 진단용 JSON 문자열로 뽑아낸다. */
        val DIAGNOSE_PAGE_JS = """
        (function () {
          try {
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
            if (window.performance && window.performance.getEntriesByType) {
              var entries = window.performance.getEntriesByType('resource') || [];
              for (var e = entries.length - 1; e >= 0 && res.length < 15; e--) {
                var n = entries[e].name || '';
                var t = (entries[e].initiatorType || '').toLowerCase();
                var nl = n.toLowerCase();
                if (t === 'video' || t === 'audio' || t === 'xmlhttprequest' || t === 'fetch' ||
                    nl.indexOf('m3u8') >= 0 || nl.indexOf('mp4') >= 0 || nl.indexOf('video') >= 0 ||
                    nl.indexOf('hls') >= 0 || nl.indexOf('stream') >= 0 || nl.indexOf('play') >= 0) {
                  res.push(t + ': ' + n.slice(0, 150));
                }
              }
            }
            return JSON.stringify({
              readyState: document.readyState || '',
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
