/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import timber.log.Timber
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val QWEN_VE = "1.2.35.46"
private const val QWEN_ORIGIN = "https://www.qianwen.com"
private val QWEN_HMAC_KEY =
    "2d473b000fdb53e617446f805d4eaaacbb324bd16ee9f6d8237abd0ab79c5e48".toByteArray(Charsets.US_ASCII)
private val QWEN_AES_KEY = "a0a6237b2b735a54".toByteArray(Charsets.US_ASCII)
private const val QWEN_UA =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/17.0 Safari/605.1.15 TONGYI_DESKTOP/0.1.0 QuarkPC/ime_voice"
private const val QWEN_CHUNK = 3840
private const val QWEN_LEAD = 6400

private val qwenJson = Json { ignoreUnknownKeys = true }

private class QwenAuth {
    val ut: String
    val chid: String = "${UUID.randomUUID()}_1"
    val reqt: String = nowMs().toString()
    val sign: String

    init {
        val utdid = VoiceDeviceStore.getOrCreateQwenUtdid()
        val packed = byteArrayOf(0x4e, 0xa4.toByte()) +
                aesCbcEncrypt(QWEN_AES_KEY, QWEN_AES_KEY, utdid.toByteArray(Charsets.US_ASCII))
        ut = base64NoWrap(packed)
        val key = "$ut$QWEN_VE$chid$reqt".toByteArray(Charsets.UTF_8)
        sign = "4ea4" + hmacSha1(QWEN_HMAC_KEY, key).toHexUpper().lowercase()
    }

    fun query(): String =
        "chid=$chid&biz_id=ai_qwen_input&from=kkframenew_quark_asr" +
                "&uc_param_str=vepffrprsvchut&ut=${percentEncode(ut)}&ve=$QWEN_VE" +
                "&pf=8002&pr=qwen&fr=mac&sv=release&ch=qianwen-ime"

    fun headers(): List<Pair<String, String>> = listOf(
        "clt-acs-ut" to percentEncode(ut),
        "clt-acs-ve" to QWEN_VE,
        "clt-acs-kp" to "",
        "clt-acs-reqt" to reqt,
        "clt-acs-wsgnver" to "1",
        "clt-acs-request-params" to "chid",
        "clt-acs-sign" to sign,
        "clt-acs-caer" to "tlbe",
        "x-wpk-reqid" to chid
    )
}

class QwenSession(onPartial: (String) -> Unit) : VoiceSession(onPartial) {
    private var auth: QwenAuth? = null
    private var ws: VoiceWebSocket? = null
    private var reader: Thread? = null
    private var sender: Thread? = null
    private var sessionId = ""
    private var roundId = ""
    private var sent = 0
    private var t0 = 0L
    private val done = CountDownLatch(1)

    override fun start() {
        t0 = System.nanoTime()
        val auth = QwenAuth().also { this.auth = it }
        val url = "wss://voice-input.qianwen.com/ws/v1/voice?" + auth.query()
        val headers = listOf(
            "Cache-Control" to "no-cache",
            "User-Agent" to QWEN_UA,
            "Origin" to QWEN_ORIGIN
        ) + auth.headers()
        ws = VoiceWebSocket(url, headers)
        attach()
        reader = Thread({ readLoop() }, "qwen-reader").apply { isDaemon = true; start() }
        sender = Thread({ sendLoop() }, "qwen-sender").apply { isDaemon = true; start() }
    }

    private fun attach() {
        val reqt = nowMs().toString()
        val chid = auth!!.chid
        val asr = """{"body":{"bitDepth":"16","channel":"mono","format":"pcm","maxEndSilence":"180000","maxStartSilence":"180000","sampleRate":"16000","type":"manualStreamStop"},"chid":"$chid","header":{"clt-acs-reqt":"$reqt","ai_polish_mode":"off"},"param":{},"route":"/app/live/init"}"""
        val pipe = """{"biz_data":{},"biz_id":"ai_command","chat_client":"native","client_tm":"$reqt","endpoint_config":{},"from":"kkframenew_quark_asr","scene":"voice_input_assistant","ai_polish_mode":"off"}"""
        val packet = Pbuf()
            .s(1, "/voice_assistant/channel/attach")
            .s(2, chid)
            .kv(3, "clt-acs-reqt", reqt)
            .kv(5, "asrConfig", asr)
            .kv(5, "pipelineContext", pipe)
            .kv(5, "trigger", "local_device")
        ws!!.sendBinary(packet.bytes())
        val deadline = System.nanoTime() + 8_000_000_000L
        while (sessionId.isEmpty() && System.nanoTime() < deadline) {
            val remain = (deadline - System.nanoTime()) / 1_000_000L
            try {
                val msg = ws!!.recv(minOf(2000L, maxOf(1L, remain)))
                handle(messageBytes(msg))
            } catch (e: SocketTimeoutException) {
                continue
            }
        }
        if (sessionId.isEmpty()) throw IOException("千问连接未返回 sessionId")
    }

