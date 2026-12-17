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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

private const val DOUBAO_WS_URL = "wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws"
private const val DOUBAO_APP_ID = "401734"
private const val DOUBAO_OK = 20000000
private const val DOUBAO_APP_KEY = "OrnqKvSSrs"
private const val DOUBAO_FIRST = 1
private const val DOUBAO_MIDDLE = 3
private const val DOUBAO_LAST = 9
private const val DOUBAO_FRAME = 640

private val DOUBAO_PHONES = listOf(
    DoubaoPhone("google", "Pixel 7 Pro", "16", "36", "BP2A.250605.031.A2", "1080*2340", "420"),
    DoubaoPhone("google", "Pixel 8", "15", "35", "AP4A.250205.002", "1080*2400", "420"),
    DoubaoPhone("google", "Pixel 9", "15", "35", "AP4A.250205.002", "1080*2424", "420"),
    DoubaoPhone("google", "Pixel 6", "14", "34", "AP2A.240805.005", "1080*2400", "420"),
    DoubaoPhone("samsung", "SM-S9210", "14", "34", "UP1A.231005.007", "1080*2340", "480"),
    DoubaoPhone("samsung", "SM-S9280", "14", "34", "UP1A.231005.007", "1080*2340", "450"),
    DoubaoPhone("samsung", "SM-S9180", "14", "34", "UP1A.231005.007", "1080*2316", "450"),
    DoubaoPhone("Xiaomi", "23127PN0CC", "14", "34", "UKQ1.230804.001", "1200*2670", "440"),
    DoubaoPhone("Xiaomi", "2211133C", "14", "34", "UKQ1.230804.001", "1080*2400", "440"),
    DoubaoPhone("Xiaomi", "24129PN74C", "15", "35", "AQ3A.240912.001", "1200*2670", "440"),
    DoubaoPhone("Redmi", "23090RA98C", "14", "34", "UKQ1.231003.002", "1220*2712", "440"),
    DoubaoPhone("Redmi", "23113RKC6C", "14", "34", "UKQ1.231003.002", "1440*3200", "560"),
    DoubaoPhone("vivo", "V2309A", "14", "34", "UP1A.231005.007", "1260*2800", "480"),
    DoubaoPhone("vivo", "V2324A", "14", "34", "UP1A.231005.007", "1260*2800", "480"),
    DoubaoPhone("OPPO", "PHZ110", "14", "34", "UKQ1.231108.001", "1264*2780", "480"),
    DoubaoPhone("OnePlus", "PJD110", "14", "34", "UKQ1.230924.001", "1440*3168", "560"),
    DoubaoPhone("OnePlus", "PJE110", "14", "34", "UKQ1.230924.001", "1264*2780", "480")
)

private val json = Json { ignoreUnknownKeys = true }

private fun doubaoUa(phone: DoubaoPhone): String =
    "com.bytedance.android.doubaoime/100406010 (Linux; U; Android ${phone.os}; en_US; " +
            "${phone.model}; Build/${phone.build}; Cronet/TTNetVersion:94cf429a 2025-11-17 " +
            "QuicVersion:1f89f732 2025-05-08"

private fun doubaoParams(phone: DoubaoPhone): List<Pair<String, String>> = listOf(
    "aid" to DOUBAO_APP_ID,
    "app_name" to "oime",
    "channel" to "official",
    "version_code" to "100406010",
    "version_name" to "1.4.6",
    "manifest_version_code" to "100406010",
    "update_version_code" to "100406010",
    "package" to "com.bytedance.android.doubaoime",
    "device_platform" to "android",
    "os" to "android",
    "os_api" to phone.api,
    "os_version" to phone.os,
    "device_type" to phone.model,
    "device_brand" to phone.brand,
    "device_model" to phone.model,
    "resolution" to phone.resolution,
    "dpi" to phone.dpi,
    "language" to "zh",
    "timezone" to "8",
    "access" to "wifi",
    "rom" to phone.build,
    "rom_version" to phone.build
)

