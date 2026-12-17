/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ---------------------------------------------------------------- protobuf

class Pbuf {
    private val out = ByteArrayOutputStream()

    private fun writeVarint(value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
    }

    fun v(field: Int, value: Int): Pbuf = v(field, value.toLong())

    fun v(field: Int, value: Long): Pbuf {
        writeVarint((field shl 3).toLong())
        writeVarint(value)
        return this
    }

    fun b(field: Int, value: ByteArray): Pbuf {
        writeVarint(((field shl 3) or 2).toLong())
        writeVarint(value.size.toLong())
        out.write(value)
        return this
    }

    fun s(field: Int, text: String): Pbuf = b(field, text.toByteArray(Charsets.UTF_8))

    fun m(field: Int, sub: Pbuf): Pbuf = b(field, sub.bytes())

    fun kv(field: Int, key: String, value: String): Pbuf =
        m(field, Pbuf().s(1, key).s(2, value))

    fun bytes(): ByteArray = out.toByteArray()
}

data class PbField(val field: Int, val varint: Long? = null, val bytes: ByteArray? = null)

fun parsePb(buf: ByteArray): List<PbField> {
    val out = ArrayList<PbField>()
    var i = 0
    fun readVarint(): Long {
        var value = 0L
        var shift = 0
        while (true) {
            if (i >= buf.size || shift >= 64) {
                throw IllegalArgumentException("protobuf varint truncated")
            }
            val b = buf[i].toInt() and 0xFF
            i++
            value = value or ((b and 0x7F).toLong() shl shift)
            if (b < 0x80) return value
            shift += 7
        }
    }

    while (i < buf.size) {
        val tag = readVarint().toInt()
        val field = tag ushr 3
        when (tag and 7) {
            0 -> out.add(PbField(field, varint = readVarint()))
            1 -> {
                i += 8
                if (i > buf.size) throw IllegalArgumentException("protobuf field truncated")
                out.add(PbField(field))
            }
            5 -> {
                i += 4
                if (i > buf.size) throw IllegalArgumentException("protobuf field truncated")
                out.add(PbField(field))
            }
            2 -> {
                val n = readVarint().toInt()
                if (n < 0 || i + n > buf.size) {
                    throw IllegalArgumentException("protobuf field truncated")
                }
                out.add(PbField(field, bytes = buf.copyOfRange(i, i + n)))
                i += n
            }
            else -> throw IllegalArgumentException("unsupported protobuf wire type")
        }
    }
    return out
}

fun List<PbField>.pbVarint(field: Int): Long? =
    firstOrNull { it.field == field }?.varint

fun List<PbField>.pbBytes(field: Int): ByteArray? =
    firstOrNull { it.field == field }?.bytes

fun List<PbField>.pbString(field: Int): String =
    pbBytes(field)?.toString(Charsets.UTF_8) ?: ""

// ------------------------------------------------------------------- snappy

fun snappyCompress(data: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    writeUvarint(out, data.size.toLong())
    var i = 0
    while (i < data.size) {
        val n = minOf(60, data.size - i)
        out.write((n - 1) shl 2)
        out.write(data, i, n)
        i += n
    }
    return out.toByteArray()
}

private fun writeUvarint(out: ByteArrayOutputStream, value: Long) {
    var v = value
    while (v >= 0x80) {
        out.write(((v and 0x7F) or 0x80).toInt())
        v = v ushr 7
    }
    out.write(v.toInt())
}

fun snappyDecompress(buf: ByteArray): ByteArray {
    var i = 0

    fun byte(): Int {
        if (i >= buf.size) throw IllegalArgumentException("snappy truncated")
        return buf[i++].toInt() and 0xFF
    }

    var length = 0L
    var shift = 0
    while (true) {
        val b = byte()
        length = length or ((b and 0x7F).toLong() shl shift)
        if (b < 0x80) break
        shift += 7
        if (shift >= 64) throw IllegalArgumentException("snappy length overflow")
    }
    if (length < 0 || length > Int.MAX_VALUE) {
        throw IllegalArgumentException("snappy length overflow")
    }
    val expected = length.toInt()
    val out = ByteArray(expected)
    var outPos = 0
    while (i < buf.size) {
        val tag = byte()
        when (tag and 3) {
            0 -> {
                var n = tag ushr 2
                if (n >= 60) {
                    val width = n - 59
                    n = 0
                    for (k in 0 until width) n = n or (byte() shl (8 * k))
                }
                n += 1
                if (i + n > buf.size || outPos + n > expected) {
                    throw IllegalArgumentException("snappy literal overflow")
                }
                System.arraycopy(buf, i, out, outPos, n)
                i += n
                outPos += n
            }
            1 -> {
                val off = ((tag ushr 5) shl 8) or byte()
                val n = ((tag ushr 2) and 7) + 4
                outPos = copySnappy(out, outPos, off, n, expected)
            }
            2 -> {
                val off = byte() or (byte() shl 8)
                val n = (tag ushr 2) + 1
                outPos = copySnappy(out, outPos, off, n, expected)
            }
            else -> {
                var off = 0
                for (k in 0 until 4) off = off or (byte() shl (8 * k))
                val n = (tag ushr 2) + 1
                outPos = copySnappy(out, outPos, off, n, expected)
            }
        }
    }
    if (outPos != expected) throw IllegalArgumentException("snappy length mismatch")
    return out
}

private fun copySnappy(out: ByteArray, outPos: Int, offset: Int, count: Int, expected: Int): Int {
    if (offset <= 0 || offset > outPos || outPos + count > expected) {
        throw IllegalArgumentException("snappy copy overflow")
    }
    var pos = outPos
    repeat(count) {
        out[pos] = out[pos - offset]
        pos++
    }
    return pos
}

