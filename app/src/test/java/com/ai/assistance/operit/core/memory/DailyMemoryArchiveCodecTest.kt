package com.ai.assistance.operit.core.memory

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class DailyMemoryArchiveCodecTest {
    private val password = "twelve-plus-characters".toCharArray()
    private fun archive(): ByteArray = ByteArrayOutputStream().also { out ->
        DailyMemoryArchiveCodec.encode(out, password) { stream -> repeat(130) { stream.write(ByteArray(65536) { n -> (n + it).toByte() }) } }
    }.toByteArray()
    @Test fun largeArchiveIsDecodedInBoundedFrames() {
        val expected = MessageDigest.getInstance("SHA-256").apply { repeat(130) { update(ByteArray(65536) { n -> (n + it).toByte() }) } }.digest()
        val actual = MessageDigest.getInstance("SHA-256")
        DailyMemoryArchiveCodec.decode(ByteArrayInputStream(archive()), password) { input ->
            val block = ByteArray(8192); var size = input.read(block)
            while(size != -1) { actual.update(block, 0, size); size = input.read(block) }
        }
        assertArrayEquals(expected, actual.digest())
    }
    @Test fun wrongPasswordTruncationAndTamperingNeverValidate() {
        val bytes = archive()
        for (bad in listOf(bytes.copyOf(bytes.size - 20), bytes.copyOf(123456), bytes.copyOf().also { it[100] = (it[100].toInt() xor 1).toByte() })) {
            assertThrows(Exception::class.java) { DailyMemoryArchiveCodec.decode(ByteArrayInputStream(bad), password) { } }
        }
        assertThrows(Exception::class.java) { DailyMemoryArchiveCodec.decode(ByteArrayInputStream(bytes), "different-password".toCharArray()) { } }
    }
}
