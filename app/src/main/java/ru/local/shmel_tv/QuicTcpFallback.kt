package ru.local.shmel_tv

import java.io.ByteArrayOutputStream

internal object QuicTcpFallback {
    fun createSocksUdpResponse(packet: ByteArray, length: Int): ByteArray? {
        if (length !in 10..packet.size ||
            packet[0].toInt() != 0 ||
            packet[1].toInt() != 0 ||
            packet[2].toInt() != 0
        ) {
            return null
        }

        val addressEnd: Int
        when (packet[3].toInt() and 0xff) {
            1 -> {
                addressEnd = 8
            }
            3 -> {
                if (length < 7) return null
                val addressLength = packet[4].toInt() and 0xff
                if (addressLength == 0) return null
                addressEnd = 5 + addressLength
            }
            4 -> {
                addressEnd = 20
            }
            else -> return null
        }

        if (addressEnd + 2 > length) return null
        val port = ((packet[addressEnd].toInt() and 0xff) shl 8) or
            (packet[addressEnd + 1].toInt() and 0xff)
        if (port != 443) return null

        val payloadOffset = addressEnd + 2
        val versionNegotiation = createVersionNegotiation(packet, payloadOffset, length)
            ?: return null
        return packet.copyOfRange(0, payloadOffset) + versionNegotiation
    }

    private fun createVersionNegotiation(
        packet: ByteArray,
        offset: Int,
        length: Int
    ): ByteArray? {
        if (length - offset < 7) return null

        val firstByte = packet[offset].toInt() and 0xff
        if (firstByte and 0xc0 != 0xc0) return null

        val version = readInt(packet, offset + 1)
        if (version == 0) return null
        if ((firstByte and 0x40) == 0) return null

        val destinationIdLength = packet[offset + 5].toInt() and 0xff
        if (destinationIdLength > 20) return null
        val sourceIdLengthOffset = offset + 6 + destinationIdLength
        if (sourceIdLengthOffset >= length) return null
        val sourceIdLength = packet[sourceIdLengthOffset].toInt() and 0xff
        if (sourceIdLength > 20 || sourceIdLengthOffset + 1 + sourceIdLength > length) {
            return null
        }

        return ByteArrayOutputStream().apply {
            write(0x80)
            write(byteArrayOf(0, 0, 0, 0))
            write(sourceIdLength)
            write(packet, sourceIdLengthOffset + 1, sourceIdLength)
            write(destinationIdLength)
            write(packet, offset + 6, destinationIdLength)
            write(byteArrayOf(0, 0, 0, 1))
            write(byteArrayOf(0x6b, 0x33, 0x43, 0xcf.toByte()))
        }.toByteArray()
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)
}
