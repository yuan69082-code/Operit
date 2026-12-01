package com.ai.assistance.operit.data.repository

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.util.vector.IndexItem
import com.ai.assistance.operit.util.vector.VectorIndexManager
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MemoryVectorPublicationTest {
    @Test fun failedSerializationKeepsReadablePublishedIndexAndRetryReplacesIt() {
        val dir = Files.createTempDirectory("memory-vector").toFile()
        val file = java.io.File(dir, "memory.idx")
        val vector = floatArrayOf(1f, 0f, 0f)
        fun fresh() = VectorIndexManager<IndexItem<Long, Any>, Long>(3, 1, file, loadExisting = false)
        try {
            fresh().apply { addItem(IndexItem(1L, vector, value = "first")); save(); close() }
            val original = file.readBytes()
            val broken = fresh().apply { addItem(IndexItem(2L, vector, value = Any())) }
            try { broken.save(); fail("a failed index must not report success") } catch (_: IOException) { }
            broken.close()
            assertArrayEquals(original, file.readBytes())
            val reloaded = VectorIndexManager<IndexItem<Long, Any>, Long>(3, 1, file)
            assertEquals(1L, reloaded.findNearest(vector, 1).single().id()); reloaded.close()
            fresh().apply { addItem(IndexItem(2L, vector, value = "second")); save(); close() }
            val updated = VectorIndexManager<IndexItem<Long, Any>, Long>(3, 1, file)
            assertEquals(2L, updated.findNearest(vector, 1).single().id()); updated.close()
            assertEquals(listOf("memory.idx"), dir.listFiles()!!.map { it.name })
        } finally { dir.deleteRecursively() }
    }
}
