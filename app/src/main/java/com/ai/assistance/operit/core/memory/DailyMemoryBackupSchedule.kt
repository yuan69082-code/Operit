package com.ai.assistance.operit.core.memory

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import com.ai.assistance.operit.data.db.AppDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Optional local restore points reuse the memory scheduler. The recovery password
 * is encrypted under Android Keystore and kept outside all application backups. */
internal class DailyMemoryBackupSchedule(private val context: Context) {
    companion object { private val lock=Mutex(); private const val ALIAS="operit-memory-backup-v1" }
    private fun file(actor: String)=AtomicFile(File(context.noBackupFilesDir,"memory-backup-${DailyMemoryContract.hash(actor)}.json"))
    private fun read(actor: String): JSONObject? { val file=file(actor); return if(file.baseFile.exists()) JSONObject(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }) else null }
    private fun write(actor: String, data: JSONObject) {
        val target=file(actor); val stream=target.startWrite()
        try { stream.write(data.toString().toByteArray(Charsets.UTF_8)); target.finishWrite(stream) }
        catch(e: Exception) { target.failWrite(stream); throw e }
    }
    private fun key(): SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS,null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    suspend fun configure(actor: String, password: CharArray, hours: Int, keep: Int) = lock.withLock {
        require(password.size>=12 && hours in 6..168 && keep in 2..30)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key()) }
        val value=cipher.doFinal(String(password).toByteArray(Charsets.UTF_8))
        write(actor,JSONObject().put("hours",hours).put("keep",keep).put("next",0).put("last_success",0)
            .put("iv",Base64.encodeToString(cipher.iv,Base64.NO_WRAP)).put("sealed",Base64.encodeToString(value,Base64.NO_WRAP)))
    }
    suspend fun disable(actor: String) = lock.withLock { file(actor).delete() }
    fun status(actor: String): JSONObject = read(actor)?.let { JSONObject().put("enabled",true).put("hours",it.getInt("hours")).put("keep",it.getInt("keep")).put("last_success",it.optLong("last_success")).put("error",it.optString("error")) }
        ?: JSONObject().put("enabled",false)
    suspend fun tick(actor: String) {
        if(!lock.tryLock()) return
        try {
            val config=read(actor) ?: return
            val now=System.currentTimeMillis(); if(config.optLong("next")>now) return
            config.put("next",now+30*60_000L); write(actor,config)
            try {
                val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,Base64.decode(config.getString("iv"),Base64.NO_WRAP))) }
                val password=cipher.doFinal(Base64.decode(config.getString("sealed"),Base64.NO_WRAP)).toString(Charsets.UTF_8).toCharArray()
                try { DailyMemoryBackup(context).export(actor,password) } finally { password.fill('\u0000') }
                config.put("last_success",now).put("next",now+config.getInt("hours")*60*60_000L).put("error",""); write(actor,config)
                val db=AppDatabase.getDatabase(context).openHelper.writableDatabase
                val expired=db.query("SELECT id,path FROM dm_backup WHERE actor=? AND state='exported_verified' ORDER BY created DESC LIMIT 8 OFFSET ?",arrayOf<Any>(actor,config.getInt("keep"))).use { c -> buildList { while(c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
                for((id,path) in expired) {
                    val old=File(path); require(old.parentFile?.canonicalFile==File(context.filesDir,"daily_memory_archives").canonicalFile && old.extension=="opmem")
                    if(old.delete()) db.execSQL("UPDATE dm_backup SET state='expired_copy',path='' WHERE actor=? AND id=?",arrayOf<Any>(actor,id))
                }
            } catch(cancelled: CancellationException) { throw cancelled }
            catch(e: Exception) { config.put("error",e.message.orEmpty().take(600)); write(actor,config) }
        } finally { lock.unlock() }
    }
}
