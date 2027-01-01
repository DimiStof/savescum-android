package com.savescum.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** What a service needs remembered: the user's own app IDs, and their sign-in. */
interface Keyring {
    fun id(name: String): String
    var login: JSONObject
}

/** What the user has to do to sign in. Without [code], the service shows one to type in here. */
class SignInStep(val url: String, val code: String?, internal val device: String = "", internal val every: Int = 5, internal val until: Long = 0)

data class Folder(val where: String, val name: String)

private class Refused(val code: Int, val body: String, label: String) : IOException("$label answered with error $code.")

/** Google Drive, Dropbox or OneDrive. Each user registers their own free app, the same one as on their PC. */
abstract class Service(val key: String, override val label: String, val keys: Keyring, private val http: OkHttpClient) : Cloud {
    /** The IDs it needs, as (setting, label). */
    abstract val fields: List<Pair<String, String>>
    abstract val setup: String
    abstract val web: String
    open val ownFoldersOnly = false
    protected abstract val tokenUrl: String

    val registered get() = fields.all { keys.id(it.first).isNotEmpty() }
    val signedIn get() = registered && keys.login.has("refresh")
    val ready get() = signedIn && folder.isNotEmpty()
    val who: String get() = keys.login.optString("name")
    val folder: String get() = keys.login.optString("folder")
    val folderName: String get() = keys.login.optString("folderName")

    fun useFolder(f: Folder) = change { put("folder", f.where).put("folderName", f.name) }
    fun signOut() { keys.login = JSONObject() }
    protected fun change(edit: JSONObject.() -> Unit) { keys.login = keys.login.apply(edit) }

    // ── Requests ──

    private fun send(r: Request, to: File? = null): Pair<String, String?> {
        for (attempt in 0..4) {
            try {
                http.newCall(r).execute().use { a ->
                    if (a.isSuccessful) {
                        if (to == null) return a.body.string() to a.header("Location")
                        a.body.byteStream().use { i -> to.outputStream().use { i.copyTo(it) } }
                        return "" to null
                    }
                    val body = a.body.string()
                    val busy = a.code == 429 || a.code in 500..504 || (a.code == 403 && "ateLimitExceeded" in body)
                    if (!busy || attempt == 4) throw Refused(a.code, body.take(600), label)
                    Thread.sleep((a.header("Retry-After")?.toLongOrNull() ?: (1L shl attempt)).coerceAtMost(30) * 1000)
                }
            } catch (e: Refused) {
                throw e
            } catch (e: IOException) {
                if (attempt >= 1) throw Trouble("Couldn't reach $label. Check your internet connection.")
            }
        }
        error("unreachable")
    }

    /** A signed-in request. */
    protected fun call(method: String, url: String, body: RequestBody? = null, headers: Map<String, String> = emptyMap(), to: File? = null): Pair<String, String?> {
        for (fresh in listOf(false, true)) {
            val r = Request.Builder().url(url).header("Authorization", "Bearer ${token(fresh)}").method(method, body)
            headers.forEach { (k, v) -> r.header(k, v) }
            try {
                return send(r.build(), to)
            } catch (e: Refused) {
                if (e.code == 401 && !fresh && "missing_scope" !in e.body) continue
                throw explain(e.code, e.body) ?: e
            }
        }
        error("unreachable")
    }

    protected fun json(method: String, url: String, body: JSONObject? = null) = JSONObject(call(method, url, body?.toString()?.toRequestBody(JSON)).first.ifEmpty { "{}" })
    protected fun plain(url: String, to: File) { send(Request.Builder().url(url).build(), to) }

    protected open fun explain(code: Int, body: String): Trouble? = when {
        code == 507 || listOf("insufficient_space", "storageQuotaExceeded", "quotaLimitReached").any { it in body } ->
            Trouble("Your $label is full. The backup there is unchanged.")
        code == 401 -> Trouble("$label has signed this phone out. Sign in again in Settings.", signedOut = true)
        code == 404 || "not_found" in body -> Trouble("The folder $folderName isn't in your $label any more. Choose one in Settings.")
        else -> null
    }