// ---------------------------------------------------------------- crypto

private fun cipher(algo: String, mode: Int, key: ByteArray, iv: ByteArray?, data: ByteArray): ByteArray {
    val c = Cipher.getInstance(algo)
    val keySpec = SecretKeySpec(key, "AES")
    if (iv != null) {
        c.init(mode, keySpec, IvParameterSpec(iv))
    } else {
        c.init(mode, keySpec)
    }
    return c.doFinal(data)
}

fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray =
    cipher("AES/ECB/PKCS5Padding", Cipher.ENCRYPT_MODE, key, null, data)

fun aesEcbDecrypt(key: ByteArray, data: ByteArray): ByteArray =
    cipher("AES/ECB/PKCS5Padding", Cipher.DECRYPT_MODE, key, null, data)

fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
    cipher("AES/CBC/PKCS5Padding", Cipher.ENCRYPT_MODE, key, iv, data)

fun ByteArray.toHexUpper(): String = buildString(size * 2) {
    for (b in this@toHexUpper) {
        val v = b.toInt() and 0xFF
        append("0123456789ABCDEF"[v ushr 4])
        append("0123456789ABCDEF"[v and 0x0F])
    }
}

fun md5Upper(data: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(data).toHexUpper()

fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)

fun sha256Upper(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).toHexUpper()

fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA1")
    mac.init(SecretKeySpec(key, "HmacSHA1"))
    return mac.doFinal(data)
}

fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

fun base64NoWrap(data: ByteArray): String =
    Base64.encodeToString(data, Base64.NO_WRAP)

fun base64Decode(data: String): ByteArray =
    Base64.decode(data, Base64.DEFAULT)

fun percentEncode(text: String): String {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder()
    for (b in bytes) {
        val c = b.toInt() and 0xFF
        val ch = c.toChar()
        if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
            ch == '-' || ch == '.' || ch == '_' || ch == '~'
        ) {
            sb.append(ch)
        } else {
            sb.append('%')
            sb.append("0123456789ABCDEF"[c ushr 4])
            sb.append("0123456789ABCDEF"[c and 0x0F])
        }
    }
    return sb.toString()
}

fun nowMs(): Long = System.currentTimeMillis()

fun formatTimestampMs(ms: Long): String {
    val d = java.util.Date(ms)
    val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
    fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
    return fmt.format(d)
}

// ---------------------------------------------------------------- secp128r1

object PointOps {
    private val P = BigInteger("FFFFFFFDFFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val A = BigInteger("FFFFFFFDFFFFFFFFFFFFFFFFFFFFFFFC", 16)
    private val N = BigInteger("FFFFFFFE0000000075A30D1B9038A115", 16)
    private val G = Pair(
        BigInteger("161FF7528B899B2D0C28607CA52C5B86", 16),
        BigInteger("CF5AC8395BAFEB13C02DA292DDED7A83", 16)
    )

    private fun addPoint(
        p: Pair<BigInteger, BigInteger>?,
        q: Pair<BigInteger, BigInteger>?
    ): Pair<BigInteger, BigInteger>? {
        if (p == null) return q
        if (q == null) return p
        val (x1, y1) = p
        val (x2, y2) = q
        if (x1 == x2 && y1.add(y2).mod(P) == BigInteger.ZERO) return null
        val slope = if (p == q) {
            val num = (x1.multiply(x1).multiply(BigInteger.valueOf(3)).add(A)).mod(P)
            val den = y1.multiply(BigInteger.valueOf(2)).mod(P)
            num.multiply(den.modInverse(P)).mod(P)
        } else {
            val num = y2.subtract(y1).mod(P)
            val den = x2.subtract(x1).mod(P)
            num.multiply(den.modInverse(P)).mod(P)
        }
        val x3 = slope.multiply(slope).subtract(x1).subtract(x2).mod(P)
        val y3 = slope.multiply(x1.subtract(x3)).subtract(y1).mod(P)
        return Pair(x3, y3)
    }

    private fun multiply(k: BigInteger, point: Pair<BigInteger, BigInteger>?): Pair<BigInteger, BigInteger>? {
        var result: Pair<BigInteger, BigInteger>? = null
        var addend = point
        var n = k
        while (n > BigInteger.ZERO) {
            if (n.testBit(0)) result = addPoint(result, addend)
            addend = addPoint(addend, addend)
            n = n.shiftRight(1)
        }
        return result
    }

    private fun hex32(v: BigInteger): String =
        v.toString(16).uppercase().padStart(32, '0')

    fun keypair(): Pair<BigInteger, String> {
        val random = SecureRandom()
        val k = BigInteger(N.bitLength(), random).mod(N.subtract(BigInteger.ONE))
            .add(BigInteger.ONE)
        val pt = multiply(k, G) ?: throw IllegalStateException("secp128r1 keypair failed")
        return Pair(k, "04" + hex32(pt.first) + hex32(pt.second))
    }

    fun sharedX(k: BigInteger, publicKey: String): String {
        if (publicKey.length != 66 || !publicKey.startsWith("04")) {
            throw IllegalArgumentException("微信服务端公钥无效")
        }
        val x = BigInteger(publicKey.substring(2, 34), 16)
        val y = BigInteger(publicKey.substring(34, 66), 16)
        val pt = multiply(k, Pair(x, y)) ?: throw IllegalStateException("微信密钥协商失败")
        return hex32(pt.first)
    }
}