private fun doubaoRegister(): DoubaoDevice {
    val phone = DOUBAO_PHONES[Random.nextInt(DOUBAO_PHONES.size)]
    val cdid = UUID.randomUUID().toString()
    val now = nowMs().toString()
    val params = doubaoParams(phone)
    val header = buildJsonObject {
        params.forEach { (k, v) -> put(k, v) }
        put("device_id", 0)
        put("install_id", 0)
        put("cdid", cdid)
        put("openudid", java.lang.Long.toHexString(Random.nextLong()).padStart(16, '0'))
        put("clientudid", UUID.randomUUID().toString())
        put("region", "CN")
        put("tz_name", "Asia/Shanghai")
        put("tz_offset", 28800)
        put("sim_region", "cn")
        put("carrier_region", "cn")
        put("cpu_abi", "arm64-v8a")
        put("build_serial", "unknown")
        put("not_request_sender", 0)
        put("sig_hash", "")
        put("google_aid", "")
        put("mc", "")
        put("serial_number", "")
    }
    val body = buildJsonObject {
        put("magic_tag", "ss_app_log")
        put("header", header)
        put("_gen_time", now.toLong())
    }.toString()
    val query = params.joinToString("&") {
        "${percentEncode(it.first)}=${percentEncode(it.second)}"
    } + "&ssmix=a&_rticket=$now&cdid=$cdid&ac=wifi"
    val url = "https://log-klink.zijieapi.com/service/2/device_register/?$query"
    val request = Request.Builder()
        .url(url)
        .header("User-Agent", doubaoUa(phone))
        .post(body.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
        .build()
    voiceHttpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException("豆包设备注册 HTTP ${response.code}")
        val obj = Json.parseToJsonElement(response.body!!.string()) as? JsonObject
            ?: throw IOException("豆包设备注册响应无效")
        val didElem = obj["device_id_str"] ?: obj["device_id"]
        val did = (didElem as? JsonPrimitive)?.content ?: ""
        if (did.isEmpty() || did == "0") throw IOException("豆包设备注册被拒绝")
        val device = DoubaoDevice(did, phone)
        VoiceDeviceStore.saveDoubaoDevice(device)
        return device
    }
}

private fun doubaoRequest(
    token: String,
    method: String,
    payload: String = "",
    audio: ByteArray = ByteArray(0),
    rid: String = "",
    frame: Int = 0
): ByteArray {
    val pb = Pbuf()
    if (token.isNotEmpty()) pb.s(2, token)
    pb.s(3, "ASR").s(5, method)
    if (payload.isNotEmpty()) pb.s(6, payload)
    if (audio.isNotEmpty()) pb.b(7, audio)
    pb.s(8, rid)
    if (frame != 0) pb.v(9, frame)
    return pb.bytes()
}

private data class DoubaoResponse(
    val event: String,
    val status: Int,
    val message: String,
    val result: String
)

private fun parseDoubaoResponse(data: ByteArray): DoubaoResponse {
    val fields = parsePb(data)
    val rawStatus = fields.pbVarint(5) ?: 0L
    val status = if (rawStatus >= (1L shl 31)) {
        (rawStatus - (1L shl 32)).toInt()
    } else {
        rawStatus.toInt()
    }
    return DoubaoResponse(
        event = fields.pbString(4),
        status = status,
        message = fields.pbString(6),
        result = fields.pbString(7)
    )
}

private fun isCjk(ch: Char): Boolean {
    val code = ch.code
    return code in 0x2E80..0x9FFF || code in 0xF900..0xFAFF || code in 0xFF00..0xFFEF
}

private fun joinSentences(parts: List<String>): String {
    val sb = StringBuilder()
    for (text in parts) {
        if (text.isEmpty()) continue
        if (sb.isNotEmpty() && !isCjk(sb[sb.length - 1]) && !isCjk(text[0])) {
            sb.append(' ')
        }
        sb.append(text)
    }
    return sb.toString()
}

class DoubaoApiSession(onPartial: (String) -> Unit) : VoiceSession(onPartial) {
    private var ws: VoiceWebSocket? = null
    private var reader: Thread? = null
    private var sender: Thread? = null
    private var rid = ""
    private val sentences = mutableMapOf<Int, String>()
    private var current = ""
    private var nextIndex = 0
    @Volatile
    private var error: Throwable? = null
    private val done = CountDownLatch(1)
    private var sent = 0
    private var t0 = 0L

    private fun loadDevice(): DoubaoDevice =
        VoiceDeviceStore.getDoubaoDevice() ?: doubaoRegister()

