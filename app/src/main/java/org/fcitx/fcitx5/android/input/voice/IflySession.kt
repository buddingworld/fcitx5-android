/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val IFLY_HOST = "100ime-iat-api.xfyun.cn"
private const val IFLY_PATH = "/v2/iat"
private const val IFLY_APPID = "100IME"
private const val IFLY_API_KEY = "15461402826c8360ebcf1270cbba88e5"
private const val IFLY_API_SECRET = "sH8v2wSSxxHTy1UNfN6dFaSqVjlmR7BB"
private const val IFLY_CHUNK = 1280
private const val IFLY_LEAD = 6400

private val iflyJson = Json { ignoreUnknownKeys = true }

private fun iflyAuthUrl(): String {
    val date = formatTimestampMs(nowMs())
    val origin = "host: $IFLY_HOST\ndate: $date\nGET $IFLY_PATH HTTP/1.1"
    val digest = hmacSha256(IFLY_API_SECRET.toByteArray(Charsets.UTF_8), origin.toByteArray(Charsets.UTF_8))
    val signature = base64NoWrap(digest)
    val authOrigin = "api_key=\"$IFLY_API_KEY\", algorithm=\"hmac-sha256\", " +
            "headers=\"host date request-line\", signature=\"$signature\""
    val auth = base64NoWrap(authOrigin.toByteArray(Charsets.UTF_8))
    return "wss://$IFLY_HOST$IFLY_PATH?authorization=${percentEncode(auth)}" +
            "&date=${percentEncode(date)}&host=${percentEncode(IFLY_HOST)}"
}

private fun iflyFrame(status: Int, audio: ByteArray, first: Boolean): String {
    val data = buildJsonObject {
        put("status", status)
        put("format", "audio/L16;rate=16000")
        put("encoding", "raw")
        put("audio", base64NoWrap(audio))
    }
    val obj = buildJsonObject {
        if (first) {
            putJsonObject("common") {
                put("app_id", IFLY_APPID)
            }
            putJsonObject("business") {
                put("language", "zh_cn")
                put("domain", "iat")
                put("accent", "mandarin")
                put("vad_eos", 3000)
                put("dwa", "wpgs")
                put("nunum", 1)
                put("ptt", 1)
            }
        }
        put("data", data)
    }
    return obj.toString()
}

class IflySession(onPartial: (String) -> Unit) : VoiceSession(onPartial) {
    private var ws: VoiceWebSocket? = null
    private var reader: Thread? = null
    private var sender: Thread? = null
    private val segs = mutableMapOf<Int, String>()
    @Volatile
    private var error: Throwable? = null
    private val done = CountDownLatch(1)
    private var sent = 0
    private var t0 = 0L

    override fun start() {
        t0 = System.nanoTime()
        ws = VoiceWebSocket(iflyAuthUrl())
        reader = Thread({ readLoop() }, "ifly-reader").apply { isDaemon = true; start() }
        sender = Thread({ sendLoop() }, "ifly-sender").apply { isDaemon = true; start() }
    }

    private fun sendChunk(audio: ByteArray, first: Boolean) {
        ws!!.sendText(iflyFrame(if (first) 0 else 1, audio, first))
        sent += audio.size
    }

