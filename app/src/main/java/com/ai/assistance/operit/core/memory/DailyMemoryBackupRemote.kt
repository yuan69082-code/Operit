package com.ai.assistance.operit.core.memory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Opt-in encrypted binary assets in a dedicated private repository. Tokens are
 * provided by the settings action, never stored in a memory, archive, or log. */
internal class DailyMemoryBackupRemote(private val token: String) {
    private val client=OkHttpClient.Builder().followRedirects(false).callTimeout(180,TimeUnit.SECONDS).build()
    private fun body(response: okhttp3.Response): String {
        val stream=response.body?.charStream() ?: return ""
        return stream.use { reader ->
            val out=StringBuilder(); val buffer=CharArray(8192)
            var n=reader.read(buffer)
            while(n!=-1) { require(out.length+n<=1024*1024) { "远端元数据超过读取预算" }; out.append(buffer,0,n); n=reader.read(buffer) }
            out.toString()
        }
    }
    private fun path(repository: String): String {
        require(repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "仓库格式为用户名/仓库名" }
        return "/repos/$repository"
    }
    private fun request(path: String, method: String = "GET", body: JSONObject? = null, allowMissing: Boolean = false): JSONObject? {
        require(token.isNotBlank() && token.length<=2000)
        val builder=Request.Builder().url("https://api.github.com$path").header("Authorization","Bearer $token")
            .header("Accept","application/vnd.github+json").header("X-GitHub-Api-Version","2022-11-28")
        if(method!="GET") builder.method(method,body?.toString()?.toRequestBody("application/json".toMediaType()) ?: if(method=="DELETE") null else "{}".toRequestBody("application/json".toMediaType()))
        return client.newCall(builder.build()).execute().use { response ->
            if(response.code==404 && allowMissing) return@use null
            require(response.isSuccessful) { "GitHub备份请求未完成（HTTP ${response.code}）；未确认的副本不算成功" }
            val raw=body(response)
            if(raw.isBlank()) JSONObject() else if(raw.startsWith("[")) JSONObject().put("items",JSONArray(raw)) else JSONObject(raw)
        }
    }
    suspend fun createPrivate(name: String): String = withContext(Dispatchers.IO) {
        require(name.matches(Regex("[A-Za-z0-9_.-]{1,80}")))
        val created=requireNotNull(request("/user/repos","POST",JSONObject().put("name",name).put("private",true).put("auto_init",true)
            .put("description","Encrypted Operit memory backups; recovery password is kept separately.")))
        require(created.getBoolean("private")); created.getString("full_name")
    }
    suspend fun upload(repository: String, file: File, keep: Int = 5): JSONObject = withContext(Dispatchers.IO) {
        require(keep in 2..30 && file.extension=="opmem" && file.length() in 1..DailyMemoryBackup.MAX_BYTES+1024*1024)
        val base=path(repository)
        require(requireNotNull(request(base)).getBoolean("private")) { "只能把私人记忆的加密备份放入私有仓库" }
        val digest=DailyMemoryBackup.fileHash(file); val tag="operit-memory-"+file.nameWithoutExtension
        val release=request("$base/releases/tags/$tag",allowMissing=true) ?: requireNotNull(request("$base/releases","POST",
            JSONObject().put("tag_name",tag).put("name",tag).put("body","Encrypted memory data. SHA-256: $digest. Historical data only; execution authority is never restored.")
                .put("draft",false).put("prerelease",true).put("make_latest","false")))
        val assets=release.getJSONArray("assets")
        var asset: JSONObject?=null
        for(i in 0 until assets.length()) if(assets.getJSONObject(i).getString("name")==file.name) asset=assets.getJSONObject(i)
        if(asset==null) {
            val releaseId=release.getLong("id")
            val req=Request.Builder().url("https://uploads.github.com$base/releases/$releaseId/assets?name=${file.name}")
                .header("Authorization","Bearer $token").header("Accept","application/vnd.github+json")
                .post(file.asRequestBody("application/octet-stream".toMediaType())).build()
            asset=client.newCall(req).execute().use { response ->
                require(response.isSuccessful) { "加密文件尚未完整上传（HTTP ${response.code}），本机副本保留" }
                JSONObject(body(response))
            }
        }
        val verified=requireNotNull(asset)
        require(verified.getString("state")=="uploaded" && verified.getLong("size")==file.length() && verified.optString("digest")=="sha256:$digest") { "远端大小或SHA-256校验未通过，不能删旧备份" }
        // Only our completed backup releases are eligible; unrelated releases stay untouched.
        val releases=requireNotNull(request("$base/releases?per_page=100")).getJSONArray("items")
        val own=(0 until releases.length()).map { releases.getJSONObject(it) }.filter { it.optString("tag_name").startsWith("operit-memory-") && it.optString("body").startsWith("Encrypted memory data. SHA-256:") }
        var removed=0
        for(old in own.drop(keep).take(8)) {
            if(old.getLong("id")==release.getLong("id")) continue
            request("$base/releases/${old.getLong("id")}","DELETE"); removed++
        }
        JSONObject().put("verified",true).put("sha256",digest).put("url",release.getString("html_url")).put("removed_old_copies",removed)
            .put("retention_pending",own.size-removed>keep).put("meaning","独立备份副本；不是双机同步，也不会改变记忆内容或执行旧行动")
    }
}