    override fun start() {
        t0 = System.nanoTime()
        try {
            handshake()
        } catch (first: Throwable) {
            Timber.w(first, "doubao api handshake failed, retry with new device")
            VoiceDeviceStore.clearDoubaoDevice()
            closeTransport()
            handshake()
        }
        reader = Thread({ readLoop() }, "doubao-reader").apply { isDaemon = true; start() }
        sender = Thread({ sendLoop() }, "doubao-sender").apply { isDaemon = true; start() }
    }

    private fun handshake() {
        val device = loadDevice()
        val url = "$DOUBAO_WS_URL?aid=$DOUBAO_APP_ID&device_id=${percentEncode(device.did)}"
        ws = VoiceWebSocket(
            url,
            listOf(
                "User-Agent" to doubaoUa(device.phone),
                "proto-version" to "v2",
                "x-custom-keepalive" to "true"
            )
        )
        rid = UUID.randomUUID().toString()
        ws!!.sendBinary(doubaoRequest(DOUBAO_APP_KEY, "StartTask", rid = rid))
        expect("TaskStarted")
        val session = buildJsonObject {
            put("audio_info", buildJsonObject {
                put("channel", 1)
                put("format", "speech_opus")
                put("sample_rate", 16000)
            })
            put("enable_punctuation", true)
            put("enable_speech_rejection", true)
            put("extra", buildJsonObject {
                put("app_name", "oime")
                put("cell_compress_rate", 8)
                put("did", device.did)
                put("enable_asr_threepass", false)
                put("enable_asr_twopass", true)
                put("input_mode", "stream")
            })
        }.toString()
        ws!!.sendBinary(doubaoRequest(DOUBAO_APP_KEY, "StartSession", session, rid = rid))
        expect("SessionStarted")
    }

