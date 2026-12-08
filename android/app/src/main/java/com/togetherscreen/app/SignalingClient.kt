package com.togetherscreen.app

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class SignalingClient(private val listener: Listener) {

    interface Listener {
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onConnectionError(message: String)
        fun onMessage(json: JSONObject)
        fun onBinaryMessage(bytes: ByteArray)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(45, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var intentionallyClosed = false

    fun connect(serverUrl: String) {
        disconnect()
        intentionallyClosed = false

        val normalized = normalizeWsUrl(serverUrl)
        val request = try {
            Request.Builder().url(normalized).build()
        } catch (e: IllegalArgumentException) {
            mainHandler.post {
                listener.onConnectionError("Invalid server URL: ${e.message}")
            }
            return
        }

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                mainHandler.post { listener.onConnected() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    mainHandler.post { listener.onMessage(json) }
                } catch (_: Exception) {
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                listener.onBinaryMessage(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!intentionallyClosed) {
                    mainHandler.post {
                        listener.onDisconnected(reason.ifEmpty { "Connection closed" })
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!intentionallyClosed) {
                    mainHandler.post {
                        listener.onConnectionError(t.message ?: "Unable to reach signaling server")
                    }
                }
            }
        })
    }

    fun send(json: JSONObject): Boolean {
        return webSocket?.send(json.toString()) == true
    }

    fun sendBinary(bytes: ByteArray): Boolean {
        return webSocket?.send(bytes.toByteString()) == true
    }

    fun queuedBytes(): Long {
        return webSocket?.queueSize() ?: 0L
    }

    fun sendCreateRoom(name: String) {
        send(JSONObject().apply {
            put("type", "create-room")
            put("name", name)
        })
    }

    fun sendJoinRoom(roomCode: String, name: String) {
        send(JSONObject().apply {
            put("type", "join-room")
            put("roomCode", roomCode)
            put("name", name)
        })
    }

    fun sendLeaveRoom() {
        send(JSONObject().apply {
            put("type", "leave-room")
        })
    }

    fun disconnect() {
        intentionallyClosed = true
        webSocket?.close(1000, "User disconnected")
        webSocket = null
    }

    companion object {
        fun normalizeWsUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            return when {
                trimmed.startsWith("ws://", ignoreCase = true) ||
                    trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
                trimmed.startsWith("https://", ignoreCase = true) ->
                    "wss://" + trimmed.substring(8)
                trimmed.startsWith("http://", ignoreCase = true) ->
                    "ws://" + trimmed.substring(7)
                else -> "wss://$trimmed"
            }
        }

        fun toHealthUrl(raw: String): String {
            val ws = normalizeWsUrl(raw)
            return when {
                ws.startsWith("wss://", ignoreCase = true) -> "https://" + ws.substring(6) + "/health"
                ws.startsWith("ws://", ignoreCase = true) -> "http://" + ws.substring(5) + "/health"
                else -> "$ws/health"
            }
        }
    }
}
