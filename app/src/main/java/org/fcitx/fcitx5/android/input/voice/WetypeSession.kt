/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val WETYPE_HOST = "wetype.weixin.qq.com"
private const val WETYPE_SIGN_KEY = "zN7rB3bL4pO8jW1o"
private val WETYPE_BOOT_KEY =
    "D4Y5U3Y2M0C0T7N4P1P7O2N6E1I2Y1U6".toByteArray(Charsets.US_ASCII)
private const val WETYPE_VERSION = "2.2.3(657)"
private const val WETYPE_OS_TYPE = "5"
private const val WETYPE_PLATFORM = "2"
private const val WETYPE_DEVICE_MODEL = "Mac16,12"
private const val WETYPE_CMD_DH = 2147483646
private const val WETYPE_CMD_UIN = 0x7FFFFDFD
private const val WETYPE_CMD_NOTIFY = 8074
private const val WETYPE_CMD_VOICE = 4548
private const val WETYPE_PACKETS_PER_REQUEST = 6
private const val WETYPE_FRAME_BYTES = 640
private const val WETYPE_LEAD = 6400

private data class WeChatReply(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray
)

private class WeChatClient {
    private var ws: VoiceWebSocket? = null
    @Volatile
    var dead = false
    private var task = 0
    var uin = "0"
    private var device = ""
    private var sessionKey: ByteArray? = null
    private var serverPublic = ""
    private var uinToken = ""

    companion object {
        fun open(): WeChatClient {
            val client = WeChatClient()
            client.ws = VoiceWebSocket(
                "wss://$WETYPE_HOST/",
                listOf("Sec-WebSocket-Protocol" to "wxws_pb")
            )
            try {
                client.handshake()
            } catch (e: Throwable) {
                client.close()
                throw e
            }
            return client
        }
    }

    private fun key(): ByteArray =
        sessionKey ?: throw IOException("微信会话密钥缺失")

    private fun handshake() {
        roundtrip("/timestamp", ByteArray(0), 0, "1", "")
        val saved = VoiceDeviceStore.getWetypeDevice()
        if (saved != null) {
            device = saved.device
            uin = saved.uin
            try {
                exchangeKey(false)
            } catch (e: Throwable) {
                register()
            }
        } else {
            register()
        }
        val latest = VoiceDeviceStore.getWetypeDevice()
        if (latest?.device != device || latest?.uin != uin) {
            VoiceDeviceStore.saveWetypeDevice(WetypeDevice(device, uin))
        }
        roundtrip("/api_v2", aesEcbEncrypt(key(), ByteArray(0)), WETYPE_CMD_NOTIFY, "1", "")
    }

    private fun exchangeKey(needUin: Boolean) {
        val (secret, publicKey) = PointOps.keypair()
        var req = Pbuf().s(1, publicKey).s(2, publicKey)
        if (needUin) req.v(3, 1)
        req = req.s(4, device)
        if (!needUin) req = req.v(5, uin.toLongOrNull() ?: 0L)
        req = req.s(7, "").s(8, WETYPE_DEVICE_MODEL).s(9, "")
        val body = request(
            "/oauth_pubkey_v2",
            aesEcbEncrypt(WETYPE_BOOT_KEY, req.bytes()),
            WETYPE_CMD_DH,
            ""
        )
        val fields = parsePb(aesEcbDecrypt(WETYPE_BOOT_KEY, body))
        val server = fields.pbString(2)
        val token = fields.pbString(4)
        if (server.isEmpty() || (needUin && token.isEmpty())) {
            throw IOException("微信密钥交换不完整")
        }
        sessionKey = PointOps.sharedX(secret, server).toByteArray(Charsets.US_ASCII)
        serverPublic = server
        uinToken = token
    }

    private fun register() {
        uin = "0"
        val body = "MAC" + "0".repeat(17 - WETYPE_DEVICE_MODEL.length) +
                WETYPE_DEVICE_MODEL + VoiceDeviceStore.randomLower(12)
        device = body + md5Upper((body + WETYPE_SIGN_KEY).toByteArray(Charsets.US_ASCII))
        exchangeKey(true)
        val req = Pbuf().s(1, device).s(2, serverPublic).s(4, uinToken)
        val token = uinToken
        val reply = request(
            "/gen_uin_v2",
            aesEcbEncrypt(key(), req.bytes()),
            WETYPE_CMD_UIN,
            token
        )
        val issued = parsePb(aesEcbDecrypt(key(), reply)).pbVarint(2)
        if (issued == null || issued == 0L) throw IOException("微信未签发 UIN")
        uin = issued.toString()
    }

    fun voice(inner: ByteArray): Pair<String, String> {
        val outer = Pbuf().b(1, inner)
        val body = aesEcbEncrypt(key(), snappyCompress(outer.bytes()))
        val reply = roundtrip("/api_v2", body, WETYPE_CMD_VOICE, "2", "")
        if (reply.status != 200 || reply.body.isEmpty()) {
            throw IOException("微信语音请求失败 ${reply.status}")
        }
        var plain = aesEcbDecrypt(key(), reply.body)
        val compress = reply.headers["Kb-CompressionType"] ?: reply.headers["CompressionType"]
        if (compress == "2") {
            plain = snappyDecompress(plain)
        }
        val top = parsePb(plain)
        val payload = top.pbBytes(1)
        val fields = parsePb(payload ?: plain)
        return fields.pbString(4) to fields.pbString(14)
    }

