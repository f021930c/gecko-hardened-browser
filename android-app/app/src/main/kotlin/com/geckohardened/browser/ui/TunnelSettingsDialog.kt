package com.geckohardened.browser.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.geckohardened.browser.BrowserApplication
import com.geckohardened.browser.databinding.DialogTunnelSettingsBinding
import com.geckohardened.browser.databinding.ItemEdgeHeaderBinding
import com.geckohardened.relay.EdgeHeader
import com.geckohardened.relay.TunnelEndpointConfig
import com.google.android.material.dialog.MaterialAlertDialogBuilder

object TunnelSettingsDialog {

    fun show(context: Context, app: BrowserApplication) {
        val inflater = LayoutInflater.from(context)
        val binding = DialogTunnelSettingsBinding.inflate(inflater)
        val current = app.settingsStore.loadTunnelConfig()

        binding.editServerUrl.setText(current.serverUrl)
        binding.editRelayPsk.setText(current.relayPskHex)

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

        if (current.edgeHeaders.isEmpty()) {
            // Start clean so user can tap a preset chip or add custom rows
        } else {
            for (h in current.edgeHeaders) {
                addHeaderRow(h.name, h.value)
            }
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

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Tunnel & Zero-Trust Auth")
            .setView(binding.root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save & Connect", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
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

                app.settingsStore.saveTunnelConfig(candidate)
                app.tunnelClient.updateConfig(candidate)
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
            return "Relay PSK must be the exact 64-character hex string printed by gecko-relay.exe."
        }
        return try {
            cfg.buildWebSocketUrl("/ws/status")
            null
        } catch (e: Exception) {
            e.message ?: "Invalid server URL"
        }
    }
}
