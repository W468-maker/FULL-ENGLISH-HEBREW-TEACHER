package com.example.voiceteacher

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * חיבור WebSocket ל-Gemini Live API.
 * מטפל בהגדרת השיחה, שליחת אודיו, קבלת אודיו ותמלול, וחיבור מחדש (resumption).
 */
class LiveClient(
    private val apiKey: String,
    private val model: String,
    private val voice: String,
    private val silenceMs: Int,
    private val systemPrompt: String,
    initialHandle: String?,
    greet: Boolean,
    private val greetText: String,
    private val listener: Listener
) {
    interface Listener {
        fun onStatus(text: String)
        fun onReady()
        fun onAudio(pcm24k: ByteArray)
        fun onInterrupted()
        fun onUserText(text: String)
        fun onModelText(text: String)
        fun onTurnComplete()
        fun onFatal(message: String)
        /** מופעל כש-Gemini קורא לכלי (שמירת מילה, טעות, פרופיל). מחזיר את התשובה לכלי. */
        fun onToolCall(name: String, args: JSONObject): JSONObject
    }

    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var socketId = 0
    @Volatile private var ready = false
    @Volatile private var everReady = false
    @Volatile private var wantOpen = false
    @Volatile private var minimalMode = false
    @Volatile private var greetPending = greet
    @Volatile private var reconnects = 0
    @Volatile private var resumeHandle: String? = initialHandle

    val currentHandle: String?
        get() = resumeHandle

    fun connect() {
        wantOpen = true
        open()
    }

    fun stop() {
        wantOpen = false
        ready = false
        socketId++
        try { socket?.close(1000, "bye") } catch (_: Exception) {}
        socket = null
    }

    fun sendAudio(pcm16k: ByteArray) {
        if (!ready) return
        val s = socket ?: return
        val audio = JSONObject()
            .put("data", Base64.encodeToString(pcm16k, Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000")
        s.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
    }

    @Synchronized
    private fun open() {
        val id = ++socketId
        ready = false
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" + apiKey
        val request = Request.Builder().url(url).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (id != socketId) return
                webSocket.send(buildSetup())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(id, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleMessage(id, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleClose(id, "קוד $code $reason")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val prefix = if (response != null) "HTTP ${response.code} ${response.message} " else ""
                handleClose(id, prefix + (t.message ?: ""))
            }
        })
    }

    private fun buildSetup(): String {
        val gen = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        if (!minimalMode && voice.isNotBlank()) {
            gen.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice))
                )
            )
        }
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", gen)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())

        if (!minimalMode) {
            setup.put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                        .put("silenceDurationMs", silenceMs)
                )
            )
            setup.put("tools", Tools.declarations())
            setup.put(
                "contextWindowCompression",
                JSONObject().put("slidingWindow", JSONObject())
            )
            val sr = JSONObject()
            val h = resumeHandle
            if (h != null) sr.put("handle", h)
            setup.put("sessionResumption", sr)
        }
        return JSONObject().put("setup", setup).toString()
    }

    private fun handleMessage(id: Int, raw: String) {
        if (id != socketId) return
        val obj = try { JSONObject(raw) } catch (e: Exception) { return }

        if (obj.has("setupComplete")) {
            ready = true
            everReady = true
            reconnects = 0
            listener.onReady()
            if (greetPending) {
                greetPending = false
                val msg = JSONObject().put(
                    "realtimeInput",
                    JSONObject().put(
                        "text",
                        greetText
                    )
                )
                socket?.send(msg.toString())
            }
        }

        obj.optJSONObject("sessionResumptionUpdate")?.let { u ->
            if (u.optBoolean("resumable", false)) {
                val h = u.optString("newHandle", "")
                if (h.isNotEmpty()) resumeHandle = h
            }
        }

        if (obj.has("goAway")) listener.onStatus("החיבור יתחדש בעוד רגע…")

        obj.optJSONObject("toolCall")?.let { handleToolCall(it) }

        obj.optJSONObject("serverContent")?.let { handleServerContent(it) }
    }

    private fun handleToolCall(tc: JSONObject) {
        val calls = tc.optJSONArray("functionCalls") ?: return
        val responses = JSONArray()
        for (i in 0 until calls.length()) {
            val c = calls.optJSONObject(i) ?: continue
            val name = c.optString("name")
            val result = try {
                listener.onToolCall(name, c.optJSONObject("args") ?: JSONObject())
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "failed")
            }
            responses.put(
                JSONObject()
                    .put("id", c.optString("id"))
                    .put("name", name)
                    .put("response", result)
            )
        }
        if (responses.length() == 0) return
        socket?.send(
            JSONObject()
                .put("toolResponse", JSONObject().put("functionResponses", responses))
                .toString()
        )
    }

    private fun handleServerContent(sc: JSONObject) {
        if (sc.optBoolean("interrupted", false)) listener.onInterrupted()

        val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val data = inline.optString("data", "")
                if (data.isNotEmpty()) listener.onAudio(Base64.decode(data, Base64.DEFAULT))
            }
        }

        val inText = sc.optJSONObject("inputTranscription")?.optString("text", "") ?: ""
        if (inText.isNotEmpty()) listener.onUserText(inText)

        val outText = sc.optJSONObject("outputTranscription")?.optString("text", "") ?: ""
        if (outText.isNotEmpty()) listener.onModelText(outText)

        if (sc.optBoolean("turnComplete", false)) listener.onTurnComplete()
    }

    private fun handleClose(id: Int, desc: String) {
        if (id != socketId) return
        ready = false
        if (!wantOpen) return

        if (!everReady) {
            if (!minimalMode) {
                // ניסיון שני עם הגדרות בסיסיות בלבד
                minimalMode = true
                resumeHandle = null
                greetPending = true
                listener.onStatus("מנסה הגדרות בסיסיות…")
                open()
                return
            }
            wantOpen = false
            listener.onFatal("החיבור נכשל: $desc")
            return
        }

        reconnects++
        if (reconnects > 6) {
            wantOpen = false
            listener.onFatal("החיבור נותק: $desc")
            return
        }
        listener.onStatus("מתחבר מחדש…")
        Thread {
            try { Thread.sleep(700) } catch (_: InterruptedException) {}
            if (wantOpen) open()
        }.start()
    }
}
