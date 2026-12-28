package com.kaeni.assistant.ai

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.roundToInt

sealed class EdgeTtsResult {
    data class Success(val mp3Bytes: ByteArray) : EdgeTtsResult()
    data class Error(val userMessage: String) : EdgeTtsResult()
}

/**
 * Free Egyptian neural voices (Microsoft Edge Read Aloud, ar-EG):
 * Shakir (male) and Salma (female). No API key, no quota, no model
 * download — the only cost is internet. This is the same unofficial
 * endpoint the open-source edge-tts project talks to; Microsoft can
 * change or close it at any time, so callers must fall back to the
 * device voice on any error. Zero dependencies: a minimal RFC 6455
 * WebSocket client over SSLSocket, plus the Sec-MS-GEC v2 token.
 *
 * Why not an on-device model? Researched 2026-12-29: Piper's Arabic
 * voice (ar_JO-kareem, ~20-63 MB) and MMS-TTS Arabic (~38 MB q8,
 * CC-BY-NC) and Nabra-82M (~83 MB int8) are all Modern Standard
 * Arabic, not Egyptian. The true Egyptian open models (VoiceTut,
 * ~0.6B params / ~3 GB VRAM; tiny-voca-neural Egyptian, 23 MB but
 * PyTorch-only with a GPL espeak fork and no ONNX export) cannot be
 * shipped in this app reliably today. Edge ar-EG is the only free
 * option that actually sounds Egyptian.
 */
object EdgeTtsClient {

    private const val HOST = "speech.platform.bing.com"
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_VERSION = "143.0.3650.75"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 20_000

    @Volatile
    private var clockSkewSeconds: Long = 0L

    /**
     * Synthesizes [text] with an ar-EG voice. Results are cached in
     * [cacheDir] by text+voice+rate+pitch, so repeated phrases speak
     * instantly and even offline after the first time.
     */
    suspend fun synthesize(
        text: String,
        voice: String,
        speechRate: Float,
        speechPitch: Float,
        cacheDir: File?
    ): EdgeTtsResult = withContext(Dispatchers.IO) {
        val clean = AiClient.cleanForSpeech(text)
            .filter { it.code >= 0x20 || it == '\n' || it == '\t' }
            .trim()
        if (clean.isBlank()) {
            return@withContext EdgeTtsResult.Error("النص فاضي.")
        }
        val ratePercent = ((speechRate - 1f) * 100f).roundToInt().coerceIn(-50, 100)
        val pitchHz = ((speechPitch - 1f) * 60f).roundToInt().coerceIn(-50, 50)

        val cacheFile = cacheDir?.let {
            val key = sha256Hex("$voice|$ratePercent|$pitchHz|$clean")
            File(it, "edge_tts_$key.mp3")
        }
        if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0) {
            try {
                return@withContext EdgeTtsResult.Success(cacheFile.readBytes())
            } catch (_: Exception) {
                // Corrupt cache entry: fall through and re-synthesize.
            }
        }

