package com.ai.assistance.operit.util.vector

import com.github.jelmerk.hnswlib.core.DistanceFunctions
import com.github.jelmerk.hnswlib.core.Item
import com.github.jelmerk.hnswlib.core.hnsw.HnswIndex
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.IOException
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 精简的HNSW向量索引管理器，支持初始化、添加、查询、保存、加载。
 */
class VectorIndexManager<T : Item<Id, FloatArray>, Id : Any>(
    private val dimensions: Int,
    private val maxElements: Int,
    private val indexFile: File? = null,
    private val loadExisting: Boolean = true
) {
    private var index: HnswIndex<Id, FloatArray, T, Float>? = null

    init {
        initIndex()
    }

    /** 初始化索引（新建或加载） */
    fun initIndex() {
        index = if (loadExisting && indexFile != null && indexFile.exists()) {
            try {
                ObjectInputStream(indexFile.inputStream()).use { it.readObject() as HnswIndex<Id, FloatArray, T, Float> }
            } catch (e: Exception) {
                com.ai.assistance.operit.util.AppLogger.e("VectorIndexManager", "Failed to load index, creating new one.", e)
                // 如果加载失败，删除可能已损坏的文件并创建一个新的
                indexFile.delete()
                HnswIndex
                    .newBuilder(dimensions, DistanceFunctions.FLOAT_COSINE_DISTANCE, maxElements)
                    .withRemoveEnabled()
                    .build()
            }
        } else {
            HnswIndex
                .newBuilder(dimensions, DistanceFunctions.FLOAT_COSINE_DISTANCE, maxElements)
                .withRemoveEnabled()
                .build()
        }
    }

    /** 添加一个向量项 */
    fun addItem(item: T) {
        ensureCapacity(size() + 1)
        index?.add(item)
    }

    /** 删除一个向量项。 */
    fun removeItem(id: Id, version: Long = Long.MAX_VALUE): Boolean {
        return index?.remove(id, version) ?: false
    }

    /** 查询最近的K个邻居 */
    fun findNearest(query: FloatArray, k: Int): List<T> {
        return index?.findNearest(query, k)?.map { it.item() } ?: emptyList()
    }

    fun size(): Int = index?.size() ?: 0

    fun maxItemCount(): Int = index?.maxItemCount ?: maxElements

    fun ensureCapacity(minCapacity: Int) {
        val current = index ?: return
        if (minCapacity > current.maxItemCount) {
            current.resize(minCapacity)
        }
    }

    /** 保存索引到文件 */
    fun save() {
        if (indexFile != null && index != null) {
            var temporary: File? = null
            try {
                val target = indexFile.absoluteFile.toPath()
                Files.createDirectories(target.parent)
                val staging = Files.createTempFile(target.parent, indexFile.name, ".pending").toFile()
                temporary = staging
                FileOutputStream(staging).use { stream ->
                    ObjectOutputStream(stream).use { output ->
                        output.writeObject(index)
                        output.flush()
                        stream.fd.sync()
                    }
                }
                // A cancelled or failed write must never leave a half-written published index.
                Files.move(staging.toPath(), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                com.ai.assistance.operit.util.AppLogger.e("VectorIndexManager", "Failed to save index to ${indexFile.absolutePath}", e)
                throw e
            } finally {
                temporary?.takeIf { it.exists() }?.delete()
            }
        }
    }

    /** 关闭索引（可选） */
    fun close() {
        index = null
    }
} 