    private fun token(fresh: Boolean): String = synchronized(this) {
        val login = keys.login
        val refresh = login.optString("refresh").ifEmpty { throw Trouble("Sign in to $label first, in Settings.", signedOut = true) }
        if (fresh || login.optLong("until") < System.currentTimeMillis() + 60_000) {
            try {
                keep(ask("grant_type" to "refresh_token", "refresh_token" to refresh))
            } catch (e: Refused) {
                throw if ("invalid_grant" in e.body) Trouble("$label has signed this phone out. Sign in again in Settings.", signedOut = true) else e
            }
        }
        keys.login.getString("access")
    }

    private fun keep(got: JSONObject) = change {
        put("access", got.getString("access_token")).put("until", System.currentTimeMillis() + got.optLong("expires_in", 3600) * 1000)
        got.optString("refresh_token").ifEmpty { null }?.let { put("refresh", it) }
    }

    protected open fun secrets() = mapOf("client_id" to keys.id(fields[0].first))
    private fun post(url: String, values: Map<String, String>) = JSONObject(send(Request.Builder().url(url).post(
        FormBody.Builder().apply { values.forEach { (k, v) -> add(k, v) } }.build()).build()).first)
    protected fun ask(vararg values: Pair<String, String>) = post(tokenUrl, secrets() + values)

    // ── Signing in ──

    abstract suspend fun begin(): SignInStep

    protected fun deviceCode(url: String, scope: String): SignInStep = try {
        val d = post(url, mapOf("client_id" to keys.id(fields[0].first), "scope" to scope))
        SignInStep(d.optString("verification_url").ifEmpty { d.getString("verification_uri") }, d.getString("user_code"), d.getString("device_code"),
            d.optInt("interval", 5), System.currentTimeMillis() + d.optLong("expires_in", 900) * 1000)
    } catch (e: Refused) { throw badSetup(e) }

    /** Waits until the code has been approved. */
    suspend fun wait(step: SignInStep) = withContext(Dispatchers.IO) {
        var every = step.every
        while (System.currentTimeMillis() < step.until) {
            delay(every * 1000L)
            try {
                signed(ask("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to step.device))
                return@withContext
            } catch (e: Refused) {
                when {
                    "authorization_pending" in e.body -> Unit
                    "slow_down" in e.body -> every += 5
                    "access_denied" in e.body || "authorization_declined" in e.body -> throw Trouble("The sign-in was turned down.")
                    "expired" in e.body -> break
                    else -> throw badSetup(e)
                }
            } catch (e: Trouble) {
                if (!e.message!!.startsWith("Couldn't reach")) throw e        // no connection for a moment: keep waiting
            }
        }
        throw Trouble("That code ran out of time. Try again.")
    }

    private fun badSetup(e: Refused): Trouble {
        val why = runCatching { JSONObject(e.body).let { it.optString("error_description").ifEmpty { it.optString("error") } } }.getOrDefault(e.body).take(160)
        return Trouble("$label didn't accept the ${fields[0].second}. Check that it's copied in full, and that every setup step was done. (${e.code}: $why)")
    }

    protected fun signed(got: JSONObject) {
        if (got.optString("refresh_token").isEmpty()) throw Trouble("$label didn't allow SaveScum to stay signed in. Try again.")
        val before = who
        keep(got)
        val name = whoNow()
        change {
            if (name != before) { remove("folder"); remove("folderName") }
            put("name", name)
        }
    }

    protected abstract fun whoNow(): String
    /** Used and total space, where the service says. */
    protected abstract fun spaceNow(): Pair<Long, Long?>
    protected abstract fun foldersIn(inside: String): List<Folder>
    protected abstract fun makeFolder(inside: String, name: String): Folder
    suspend fun space() = io { spaceNow() }
    suspend fun folders(inside: String) = io { foldersIn(inside) }
    suspend fun newFolder(inside: String, name: String) = io { makeFolder(inside, name) }

    // ── The backup ──

    protected abstract fun all(): List<CloudFile>
    protected abstract fun get(name: String, to: File)
    protected abstract fun put(name: String, file: File): CloudFile
    /** The service's own kind of checksum. */
    abstract fun digest(file: File): String

    override fun same(file: File, from: CloudFile) = digest(file) == from.sha

    override suspend fun list(account: Account, app: Int) = io { all() }

    override suspend fun download(account: Account, app: Int, file: CloudFile, to: File) = io {
        val part = File(to.path + ".part")
        try {
            get(file.name, part)
            if (file.sha.isNotEmpty() && digest(part) != file.sha) throw Trouble("The backup changed while it was downloading. Try again.")
            part.copyTo(to, overwrite = true)
        } finally { part.delete() }
        Unit
    }

    /** One after the other, in the order given: the index goes after the pieces it needs. */
    override suspend fun upload(account: Account, app: Int, files: Map<String, File>) = io {
        for ((name, file) in files) {
            val sent = put(name, file)
            if (sent.sha.isNotEmpty() && sent.sha != digest(file)) throw Trouble("The upload to $label was damaged on the way. Try again.")
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        try { block() } catch (e: Refused) { throw Trouble(e.message!!) }
    }

    companion object {
        val JSON = "application/json".toMediaType()
        val BYTES = "application/octet-stream".toMediaType()
        val KEYS = listOf("google", "dropbox", "onedrive")
        /** Long waits only for large files. */
        val web: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS).build() }

        fun of(key: String, keys: Keyring, http: OkHttpClient = web): Service = when (key) {
            "google" -> Google(keys, http)
            "dropbox" -> Dropbox(keys, http)
            else -> OneDrive(keys, http)
        }
        fun label(key: String) = when (key) { "google" -> "Google Drive"; "dropbox" -> "Dropbox"; "onedrive" -> "OneDrive"; else -> "Steam Cloud" }

        fun hash(kind: String, file: File): ByteArray = MessageDigest.getInstance(kind).also { d ->
            file.inputStream().use { i ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = i.read(buf); if (n < 0) break; d.update(buf, 0, n) }
            }
        }.digest()
        fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
    }
}

