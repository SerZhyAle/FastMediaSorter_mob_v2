package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * The framing of contract DEVICE-EXCHANGE section 7.1: a 4-byte unsigned big-endian length, then exactly
 * that many bytes of one UTF-8 JSON object. A frame therefore starts with `0x00`, which is how the server's
 * one port tells an envelope stream from a TLS handshake (`0x16`) and, inside TLS, from an HTTP request.
 */
object DeviceExchangeFrameCodec {

    /** The limit of 7.1 until the stream is authenticated (`welcome` or `enrolled` included). */
    const val MAX_FRAME_BODY = 16_384

    /** The limit of 7.1 after `welcome` or `enrolled`, in both directions (section 15, item T). */
    const val MAX_FRAME_BODY_AUTHENTICATED = 262_144

    /** DEVICE-EXCHANGE 1.43 section 67.3: max UTF-8 bytes of clear circle box payload. */
    const val MAX_CIRCLE_CLEAR_BYTES = 65_536

    /** DEVICE-EXCHANGE 1.43 section 67.3: max UTF-8 bytes of wire `box` JSON in `circle-box-put`. */
    const val MAX_CIRCLE_BOX_BYTES = 98_304
    private const val LENGTH_BYTES = 4

    fun fitsCircleClearBound(payloadUtf8Bytes: Int): Boolean = payloadUtf8Bytes in 0..MAX_CIRCLE_CLEAR_BYTES

    fun fitsCircleBoxBound(box: JsonObject): Boolean =
        box.toString().toByteArray(Charsets.UTF_8).size <= MAX_CIRCLE_BOX_BYTES

    fun frame(envelope: DeviceExchangeEnvelope, maxBody: Int = MAX_FRAME_BODY): ByteArray {
        val body = envelope.encode().toByteArray(Charsets.UTF_8)
        if (body.size > maxBody) throw DeviceExchangeWireException("envelope above the frame limit")
        return ByteBuffer.allocate(LENGTH_BYTES + body.size).putInt(body.size).put(body).array()
    }

    fun write(output: OutputStream, envelope: DeviceExchangeEnvelope, maxBody: Int = MAX_FRAME_BODY) {
        output.write(frame(envelope, maxBody))
        output.flush()
    }

    /**
     * Reads the next envelope. Null at a clean end of stream before a frame starts; a zero length, one above
     * [maxBody], a truncated body or an invalid envelope throws [DeviceExchangeWireException].
     */
    fun read(input: InputStream, maxBody: Int = MAX_FRAME_BODY): DeviceExchangeEnvelope? {
        val data = DataInputStream(input)
        val first = data.read()
        if (first < 0) return null
        val rest = ByteArray(LENGTH_BYTES - 1)
        val body = try {
            data.readFully(rest)
            val length = ByteBuffer.wrap(byteArrayOf(first.toByte()) + rest).int
            if (length !in 1..maxBody) throw DeviceExchangeWireException("frame length out of range")
            ByteArray(length).also(data::readFully)
        } catch (truncated: EOFException) {
            throw DeviceExchangeWireException("stream ended inside a frame", truncated)
        }
        return DeviceExchangeEnvelope.decode(body.toString(Charsets.UTF_8))
    }
}
