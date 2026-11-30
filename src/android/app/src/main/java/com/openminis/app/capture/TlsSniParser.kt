package com.openminis.app.capture

/**
 * Pure JVM-testable TLS ClientHello detector and SNI (`server_name`) extractor.
 */
object TlsSniParser {

    private const val TLS_CONTENT_HANDSHAKE = 0x16
    private const val TLS_HANDSHAKE_CLIENT_HELLO = 0x01
    private const val EXT_SERVER_NAME = 0x0000
    private const val SNI_HOST_NAME_TYPE = 0x00

    /**
     * Returns true if the leading bytes look like a TLS Record containing a
     * Handshake ClientHello message (`0x16 0x03 0x00..0x04 <lenHi> <lenLo> 0x01`).
     */
    fun looksLikeTlsClientHello(buf: ByteArray, len: Int): Boolean {
        val limit = minOf(len, buf.size)
        if (limit < 6) return false
        val contentType = buf[0].toInt() and 0xFF
        val majorVersion = buf[1].toInt() and 0xFF
        val minorVersion = buf[2].toInt() and 0xFF
        val handshakeType = buf[5].toInt() and 0xFF
        return contentType == TLS_CONTENT_HANDSHAKE &&
            majorVersion == 0x03 &&
            minorVersion in 0x00..0x04 &&
            handshakeType == TLS_HANDSHAKE_CLIENT_HELLO
    }

    /**
     * Extracts the `host_name` value from the TLS `server_name` (SNI) extension
     * of a ClientHello record, or returns `null` if absent or malformed/truncated.
     */
    fun extractSni(clientHello: ByteArray, length: Int = clientHello.size): String? {
        val limit = minOf(length, clientHello.size)
        if (!looksLikeTlsClientHello(clientHello, limit)) return null
        if (limit < 9) return null

        val recordLength = u16(clientHello, 3)
        val recordEnd = minOf(limit, 5 + recordLength)
        if (recordEnd < 9) return null

        val handshakeLength = u24(clientHello, 6)
        val handshakeEnd = minOf(recordEnd, 9 + handshakeLength)

        // ClientHello body begins at offset 9:
        // client_version (2) + random (32) = 34 bytes
        var offset = 9 + 2 + 32
        if (offset >= handshakeEnd) return null

        // Session ID: 1-byte length + bytes
        val sessionIdLen = clientHello[offset].toInt() and 0xFF
        offset += 1 + sessionIdLen
        if (offset + 2 > handshakeEnd) return null

        // Cipher Suites: 2-byte length + bytes
        val cipherSuitesLen = u16(clientHello, offset)
        offset += 2 + cipherSuitesLen
        if (offset + 1 > handshakeEnd) return null

        // Compression Methods: 1-byte length + bytes
        val compressionLen = clientHello[offset].toInt() and 0xFF
        offset += 1 + compressionLen
        if (offset + 2 > handshakeEnd) return null

        // Extensions: 2-byte total length + extension entries
        val extensionsLen = u16(clientHello, offset)
        offset += 2
        val extensionsEnd = minOf(handshakeEnd, offset + extensionsLen)

        while (offset + 4 <= extensionsEnd) {
            val extType = u16(clientHello, offset)
            val extLen = u16(clientHello, offset + 2)
            offset += 4
            if (offset + extLen > extensionsEnd) break

            if (extType == EXT_SERVER_NAME && extLen >= 2) {
                val listLen = u16(clientHello, offset)
                var pos = offset + 2
                val listEnd = minOf(offset + extLen, pos + listLen)
                while (pos + 3 <= listEnd) {
                    val nameType = clientHello[pos].toInt() and 0xFF
                    val nameLen = u16(clientHello, pos + 1)
                    pos += 3
                    if (pos + nameLen > listEnd) break
                    if (nameType == SNI_HOST_NAME_TYPE && nameLen > 0) {
                        val host = String(clientHello, pos, nameLen, Charsets.US_ASCII).trim()
                        if (host.isNotEmpty()) return host
                    }
                    pos += nameLen
                }
            }
            offset += extLen
        }
        return null
    }

    private fun u16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun u24(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 16) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            (buf[offset + 2].toInt() and 0xFF)
}