class Google(keys: Keyring, http: OkHttpClient) : Service("google", "Google Drive", keys, http) {
    override val fields = listOf("google_id" to "Client ID", "google_secret" to "Client secret")
    override val web = "https://console.cloud.google.com/projectcreate"
    override val setup = "1. At console.cloud.google.com, make a project with any name.\n2. Search for Google Drive API there, and press Enable.\n" +
        "3. Open Google Auth Platform, press Get started, and choose External.\n4. Under Audience, press Publish app. Without this, Google signs you out every 7 days.\n" +
        "5. Under Clients, create one with the type TVs and Limited Input devices.\n6. Put its Client ID and Client secret in here."
    override val ownFoldersOnly = true
    override val tokenUrl = "https://oauth2.googleapis.com/token"
    private val api = "https://www.googleapis.com/drive/v3/files"
    private val kind = "application/vnd.google-apps.folder"
    private var ids = emptyMap<String, String>()

    override fun secrets() = super.secrets() + ("client_secret" to keys.id("google_secret"))
    override suspend fun begin() = withContext(Dispatchers.IO) { deviceCode("https://oauth2.googleapis.com/device/code", "https://www.googleapis.com/auth/drive.file") }

    private fun about(field: String) = json("GET", "https://www.googleapis.com/drive/v3/about?fields=$field").getJSONObject(field)
    override fun whoNow() = about("user").let { it.optString("emailAddress").ifEmpty { it.optString("displayName") } }
    override fun spaceNow() = about("storageQuota").let { it.optString("usage", "0").toLong() to it.optString("limit").toLongOrNull() }

    private fun find(q: String, what: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var page = ""
        do {
            val url = api.toHttpUrl().newBuilder().addQueryParameter("q", q).addQueryParameter("fields", "nextPageToken,files($what)")
                .addQueryParameter("pageSize", "1000").addQueryParameter("orderBy", "modifiedTime")
            if (page.isNotEmpty()) url.addQueryParameter("pageToken", page)
            val got = json("GET", url.build().toString())
            out += got.getJSONArray("files").objects()
            page = got.optString("nextPageToken")
        } while (page.isNotEmpty())
        return out
    }

