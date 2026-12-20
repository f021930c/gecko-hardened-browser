/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.components

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import mozilla.components.lib.crash.Crash
import mozilla.components.lib.crash.CrashReporter
import mozilla.components.lib.crash.service.CrashReporterService
import mozilla.components.concept.base.crash.Breadcrumb
import org.mozilla.reference.browser.BrowserApplication
import org.mozilla.reference.browser.R

/**
 * Hardened no-op crash reporter: disables external Mozilla Socorro and Sentry network uploads
 * so crash dumps never leak outside the encrypted Windows relay.
 */
class Analytics(private val context: Context) {
    val crashReporter: CrashReporter by lazy {
        val noOpService = object : CrashReporterService {
            override val id: String = "noop"
            override val name: String = "Disabled"
            override fun createCrashReportUrl(identifier: String): String? = null
            override fun report(crash: Crash.UncaughtExceptionCrash): String? = null
            override fun report(crash: Crash.NativeCodeCrash): String? = null
            override fun report(throwable: Throwable, breadcrumbs: ArrayList<Breadcrumb>): String? = null
        }

        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_IMMUTABLE
            } else {
                0
            }

        CrashReporter(
            context = context,
            services = listOf(noOpService),
            telemetryServices = emptyList(),
            shouldPrompt = CrashReporter.Prompt.NEVER,
            promptConfiguration =
                CrashReporter.PromptConfiguration(
                    appName = context.getString(R.string.app_name),
                    organizationName = "GeckoHardened",
                ),
            nonFatalCrashIntent =
                PendingIntent.getBroadcast(context, 0, Intent(BrowserApplication.NON_FATAL_CRASH_BROADCAST), flags),
            enabled = false,
        )
    }
}

fun isSentryEnabled() = false
