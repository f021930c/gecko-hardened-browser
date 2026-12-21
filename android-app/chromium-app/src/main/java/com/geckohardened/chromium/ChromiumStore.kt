package com.geckohardened.chromium

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedPage(val title: String, val url: String)

class ChromiumBrowserStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chromium_browser_data", Context.MODE_PRIVATE)

    fun getBookmarks(): List<SavedPage> = readList("bookmarks")

    fun isBookmarked(url: String): Boolean = getBookmarks().any { it.url == url }

    fun toggleBookmark(title: String, url: String): Boolean {
        if (url.isBlank()) return false
        val list = getBookmarks().toMutableList()
        val idx = list.indexOfFirst { it.url == url }
        val added = if (idx >= 0) {
            list.removeAt(idx)
            false
        } else {
            list.add(0, SavedPage(title.ifBlank { url }, url))
            true
        }
        writeList("bookmarks", list.take(100))
        return added
    }

    fun getHistory(): List<SavedPage> = readList("history")

    fun recordHistory(title: String, url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        val list = getHistory().toMutableList()
        list.removeAll { it.url == url }
        list.add(0, SavedPage(title.ifBlank { url }, url))
        writeList("history", list.take(100))
    }

    fun clearHistory() {
        prefs.edit().remove("history").apply()
    }

    private fun readList(key: String): List<SavedPage> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val u = obj.optString("url", "")
                if (u.isBlank()) null else SavedPage(obj.optString("title", u), u)
            }
        }.getOrDefault(emptyList())
    }

    private fun writeList(key: String, items: List<SavedPage>) {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("title", it.title).put("url", it.url)) }
        prefs.edit().putString(key, arr.toString()).apply()
    }
}
