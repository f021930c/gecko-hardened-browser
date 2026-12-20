/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

@file:Suppress("ForbiddenComment")

package org.mozilla.reference.browser

import android.content.Context
import android.net.Uri
import mozilla.components.browser.errorpages.ErrorPages
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.request.ErrorType
import mozilla.components.concept.engine.request.RequestInterceptor
import org.mozilla.reference.browser.ext.components
import org.mozilla.reference.browser.tabs.PrivatePage

/**
 * Hardened request interceptor blocking non-Gecko external Android scheme escapes (intent://, market://, mailto:, tel:).
 */
class AppRequestInterceptor(private val context: Context) : RequestInterceptor {
    override fun onLoadRequest(
        engineSession: EngineSession,
        uri: String,
        lastUri: String?,
        hasUserGesture: Boolean,
        isSameDomain: Boolean,
        isRedirect: Boolean,
        isDirectNavigation: Boolean,
        isSubframeRequest: Boolean,
    ): RequestInterceptor.InterceptionResponse? {
        if (uri == "about:privatebrowsing") {
            val page = PrivatePage.createPrivateBrowsingPage(context, uri)
            return RequestInterceptor.InterceptionResponse.Content(page, encoding = "base64")
        }
        if (uri == "about:crashes" || uri == "about:config") {
            return RequestInterceptor.InterceptionResponse.Url("about:blank")
        }

        val scheme = runCatching { Uri.parse(uri).scheme?.lowercase() }.getOrNull() ?: ""
        val allowedScheme =
            scheme == "https" ||
                scheme == "http" ||
                scheme == "about" ||
                scheme == "data" ||
                scheme == "blob" ||
                scheme == "moz-extension" ||
                scheme == "resource"

        if (!allowedScheme) {
            // Block intent://, market://, tel:, mailto:, and external app deep links from escaping the proxy
            return RequestInterceptor.InterceptionResponse.Deny
        }

        return context.components.services.accountsAuthFeature.interceptor.onLoadRequest(
            engineSession,
            uri,
            lastUri,
            hasUserGesture,
            isSameDomain,
            isRedirect,
            isDirectNavigation,
            isSubframeRequest,
        )
    }

    override fun onErrorRequest(
        session: EngineSession,
        errorType: ErrorType,
        uri: String?,
    ): RequestInterceptor.ErrorResponse {
        val errorPage = ErrorPages.createUrlEncodedErrorPage(context, errorType, uri)
        return RequestInterceptor.ErrorResponse(errorPage)
    }

    override fun interceptsAppInitiatedRequests() = true
}
