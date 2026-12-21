/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.geckohardened.relay.EdgeHeader
import com.geckohardened.relay.TunnelEndpointConfig
import org.mozilla.reference.browser.databinding.DialogTunnelSettingsBinding
import org.mozilla.reference.browser.databinding.ItemEdgeHeaderBinding

object TunnelSettingsDialog {

    fun show(context: Context) {
        val relay = RelayController.get(context)
        val darkCtx = ContextThemeWrapper(
            context,
            androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert,
        )
        val inflater = LayoutInflater.from(darkCtx)
        val binding = DialogTunnelSettingsBinding.inflate(inflater)
        val current = relay.settingsStore.loadTunnelConfig()

        binding.editServerUrl.setText(current.serverUrl)
        binding.editRelayPsk.setText(current.relayPskHex)
        binding.chkMatchExitTimezone.isChecked = relay.settingsStore.isMatchExitTimezoneEnabled()

        val rowBindings = mutableListOf<ItemEdgeHeaderBinding>()

        fun addHeaderRow(initialName: String = "", initialValue: String = "") {
            val row = ItemEdgeHeaderBinding.inflate(inflater, binding.headersContainer, false)
            row.editHeaderName.setText(initialName)
            row.editHeaderValue.setText(initialValue)
            row.btnRemoveHeader.setOnClickListener {
                binding.headersContainer.removeView(row.root)
                rowBindings.remove(row)
            }
            binding.headersContainer.addView(row.root)
            rowBindings.add(row)
        }

        for (h in current.edgeHeaders) {
            addHeaderRow(h.name, h.value)
        }

        binding.btnPresetPangolin.setOnClickListener {
            addHeaderRow("P-Access-Token", "")
        }
        binding.btnPresetCloudflare.setOnClickListener {
            addHeaderRow("CF-Access-Client-Id", "")
            addHeaderRow("CF-Access-Client-Secret", "")
        }
        binding.btnPresetBearer.setOnClickListener {
            addHeaderRow("Authorization", "Bearer ")
        }
        binding.btnAddCustomHeader.setOnClickListener {
            addHeaderRow("", "")
        }

        val dialog = AlertDialog.Builder(darkCtx)
            .setTitle("Encrypted Tunnel & Zero-Trust Auth")
            .setView(binding.root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save & Connect", null)
            .create()

        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.parseColor("#94A3B8"))
            val posBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            posBtn?.setTextColor(Color.parseColor("#38BDF8"))
            posBtn?.setOnClickListener {
                val url = binding.editServerUrl.text.toString().trim()
                val psk = binding.editRelayPsk.text.toString().trim()
                val headers = rowBindings.mapNotNull { r ->
                    val name = r.editHeaderName.text.toString().trim()
                    val value = r.editHeaderValue.text.toString().trim()
                    if (name.isNotEmpty()) EdgeHeader(name, value) else null
                }

                val candidate = TunnelEndpointConfig(
                    serverUrl = url,
                    relayPskHex = psk,
                    edgeHeaders = headers,
                )

                val errorMsg = validate(candidate)
                if (errorMsg != null) {
                    binding.txtValidationError.text = errorMsg
                    binding.txtValidationError.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                relay.settingsStore.setMatchExitTimezoneEnabled(binding.chkMatchExitTimezone.isChecked)
                relay.applyNewConfig(candidate)
                relay.pushCurrentTimezonePolicy()
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    private fun validate(cfg: TunnelEndpointConfig): String? {
        if (cfg.serverUrl.isBlank()) {
            return "Enter your Pangolin or Cloudflare HTTPS tunnel URL."
        }
        if (!TunnelEndpointConfig.isValidHexPsk(cfg.relayPskHex)) {
            return "Relay PSK must be the exact 64-character hex string printed by gecko-relay."
        }
        return try {
            cfg.buildWebSocketUrl("/ws/status")
            null
        } catch (e: Exception) {
            e.message ?: "Invalid server URL"
        }
    }
}
