/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.Deflater

private const val BAIDU_HOST = "vse.baidu.com"
private const val BAIDU_BASE = "/v2"
private const val BAIDU_VER = "4.8.3.285"
private const val BAIDU_PID = 597
private const val BAIDU_KEY = "com.baidu.input_nlu"
private const val BAIDU_APP = "com.baidu.input"
private const val BAIDU_PACK = 8
private const val BAIDU_FRAME = 640
private const val BAIDU_LEAD = 6400
private val BAIDU_REALTIME_LOG =
    """{"realtime-log":"INPUT&a1&13.3.16.2&0&com.baidu.input"}""".toByteArray(Charsets.UTF_8)
private val baiduJson = Json { ignoreUnknownKeys = true }

private val baiduHttpClient: OkHttpClient by lazy {
    voiceHttpClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
}

private fun baiduPkt(type: Int, payload: ByteArray): ByteArray {
    val buf = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(payload.size + 1)
    buf.put(type.toByte())
    buf.put(payload)
    return buf.array()
}

private fun baiduStartPkt(sn: String, cuid: String): ByteArray {
    val obj = buildJsonObject {
        put("key", BAIDU_KEY)
        put("appid", BAIDU_PID)
        put("pam", "")
        put("vp_pam", "")
        put("wwd", "")
        put("ctl", """{"s_wake":true,"s_sdk_vad_mode":1,"s_link_switch":"ws"}""")
        put("cuid", cuid)
        put("sdk_vad_mode", 0)
        put("pfm", "")
        put("ver", BAIDU_VER)
        put("use_mapping", 0)
        put("map_multi_info", "")
        put("pid", BAIDU_PID)
        put("smr", 16000)
        put("trig", 0)
        put("enable_combined_tts", 1)
        put("sn", sn)
        put("lsn", sn)
        put("rgn_id", "")
        put("app", BAIDU_APP)
        put("offline_auth_ctrl", 0)
        put("cid", 0)
        put("prop_list", buildJsonArray { add(10005) })
        put("debug", 0)
        put("msn", sn)
        put("crt", 0)
        put("dep", """{"pkg":"com.apple.mobilenotes"}""")
        put("cookie", "")
        put("masr", 0)
        put("midx", 1)
        put("fun", 537198592)
    }
    val raw = obj.toString().toByteArray(Charsets.UTF_8)
    val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
    deflater.setInput(raw)
    deflater.finish()
    val deflated = ByteArrayOutputStream()
    val chunk = ByteArray(4096)
    while (!deflater.finished()) {
        val n = deflater.deflate(chunk)
        if (n > 0) deflated.write(chunk, 0, n)
    }
    deflater.end()
    val crc = CRC32().apply { update(raw) }.value.toInt()
    val tail = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(crc)
        .putInt(raw.size)
        .array()
    val payload = ByteArrayOutputStream()
    payload.write("u{".toByteArray(Charsets.US_ASCII))
    payload.write(byteArrayOf(8, 0, 0, 0, 0, 0, 0, 3))
    payload.write(deflated.toByteArray())
    payload.write(tail)
    return baiduPkt(0, payload.toByteArray())
}

