package com.ai.assistance.operit.core.memory

import java.io.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Authenticated 64 KiB frames: decrypting a large archive never buffers the archive.
 * A mandatory authenticated empty final frame detects truncation at a frame boundary. */
internal object DailyMemoryArchiveCodec {
    const val CHUNK = 65536
    private val magic = "OPMEM001".toByteArray(Charsets.US_ASCII)
    private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
        require(password.size >= 12) { "备份口令至少12个字符；口令不会和备份一起保存" }
        val spec = PBEKeySpec(password, salt, 210_000, 256)
        return try { SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") }
        finally { spec.clearPassword() }
    }
    private fun crypt(mode: Int, key: SecretKeySpec, header: ByteArray, number: Int, input: ByteArray): ByteArray {
        require(number >= 0)
        val nonce = ByteBuffer.allocate(12).put(header, 24, 8).putInt(number).array()
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(128, nonce)); updateAAD(header)
            updateAAD(ByteBuffer.allocate(4).putInt(number).array()); doFinal(input)
        }
    }
    fun encode(output: OutputStream, password: CharArray, write: (OutputStream) -> Unit) {
        val random = SecureRandom(); val salt = ByteArray(16).also(random::nextBytes)
        val header = magic + salt + ByteArray(8).also(random::nextBytes)
        val secret = key(password, salt); val dest = DataOutputStream(output)
        dest.write(header)
        val framed = object : OutputStream() {
            val buffer = ByteArray(CHUNK); var size = 0; var number = 0
            fun frame() {
                val value = crypt(Cipher.ENCRYPT_MODE, secret, header, number++, buffer.copyOf(size))
                dest.writeInt(value.size); dest.write(value); size = 0
            }
            override fun write(value: Int) { buffer[size++] = value.toByte(); if (size == CHUNK) frame() }
            override fun write(value: ByteArray, off: Int, len: Int) {
                var at = off; var remaining = len
                while (remaining > 0) { val count = minOf(CHUNK - size, remaining); value.copyInto(buffer, size, at, at + count)
                    size += count; at += count; remaining -= count; if (size == CHUNK) frame() }
            }
            override fun close() { /* Caller cannot omit the final frame or close the destination. */ }
        }
        write(framed)
        if (framed.size > 0) framed.frame()
        framed.frame(); dest.flush()
    }
    fun decode(input: InputStream, password: CharArray, read: (InputStream) -> Unit) {
        val src = DataInputStream(input); val header = ByteArray(32); src.readFully(header)
        require(header.copyOfRange(0, 8).contentEquals(magic)) { "不是受支持的记忆备份" }
        val secret = key(password, header.copyOfRange(8, 24))
        val framed = object : InputStream() {
            var number = 0; var buffer = ByteArray(0); var at = 0; var ended = false
            fun next(): Boolean {
                if (ended) return false
                val length = src.readInt(); require(length in 16..CHUNK + 16) { "备份分块损坏" }
                val bytes = ByteArray(length); src.readFully(bytes)
                buffer = crypt(Cipher.DECRYPT_MODE, secret, header, number++, bytes); at = 0
                if (buffer.isEmpty()) { ended = true; require(src.read() == -1) { "备份尾部多出未验证内容" }; return false }
                return true
            }
            override fun read(): Int {
                if (at == buffer.size && !next()) return -1
                return buffer[at++].toInt() and 255
            }
            override fun read(value: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (at == buffer.size && !next()) return -1
                val count = minOf(length, buffer.size - at); buffer.copyInto(value, offset, at, at + count); at += count; return count
            }
            override fun close() { }
        }
        read(framed)
        // A caller reading only a header is not a successful integrity check.
        val discard = ByteArray(CHUNK)
        while (framed.read(discard) != -1) { }
        check(framed.ended)
    }
}