    private fun messageBytes(msg: VoiceWebSocket.Message): ByteArray = when (msg) {
        is VoiceWebSocket.Message.Binary -> msg.data
        is VoiceWebSocket.Message.Text -> msg.text.toByteArray(Charsets.UTF_8)
    }

    private fun base(route: String): Pbuf =
        Pbuf()
            .s(1, route)
            .s(2, auth!!.chid)
            .kv(3, "clt-acs-reqt", nowMs().toString())
            .kv(4, "roundId", roundId)
            .kv(4, "sessionId", sessionId)

    private fun sendChunk(pcm: ByteArray) {
        val audio = Pbuf().s(1, "audio").s(2, "pcm").b(3, pcm)
        val packet = base("/voice_assistant/channel/asr/send")
            .kv(5, "streamInputState", "process")
            .m(6, audio)
        ws!!.sendBinary(packet.bytes())
        sent += pcm.size
    }

    private fun complete() {
        ws!!.sendBinary(base("/voice_assistant/channel/asr/complete").bytes())
    }

    private fun sendLoop() {
        var pending = ByteArray(QWEN_LEAD)
        var nextSend = System.nanoTime()
        try {
            while (!stop.get()) {
                val audio = takeAudio()
                if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
                var offset = 0
                while (pending.size - offset >= QWEN_CHUNK) {
                    val delay = nextSend - System.nanoTime()
                    if (delay > 0 && sleepCheckingStop(delay / 1_000_000L)) return
                    sendChunk(pending.copyOfRange(offset, offset + QWEN_CHUNK))
                    offset += QWEN_CHUNK
                    nextSend = maxOf(nextSend + 120_000_000L, System.nanoTime() - 120_000_000L)
                }
                if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
                if (isReleased()) break
                if (sleepCheckingStop(10)) return
            }
            val audio = takeAudio()
            if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
            var offset = 0
            while (pending.size - offset >= QWEN_CHUNK) {
                sendChunk(pending.copyOfRange(offset, offset + QWEN_CHUNK))
                offset += QWEN_CHUNK
            }
            val remain = pending.size - offset
            if (remain > 0) {
                val tail = ByteArray(QWEN_CHUNK)
                System.arraycopy(pending, offset, tail, 0, remain)
                sendChunk(tail)
            }
            complete()
            done.await(2000, TimeUnit.MILLISECONDS)
        } catch (exc: Throwable) {
            Timber.w(exc, "qwen send error")
            error = exc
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
                    Timber.w(e, "qwen read error")
                    error = e
                }
                return
            }
            runCatching { handle(messageBytes(msg)) }
        }
    }

    private fun handle(data: ByteArray) {
        val obj = runCatching {
            qwenJson.parseToJsonElement(data.toString(Charsets.UTF_8))
        }.getOrNull() as? JsonObject ?: return
        val info = obj["data"] as? JsonObject
        if (info != null) {
            val sid = (info["sessionId"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
            if (!sid.isNullOrEmpty()) {
                if (sessionId.isEmpty()) {
                    sessionId = sid
                    roundId = (info["roundId"] as? JsonPrimitive)
                        ?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                        ?: "ro_${sid}_0"
                }
                val newRound = (info["newRoundId"] as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                if (!newRound.isNullOrEmpty()) {
                    roundId = newRound
                    done.countDown()
                    stop.set(true)
                }
            }
        }
        walk(obj)
    }

    private fun walk(value: JsonElement) {
        when (value) {
            is JsonObject -> {
                val content = value["content"] as? JsonObject
                val text = (content?.get("text") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                if (!text.isNullOrBlank()) {
                    updateTranscript(text)
                }
                for (v in value.values) walk(v)
            }
            is JsonArray -> for (v in value) walk(v)
            else -> {}
        }
    }

    override fun finish() {
        if (cancelled) return
        joinThread(sender, 6000)
        stop.set(true)
        closeTransport()
        Timber.d(
            "qwen final after %d ms text=%s",
            (System.nanoTime() - t0) / 1_000_000L, text
        )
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
