package cn.stbu.helper.backend.settings

import android.content.Context
import android.util.JsonReader
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal object AppUpdates {
    const val RELEASE_PAGE = "https://github.com/Voltucit/StbuHelper/releases/latest"
    private const val API = "https://api.github.com/repos/Voltucit/StbuHelper/releases/latest"
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    // Reserve the interval before I/O, including when two activities resume together.
    @Synchronized
    private fun beginCheck(context: Context): Boolean {
        val settings = context.getSharedPreferences("app-updates", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = settings.getLong("lastAttempt", 0L)
        if (last > 0 && now >= last && now - last < DAY_MS) return false
        settings.edit().putLong("lastAttempt", now).apply()
        return true
    }

    fun checkIfDue(context: Context): JSONObject {
        if (!beginCheck(context)) return JSONObject()
        val connection = URL(API).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 4000
            connection.readTimeout = 5000
            connection.setRequestProperty("User-Agent", "StbuHelper")
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return JSONObject()

            var tag = ""
            var draft = true
            var prerelease = true
            JsonReader(connection.inputStream.bufferedReader(Charsets.UTF_8)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "tag_name" -> tag = reader.nextString()
                        "draft" -> draft = reader.nextBoolean()
                        "prerelease" -> prerelease = reader.nextBoolean()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            if (draft || prerelease || tag.length !in 1..48) return JSONObject()
            return JSONObject().put("tag", tag)
        } finally {
            connection.disconnect()
        }
    }
}
