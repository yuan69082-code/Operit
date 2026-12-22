package com.ai.assistance.operit.data.sync

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Sync has its own supervised I/O scope. It never owns chat/model execution locks. */
class CloudChatSync private constructor(private val context: Context) {
    data class Status(val enabled: Boolean = false, val running: Boolean = false, val pending: Int = 0,
        val conflicts: Int = 0, val catchingUp: Boolean = false, val lastSuccess: Long = 0L, val error: String? = null)
    private val state = MutableStateFlow(Status())
    val status = state.asStateFlow()
    private val modules = MutableStateFlow<Map<String,String>>(emptyMap())
    internal val moduleStatus = modules.asStateFlow()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val refresh = CloudSyncRefreshBus()
    val updates = refresh.updates
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val vault = SyncVault(context)
    private val connections = SyncConnection()
    private var loop: Job? = null
    @Volatile private var config: JSONObject? = null
    private var transport: SyncTransport? = null
    @Volatile private var enabledRole: String? = null
    private val database get() = AppDatabase.getDatabase(context)
    private fun store() = CloudSyncStore(database.openHelper.writableDatabase)

    companion object {
        @Volatile private var instance: CloudChatSync? = null
        fun get(context: Context): CloudChatSync = instance ?: synchronized(this) {
            instance ?: CloudChatSync(context.applicationContext).also { instance = it }
        }
    }