    private fun file(f: JSONObject) = CloudFile(f.getString("name"), f.optString("sha1Checksum"), 0, f.optString("size", "0").toInt())

    override fun all(): List<CloudFile> {
        // Drive allows two files with one name. The newest wins, as it's last in this order
        val found = find("'$folder' in parents and trashed=false", "id,name,size,sha1Checksum,modifiedTime").associateBy { it.getString("name") }
        if (found.isEmpty() && json("GET", "$api/$folder?fields=trashed").optBoolean("trashed"))
            throw Trouble("The folder $folderName is in your Google Drive's bin. Choose another in Settings.")
        ids = found.mapValues { it.value.getString("id") }
        return found.values.map { file(it) }
    }

    override fun get(name: String, to: File) { call("GET", "$api/${ids.getValue(name)}?alt=media", to = to) }

    override fun put(name: String, file: File): CloudFile {
        val old = ids[name]
        val base = api.replace("/drive/", "/upload/drive/")
        val ask = "uploadType=resumable&fields=id,name,size,sha1Checksum,modifiedTime"
        val meta = JSONObject()
        if (old == null) meta.put("name", name).put("parents", JSONArray(listOf(folder)))
        val place = call(if (old == null) "POST" else "PATCH", if (old == null) "$base?$ask" else "$base/$old?$ask", meta.toString().toRequestBody(JSON)).second
            ?: throw Trouble("Google Drive didn't accept the upload. Try again.")
        val made = JSONObject(call("PUT", place, file.asRequestBody(BYTES)).first)
        ids = ids + (name to made.getString("id"))
        return file(made)
    }

    override fun foldersIn(inside: String) = find("mimeType='$kind' and trashed=false", "id,name").map { Folder(it.getString("id"), it.getString("name")) }
    override fun makeFolder(inside: String, name: String) =
        Folder(json("POST", "$api?fields=id", JSONObject().put("name", name).put("mimeType", kind)).getString("id"), name)
    override fun digest(file: File) = hash("SHA-1", file).toByteString().hex()
}

class Dropbox(keys: Keyring, http: OkHttpClient) : Service("dropbox", "Dropbox", keys, http) {
    override val fields = listOf("dropbox_id" to "App key")
    override val web = "https://www.dropbox.com/developers/apps/create"
    override val setup = "1. At dropbox.com/developers/apps, create an app with Scoped access and Full Dropbox, and any name.\n2. On its Permissions page, tick " +
        "files.metadata.read, files.content.read and files.content.write, then press Submit. Do this before you sign in.\n" +
        "3. On its Settings page, copy the App key and put it in here."
    override val tokenUrl = "https://api.dropboxapi.com/oauth2/token"
    internal var big = 140_000_000
    internal var partSize = 32_000_000
    private var verifier = ""

