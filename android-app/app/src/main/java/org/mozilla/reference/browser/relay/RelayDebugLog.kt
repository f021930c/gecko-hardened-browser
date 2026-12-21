/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * In-memory bounded ring buffer capturing DRM/EME, <video>, HTTP >=400/network, JS console,
 * and encrypted tunnel events for one-tap copying from the Audit / Debug dialog.
 */
object RelayDebugLog {
    private const val MAX_ENTRIES = 150
    private val lock = Any()
    private val entries = ArrayDeque<Entry>(MAX_ENTRIES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    data class Entry(
        val timestamp: String,
        val category: String,
        val isError: Boolean,
        val message: String,
    ) {
        fun format(): String = "$timestamp [$category] $message"
    }

    fun record(category: String, message: String, isError: Boolean = false) {
        val clean = message.replace('\n', ' ').trim().take(360)
        if (clean.isEmpty()) return
        synchronized(lock) {
            val ts = timeFmt.format(Date())
            if (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(Entry(ts, category.uppercase(Locale.US), isError, clean))
        }
    }

    fun count(): Int = synchronized(lock) { entries.size }

    fun errorCount(): Int = synchronized(lock) { entries.count { it.isError } }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    fun dumpAll(): String = synchronized(lock) {
        if (entries.isEmpty()) {
            "(No debug events captured yet. Open a video/page, then reopen Audit -> Debug & Errors.)"
        } else {
            entries.joinToString("\n") { it.format() }
        }
    }

    fun dumpErrorsOnly(): String = synchronized(lock) {
        val errs = entries.filter { it.isError }
        if (errs.isEmpty()) {
            "(No errors captured yet.)"
        } else {
            errs.joinToString("\n") { it.format() }
        }
    }
}