    private fun sendLoop() {
        var pending = ByteArray(IFLY_LEAD)
        var nextSend = System.nanoTime()
        var first = true
        try {
            while (!stop.get()) {
                val audio = takeAudio()
                if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
                var offset = 0
                while (pending.size - offset >= IFLY_CHUNK) {
                    val delay = nextSend - System.nanoTime()
                    if (delay > 0 && sleepCheckingStop(delay / 1_000_000L)) return
                    sendChunk(pending.copyOfRange(offset, offset + IFLY_CHUNK), first)
                    first = false
                    offset += IFLY_CHUNK
                    nextSend = maxOf(nextSend + 40_000_000L, System.nanoTime() - 40_000_000L)
                }
                if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
                if (isReleased()) break
                if (sleepCheckingStop(10)) return
            }
            val audio = takeAudio()
            if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
            var offset = 0
            while (pending.size - offset >= IFLY_CHUNK) {
                sendChunk(pending.copyOfRange(offset, offset + IFLY_CHUNK), first)
                first = false
                offset += IFLY_CHUNK
            }
            val remain = pending.size - offset
            if (remain > 0) {
                sendChunk(pending.copyOfRange(offset, pending.size), first)
                first = false
            }
            ws!!.sendText(iflyFrame(2, ByteArray(0), first))
            done.await(4000, TimeUnit.MILLISECONDS)
        } catch (exc: Throwable) {
            error = exc
            Timber.w(exc, "ifly send error")
        } finally {
            stop.set(true)
        }
    }

    private fun readLoop() {
        while (!stop.get()) {
            val msg = try {
                ws!!.recv(500)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: Throwable) {
                if (!stop.get() && !closed && !cancelled) {
                    error = e
                    Timber.w(e, "ifly read error")
                }
                return
            }
            val bytes = when (msg) {
                is VoiceWebSocket.Message.Binary -> msg.data
                is VoiceWebSocket.Message.Text -> msg.text.toByteArray(Charsets.UTF_8)
            }
            runCatching { handle(bytes) }.onFailure { Timber.w(it, "ifly handle error") }
        }
    }

    private fun handle(data: ByteArray) {
        val obj = runCatching {
            iflyJson.parseToJsonElement(data.toString(Charsets.UTF_8))
        }.getOrNull() as? JsonObject ?: return
        val code = (obj["code"] as? JsonPrimitive)?.intOrNull ?: 0
        if (code != 0) {
            error = IOException((obj["message"] as? JsonPrimitive)?.content ?: "识别失败")
            done.countDown()
            return
        }
        val text = pgsText(obj)
        if (text != null && text != this.text) updateTranscript(text)
        val status = ((obj["data"] as? JsonObject)?.get("status") as? JsonPrimitive)?.intOrNull
        if (status == 2) done.countDown()
    }

    private fun pgsText(obj: JsonObject): String? {
        val data = obj["data"] as? JsonObject ?: return null
        val result = data["result"] as? JsonObject ?: return null
        val sn = (result["sn"] as? JsonPrimitive)?.intOrNull ?: return null
        val text = StringBuilder()
        val ws = result["ws"] as? JsonArray
        if (ws != null) {
            for (word in ws) {
                val w = word as? JsonObject ?: continue
                val cw = w["cw"] as? JsonArray ?: continue
                val first = cw.firstOrNull() as? JsonObject ?: continue
                val piece = (first["w"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (piece != null) text.append(piece)
            }
        }
        val pgs = (result["pgs"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (pgs == "rpl") {
            val rg = result["rg"] as? JsonArray
            if (rg != null && rg.size == 2) {
                val start = (rg[0] as? JsonPrimitive)?.intOrNull
                val end = (rg[1] as? JsonPrimitive)?.intOrNull
                if (start != null && end != null) {
                    val toRemove = segs.keys.filter { it in start..end }
                    toRemove.forEach { segs.remove(it) }
                }
            }
        }
        segs[sn] = text.toString()
        return segs.keys.sorted().joinToString("") { segs[it] ?: "" }
    }

    override fun finish() {
        if (cancelled) return
        joinThread(sender, 8000)
        stop.set(true)
        closeTransport()
        if (error != null && text.isEmpty()) {
            Timber.w(error, "ifly failed")
        }
        Timber.d("ifly final after %d ms text=%s", (System.nanoTime() - t0) / 1_000_000L, text)
    }

    override fun closeTransport() {
        val currentWs = ws
        ws = null
        runCatching { currentWs?.close() }
    }

    override fun close() {
        closed = true
        stop.set(true)
        closeTransport()
        joinThread(reader, 2000)
        joinThread(sender, 2000)
    }

    private fun appendBytes(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }
}
