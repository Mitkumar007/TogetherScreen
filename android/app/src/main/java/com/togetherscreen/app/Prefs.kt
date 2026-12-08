package com.togetherscreen.app

import android.content.Context

class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("togetherscreen_prefs", Context.MODE_PRIVATE)

    var userName: String
        get() = prefs.getString("user_name", "Partner") ?: "Partner"
        set(value) = prefs.edit().putString("user_name", value.trim().ifEmpty { "Partner" }).apply()

    var serverUrl: String
        get() {
            val saved = prefs.getString("server_url", null)
            return if (saved.isNullOrBlank() || saved == LEGACY_DEFAULT_URL) {
                DEFAULT_SERVER_URL
            } else {
                saved
            }
        }
        set(value) = prefs.edit().putString("server_url", value.trim().ifEmpty { DEFAULT_SERVER_URL }).apply()

    var turnUrl: String
        get() = prefs.getString("turn_url", "") ?: ""
        set(value) = prefs.edit().putString("turn_url", value.trim()).apply()

    var turnUser: String
        get() = prefs.getString("turn_user", "") ?: ""
        set(value) = prefs.edit().putString("turn_user", value.trim()).apply()

    var turnPass: String
        get() = prefs.getString("turn_pass", "") ?: ""
        set(value) = prefs.edit().putString("turn_pass", value).apply()

    companion object {
        private const val LEGACY_DEFAULT_URL = "ws://10.0.2.2:8080"
        const val DEFAULT_SERVER_URL = "wss://togetherscreen-signaling.onrender.com"
    }
}