    private fun expect(event: String) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            val remain = (deadline - System.nanoTime()) / 1_000_000L
            if (remain <= 0) throw IOException("豆包 $event 超时")
            val msg = ws!!.recv(remain)
            val data = when (msg) {
                is VoiceWebSocket.Message.Binary -> msg.data
                is VoiceWebSocket.Message.Text -> msg.text.toByteArray(Charsets.UTF_8)
            }
            val resp = parseDoubaoResponse(data)
            if (resp.event.endsWith("Failed")) {
                throw IOException("豆包 ${resp.event} ${resp.status} ${resp.message}")
            }
            if (resp.event == event) {
                if (resp.status != DOUBAO_OK) {
                    throw IOException("豆包 $event ${resp.status} ${resp.message}")
                }
                return
            }
        }
    }

    private fun meta(index: Int, ts0: Long): String = buildJsonObject {
        put("extra", buildJsonObject {})
        put("timestamp_ms", ts0 + index * 20L)
    }.toString()

    private fun sendLoop() {
        var pending = ByteArray(0)
        var nextSend = System.nanoTime()
        var encoder: OpusEncoder? = null
        var index = 0
        val ts0 = nowMs()
        try {
            val enc = OpusEncoder(16000)
            encoder = enc
            while (!stop.get()) {
                pending = appendBytes(pending, takeAudio())
                var offset = 0
                while (pending.size - offset >= DOUBAO_FRAME) {
                    val delay = nextSend - System.nanoTime()
                    if (delay > 0 && sleepCheckingStop(delay / 1_000_000L)) return
                    val frame = pending.copyOfRange(offset, offset + DOUBAO_FRAME)
                    offset += DOUBAO_FRAME
                    val packet = enc.encode(frame)
                    val kind = if (index == 0) DOUBAO_FIRST else DOUBAO_MIDDLE
                    ws!!.sendBinary(
                        doubaoRequest(
                            "", "TaskRequest", meta(index, ts0), packet, rid, kind
                        )
                    )
                    index++
                    sent += frame.size
                    nextSend = maxOf(nextSend + 20_000_000L, System.nanoTime() - 20_000_000L)
                }
                if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
                if (isReleased()) break
                if (sleepCheckingStop(10)) return
            }
            pending = appendBytes(pending, takeAudio())
            var offset = 0
            while (pending.size - offset >= DOUBAO_FRAME) {
                val frame = pending.copyOfRange(offset, offset + DOUBAO_FRAME)
                offset += DOUBAO_FRAME
                val packet = enc.encode(frame)
                val kind = if (index == 0) DOUBAO_FIRST else DOUBAO_MIDDLE
                ws!!.sendBinary(
                    doubaoRequest("", "TaskRequest", meta(index, ts0), packet, rid, kind)
                )
                index++
            }
            val remain = pending.size - offset
            if (remain > 0) {
                val tail = ByteArray(DOUBAO_FRAME)
                System.arraycopy(pending, offset, tail, 0, remain)
                val packet = enc.encode(tail)
                val kind = if (index == 0) DOUBAO_FIRST else DOUBAO_MIDDLE
                ws!!.sendBinary(
                    doubaoRequest("", "TaskRequest", meta(index, ts0), packet, rid, kind)
                )
                index++
            }
            ws!!.sendBinary(
                doubaoRequest("", "TaskRequest", meta(index, ts0), ByteArray(0), rid, DOUBAO_LAST)
            )
            ws!!.sendBinary(doubaoRequest(DOUBAO_APP_KEY, "FinishSession", rid = rid))
            val waitMs = 10_000L + index * 5L
            done.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (exc: Throwable) {
            error = exc
            Timber.w(exc, "doubao api send error")
        } finally {
            encoder?.close()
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
                if (!stop.get() && !closed && !cancelled) error = e
                return
            }
            val data = when (msg) {
                is VoiceWebSocket.Message.Binary -> msg.data
                is VoiceWebSocket.Message.Text -> msg.text.toByteArray(Charsets.UTF_8)
            }
            val resp = runCatching { parseDoubaoResponse(data) }.getOrNull() ?: continue
            if (resp.result.isNotEmpty()) {
                val text = updateText(resp.result)
                if (text != null && text != this.text) {
                    updateTranscript(text)
                }
            }
            if (resp.event.endsWith("Failed")) {
                error = IOException("豆包 ${resp.event} ${resp.status} ${resp.message}")
                done.countDown()
                return
            }
            if (resp.event == "SessionFinished") {
                done.countDown()
                return
            }
        }
    }

    private fun updateText(raw: String): String? {
        val obj = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return null
        val results = obj["results"] as? JsonArray ?: return null
        if (results.none { it is JsonObject && it.containsKey("index") }) {
            val first = results.firstOrNull() as? JsonObject ?: return null
            val text = (first["text"] as? JsonPrimitive)?.content
            if (text.isNullOrEmpty()) return null
            sentences.clear()
            current = text
            return text
        }
        for (element in results) {
            val result = element as? JsonObject ?: continue
            val text = (result["text"] as? JsonPrimitive)?.content
            if (text.isNullOrEmpty()) continue
            val extra = result["extra"] as? JsonObject
            val nonstream = (extra?.get("nonstream_result") as? JsonPrimitive)?.booleanOrNull == true
            val isInterim = (result["is_interim"] as? JsonPrimitive)?.booleanOrNull
            val vadFinished = (result["is_vad_finished"] as? JsonPrimitive)?.booleanOrNull
            val fin = nonstream || (isInterim == false && vadFinished == true)
            if (fin) {
                val idx = (result["index"] as? JsonPrimitive)?.intOrNull ?: nextIndex
                sentences[idx] = text
                nextIndex = maxOf(nextIndex, idx + 1)
                current = ""
            } else {
                current = text
            }
        }
        val parts = sentences.keys.sorted().mapNotNull { sentences[it] }.toMutableList()
        if (current.isNotEmpty()) parts.add(current)
        return joinSentences(parts)
    }

    override fun finish() {
        if (cancelled) return
        joinThread(sender, 15_000)
        stop.set(true)
        closeTransport()
        val parts = sentences.keys.sorted().mapNotNull { sentences[it] }.toMutableList()
        if (current.isNotEmpty()) parts.add(current)
        val final = joinSentences(parts)
        if (final.isNotEmpty()) text = final
        if (error != null && text.isEmpty()) {
            Timber.w(error, "doubao api failed")
            VoiceDeviceStore.clearDoubaoDevice()
        }
        Timber.d("doubao api final after %d ms text=%s", (System.nanoTime() - t0) / 1_000_000L, text)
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
        if (b.isEmpty()) return a
        if (a.isEmpty()) return b
        val out = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }
}
