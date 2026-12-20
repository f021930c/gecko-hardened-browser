/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser

import android.content.Context
import mozilla.components.browser.engine.gecko.GeckoEngine
import mozilla.components.browser.engine.gecko.fetch.GeckoViewFetchClient
import mozilla.components.concept.engine.DefaultSettings
import mozilla.components.concept.engine.Engine
import mozilla.components.concept.fetch.Client
import mozilla.components.feature.webcompat.WebCompatFeature
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.reference.browser.relay.RelayController

/**
 * Holds the process-wide hardened [GeckoRuntime] wired strictly to our loopback SOCKS5 + WSS AES-256-GCM relay.
 * Every browser tab AND every [GeckoViewFetchClient] request (downloads, icons, search suggestions, add-ons, Rust HTTP)
 * shares this runtime and obeys our fail-closed geckoview-config.yaml + proxy-guard WebExtension.
 */
object EngineProvider {
    private var runtime: GeckoRuntime? = null

    @Synchronized
    fun getOrCreateRuntime(context: Context): GeckoRuntime {
        if (runtime == null) {
            val relay = RelayController.get(context)
            val yamlPath = relay.prepareGeckoConfigFile()

            val settings = GeckoRuntimeSettings.Builder()
                .configFilePath(yamlPath)
                .aboutConfigEnabled(false)
                .remoteDebuggingEnabled(false)
                .consoleOutput(false)
                .extensionsWebAPIEnabled(true)
                .javaScriptEnabled(true)
                // Intentionally NO crashHandler(...) so minidumps never escape unproxied
                .build()

            val created = GeckoRuntime.create(context.applicationContext, settings)
            relay.attachProxyGuardExtension(created)
            runtime = created
        }

        return requireNotNull(runtime)
    }

    fun createEngine(
        context: Context,
        defaultSettings: DefaultSettings,
    ): Engine {
        val runtime = getOrCreateRuntime(context)

        return GeckoEngine(context, defaultSettings, runtime).also {
            WebCompatFeature.install(it)
        }
    }

    fun createClient(context: Context): Client {
        val runtime = getOrCreateRuntime(context)
        return GeckoViewFetchClient(context, runtime)
    }
}