    /** Called on app startup; absent credentials do not open or change the existing database. */
    fun start() {
        synchronized(this) {
            if (loop?.isActive == true) return
            loop = scope.launch {
                try {
                    lock.withLock {
                        config = vault.read()
                        val saved = config ?: return@launch
                        if (!saved.getBoolean("enabled")) return@launch
                        val s = store(); s.install()
                        s.bind(saved.getString("role"), saved.getString("subject"), saved.getString("device"))
                        transport = connections.client(saved)
                        enabledRole = saved.getString("role")
                        state.value = state.value.copy(enabled = true)
                    }
                    val settings = requireNotNull(config)
                    val connection = requireNotNull(transport)
                    launch { runCompanion(settings, connection) }
                    while (isActive) {
                        syncNow()
                        enabledRole?.let { role -> com.ai.assistance.operit.core.memory.DailyMemoryCloud(context).tick(role) }
                        delay(if (state.value.error == null) 3000L else 15000L)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { report(error) }
            }
        }
    }

    internal fun syncsRole(role: String): Boolean = enabledRole == role

    /** Both devices can edit. Only the enrolled first phone consumes shared calendar and
     * study work, even during a network partition or a pause. Local-only roles keep their runner. */
    internal fun runsSharedWork(role: String): Boolean {
        val saved = config ?: vault.read() ?: return true
        return saved.getString("role") != role || saved.getBoolean("first")
    }

    internal suspend fun syncAll() {
        wake.trySend(Unit)
        syncNow()
    }

    private suspend fun runCompanion(saved: JSONObject, client: SyncTransport) {
        while (currentCoroutineContext().isActive) {
            try {
                val health = client.get("/v1/health")
                if (health.optInt("companion_protocol") != 1)
                    throw SyncDataError("upgrade_server")
                CompanionSync(context, saved, client).use { companion ->
                    modules.value = mapOf("runner" to if (saved.getBoolean("first")) "here" else "peer")
                    while (currentCoroutineContext().isActive) {
                        val copies = companion.tick { module, result ->
                            modules.value = modules.value + (module to result)
                        }
                        modules.value = modules.value + ("copies" to copies.toString())
                        if (health.optInt("game_protocol") == 1) {
                            try {
                                com.ai.assistance.operit.core.companion.games.GameHouse(context)
                                    .synchronize(saved.getString("role"))
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (e: Exception) { AppLogger.w("CloudChatSync","Game sync: " + syncFailureCode(e)) }
                        }
                        withTimeoutOrNull(if ("more" in modules.value.values) 1500L else 10000L) { wake.receive() }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                modules.value = mapOf("service" to syncFailureCode(error))
                withTimeoutOrNull(30000L) { wake.receive() }
            }
        }
    }

    /** A bound game can only be advanced on the same registered subject.
     * Keep transport credentials out of both the game ledger and model input. */
    internal suspend fun gameRequest(role: String, subject: String, body: JSONObject): JSONObject {
        val saved = requireNotNull(vault.read()) { "双机连接不可用" }
        check(saved.getString("role") == role && saved.getString("subject") == subject && saved.getBoolean("enabled")) {
            "双机同步已暂停或绑定已变化，保留原对局"
        }
        return connections.client(saved).post("/v1/game",body.put("device",saved.getString("device")))
    }

    /** Memory reuses this connection, but receives no copy of its credentials. */
    internal suspend fun memoryBinding(role: String): JSONObject? = withContext(Dispatchers.IO) {
        val saved = vault.read() ?: return@withContext null
        if (saved.getString("role") != role) return@withContext null
        JSONObject().put("subject", saved.getString("subject")).put("device", saved.getString("device"))
            .put("enabled", saved.getBoolean("enabled"))
    }
    internal suspend fun memoryRequest(role: String, path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        require(path.startsWith("/v1/memory/") || path == "/v1/health")
        val saved = requireNotNull(vault.read()) { "聊天同步连接尚未配置" }
        require(saved.getString("role") == role && saved.getBoolean("enabled")) { "当前助手的同步连接已暂停或不匹配，记忆结果保留待确认" }
        val client = connections.client(saved)
        if (body == null) client.get(path) else client.post(path, body)
    }

    suspend fun configure(connection: String, firstPhone: Boolean) = withContext(Dispatchers.IO) {
        val input = JSONObject(connection)
        // Version 1 connection files remain usable; only the wire format moves to version 2.
        require(input.getInt("protocol") in 1..2)
        input.put("protocol", 2)
        val endpoint = input.getString("endpoint").toHttpUrl()
        require(endpoint.isHttps && endpoint.username.isEmpty() && endpoint.password.isEmpty() && endpoint.query == null && endpoint.encodedPath == "/") {
            "HTTPS origin required"
        }
        require(input.getString("token").length >= 32)
        require(input.getString("subject").matches(Regex("[A-Za-z0-9_.:-]{1,240}")))
        val role = AssistantScope.currentId(context)
        require(!AssistantScope.isGroup(role)) { "Select an individual assistant before binding" }
        ChatHistoryManager.getInstance(context).pinLegacyChatOwners()
        lock.withLock {
            val s = store(); s.install()
            val binding = s.binding()
            if (binding != null) {
                require(binding.getString("role") == role && binding.getString("subject") == input.getString("subject")) {
                    "This phone is already bound to a different assistant or subject"
                }
            }
            val device = vault.deviceId()
            input.put("role", role).put("device", device).put("first", firstPhone).put("enabled", true)
            val client = connections.client(input)
            client.get("/v1/health")
            client.post("/v1/enroll", JSONObject().put("device", device).put("first", firstPhone))
            s.bind(role, input.getString("subject"), device, replaceDevice = true)
            vault.write(input)
            config = input; transport = client; enabledRole = role
            state.value = Status(enabled = true, pending = s.pendingCount())
        }
        // runCompanion captures its original connection. After successful rebinding,
        // stop it outside the chat mutex before starting with the verified settings.
        withContext(NonCancellable) {
            val previous = synchronized(this@CloudChatSync) { loop }
            previous?.cancelAndJoin()
            start()
        }
    }

    suspend fun pause() = withContext(Dispatchers.IO) {
        enabledRole = null
        loop?.cancelAndJoin(); loop = null
        lock.withLock {
            // Pause transport only: edits made while paused must still enter the durable queue.
            config?.let { saved -> saved.put("enabled", false); vault.write(saved) }
            modules.value = emptyMap()
            state.value = state.value.copy(enabled = false, running = false)
        }
    }

    suspend fun resume() = withContext(Dispatchers.IO) {
        lock.withLock {
            val saved = config ?: vault.read() ?: error("Configure sync first")
            saved.put("enabled", true); vault.write(saved)
            val s = store(); s.install(); s.bind(saved.getString("role"), saved.getString("subject"), saved.getString("device"))
            config = saved; transport = connections.client(saved); enabledRole = saved.getString("role")
            state.value = state.value.copy(enabled = true)
        }
        start()
    }

    suspend fun syncNow() = withContext(Dispatchers.IO) {
        lock.withLock {
            val settings = config ?: return@withLock
            if (!settings.getBoolean("enabled")) return@withLock
            val client = transport ?: return@withLock
            state.value = state.value.copy(running = true, error = null)
            val affected = mutableSetOf<String>()
            try {
                val s = store()
                val assets = CloudSyncAssets(context)
                // Bound each pass so long initial imports remain cancellable and don't starve pulls.
                var sent = 0
                while (sent < 64) {
                    ensureActive()
                    var pending = s.prepare() ?: break
                    if (!pending.wireReady) pending = s.prepareWire(pending, assets.encode(pending.operation))
                    assets.upload(pending.operation, client)
                    val result = client.post("/v1/push", JSONObject().put("device", settings.getString("device"))
                        .put("operations", JSONArray().put(pending.operation))).getJSONArray("results")
                    require(result.length() == 1)
                    val acknowledged = result.getJSONObject(0)
                    acknowledged.put("record", assets.decode(acknowledged.getJSONObject("record"), client))
                    affected.addAll(s.acknowledge(pending, acknowledged))
                    sent++
                }
                // During initial seeding, pull only after the complete local batch. Otherwise
                // incoming baseline records would turn still-unseeded rows into edit conflicts.
                var catchingUp = s.pendingCount() > 0
                if (s.pendingCount() == 0 || sent == 0) {
                    var pages = 0
                    do {
                        ensureActive()
                        val page = client.get("/v1/changes?after=${s.cursor()}")
                        val records = page.getJSONArray("records")
                        for (i in 0 until records.length()) records.put(i, assets.decode(records.getJSONObject(i), client))
                        affected.addAll(s.receive(page))
                        catchingUp = page.getBoolean("more") || s.pendingCount() > 0 || s.conflicts().isNotEmpty()
                        pages++
                    } while (page.getBoolean("more") && pages < 16)
                    if (settings.getBoolean("first") && s.pendingCount() == 0 && s.conflicts().isEmpty()) {
                        client.post("/v1/ready", JSONObject().put("device", settings.getString("device")))
                    }
                }
                state.value = Status(true, false, s.pendingCount(), s.conflicts().size, catchingUp, System.currentTimeMillis())
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { report(error) }
            finally {
                // A later network failure must not hide already committed incoming messages.
                if (affected.isNotEmpty()) withContext(NonCancellable) {
                    database.invalidationTracker.refreshVersionsAsync()
                    refresh.notifyChanged()
                }
                state.value = state.value.copy(running = false)
            }
        }
    }

    /** Catch up before constructing model context. A bounded network wait never owns the send lock. */
    suspend fun beforeTurn(role: String?): Boolean {
        if (enabledRole == null || enabledRole != role) return true
        val ready = withTimeoutOrNull(5000L) {
            do {
                syncNow()
                if (state.value.error != null || state.value.conflicts > 0) return@withTimeoutOrNull false
            } while (state.value.catchingUp)
            true
        } ?: false
        if (!ready) state.value = state.value.copy(error = "catchup_pending")
        return ready
    }

    internal suspend fun conflicts(): List<CloudSyncStore.Conflict> = withContext(Dispatchers.IO) {
        lock.withLock { if (config == null) emptyList() else store().conflicts() }
    }

    suspend fun resolve(kind: String, key: String, useLocal: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            val affected = store().resolve(kind, key, useLocal)
            database.invalidationTracker.refreshVersionsAsync()
            if (affected.isNotEmpty()) refresh.notifyChanged()
        }
        syncNow()
    }

    suspend fun exportArchive(uri: Uri) = withContext(Dispatchers.IO) {
        lock.withLock {
            val saved = checkNotNull(config) { "Configure sync first" }
            requireNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use { out ->
                store().exportArchive(out)
                CompanionLedger(context, saved.getString("role"), saved.getString("subject")).use { it.export(out) }
            }
        }
    }

    private fun report(error: Exception) {
        // Request bodies and exception messages can contain credentials/content. Log only type.
        val code = syncFailureCode(error)
        AppLogger.e("CloudChatSync", "Sync failed: $code")
        state.value = state.value.copy(running = false, error = code)
    }
}

/** A busy chat UI must never hold up durable synchronization or cancellation.
 * Signals request a reload of the current chat, so coalescing cannot lose another chat's update. */
internal class CloudSyncRefreshBus {
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val updates = changed.asSharedFlow()
    fun notifyChanged() { changed.tryEmit(Unit) }
}

internal class SyncHttpError(val code: String) : Exception(code)
internal class SyncDataError(val code: String) : IllegalStateException(code)

/** Explain the failing operation without exposing exception messages, content or credentials. */
internal fun syncFailureCode(error: Exception): String {
    if (error is SyncHttpError) return error.code
    if (error is SyncDataError) return error.code
    val origin = error.stackTrace.firstOrNull { it.className.startsWith("com.ai.assistance.operit.data.sync.") }
    val location = origin?.let { ":${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.orEmpty()
    return error.javaClass.simpleName + location
}

internal interface CompanionWire {
    suspend fun post(path: String, data: JSONObject): JSONObject
    suspend fun upload(digest: String, file: File)
    suspend fun download(digest: String, file: File)
}

/** Owner polls and page pulls share the authenticated connection. A changed binding,
 * token or certificate gets a new pool and a fresh TLS context before any request. */
internal class SyncConnection {
    private var current: SyncTransport? = null

    @Synchronized fun client(saved: JSONObject): SyncTransport {
        val active = current
        if (active != null && active.matches(saved)) return active
        return SyncTransport(JSONObject(saved.toString())).also { current = it }
    }
}

internal class SyncTransport(private val config: JSONObject) : CompanionWire {
    internal fun matches(saved: JSONObject): Boolean = config.toString() == saved.toString()
    private val client: OkHttpClient
    init {
        val builder = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
        val pem = config.optString("certificate", "")
        if (pem.isNotBlank()) {
            val certificate = CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream())
            val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("sync", certificate) }
            val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
                .trustManagers.filterIsInstance<X509TrustManager>().single()
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
            builder.sslSocketFactory(ssl.socketFactory, manager)
            // Default hostname verification remains active, including IP SAN verification.
        }
        client = builder.build()
    }
    suspend fun get(path: String): JSONObject = request(path, null)
    override suspend fun post(path: String, data: JSONObject): JSONObject = request(path, data)
    private fun builder(path: String) = Request.Builder().url(config.getString("endpoint").trimEnd('/') + path)
        .header("Authorization", "Bearer " + config.getString("token"))
        .header("X-Sync-Protocol", "2").header("X-Sync-Subject", config.getString("subject"))
    override suspend fun upload(digest: String, file: File) {
        require(digest.matches(Regex("[a-f0-9]{64}")))
        exchange(builder("/v1/assets/$digest").put(file.asRequestBody("application/octet-stream".toMediaType())).build()) {
            if (!it.isSuccessful) throw SyncHttpError("asset_upload_${it.code}")
        }
    }
    override suspend fun download(digest: String, file: File) {
        require(digest.matches(Regex("[a-f0-9]{64}")))
        exchange(builder("/v1/assets/$digest").build()) { response ->
            if (!response.isSuccessful) throw SyncHttpError("asset_download_${response.code}")
            val body = requireNotNull(response.body)
            require(body.contentLength() in 0..64L * 1024L * 1024L)
            body.byteStream().use { input -> file.outputStream().use { output ->
                val buffer = ByteArray(65536); var total = 0L
                while (true) {
                    val n = input.read(buffer); if (n < 0) break
                    total += n; require(total <= 64L * 1024L * 1024L)
                    output.write(buffer, 0, n)
                }
                require(total == body.contentLength())
            } }
        }
    }
    private suspend fun request(path: String, data: JSONObject?): JSONObject {
        val request = builder(path)
        if (data != null) request.post(data.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        return exchange(request.build()) { response ->
            val body = requireNotNull(response.body)
            require(body.contentLength() <= 8L * 1024L * 1024L)
            val source = body.source()
            require(!source.request(8L * 1024L * 1024L + 1L)) { "Sync response too large" }
            val result = JSONObject(source.readUtf8())
            if (!response.isSuccessful) throw SyncHttpError(result.optString("error", "http_${response.code}"))
            result
        }
    }

    private suspend fun <T> exchange(request: Request, read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use(read)
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }
}

/** Device-bound credentials and device ID never enter ordinary exports or Android backup. */
private class SyncVault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "cloud-chat-sync.aes"))
    private val deviceFile = AtomicFile(File(context.noBackupFilesDir, "cloud-chat-sync-device"))
    fun deviceId(): String {
        if (deviceFile.baseFile.exists()) return String(deviceFile.readFully(), Charsets.UTF_8).also { UUID.fromString(it) }
        // Persist before enrollment: a lost enrollment reply must retry with the same device ID.
        val id = read()?.getString("device") ?: UUID.randomUUID().toString()
        val output = deviceFile.startWrite()
        try { output.write(id.toByteArray(Charsets.UTF_8)); deviceFile.finishWrite(output) }
        catch (error: Exception) { deviceFile.failWrite(output); throw error }
        return id
    }
    private fun key(): java.security.Key {
        val alias = "operit-cloud-chat-sync"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized fun read(): JSONObject? {
        if (!file.baseFile.exists()) return null
        val bytes = file.readFully(); require(bytes.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0,12)))
        return JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
    }
    @Synchronized fun write(value: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val bytes = cipher.iv + cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8))
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (error: Exception) { file.failWrite(output); throw error }
    }
}
