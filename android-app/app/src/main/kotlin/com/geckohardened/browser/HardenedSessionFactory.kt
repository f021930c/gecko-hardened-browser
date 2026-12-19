package com.geckohardened.browser

import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebResponse
import java.io.File

/**
 * Builds hardened GeckoSession instances that block non-Gecko Android OS escape hatches:
 * - Blocks intent://, market://, mailto:, tel:, and external custom deep-link schemes
 * - Streams external file responses directly from GeckoView's already-proxied WebResponse.body
 *   into private app storage rather than passing URLs to Android's unproxied DownloadManager
 */
object HardenedSessionFactory {

    interface SessionCallbacks {
        fun onUrlChanged(url: String)
        fun onCanGoBackChanged(canGoBack: Boolean)
        fun onProgressChanged(progress: Int)
        fun onBlockedExternalScheme(uri: String)
        fun onSafeDownloadSaved(file: File)
        fun onDownloadFailed(reason: String)
    }

    fun create(
        runtime: GeckoRuntime,
        downloadsDir: File,
        scope: CoroutineScope,
        callbacks: SessionCallbacks,
    ): GeckoSession {
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(true)
            .useTrackingProtection(true)
            .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .build()

        val session = GeckoSession(settings)

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                if (!url.isNullOrBlank()) {
                    callbacks.onUrlChanged(url)
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                callbacks.onCanGoBackChanged(canGoBack)
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny> {
                val uriStr = request.uri.trim()
                val scheme = runCatching { Uri.parse(uriStr).scheme?.lowercase() }.getOrNull() ?: ""

                // Allow only web & internal safe schemes; block intent://, market://, tel:, mailto:, etc.
                val allowed = scheme == "https" ||
                    scheme == "http" ||
                    (uriStr == "about:blank") ||
                    scheme == "data" ||
                    scheme == "blob"

                return if (allowed) {
                    GeckoResult.fromValue(AllowOrDeny.ALLOW)
                } else {
                    callbacks.onBlockedExternalScheme(uriStr)
                    GeckoResult.fromValue(AllowOrDeny.DENY)
                }
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onProgressChange(session: GeckoSession, progress: Int) {
                callbacks.onProgressChanged(progress)
            }
        }

        // Prevent unproxied Android DownloadManager leaks & recover cleanly if OS reclaims a background tab process
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) {
                if (!session.isOpen) {
                    session.open(runtime)
                }
            }

            override fun onKill(session: GeckoSession) {
                if (!session.isOpen) {
                    session.open(runtime)
                }
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                val bodyStream = response.body
                if (bodyStream == null) {
                    callbacks.onDownloadFailed("Empty download stream")
                    return
                }
                scope.launch(Dispatchers.IO) {
                    try {
                        if (!downloadsDir.exists()) downloadsDir.mkdirs()
                        val rawName = Uri.parse(response.uri).lastPathSegment
                            ?.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                            ?.takeIf { it.isNotBlank() }
                            ?: "download_${System.currentTimeMillis()}.bin"
                        val outFile = File(downloadsDir, rawName)
                        bodyStream.use { input ->
                            outFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        withContext(Dispatchers.Main) {
                            callbacks.onSafeDownloadSaved(outFile)
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            callbacks.onDownloadFailed(e.message ?: "Download failed")
                        }
                    }
                }
            }
        }

        // Deny OS geolocation/notification permission prompts by default
        session.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission,
            ): GeckoResult<Int> {
                return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
            }
        }

        session.open(runtime)
        return session
    }
}