    private fun request(path: String, body: ByteArray, cmd: Int, token: String): ByteArray {
        val reply = roundtrip(path, body, cmd, "1", token)
        if (reply.status != 200 || reply.body.isEmpty()) {
            throw IOException("微信 $path 状态 ${reply.status}")
        }
        return reply.body
    }

    private fun roundtrip(
        path: String,
        body: ByteArray,
        cmd: Int,
        compress: String,
        token: String
    ): WeChatReply {
        try {
            return doRoundtrip(path, body, cmd, compress, token)
        } catch (e: Throwable) {
            dead = true
            throw e
        }
    }

    private fun doRoundtrip(
        path: String,
        body: ByteArray,
        cmd: Int,
        compress: String,
        token: String
    ): WeChatReply {
        val dh = cmd == WETYPE_CMD_DH
        val genUin = cmd == WETYPE_CMD_UIN
        if (!dh && !genUin) task++
        val taskId: Int = if (dh || genUin) cmd else task
        val trace = VoiceDeviceStore.randomLower(16)
        val digest = md5Upper(body)
        val ts = nowMs().toString()
        val signed = when {
            dh -> listOf(WETYPE_OS_TYPE, WETYPE_VERSION, WETYPE_PLATFORM, ts, digest, trace, cmd.toString())
            genUin -> listOf(
                WETYPE_OS_TYPE, WETYPE_VERSION, WETYPE_PLATFORM, ts, digest, token, trace, cmd.toString()
            )
            else -> listOf(
                WETYPE_OS_TYPE, WETYPE_VERSION, WETYPE_PLATFORM, cmd.toString(), "0", ts, digest,
                uin, trace, taskId.toString()
            )
        }
        val sign = sha256Upper((signed.joinToString("") + WETYPE_SIGN_KEY).toByteArray(Charsets.UTF_8))

        val headers = ArrayList<Pair<String, String>>()
        if (token.isNotEmpty()) headers.add("Kb-GenUinToken" to token)
        headers.add("Kb-Uin" to uin)
        if (dh || genUin) headers.add("Kb-DeviceCodeRestrictionV2" to "1")
        if (!dh) {
            sessionKey?.let {
                headers.add("Kb-SharedKeySuffix" to String(it, it.size - 4, 4, Charsets.US_ASCII))
            }
            headers.add("Kb-CmdId" to cmd.toString())
            headers.add("Kb-SubCmdId" to "0")
        }
        headers.addAll(
            listOf(
                "Kb-OsType" to WETYPE_OS_TYPE,
                "Kb-Version" to WETYPE_VERSION,
                "Kb-SystemVersion" to "27.0.0",
                "Kb-PackageType" to "3",
                "Use_DebugNet" to "0",
                "Kb-TimeStamp" to ts,
                "Kb-BodyMd5" to digest,
                "Kb-TraceId" to trace,
                "Kb-TaskId" to taskId.toString(),
                "Kb-Scene" to "2",
                "Kb-Sign" to sign,
                "Content-Length" to body.size.toString(),
                "Kb-CompressionType" to compress,
                "Content-Type" to "application/octet-stream",
                "HOST" to WETYPE_HOST
            )
        )
        var http = Pbuf().s(1, "POST").s(3, path).s(4, "")
        for ((k, v) in headers) {
            http = http.kv(5, k, v)
        }
        http = http.b(6, body)
        val frame = Pbuf().v(1, 0).v(2, 0).v(3, taskId).m(5, http)
        val socket = ws ?: throw IOException("微信连接已关闭")
        socket.sendBinary(frame.bytes())
        val raw = socket.recv(15_000)
        val rawBytes = when (raw) {
            is VoiceWebSocket.Message.Binary -> raw.data
            is VoiceWebSocket.Message.Text -> raw.text.toByteArray(Charsets.UTF_8)
        }
        val top = parsePb(rawBytes)
        val payload = top.pbBytes(4)
        val fields = if (payload != null) parsePb(payload) else emptyList()
        val replyHeaders = HashMap<String, String>()
        for (f in fields) {
            if (f.field == 5 || f.bytes == null) continue
            val kv = runCatching { parsePb(f.bytes) }.getOrNull() ?: continue
            if (kv.size >= 2) {
                val k = kv[0].bytes
                val v = kv[1].bytes
                if (k != null && v != null) {
                    replyHeaders[String(k, Charsets.UTF_8)] = String(v, Charsets.UTF_8)
                }
            }
        }
        return WeChatReply(
            status = (fields.pbVarint(2) ?: 0L).toInt(),
            headers = replyHeaders,
            body = fields.pbBytes(5) ?: ByteArray(0)
        )
    }