    override suspend fun begin(): SignInStep {
        verifier = ByteArray(48).also { SecureRandom().nextBytes(it) }.toByteString().base64Url().trimEnd('=')
        val challenge = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()).toByteString().base64Url().trimEnd('=')
        return SignInStep("https://www.dropbox.com/oauth2/authorize".toHttpUrl().newBuilder().addQueryParameter("client_id", keys.id("dropbox_id"))
            .addQueryParameter("response_type", "code").addQueryParameter("token_access_type", "offline")
            .addQueryParameter("code_challenge", challenge).addQueryParameter("code_challenge_method", "S256").build().toString(), null)
    }

    suspend fun finish(code: String) = withContext(Dispatchers.IO) {
        try {
            signed(ask("grant_type" to "authorization_code", "code" to code.trim(), "code_verifier" to verifier))
        } catch (e: Refused) {
            throw Trouble(if ("invalid_grant" in e.body) "Dropbox didn't accept that code. Open the page again for a new one."
                else "Dropbox didn't accept the App key. Check that it's copied in full.")
        }
    }

    override fun explain(code: Int, body: String) = if ("missing_scope" in body || "not permitted to access this endpoint" in body)
        Trouble("Your Dropbox app is missing a permission. On its Permissions page, tick files.metadata.read, files.content.read and files.content.write, " +
            "press Submit, then sign in again here.") else super.explain(code, body)

    private fun rpc(name: String, body: String) = JSONObject(call("POST", "https://api.dropboxapi.com/2/$name", body.toRequestBody(JSON)).first)
    override fun whoNow(): String = rpc("users/get_current_account", "null").getString("email")
    override fun spaceNow() = rpc("users/get_space_usage", "null").let { o ->
        o.getLong("used") to o.optJSONObject("allocation")?.optLong("allocated")?.takeIf { it > 0 } }

    private fun entries(path: String): List<JSONObject> {
        var got = rpc("files/list_folder", JSONObject().put("path", if (path == "/") "" else path).put("limit", 2000).toString())
        val out = got.getJSONArray("entries").objects().toMutableList()
        while (got.optBoolean("has_more")) {
            got = rpc("files/list_folder/continue", JSONObject().put("cursor", got.getString("cursor")).toString())
            out += got.getJSONArray("entries").objects()
        }
        return out
    }

    private fun path(name: String) = "${folder.trimEnd('/')}/$name"
    private fun file(f: JSONObject) = CloudFile(f.getString("name"), f.optString("content_hash"), 0, f.getInt("size"))
    override fun all() = entries(folder).filter { it.getString(".tag") == "file" }.map { file(it) }

    private fun content(name: String, arg: JSONObject, body: RequestBody = ByteArray(0).toRequestBody(BYTES), to: File? = null) =
        call("POST", "https://content.dropboxapi.com/2/files/$name", body, mapOf("Dropbox-API-Arg" to ascii(arg.toString())), to).first
    private fun ascii(s: String) = buildString { for (c in s) if (c.code in 32..126) append(c) else append("\\u%04x".format(c.code)) }

    override fun get(name: String, to: File) { content("download", JSONObject().put("path", path(name)), to = to) }

    override fun put(name: String, file: File): CloudFile {
        val commit = JSONObject().put("path", path(name)).put("mode", "overwrite").put("mute", true)
        if (file.length() <= big) return file(JSONObject(content("upload", commit, file.asRequestBody(BYTES))))
        file.inputStream().use { i ->
            val buf = ByteArray(partSize)
            fun next(): RequestBody {
                var n = 0
                while (n < buf.size) { val r = i.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                return buf.copyOf(n).toRequestBody(BYTES)
            }
            var part = next()
            var done = part.contentLength()
            val session = JSONObject(content("upload_session/start", JSONObject(), part)).getString("session_id")
            val at = { JSONObject().put("session_id", session).put("offset", done) }
            while (file.length() - done > partSize) {
                part = next()
                content("upload_session/append_v2", JSONObject().put("cursor", at()), part)
                done += part.contentLength()
            }
            return file(JSONObject(content("upload_session/finish", JSONObject().put("cursor", at()).put("commit", commit), next())))
        }
    }

    override fun foldersIn(inside: String) = entries(inside).filter { it.getString(".tag") == "folder" }
        .map { Folder(it.getString("path_display"), it.getString("name")) }.sortedBy { it.name.lowercase() }
    override fun makeFolder(inside: String, name: String) = rpc("files/create_folder_v2", JSONObject().put("path", "${inside.trimEnd('/')}/$name").toString())
        .getJSONObject("metadata").getString("path_display").let { Folder(it, it.trim('/')) }

    /** The SHA-256 of the SHA-256 of every 4 MB. */
    override fun digest(file: File): String {
        val whole = MessageDigest.getInstance("SHA-256")
        var part = MessageDigest.getInstance("SHA-256")
        var left = 4 shl 20
        file.inputStream().use { i ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = i.read(buf, 0, minOf(buf.size, left))
                if (n < 0) break
                part.update(buf, 0, n)
                left -= n
                if (left == 0) { whole.update(part.digest()); part = MessageDigest.getInstance("SHA-256"); left = 4 shl 20 }
            }
        }
        if (left < 4 shl 20) whole.update(part.digest())
        return whole.digest().toByteString().hex()
    }
}

