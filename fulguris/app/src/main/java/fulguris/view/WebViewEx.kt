package fulguris.view

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintJob
import android.print.PrintManager
import android.text.format.Formatter
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebView
import androidx.core.text.parseAsHtml
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import fulguris.R
import fulguris.di.configPrefs
import fulguris.extensions.ihs
import fulguris.extensions.snackbar
import android.view.Gravity
import timber.log.Timber

/**
 * Specialising WebView could be useful at some point.
 * We may want to get rid of [WebPageTab].
 *
 * We used that to try debug our issue with ALT + TAB scrolling back to the top of the page.
 * We could not figure out that issue though.
 */
class WebViewEx : WebView {
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs) {
        initNestedScrollDetection()
    }

    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(context, attrs, defStyleAttr) {
        initNestedScrollDetection()
    }

    //
    lateinit var proxy: WebPageTab

    /**
     * True when the current touch gesture started on a nested CSS scrollable element
     * (e.g. a div with overflow:auto/scroll whose content overflows).
     * Set from JavaScript via [NestedScrollBridge] on `touchstart`, reset on `touchend`/`touchcancel`.
     * Read from [PullRefreshLayout.canChildScrollUp] on the UI thread.
     */
    @Volatile
    var isTouchOnNestedScrollable: Boolean = false

    @SuppressLint("JavascriptInterface")
    private fun initNestedScrollDetection() {
        addJavascriptInterface(NestedScrollBridge(), NESTED_SCROLL_JS_INTERFACE)
        addJavascriptInterface(BlobDownloadBridge(), BLOB_JS_INTERFACE)
        addJavascriptInterface(ZeroHopMediaBridge(), "__zeroHopMedia")
        installDocumentStartHardening()
    }

    private fun installDocumentStartHardening() {
        runCatching {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                return
            }
            val relay = com.geckohardened.chromium.ChromiumRelayController.get(context)
            val tz = relay.exitTimezone.ifBlank { "Asia/Kolkata" }
            val offset = relay.exitOffsetMin
            val script = """
                (function() {
                  if (window.__zeroHopHardened) return;
                  window.__zeroHopHardened = true;
                  try {
                    ["RTCPeerConnection", "webkitRTCPeerConnection", "mozRTCPeerConnection"].forEach(function(k) {
                      if (k in window) {
                        Object.defineProperty(window, k, {
                          value: function() { throw new Error("WebRTC disabled for leak protection"); },
                          configurable: false
                        });
                      }
                    });
                    var OrigDTF = Intl.DateTimeFormat;
                    function PatchedDTF(locales, options) {
                      var opts = Object.assign({}, options || {});
                      if (!opts.timeZone) opts.timeZone = "$tz";
                      return new OrigDTF(locales, opts);
                    }
                    PatchedDTF.prototype = OrigDTF.prototype;
                    PatchedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
                    Intl.DateTimeFormat = PatchedDTF;
                    Date.prototype.getTimezoneOffset = function() { return $offset; };
                    var origToString = Date.prototype.toString;
                    var origToTimeString = Date.prototype.toTimeString;
                    var pad2 = function(n) { return (n < 10 ? "0" : "") + n; };
                    var sign = $offset <= 0 ? "+" : "-";
                    var absMin = Math.abs($offset);
                    var gmtStr = "GMT" + sign + pad2(Math.floor(absMin / 60)) + pad2(absMin % 60);
                    var tzLabel = "$tz" === "Asia/Kolkata" ? "India Standard Time" : "$tz";
                    Date.prototype.toString = function() {
                      var s = origToString.call(this);
                      return s.replace(/GMT[+-]\d{4}( \([^)]*\))?/, gmtStr + " (" + tzLabel + ")");
                    };
                    Date.prototype.toTimeString = function() {
                      var s = origToTimeString.call(this);
                      return s.replace(/GMT[+-]\d{4}( \([^)]*\))?/, gmtStr + " (" + tzLabel + ")");
                    };
                    if (!window.__zeroHopTvHoverCss) {
                      window.__zeroHopTvHoverCss = true;
                      var injectHover = function() {
                        try {
                          if (!document.head || document.getElementById('__zhHoverCss')) return;
                          var st = document.createElement('style');
                          st.id = '__zhHoverCss';
                          st.textContent = 'a:hover,button:hover,[role="button"]:hover,input:hover,select:hover,a:focus-visible,button:focus-visible{outline:2.5px solid #38bdf8 !important;outline-offset:2px !important;border-radius:4px !important;}';
                          document.head.appendChild(st);
                        } catch (_) {}
                      };
                      if (document.readyState === 'loading') {
                        document.addEventListener('DOMContentLoaded', injectHover, { once: true });
                      } else {
                        injectHover();
                      }
                    }
                    if (!window.__zeroHopMediaHooked) {
                      window.__zeroHopMediaHooked = true;
                      var reportMedia = function() {
                        try {
                          var vids = document.querySelectorAll('video');
                          var active = false;
                          for (var i = 0; i < vids.length; i++) {
                            var v = vids[i];
                            if (!v.paused && !v.ended && v.readyState >= 2 && (v.videoWidth > 0 || v.clientWidth > 0)) {
                              active = true;
                              break;
                            }
                          }
                          if (window.__zeroHopMedia) window.__zeroHopMedia.setPlaying(active);
                        } catch (_) {}
                      };
                      ['playing', 'play', 'pause', 'ended', 'emptied'].forEach(function(ev) {
                        document.addEventListener(ev, reportMedia, true);
                      });
                      window.addEventListener('pagehide', function() {
                        try { if (window.__zeroHopMedia) window.__zeroHopMedia.setPlaying(false); } catch (_) {}
                      });
                      document.addEventListener('error', function(e) {
                        try {
                          var t = e.target;
                          if (t && t.tagName === 'VIDEO' && t.error && window.__zeroHopMedia) {
                            window.__zeroHopMedia.logEvent('VIDEO', 'code=' + t.error.code + ' msg=' + (t.error.message || '') + ' src=' + (t.currentSrc || '').slice(0, 120), true);
                          }
                        } catch (_) {}
                      }, true);
                    }
                    // Capture EME / Widevine DRM and failed playback/license API calls for Audit debugging
                    var zhLog = function(cat, msg, isErr) {
                      try { if (window.__zeroHopMedia) window.__zeroHopMedia.logEvent(cat, String(msg).slice(0, 340), !!isErr); } catch (_) {}
                    };
                    if (navigator.requestMediaKeySystemAccess && !navigator.__zhDrmHooked) {
                      navigator.__zhDrmHooked = true;
                      var origRMKSA = navigator.requestMediaKeySystemAccess.bind(navigator);
                      var summarizeCfgs = function(cfgs) {
                        try {
                          return (cfgs || []).slice(0, 2).map(function(c) {
                            var vc = (c.videoCapabilities || []).slice(0, 2).map(function(v) { return (v.contentType || '') + '[' + (v.robustness || '') + (v.encryptionScheme ? '/' + v.encryptionScheme : '') + ']'; }).join(';');
                            var ac = (c.audioCapabilities || []).slice(0, 1).map(function(a) { return (a.contentType || '') + '[' + (a.robustness || '') + ']'; }).join(';');
                            return 'di=' + (c.distinctiveIdentifier || '') + ' ps=' + (c.persistentState || '') + ' v=(' + vc + ') a=(' + ac + ')';
                          }).join(' | ');
                        } catch (_) { return ''; }
                      };
                      var cloneCfgs = function(cfgs, stripRobustness, stripAudio) {
                        return (cfgs || []).map(function(c) {
                          var out = Object.assign({}, c);
                          if (out.distinctiveIdentifier === 'not-allowed') out.distinctiveIdentifier = 'optional';
                          if (out.persistentState === 'not-allowed') out.persistentState = 'optional';
                          if (out.videoCapabilities) {
                            out.videoCapabilities = out.videoCapabilities.map(function(v) {
                              var nv = Object.assign({}, v);
                              if (stripRobustness) { nv.robustness = ''; delete nv.encryptionScheme; }
                              return nv;
                            });
                          }
                          if (out.audioCapabilities) {
                            out.audioCapabilities = stripAudio ? [] : out.audioCapabilities.map(function(a) {
                              var na = Object.assign({}, a);
                              if (stripRobustness) { na.robustness = ''; delete na.encryptionScheme; }
                              return na;
                            });
                          }
                          return out;
                        });
                      };
                      var wrapAccess = function(ks, access) {
                        try {
                          var cfg = access.getConfiguration();
                          var vc = (cfg.videoCapabilities || []).map(function(v) { return (v.contentType || '') + '[' + (v.robustness || '') + ']'; }).slice(0, 2).join(',');
                          zhLog('DRM', 'RMKSA OK ' + ks + ' ' + vc, false);
                          var origCMK = access.createMediaKeys.bind(access);
                          access.createMediaKeys = function() {
                            return origCMK().then(function(mk) {
                              if (mk.getStatusForPolicy) {
                                var origGSFP = mk.getStatusForPolicy.bind(mk);
                                mk.getStatusForPolicy = function(p) {
                                  return origGSFP(p).then(function(st) {
                                    zhLog('DRM', 'getStatusForPolicy(' + JSON.stringify(p || {}) + ')=' + st, st !== 'usable');
                                    return st;
                                  }, function(err) {
                                    zhLog('DRM', 'getStatusForPolicy ERR ' + err, true);
                                    throw err;
                                  });
                                };
                              }
                              var origCS = mk.createSession.bind(mk);
                              mk.createSession = function(st) {
                                var sess = origCS(st);
                                var origGR = sess.generateRequest.bind(sess);
                                sess.generateRequest = function(it, id) {
                                  return origGR(it, id).catch(function(err) {
                                    zhLog('DRM', 'generateRequest ERR ' + err, true);
                                    throw err;
                                  });
                                };
                                var origUpd = sess.update.bind(sess);
                                sess.update = function(resp) {
                                  return origUpd(resp).catch(function(err) {
                                    zhLog('DRM', 'session.update ERR ' + err, true);
                                    throw err;
                                  });
                                };
                                return sess;
                              };
                              return mk;
                            }, function(err) {
                              zhLog('DRM', 'createMediaKeys ERR ' + err, true);
                              throw err;
                            });
                          };
                        } catch (_) {}
                        return access;
                      };
                      navigator.requestMediaKeySystemAccess = function(ks, cfgs) {
                        return origRMKSA(ks, cfgs).then(function(access) {
                          return wrapAccess(ks, access);
                        }, function(err) {
                          if (ks === 'com.widevine.alpha' && cfgs && cfgs.length) {
                            var summary = summarizeCfgs(cfgs);
                            // Retry 1: allow Android WebView PROTECTED_MEDIA_ID (distinctiveIdentifier: optional)
                            return origRMKSA(ks, cloneCfgs(cfgs, false, false)).then(function(a1) {
                              zhLog('DRM', 'RMKSA RETRY1 OK (di=optional) orig=' + summary, false);
                              return wrapAccess(ks, a1);
                            }).catch(function() {
                              // Retry 2: also relax robustness & encryptionScheme so WebView picks native L1/L3
                              return origRMKSA(ks, cloneCfgs(cfgs, true, false)).then(function(a2) {
                                zhLog('DRM', 'RMKSA RETRY2 OK (relaxed) orig=' + summary, false);
                                return wrapAccess(ks, a2);
                              }).catch(function() {
                                zhLog('DRM', 'RMKSA ERR ' + ks + ': ' + err + ' | ' + summary, true);
                                throw err;
                              });
                            });
                          }
                          zhLog('DRM', 'RMKSA ERR ' + ks + ': ' + err + ' | ' + summarizeCfgs(cfgs), true);
                          throw err;
                        });
                      };
                    }
                    if (window.fetch && !window.__zhFetchHooked) {
                      window.__zhFetchHooked = true;
                      var origFetch = window.fetch.bind(window);
                      window.fetch = function(input, init) {
                        var u = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                        return origFetch(input, init).then(function(res) {
                          if (res && res.status >= 400) {
                            try {
                              var clone = res.clone();
                              clone.text().then(function(txt) {
                                zhLog('HTTP', res.status + ' ' + u.slice(0, 140) + ' | ' + txt.slice(0, 160), true);
                              }).catch(function() {
                                zhLog('HTTP', res.status + ' ' + u.slice(0, 180), true);
                              });
                            } catch (_) {
                              zhLog('HTTP', res.status + ' ' + u.slice(0, 180), true);
                            }
                          }
                          return res;
                        }, function(err) {
                          zhLog('HTTP', 'FETCH ERR ' + u.slice(0, 140) + ': ' + err, true);
                          throw err;
                        });
                      };
                    }
                    if (window.XMLHttpRequest && !window.__zhXhrHooked) {
                      window.__zhXhrHooked = true;
                      var origOpen = XMLHttpRequest.prototype.open;
                      var origSend = XMLHttpRequest.prototype.send;
                      XMLHttpRequest.prototype.open = function(m, u) {
                        this.__zhUrl = String(u || '');
                        return origOpen.apply(this, arguments);
                      };
                      XMLHttpRequest.prototype.send = function() {
                        this.addEventListener('loadend', function() {
                          try {
                            if (this.status === 0 || this.status >= 400) {
                              var body = (this.responseType === '' || this.responseType === 'text') ? String(this.responseText || '').slice(0, 140) : ('[' + this.responseType + ']');
                              zhLog('XHR', this.status + ' ' + (this.__zhUrl || '').slice(0, 140) + ' | ' + body, true);
                            }
                          } catch (_) {}
                        });
                        return origSend.apply(this, arguments);
                      };
                    }
                  } catch (_) {}
                })();
            """.trimIndent()
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, script, setOf("*"))
        }
    }

    private inner class ZeroHopMediaBridge {
        @android.webkit.JavascriptInterface
        fun setPlaying(playing: Boolean) {
            com.geckohardened.chromium.ChromiumRelayController.get(context).setVideoPlaying(playing)
        }

        @android.webkit.JavascriptInterface
        fun logEvent(category: String, message: String, isError: Boolean) {
            com.geckohardened.chromium.ChromiumDebugLog.record(category, message, isError)
        }
    }

    /**
     * Set this callback before calling evaluateJavascript with the blob-reading script.
     * It will be invoked on the main thread with the data URL ("data:<mime>;base64,...")
     * and the filename captured from the HTML5 download attribute (may be empty).
     */
    var onBlobDownload: ((dataUrl: String, filename: String) -> Unit)? = null

    /**
     * Map of URL → filename, populated by [BlobDownloadBridge.onFilename]
     * when BlobHook.js intercepts an anchor click whose `download` attribute
     * names the file (blob: and ordinary URLs alike — the WebView's download
     * listener never receives the attribute itself). Consumed (removed) by
     * [LightningDownloadListener] when the matching download starts, so the
     * dialog and the saved file use the attribute's name.
     */
    val blobFilenames: MutableMap<String, String> = mutableMapOf()

    /**
     * Set to true when the user confirmed a blob download via the early dialog shown
     * from [BlobDownloadBridge.onConfirmDownload]. [LightningDownloadListener] checks
     * this to skip showing a duplicate dialog when onDownloadStart fires.
     */
    @Volatile
    var blobDownloadPreConfirmed: Boolean = false

    /**
     * JavaScript interface that lets injected page scripts tell us whether the current
     * touch gesture started on a nested scrollable CSS element.
     */
    inner class NestedScrollBridge {
        @JavascriptInterface
        fun setNestedScrollable(value: Boolean) {
            isTouchOnNestedScrollable = value
        }
    }

    /**
     * JavaScript interface for receiving blob data URLs produced by the blob-download script.
     */
    inner class BlobDownloadBridge {
        @JavascriptInterface
        fun onData(dataUrl: String, filename: String) {
            val cb = onBlobDownload ?: return
            onBlobDownload = null
            Handler(Looper.getMainLooper()).post { cb(dataUrl, filename) }
        }

        @JavascriptInterface
        fun onError(message: String) {
            onBlobDownload = null
            Timber.w("Blob download JS error: %s", message)
        }

        /**
         * Called by BlobHook.js when it intercepts a click on an anchor with a
         * download attribute (blob: or ordinary URLs). This fires BEFORE
         * onDownloadStart, allowing the download dialog to show the correct
         * filename (the WebView's download listener never receives the
         * download attribute).
         */
        @JavascriptInterface
        fun onFilename(blobUrl: String, filename: String) {
            synchronized(blobFilenames) {
                // Entries are consumed by LightningDownloadListener when the
                // download starts; cap the map so a page that fires many
                // anchor clicks without downloads can't grow it unbounded.
                if (blobFilenames.size > 64) blobFilenames.clear()
                blobFilenames[blobUrl] = filename
            }
        }

        /**
         * Called by BlobHook.js when a large Response.blob() download is in progress.
         * Reports progress (loaded/total bytes) so the browser can show a progress bar.
         */
        @JavascriptInterface
        fun onProgress(loaded: Long, total: Long) {
            val percent = if (total > 0) (loaded * 100 / total).toInt().coerceIn(0, 100) else 0
            Handler(Looper.getMainLooper()).post {
                (context as? fulguris.activity.WebBrowserActivity)?.onBlobDownloadProgress(percent)
            }
        }

        /**
         * Called by BlobHook.js when a Response with Content-Disposition: attachment
         * is about to be read as a blob. Shows the download confirmation dialog
         * BEFORE the body is fetched, so the user can decide immediately.
         *
         * @param callbackId  JS callback identifier (window[callbackId](true/false))
         * @param filename    filename extracted from headers or URL
         * @param totalBytes  body size as a string (to avoid JS number issues)
         * @param contentType MIME type from the response
         */
        @JavascriptInterface
        fun onConfirmDownload(callbackId: String, filename: String, totalBytes: String, contentType: String) {
            // Validate callbackId to prevent JS injection
            if (!callbackId.matches(Regex("^_bc\\d+$"))) return

            val size = totalBytes.toLongOrNull() ?: 0L
            val sizeStr = if (size > 0) Formatter.formatFileSize(context, size)
                else context.getString(R.string.unknown_file_size)
            val displayName = filename.ifBlank { "download" }

            // Detect file type for display
            val ext = displayName.substringAfterLast('.', "").lowercase()
            val fileType = if (contentType.isNotBlank() && contentType != "application/octet-stream") {
                contentType
            } else if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: contentType.ifBlank { context.getString(R.string.unknown_file_type) }
            } else {
                contentType.ifBlank { context.getString(R.string.unknown_file_type) }
            }

            val message = context.getString(R.string.dialog_download_message, displayName, fileType, sizeStr)

            Handler(Looper.getMainLooper()).post {
                MaterialAlertDialogBuilder(context)
                    .setIcon(R.drawable.ic_download_outline)
                    .setTitle(R.string.dialog_download_title)
                    .setMessage(message.parseAsHtml())
                    .setPositiveButton(R.string.action_download) { _, _ ->
                        blobDownloadPreConfirmed = true
                        // Show pending snackbar immediately, before the body is fetched
                        (context as? android.app.Activity)?.let { activity ->
                            val gravity = if (activity.configPrefs.toolbarsBottom) Gravity.TOP else Gravity.BOTTOM
                            activity.snackbar(activity.getString(R.string.download_pending) + ' ' + displayName, gravity)
                        }
                        evaluateJavascript("window['$callbackId'](true)", null)
                    }
                    .setNegativeButton(R.string.action_cancel) { _, _ ->
                        evaluateJavascript("window['$callbackId'](false)", null)
                    }
                    .setOnCancelListener {
                        evaluateJavascript("window['$callbackId'](false)", null)
                    }
                    .show()
            }
        }
    }

    companion object {
        const val NESTED_SCROLL_JS_INTERFACE = "_fulgurisScroll"
        const val BLOB_JS_INTERFACE = "_fulgurisBlobDownload"
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {

        /*
        if (event?.keyCode == KeyEvent.KEYCODE_TAB) {
            Log.v("WebViewEx","Tab: " + event.action.toString())
        }
        */

        return super.dispatchKeyEvent(event)
    }

    /**
     * Start a print job, thus notably enabling saving a web page as PDF.
     */
    fun print() : PrintJob {
        val printManager: PrintManager = context.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val printAdapter: PrintDocumentAdapter = createPrintDocumentAdapter(title as String)
        val jobName = title as String
        val builder: PrintAttributes.Builder = PrintAttributes.Builder()
        builder.setMediaSize(PrintAttributes.MediaSize.ISO_A4)
        return printManager.print(jobName, printAdapter, builder.build())
    }

    /**
     * We shied away from overriding [WebView.destroy] so here we have that function instead.
     */
    private fun destruction() {
        Timber.d("destruction")
        stopLoading()
        onPause()
        clearHistory()
        visibility = View.GONE
        removeAllViews()
        destroyDrawingCache()
        destroy()
    }

    /**
     * Tell if this object should be destroyed.
     */
    private var iNeedDestruction = false

    /**
     * Does just that.
     */
    fun destroyIfNeeded() {
        Timber.d("destroyIfNeeded: $iNeedDestruction")
        if (iNeedDestruction) {
            destruction()
        }
    }

    /**
     * Destroy self if no parent else mark this as needing destruction.
     * This is was needed to accommodate for WebView animation.
     */
    fun autoDestruction() {
        Timber.d("autoDestruction: $parent")
        if (parent!=null) {
            // There is probably still an animation running
            iNeedDestruction = true
        } else {
            destruction()
        }
    }

    /**
     *
     */
    override fun onGenericMotionEvent(event: MotionEvent?): Boolean {
        //Timber.d("onGenericMotionEvent $event")
        return super.onGenericMotionEvent(event)
    }

    /**
     *
     */
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        //Timber.d("onTouchEvent $event")
        return super.onTouchEvent(event)
    }

    /**
     *
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent?): Boolean {
        //Timber.d("dispatchGenericMotionEvent $event")
        return super.dispatchGenericMotionEvent(event)
    }

    /**
     *
     */
    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        //Timber.d("dispatchTouchEvent $event")
        return super.dispatchTouchEvent(event)
    }

    /**
     * Overrides [WebView.loadUrl(String)].
     */
    override fun loadUrl(url: String) {
        Timber.i("$ihs : loadUrl: $url")
        super.loadUrl(url)
    }

    /**
     * Overrides [WebView.loadUrl(String, Map)].
     */
    override fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) {
        Timber.i("$ihs : loadUrl: $url (${additionalHttpHeaders.size} headers)")
        super.loadUrl(url, additionalHttpHeaders)
    }

}