        try {
            var audio: ByteArray
            try {
                audio = synthesizeOnce(clean, voice, ratePercent, pitchHz)
            } catch (e: HandshakeException) {
                // 403 usually means our clock is outside the server's
                // 5-minute token window: adopt the server Date and retry once.
                val serverDate = e.serverDateMillis
                if (e.status != 403 || serverDate == null) throw e
                clockSkewSeconds = (serverDate - System.currentTimeMillis()) / 1000L
                audio = synthesizeOnce(clean, voice, ratePercent, pitchHz)
            }
            if (audio.isEmpty()) {
                return@withContext EdgeTtsResult.Error("صوت المصري مرجّعش صوت.")
            }
            if (cacheFile != null) {
                try {
                    cacheFile.parentFile?.mkdirs()
                    cacheFile.writeBytes(audio)
                    // Keep the phrase cache bounded (oldest first out).
                    cacheFile.parentFile
                        ?.listFiles { file -> file.name.startsWith("edge_tts_") }
                        ?.sortedBy { it.lastModified() }
                        ?.let { files ->
                            if (files.size > 200) {
                                files.take(files.size - 200).forEach { it.delete() }
                            }
                        }
                } catch (_: Exception) {
                    // Cache is best-effort only.
                }
            }
            EdgeTtsResult.Success(audio)
        } catch (_: UnknownHostException) {
            EdgeTtsResult.Error("مفيش نت للصوت المصري المجاني.")
        } catch (_: SocketTimeoutException) {
            EdgeTtsResult.Error("الصوت المصري أخد وقت طويل.")
        } catch (e: HandshakeException) {
            EdgeTtsResult.Error("خدمة الصوت المصري رفضت الاتصال (${e.status}).")
        } catch (e: Exception) {
            EdgeTtsResult.Error("مشكلة في الصوت المصري: ${e.localizedMessage ?: "خطأ غير معروف"}")
        }
    }

    private class HandshakeException(
        val status: Int,
        val serverDateMillis: Long?
    ) : Exception("HTTP $status")

    private fun synthesizeOnce(
        text: String,
        voice: String,
        ratePercent: Int,
        pitchHz: Int
    ): ByteArray {
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val path = "/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&ConnectionId=$connectionId" +
            "&Sec-MS-GEC=${generateSecMsGec()}" +
            "&Sec-MS-GEC-Version=2-$CHROMIUM_VERSION"

        val socket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket() as SSLSocket
        socket.use { sock ->
            sock.connect(InetSocketAddress(HOST, 443), CONNECT_TIMEOUT_MS)
            sock.soTimeout = READ_TIMEOUT_MS
            sock.startHandshake()
            val out = sock.outputStream
            val input = BufferedInputStream(sock.inputStream)

            val wsKey = Base64.encodeToString(
                ByteArray(16).also { SecureRandom().nextBytes(it) },
                Base64.NO_WRAP
            )
            val muid = ByteArray(16).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02X".format(it) }
            val request = buildString {
                append("GET $path HTTP/1.1\r\n")
                append("Host: $HOST\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: $wsKey\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("Pragma: no-cache\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold\r\n")
                append(
                    "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                        "AppleWebKit/537.36 (KHTML, like Gecko) " +
                        "Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0\r\n"
                )
                append("Accept-Encoding: identity\r\n")
                append("Accept-Language: en-US,en;q=0.9\r\n")
                append("Cookie: muid=$muid;\r\n")
                append("\r\n")
            }
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.flush()

            val responseHeaders = readHttpHeaders(input)
            val statusLine = responseHeaders.lineSequence().firstOrNull().orEmpty()
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            if (status != 101) {
                throw HandshakeException(status, parseHttpDate(responseHeaders))
            }

            // 1) speech.config
            sendTextFrame(
                out,
                "X-Timestamp:${edgeDateString()}\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
                    "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
                    "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"
            )
            // 2) SSML
            val rate = if (ratePercent >= 0) "+$ratePercent%" else "$ratePercent%"
            val pitch = if (pitchHz >= 0) "+${pitchHz}Hz" else "${pitchHz}Hz"
            val ssml = "<speak version='1.0' " +
                "xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='ar-EG'>" +
                "<voice name='$voice'>" +
                "<prosody pitch='$pitch' rate='$rate' volume='+0%'>" +
                escapeXml(text) +
                "</prosody></voice></speak>"
            sendTextFrame(
                out,
                "X-RequestId:${UUID.randomUUID().toString().replace("-", "")}\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${edgeDateString()}Z\r\n" +
                    "Path:ssml\r\n\r\n" +
                    ssml
            )

            val audio = ByteArrayOutputStream()
            var fragmentedOpcode = -1
            val fragmented = ByteArrayOutputStream()
            while (true) {
                val frame = readFrame(input) ?: break
                val payload: ByteArray
                val opcode: Int
                if (frame.opcode == OP_CONTINUATION) {
                    fragmented.write(frame.payload)
                    if (!frame.fin) continue
                    opcode = fragmentedOpcode
                    payload = fragmented.toByteArray()
                    fragmented.reset()
                    fragmentedOpcode = -1
                } else if (!frame.fin &&
                    (frame.opcode == OP_TEXT || frame.opcode == OP_BINARY)
                ) {
                    fragmentedOpcode = frame.opcode
                    fragmented.write(frame.payload)
                    continue
                } else {
                    opcode = frame.opcode
                    payload = frame.payload
                }

                when (opcode) {
                    OP_PING -> sendFrame(out, OP_PONG, payload)
                    OP_CLOSE -> return audio.toByteArray()
                    OP_TEXT -> {
                        val message = payload.toString(Charsets.UTF_8)
                        val headers = message.substringBefore("\r\n\r\n")
                        if (headers.lineSequence().any { it.trim() == "Path:turn.end" }) {
                            try {
                                sendFrame(out, OP_CLOSE, ByteArray(0))
                            } catch (_: Exception) {
                            }
                            return audio.toByteArray()
                        }
                    }
                    OP_BINARY -> {
                        if (payload.size < 2) continue
                        val headerLength =
                            ((payload[0].toInt() and 0xFF) shl 8) or
                                (payload[1].toInt() and 0xFF)
                        if (2 + headerLength > payload.size) continue
                        val headers = payload
                            .copyOfRange(2, 2 + headerLength)
                            .toString(Charsets.UTF_8)
                        val isAudio = headers.lineSequence()
                            .any { it.trim() == "Path:audio" }
                        if (isAudio && payload.size > 2 + headerLength) {
                            audio.write(
                                payload,
                                2 + headerLength,
                                payload.size - 2 - headerLength
                            )
                        }
                    }
                }
            }
            return audio.toByteArray()
        }
    }

    // ---- Minimal RFC 6455 framing ----

    private const val OP_CONTINUATION = 0
    private const val OP_TEXT = 1
    private const val OP_BINARY = 2
    private const val OP_CLOSE = 8
    private const val OP_PING = 9
    private const val OP_PONG = 10

    private class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun sendTextFrame(out: OutputStream, text: String) {
        sendFrame(out, OP_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    private fun sendFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val maskKey = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val header = ByteArrayOutputStream()
        header.write(0x80 or opcode)
        when {
            payload.size < 126 -> header.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                header.write(0x80 or 126)
                header.write((payload.size shr 8) and 0xFF)
                header.write(payload.size and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) {
                    header.write(((payload.size.toLong() shr shift) and 0xFF).toInt())
                }
            }
        }
        header.write(maskKey)
        out.write(header.toByteArray())
        val masked = ByteArray(payload.size) { i ->
            (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
        }
        out.write(masked)
        out.flush()
    }

    private fun readFrame(input: InputStream): Frame? {
        val first = input.read()
        if (first < 0) return null
        val second = input.read()
        if (second < 0) return null
        val fin = first and 0x80 != 0
        val opcode = first and 0x0F
        val masked = second and 0x80 != 0
        var length = (second and 0x7F).toLong()
        when (length) {
            126L -> length = ((readByte(input) shl 8) or readByte(input)).toLong()
            127L -> {
                length = 0
                repeat(8) { length = (length shl 8) or readByte(input).toLong() }
            }
        }
        val maskKey = if (masked) readFully(input, 4) else null
        val payload = readFully(input, length.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return Frame(fin, opcode, payload)
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw IllegalStateException("الاتصال اتقفل فجأة")
        return b
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) throw IllegalStateException("الاتصال اتقفل فجأة")
            offset += read
        }
        return buffer
    }

    private fun readHttpHeaders(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (bytes.size() < 64 * 1024) {
            val b = input.read()
            if (b < 0) break
            bytes.write(b)
            matched = if (b.toByte() == terminator[matched]) matched + 1 else 0
            if (matched == terminator.size) break
        }
        return bytes.toString(Charsets.US_ASCII.name())
    }

    private fun parseHttpDate(headers: String): Long? {
        val dateLine = headers.lineSequence()
            .firstOrNull { it.startsWith("Date:", ignoreCase = true) }
            ?: return null
        val value = dateLine.substringAfter(':').trim()
        return try {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("GMT") }
                .parse(value)?.time
        } catch (_: Exception) {
            null
        }
    }

    // ---- Sec-MS-GEC v2 token (ported from the open-source edge-tts) ----

    private fun generateSecMsGec(): String {
        val unixSeconds = System.currentTimeMillis() / 1000L + clockSkewSeconds
        val epochSeconds = unixSeconds + 11_644_473_600L
        val roundedSeconds = epochSeconds - (epochSeconds % 300L)
        val ticks = roundedSeconds * 10_000_000L
        val data = "$ticks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update("Copyright (C) Microsoft Corporation. All rights reserved."
                .toByteArray(Charsets.US_ASCII))
            update(data)
        }.digest()
        val cs64 = cs64Digest(data, digest)
        return "${cs64.toHex()}-${digest.toHex()}"
    }

    private val cs64Coefficients = arrayOf(
        intArrayOf(0xE82E91B1.toInt(), 0xB32700D0.toInt()),
        intArrayOf(0x44DE24C6, 0x88DFF51D.toInt()),
        intArrayOf(0x3BEB65BC, 0x29514038),
        intArrayOf(0xC89C5933.toInt(), 0xB328CBDF.toInt()),
        intArrayOf(0x8D1EC211.toInt(), 0xD405B4D5.toInt()),
        intArrayOf(0x314EF5D5, 0x26E55F3C),
        intArrayOf(0xE92491B1.toInt(), 0x607801C6),
        intArrayOf(0xF0A5B9D5.toInt(), 0x82B2C1FB.toInt()),
        intArrayOf(0x06064CF3, 0xFA51A3DA.toInt()),
        intArrayOf(0xDA79FA60.toInt(), 0x207CC464),
        intArrayOf(0xBED20560.toInt(), 0x3C3C74F3),
        intArrayOf(0x89F9C9F8.toInt(), 0xD2D14B61.toInt()),
        intArrayOf(0x35FA38C6, 0xBB04A2C1.toInt()),
        intArrayOf(0xCB49E3C6.toInt(), 0xC5626167.toInt())
    )

    private fun rol16(value: Int): Int = (value shl 16) or (value ushr 16)

    private fun cs64Digest(data: ByteArray, digest: ByteArray): ByteArray {
        fun le32(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)

        val keyA = le32(digest, 0) or 1
        val keyB = le32(digest, 4) or 1
        val factors = intArrayOf(keyA * 0x82893933.toInt(), keyB * 0x82893933.toInt())
        val terms = mutableListOf<Int>()
        val offsets = mutableListOf<Int>()
        cs64Coefficients.forEachIndexed { index, (coefficient, offset) ->
            terms += coefficient * factors[index % 2]
            offsets += offset
        }
        // Words of (0x00 + data), little-endian, padded to an even count.
        val padded = ByteArray(1 + data.size).also { data.copyInto(it, 1) }
        val wordCount = ((padded.size + 3) / 4).let { if (it % 2 == 1) it + 1 else it }
        for (index in 0 until wordCount) {
            var word = 0
            for (j in 0 until 4) {
                val pos = index * 4 + j
                if (pos < padded.size) {
                    word = word or ((padded[pos].toInt() and 0xFF) shl (8 * j))
                }
            }
            var term = word * (if (index % 2 == 0) keyA else keyB)
            var offset = rol16(word) *
                (if (index % 2 == 0) 0xEF0569FB.toInt() else 0xC31713DB.toInt())
            if (index == 0) {
                term += 0xF2F90B1A.toInt() * factors[0]
                offset += 0x0B1A0000
            }
            terms += term
            offsets += offset
        }

        var swapAcc = 0
        var swapLast = 0
        var state = 0
        var acc = 0
        var index = 0
        while (index < terms.size) {
            val x = terms[index]
            val y = terms[index + 1]
            var t = rol16(offsets[index] + x)
            var q = t * 0x76F50F34
            swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q
            t = rol16(offsets[index + 1] + y)
            q = t * 0x1881CE3C
            swapLast = rol16(q) * 0x35BD1EC9 + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111.toInt()
            state = rol16(state) * 0x87085B9F.toInt()
            state = rol16(state) * 0x12CEB96D
            state = rol16(state) * 0x257E1D83
            acc += state
            t = state * keyB + y
            t = rol16(t) * 0xA27416F5.toInt()
            t = rol16(t) * 0xD38396FF.toInt()
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
            acc += state
            index += 2
        }

        val result = ByteArray(8)
        val first = swapLast xor state
        val second = swapAcc xor acc
        for (j in 0 until 4) {
            result[j] = ((first shr (8 * j)) and 0xFF).toByte()
            result[4 + j] = ((second shr (8 * j)) and 0xFF).toByte()
        }
        return result
    }

    // ---- Helpers ----

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02X".format(it) }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun escapeXml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun edgeDateString(): String {
        val days = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val months = arrayOf(
            "Jan", "Feb", "Mar", "Apr", "May", "Jun",
            "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
        )
        val cal = Calendar.getInstance(TimeZone.getTimeZone("GMT"))
        val dayIndex = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
        return String.format(
            Locale.US,
            "%s %s %02d %04d %02d:%02d:%02d GMT+0000 (Coordinated Universal Time)",
            days[dayIndex],
            months[cal.get(Calendar.MONTH)],
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.YEAR),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            cal.get(Calendar.SECOND)
        )
    }
}