    fun close() {
        val socket = ws
        ws = null
        runCatching { socket?.close() }
    }
}

class WetypeSession(onPartial: (String) -> Unit) : VoiceSession(onPartial) {
    private var client: WeChatClient? = null
    private var opus: OpusEncoder? = null
    private var sender: Thread? = null
    @Volatile
    private var polished = ""
    @Volatile
    private var error: Throwable? = null
    private var seq = 0
    private var total = 0
    private var t0 = 0L
    private val voiceId = UUID.randomUUID().toString().replace("-", "")

    override fun start() {
        t0 = System.nanoTime()
        opus = OpusEncoder(64000)
        client = WeChatClient.open()
        sender = Thread({ sendLoop() }, "wetype-sender").apply { isDaemon = true; start() }
    }

    private fun voicePacket(payload: ByteArray?, seq: Int, isEnd: Boolean): ByteArray {
        var inner = Pbuf().s(2, voiceId)
        if (payload != null && payload.isNotEmpty()) inner = inner.b(4, payload)
        inner = inner.v(5, 5)
        if (isEnd) inner = inner.v(6, 1)
        inner = inner.v(7, seq)
        if (total > 0) inner = inner.v(11, total)
        inner = inner.v(22, 1).v(23, 1).v(24, 1)
        return inner.bytes()
    }

    private fun send(opusPayload: ByteArray?, seq: Int, isEnd: Boolean) {
        val packet = voicePacket(opusPayload, seq, isEnd)
        val (text, polishedText) = client!!.voice(packet)
        if (text.isNotEmpty()) {
            updateTranscript(text)
        }
        if (polishedText.isNotEmpty()) {
            polished = polishedText
        }
    }

    private fun upload(packets: List<ByteArray>, isEnd: Boolean) {
        seq++
        val framed = ByteArrayOutputStream()
        if (seq == 1) {
            framed.write("#!OPUS_RAW_V1".toByteArray(Charsets.US_ASCII))
            framed.write(byteArrayOf(0x02, 0x01, 0x00))
        }
        for (packet in packets) {
            val len = packet.size
            framed.write(len and 0xFF)
            framed.write((len ushr 8) and 0xFF)
            framed.write(packet)
        }
        val bytes = framed.toByteArray()
        total += bytes.size
        send(bytes, seq, isEnd)
    }

    private fun sendLoop() {
        var pending = ByteArray(WETYPE_LEAD)
        val packets = ArrayList<ByteArray>()
        try {
            val encoder = opus ?: throw IOException("opus encoder not ready")
            while (!stop.get()) {
                val audio = takeAudio()
                if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
                var offset = 0
                while (pending.size - offset >= WETYPE_FRAME_BYTES) {
                    val frame = pending.copyOfRange(offset, offset + WETYPE_FRAME_BYTES)
                    offset += WETYPE_FRAME_BYTES
                    packets.add(encoder.encode(frame))
                }
                if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
                while (packets.size >= WETYPE_PACKETS_PER_REQUEST) {
                    upload(packets.subList(0, WETYPE_PACKETS_PER_REQUEST).toList(), false)
                    repeat(WETYPE_PACKETS_PER_REQUEST) { packets.removeAt(0) }
                }
                if (isReleased()) break
                if (sleepCheckingStop(10)) return
            }
            val audio = takeAudio()
            if (audio.isNotEmpty()) pending = appendBytes(pending, audio)
            var offset = 0
            while (pending.size - offset >= WETYPE_FRAME_BYTES) {
                val frame = pending.copyOfRange(offset, offset + WETYPE_FRAME_BYTES)
                offset += WETYPE_FRAME_BYTES
                packets.add(encoder.encode(frame))
            }
            while (packets.size >= WETYPE_PACKETS_PER_REQUEST) {
                upload(packets.subList(0, WETYPE_PACKETS_PER_REQUEST).toList(), false)
                repeat(WETYPE_PACKETS_PER_REQUEST) { packets.removeAt(0) }
            }
            upload(packets.toList(), true)
            for (i in 0 until 8) {
                if (polished.isNotEmpty()) break
                if (sleepCheckingStop(250)) return
                send(null, 0, true)
            }
            Timber.d("wetype done %d ms", (System.nanoTime() - t0) / 1_000_000L)
        } catch (exc: Throwable) {
            error = exc
            Timber.w(exc, "wetype error")
        } finally {
            stop.set(true)
        }
    }

    override fun finish() {
        if (cancelled) return
        joinThread(sender, 10_000)
        stop.set(true)
        closeTransport()
        if (polished.isNotEmpty()) text = polished
        if (error != null && text.isEmpty()) {
            Timber.w(error, "wetype failed")
        }
        Timber.d("wetype final after %d ms text=%s", (System.nanoTime() - t0) / 1_000_000L, text)
    }

    override fun closeTransport() {
        val current = client
        client = null
        runCatching { current?.close() }
    }

    override fun close() {
        closed = true
        stop.set(true)
        closeTransport()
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