private class BaiduUploadBody(
    private val queue: LinkedBlockingQueue<ByteArray>
) : RequestBody() {
    override fun contentType() = "application/octet-stream".toMediaType()

    override fun contentLength() = -1L

    override fun writeTo(sink: BufferedSink) {
        while (true) {
            val data = try {
                queue.poll(120, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } ?: continue
            if (data.isEmpty()) return
            sink.write(data)
            sink.flush()
        }
    }

    override fun isOneShot(): Boolean = true
}

class BaiduSession(onPartial: (String) -> Unit) : VoiceSession(onPartial) {
    private val sn = UUID.randomUUID().toString().replace("-", "")
    private var cuid = ""
    private var downCall: Call? = null
    private var upCall: Call? = null
    private var downResponse: Response? = null
    private var downThread: Thread? = null
    private var upThread: Thread? = null
    private var sender: Thread? = null
    private var opus: OpusEncoder? = null
    @Volatile
    private var error: Throwable? = null
    private val done = CountDownLatch(1)
    private val uploadQueue = LinkedBlockingQueue<ByteArray>()
    private val uploadEnded = AtomicBoolean(false)
    private var sent = 0
    private var t0 = 0L

    override fun start() {
        t0 = System.nanoTime()
        cuid = VoiceDeviceStore.getOrCreateBaiduCuid()
        uploadQueue.offer(baiduStartPkt(sn, cuid))
        uploadQueue.offer(baiduPkt(5, BAIDU_REALTIME_LOG))

        downThread = Thread({ runDownload() }, "baidu-down").apply { isDaemon = true; start() }
        upThread = Thread({ runUpload() }, "baidu-up").apply { isDaemon = true; start() }
        sender = Thread({ sendLoop() }, "baidu-sender").apply { isDaemon = true; start() }
    }

    private fun runDownload() {
        try {
            val req = Request.Builder()
                .url("https://$BAIDU_HOST$BAIDU_BASE/down?sn=$sn")
                .header("Content-Type", "text/json")
                .header("Accept-Encoding", "identity")
                .post(ByteArray(0).toRequestBody("text/json".toMediaType()))
                .build()
            val call = baiduHttpClient.newCall(req)
            downCall = call
            if (cancelled || closed) {
                call.cancel()
                return
            }
            val response = call.execute()
            downResponse = response
            if (!response.isSuccessful) {
                throw IOException("百度下行 HTTP ${response.code}")
            }
            val input = response.body?.byteStream() ?: throw IOException("百度下行无响应体")
            val head = ByteArray(4)
            while (!stop.get()) {
                readFully(input, head)
                val n = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt()
                if (n <= 0 || n > 1_000_000) throw IOException("百度下行帧长度异常")
                val frame = ByteArray(n)
                readFully(input, frame)
                handleFrame(frame[0].toInt() and 0xFF, frame.copyOfRange(1, frame.size))
                if (done.count == 0L) break
            }
        } catch (exc: Throwable) {
            if (!stop.get() && !closed && !cancelled) {
                error = exc
                Timber.w(exc, "baidu read error")
            }
        } finally {
            done.countDown()
        }
    }

    private fun runUpload() {
        try {
            val body = BaiduUploadBody(uploadQueue)
            val req = Request.Builder()
                .url("https://$BAIDU_HOST$BAIDU_BASE/up?sn=$sn")
                .header("Content-Type", "application/octet-stream")
                .post(body)
                .build()
            val call = baiduHttpClient.newCall(req)
            upCall = call
            if (cancelled || closed) {
                call.cancel()
                return
            }
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    if (error == null) error = IOException("百度上行 HTTP ${response.code}")
                    done.countDown()
                }
            }
        } catch (exc: Throwable) {
            if (!stop.get() && !closed && !cancelled) {
                if (error == null) error = exc
                done.countDown()
                Timber.w(exc, "baidu up error")
            }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n < 0) throw EOFException("百度下行关闭")
            offset += n
        }
    }

    private fun handleFrame(typ: Int, body: ByteArray) {
        if (typ == 243 || typ == 244 || body.isEmpty()) {
            if (typ == 243) done.countDown()
            return
        }
        val obj = runCatching {
            baiduJson.parseToJsonElement(body.toString(Charsets.UTF_8))
        }.getOrNull() as? JsonObject ?: return
        val result = obj["result"] as? JsonObject
        val words = result?.get("word") as? JsonArray
        val first = words?.firstOrNull() as? JsonPrimitive
        if (first != null && first.isString && first.content.isNotEmpty() && first.content != text) {
            updateTranscript(first.content)
        }
        val errNo = (obj["err_no"] as? JsonPrimitive)?.intOrNull ?: 0
        if (errNo != 0 && text.isEmpty()) {
            error = IOException((obj["err_msg"] as? JsonPrimitive)?.content ?: "识别失败")
            done.countDown()
        }
        val resultType = (obj["result_type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (resultType == "TS_RESULT_TYPE_ONEBSET") {
            done.countDown()
        }
    }

    private fun writeUp(data: ByteArray) {
        uploadQueue.offer(data)
    }

    private fun endUpload() {
        if (uploadEnded.compareAndSet(false, true)) {
            uploadQueue.offer(ByteArray(0))
        }
    }

    private fun sendBatch(batch: List<ByteArray>, first: Boolean) {
        val payload = ByteArrayOutputStream()
        if (first) payload.write(byteArrayOf(0x44, 0x00, 0x00, 0x00))
        for (packet in batch) payload.write(packet)
        writeUp(baiduPkt(1, payload.toByteArray()))
    }

    private fun encodeBaidu(pcm: ByteArray, encoder: OpusEncoder): ByteArray {
        val data = encoder.encode(pcm)
        val header = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
            .putInt(data.size)
            .putInt(0)
            .array()
        val out = ByteArray(8 + data.size)
        System.arraycopy(header, 0, out, 0, 8)
        System.arraycopy(data, 0, out, 8, data.size)
        return out
    }

    private fun sendLoop() {
        var pending = ByteArray(BAIDU_LEAD)
        var nextSend = System.nanoTime()
        var first = true
        var frames = 0
        val batch = ArrayList<ByteArray>()
        var encoder: OpusEncoder? = null
        try {
            val enc = OpusEncoder(32000)
            encoder = enc
            opus = enc
            while (!stop.get()) {
                val audio = takeAudio()
                if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
                var offset = 0
                while (pending.size - offset >= BAIDU_FRAME) {
                    val frame = pending.copyOfRange(offset, offset + BAIDU_FRAME)
                    offset += BAIDU_FRAME
                    batch.add(encodeBaidu(frame, enc))
                    frames++
                    if (batch.size >= BAIDU_PACK) {
                        val delay = nextSend - System.nanoTime()
                        if (delay > 0 && sleepCheckingStop(delay / 1_000_000L)) return
                        sendBatch(batch, first)
                        first = false
                        batch.clear()
                        sent += frames * BAIDU_FRAME
                        frames = 0
                        nextSend = maxOf(nextSend + 160_000_000L, System.nanoTime() - 160_000_000L)
                    }
                }
                if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
                if (isReleased()) break
                if (sleepCheckingStop(10)) return
            }
            val audio = takeAudio()
            if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
            var offset = 0
            while (pending.size - offset >= BAIDU_FRAME) {
                val frame = pending.copyOfRange(offset, offset + BAIDU_FRAME)
                offset += BAIDU_FRAME
                batch.add(encodeBaidu(frame, enc))
            }
            val remain = pending.size - offset
            if (remain > 0) {
                val tail = ByteArray(BAIDU_FRAME)
                System.arraycopy(pending, offset, tail, 0, remain)
                batch.add(encodeBaidu(tail, enc))
            }
            while (batch.size >= BAIDU_PACK) {
                sendBatch(batch.subList(0, BAIDU_PACK).toList(), first)
                first = false
                repeat(BAIDU_PACK) { batch.removeAt(0) }
            }
            if (batch.isNotEmpty()) {
                sendBatch(batch.toList(), first)
            }
            writeUp(baiduPkt(9, ByteArray(0)))
            writeUp(baiduPkt(7, ByteArray(0)))
            endUpload()
            done.await(8000, TimeUnit.MILLISECONDS)
        } catch (exc: Throwable) {
            error = exc
            Timber.w(exc, "baidu send error")
        } finally {
            encoder?.close()
            stop.set(true)
        }
    }

    override fun finish() {
        if (cancelled) return
        joinThread(sender, 12_000)
        stop.set(true)
        closeTransport()
        if (error != null && text.isEmpty()) {
            Timber.w(error, "baidu failed")
        }
        Timber.d("baidu final after %d ms text=%s", (System.nanoTime() - t0) / 1_000_000L, text)
    }

    override fun closeTransport() {
        runCatching { downCall?.cancel() }
        runCatching { upCall?.cancel() }
        runCatching { downResponse?.close() }
        downResponse = null
        endUpload()
    }

    override fun close() {
        closed = true
        stop.set(true)
        closeTransport()
        joinThread(downThread, 2000)
        joinThread(upThread, 2000)
        joinThread(sender, 2000)
        val encoder = opus
        opus = null
        runCatching { encoder?.close() }
    }

    private fun appendBytes(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }
}