class OneDrive(keys: Keyring, http: OkHttpClient) : Service("onedrive", "OneDrive", keys, http) {
    override val fields = listOf("onedrive_id" to "Application ID")
    override val web = "https://portal.azure.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade"
    override val setup = "1. At portal.azure.com, open App registrations and press New registration. If Microsoft says you have no directory, it wants you to sign up for " +
        "Azure first. That's free, but may ask for a card.\n2. Use any name, and choose personal Microsoft accounts.\n3. Under Authentication, set Allow public client " +
        "flows to Yes, and save.\n4. On Overview, copy the Application (client) ID and put it in here."
    private val login = "https://login.microsoftonline.com/consumers/oauth2/v2.0"
    override val tokenUrl = "$login/token"
    private val api = "https://graph.microsoft.com/v1.0/me/drive"

    override suspend fun begin() = withContext(Dispatchers.IO) { deviceCode("$login/devicecode", "Files.ReadWrite offline_access") }

    private fun at(path: String, tail: String): String {
        if (path.trim('/').isEmpty()) return "$api/root$tail"
        val url = "https://x/".toHttpUrl().newBuilder().apply { path.trim('/').split('/').forEach { addPathSegment(it) } }.build()
        return "$api/root:${url.encodedPath.removePrefix("//").let { "/" + it.trimStart('/') }}:$tail"
    }

    override fun whoNow() = (json("GET", api).optJSONObject("owner")?.optJSONObject("user") ?: JSONObject())
        .let { it.optString("email").ifEmpty { it.optString("displayName").ifEmpty { "Signed in" } } }
    override fun spaceNow() = (json("GET", api).optJSONObject("quota") ?: JSONObject()).let { q -> q.optLong("used") to q.optLong("total").takeIf { it > 0 } }

    private fun children(path: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var url = at(path, "/children") + "?\$top=999"
        while (url.isNotEmpty()) {
            val got = json("GET", url)
            out += got.getJSONArray("value").objects()
            url = got.optString("@odata.nextLink")
        }
        return out
    }

    private fun file(f: JSONObject) = CloudFile(f.getString("name"), f.optJSONObject("file")?.optJSONObject("hashes")?.optString("quickXorHash").orEmpty(), 0, f.getInt("size"))
    override fun all() = children(folder).filter { it.has("file") }.map { file(it) }

    override fun get(name: String, to: File) {
        // The address that comes back is good on its own. Sending our sign-in along with it is refused
        plain(json("GET", at("$folder/$name", "").removeSuffix(":")).optString("@microsoft.graph.downloadUrl")
            .ifEmpty { throw Trouble("OneDrive didn't offer a download for the backup. Try again.") }, to)
    }

    override fun put(name: String, file: File) = file(JSONObject(call("PUT", at("$folder/$name", "/content"), file.asRequestBody(BYTES)).first))
    override fun foldersIn(inside: String) = children(inside).filter { it.has("folder") }
        .map { Folder("${inside.trimEnd('/')}/${it.getString("name")}", it.getString("name")) }.sortedBy { it.name.lowercase() }
    override fun makeFolder(inside: String, name: String) = json("POST", at(inside, "/children"), JSONObject().put("name", name).put("folder", JSONObject())
        .put("@microsoft.graph.conflictBehavior", "fail")).let { Folder("${inside.trimEnd('/')}/${it.getString("name")}", "$inside/$name".trim('/')) }

    /** Microsoft's QuickXorHash: every byte is XORed into 160 bits, 11 bits further along each time. */
    override fun digest(file: File): String {
        val fold = ByteArray(160)           // bytes 160 apart land on the same spot
        var size = 0L
        file.inputStream().use { i ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                for (k in 0 until n) { val at = ((size + k) % 160).toInt(); fold[at] = (fold[at].toInt() xor buf[k].toInt()).toByte() }
                size += n
            }
        }
        var out = BigInteger.ZERO
        for (k in 0 until 160) out = out xor (BigInteger.valueOf(fold[k].toLong() and 0xff) shl (k * 11 % 160))
        out = (out xor (out shr 160)) and (BigInteger.ONE.shl(160) - BigInteger.ONE)
        out = out xor (BigInteger.valueOf(size) shl 96)
        return ByteArray(20) { k -> (out shr (k * 8)).toByte() }.toByteString().base64()
    }
}
