package com.joseph.cybermanwatch

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Minimal Telegram Bot API client. Talks only to api.telegram.org.
 * The bot token is used to build request URLs and is never logged.
 */
class TelegramApi(private val token: String) {

    data class Update(
        val updateId: Long,
        val chatId: Long,
        val text: String?,
        val callbackData: String?,
        val callbackQueryId: String?
    )

    fun sendMessage(chatId: Long, text: String, withControls: Boolean = false): Boolean {
        val body = JSONObject()
            .put("chat_id", chatId)
            .put("text", text)
            .put("disable_web_page_preview", true)
        if (withControls) body.put("reply_markup", controlsKeyboard())
        return post("sendMessage", body) != null
    }

    fun answerCallback(callbackQueryId: String, text: String = "") {
        val body = JSONObject().put("callback_query_id", callbackQueryId)
        if (text.isNotEmpty()) body.put("text", text)
        post("answerCallbackQuery", body)
    }

    /** Long-poll getUpdates. Returns null on network/HTTP failure. */
    fun getUpdates(offset: Long, timeoutSec: Int = 25): List<Update>? {
        val qs = "offset=$offset&timeout=$timeoutSec" +
            "&allowed_updates=" + URLEncoder.encode("[\"message\",\"callback_query\"]", "UTF-8")
        val json = get("getUpdates?$qs", readTimeoutMs = (timeoutSec + 15) * 1000) ?: return null
        if (!json.optBoolean("ok", false)) return null
        val result = json.optJSONArray("result") ?: return emptyList()
        val updates = mutableListOf<Update>()
        for (i in 0 until result.length()) {
            val u = result.optJSONObject(i) ?: continue
            val updateId = u.optLong("update_id", -1)
            val msg = u.optJSONObject("message")
            val cb = u.optJSONObject("callback_query")
            when {
                msg != null -> {
                    val chatId = msg.optJSONObject("chat")?.optLong("id", 0) ?: 0
                    updates.add(Update(updateId, chatId, msg.optString("text").ifEmpty { null }, null, null))
                }
                cb != null -> {
                    val chatId = cb.optJSONObject("message")
                        ?.optJSONObject("chat")?.optLong("id", 0) ?: 0
                    updates.add(
                        Update(
                            updateId, chatId, null,
                            cb.optString("data").ifEmpty { null }, cb.optString("id").ifEmpty { null }
                        )
                    )
                }
                else -> updates.add(Update(updateId, 0, null, null, null))
            }
        }
        return updates
    }

    /** Used by "Detect chat ID": most recent private-chat sender, or null. */
    fun detectChatId(): Long? {
        val json = get("getUpdates?timeout=0", readTimeoutMs = 15_000) ?: return null
        if (!json.optBoolean("ok", false)) return null
        val result = json.optJSONArray("result") ?: return null
        var found: Long? = null
        for (i in 0 until result.length()) {
            val msg = result.optJSONObject(i)?.optJSONObject("message") ?: continue
            val chat = msg.optJSONObject("chat") ?: continue
            if (chat.optString("type") == "private") {
                val id = chat.optLong("id", 0)
                if (id != 0L) found = id
            }
        }
        return found
    }

    fun getMe(): String? {
        val json = get("getMe", readTimeoutMs = 15_000) ?: return null
        if (!json.optBoolean("ok", false)) return null
        return json.optJSONObject("result")?.optString("username")
    }

    private fun controlsKeyboard(): JSONObject {
        fun btn(label: String, data: String) =
            JSONObject().put("text", label).put("callback_data", data)
        val rows = JSONArray()
            .put(JSONArray().put(btn("⏮ Back", "prev")).put(btn("⏯ Play/Pause", "toggle")).put(btn("⏭ Skip", "next")))
            .put(JSONArray().put(btn("🔉 Vol-", "vol-")).put(btn("🔊 Vol+", "vol+")))
            .put(JSONArray().put(btn("🔔 Ring phone", "ring")).put(btn("🔦 Flashlight", "flashlight")))
        return JSONObject().put("inline_keyboard", rows)
    }

    private fun get(path: String, readTimeoutMs: Int): JSONObject? = request("GET", path, null, readTimeoutMs)

    private fun post(method: String, body: JSONObject): JSONObject? =
        request("POST", method, body.toString(), 20_000)

    private fun request(method: String, path: String, body: String?, readTimeoutMs: Int): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://api.telegram.org/bot$token/$path").openConnection()
                as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return null
            if (code !in 200..299) null else JSONObject(text)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
