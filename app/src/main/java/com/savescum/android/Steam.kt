package com.savescum.android

import android.os.Build
import android.util.Log
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.authentication.AuthenticationException
import `in`.dragonbra.javasteam.steam.authentication.IAuthenticator
import `in`.dragonbra.javasteam.steam.authentication.IChallengeUrlChanged
import `in`.dragonbra.javasteam.steam.authentication.SteamAuthentication
import `in`.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.io.RandomAccessFile
import java.security.Security
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.random.Random

/** A problem to show the user as it is. */
class Trouble(message: String, val signedOut: Boolean = false) : Exception(message)

data class Account(val name: String, val token: String)

data class CloudFile(val name: String, val sha: String, val time: Long, val size: Int)

/** Where backups are kept. Steam's cloud, or a stand-in for tests. */
interface Cloud {
    val label: String get() = "Steam"
    /** Whether a file here is the one in the cloud. */
    fun same(file: File, from: CloudFile) = Backup.sha1(file) == from.sha
    suspend fun list(account: Account, app: Int): List<CloudFile>
    suspend fun download(account: Account, app: Int, file: CloudFile, to: File)
    suspend fun upload(account: Account, app: Int, files: Map<String, File>)
}

/** Steam sign-in and cloud files, over the same connection the Steam program uses. */
object Steam : Cloud {
    private const val TAG = "SaveScum"
    private const val LOGIN_ID = 0x5A5C01      // differs from Steam's own, so signing in here doesn't sign it out

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var client: SteamClient? = null
    private var pump: Job? = null
    private val connected = MutableStateFlow<Boolean?>(null)
    private val logon = MutableStateFlow<EResult?>(null)

    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()

    private val deviceName = "${Build.MANUFACTURER} ${Build.MODEL} (SaveScum)"

    init {
        // Android's built-in "BC" security provider is cut down. JavaSteam needs the full one.
        Security.removeProvider("BC")
        Security.addProvider(BouncyCastleProvider())
    }

    private suspend fun connect(): SteamClient = lock.withLock {
        client?.let { if (connected.value == true) return it }
        close()
        val c = SteamClient()
        val callbacks = CallbackManager(c)
        callbacks.subscribe(ConnectedCallback::class.java) { connected.value = true }
        callbacks.subscribe(DisconnectedCallback::class.java) {
            connected.value = false
            logon.value = null
        }
        callbacks.subscribe(LoggedOnCallback::class.java) { logon.value = it.result }
        connected.value = null
        client = c
        pump = scope.launch {
            while (isActive) runCatching { callbacks.runWaitCallbacks(500L) }.onFailure { Log.w(TAG, "callback", it) }
        }
        c.connect()
        if (withTimeoutOrNull(20_000) { connected.filterNotNull().first() } != true) {
            close()
            throw Trouble("Couldn't reach Steam. Check your internet connection.")
        }
        c
    }

    private fun close() {
        runCatching { client?.disconnect() }
        pump?.cancel()
        client = null
        pump = null
        connected.value = null
        logon.value = null
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) { lock.withLock { close() } }

    // ── Signing in ──────────────────────────────────────────────────────────

    /** Waits for the user to approve the link in the Steam app, on this phone or by scanning it. */
    suspend fun signInByLink(onLink: (String) -> Unit): Account = withContext(Dispatchers.IO) {
        friendly {
            val session = SteamAuthentication(connect()).beginAuthSessionViaQR(details()).await()
            session.challengeUrlChanged = IChallengeUrlChanged { s -> s?.challengeUrl?.let(onLink) }
            onLink(session.challengeUrl)
            session.pollingWaitForResult().await().let { Account(it.accountName, it.refreshToken) }
        }
    }

    /** What Steam wants after the password. The screen completes [answer] with the code. */
    class CodeRequest(val email: Boolean, val wrong: Boolean, val answer: CompletableDeferred<String> = CompletableDeferred())

    /** The password goes to Steam, encrypted with Steam's own key, and is never stored. */
    suspend fun signInByPassword(name: String, password: String, onApprove: () -> Unit, onCode: (CodeRequest) -> Unit): Account =
        withContext(Dispatchers.IO) {
            friendly {
                val d = details().apply {
                    username = name
                    this.password = password
                    authenticator = object : IAuthenticator {
                        override fun acceptDeviceConfirmation() = scope.future { onApprove(); true }
                        override fun getDeviceCode(previousCodeWasIncorrect: Boolean) = ask(false, previousCodeWasIncorrect)
                        override fun getEmailCode(email: String?, previousCodeWasIncorrect: Boolean) = ask(true, previousCodeWasIncorrect)
                        private fun ask(email: Boolean, wrong: Boolean) =
                            scope.future { CodeRequest(email, wrong).also(onCode).answer.await().trim() }
                    }
                }
                val session = try {
                    SteamAuthentication(connect()).beginAuthSessionViaCredentials(d).await()
                } finally {
                    d.password = null
                }
                session.pollingWaitForResult().await().let { Account(it.accountName, it.refreshToken) }
            }
        }

    private fun details() = AuthSessionDetails().apply {
        deviceFriendlyName = deviceName
        persistentSession = true
    }

    private inline fun <T> friendly(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        if (e is Trouble || e is kotlinx.coroutines.CancellationException) throw e
        Log.w(TAG, "sign-in", e)
        val why = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<AuthenticationException>().firstOrNull()?.result
        throw Trouble(
            when (why) {
                EResult.InvalidPassword -> "Steam says the name or password is wrong."
                EResult.RateLimitExceeded, EResult.AccountLoginDeniedThrottle -> "Too many tries. Steam wants you to wait a while."
                EResult.Expired, EResult.FileNotFound -> "That sign-in ran out of time. Try again."
                EResult.TwoFactorCodeMismatch, EResult.InvalidLoginAuthCode -> "That code wasn't right. Try again."
                null -> "Sign-in didn't finish: ${e.message ?: "unknown problem"}"
                else -> "Steam didn't accept the sign-in ($why)."
            }
        )
    }

    private suspend fun cloud(account: Account): SteamCloud {
        val c = connect()
        if (logon.value != EResult.OK) {
            logon.value = null
            c.getHandler(SteamUser::class.java)!!.logOn(LogOnDetails().apply {
                username = account.name
                accessToken = account.token
                shouldRememberPassword = true
                loginID = LOGIN_ID
                machineName = deviceName
            })
            when (val r = withTimeoutOrNull(30_000) { logon.filterNotNull().first() }) {
                EResult.OK -> Unit
                null -> { disconnect(); throw Trouble("Steam took too long to answer. Try again.") }
                EResult.InvalidPassword, EResult.AccessDenied, EResult.Expired, EResult.Revoked ->
                    throw Trouble("Steam has signed this phone out. Sign in again.", signedOut = true)
                else -> { disconnect(); throw Trouble("Steam sign-in didn't work ($r). Try again soon.") }
            }
        }
        return c.getHandler(SteamCloud::class.java)!!
    }

    // ── Cloud files ─────────────────────────────────────────────────────────

    override suspend fun list(account: Account, app: Int): List<CloudFile> = withContext(Dispatchers.IO) {
        val all = cloud(account).getAppFileListChange(app).await()
        all.files.filter { !it.persistState.toString().endsWith("Deleted") }.map { f ->
            CloudFile(all.pathPrefixes.getOrElse(f.pathPrefixIndex) { "" } + f.filename,
                f.shaFile.joinToString("") { "%02x".format(it) }, f.timestamp.time, f.rawFileSize)
        }
    }

    override suspend fun download(account: Account, app: Int, file: CloudFile, to: File): Unit = withContext(Dispatchers.IO) {
        val info = cloud(account).clientFileDownload(app, file.name).await()
        if (info.encrypted) throw Trouble("Steam sent the backup encrypted, which SaveScum can't read.")
        if (info.urlHost.isEmpty()) throw Trouble("Steam didn't offer a download for the backup. Try again.")
        val request = Request.Builder().url((if (info.useHttps) "https://" else "http://") + info.urlHost + info.urlPath)
            .headers(headers(info.requestHeaders.map { it.name to it.value })).build()
        val part = File(to.path + ".part")
        http.newCall(request).execute().use { r ->
            if (!r.isSuccessful) throw Trouble("The download from Steam failed (${r.code}). Try again.")
            var input = r.body.byteStream()
            if (info.fileSize != info.rawFileSize) {        // Steam zips some files for the trip
                input = ZipInputStream(input).also { it.nextEntry ?: throw Trouble("The download from Steam was empty.") }
            }
            input.use { i -> part.outputStream().use { i.copyTo(it) } }
        }
        if (Backup.sha1(part) != file.sha) {
            part.delete()
            throw Trouble("The download from Steam was damaged. Try again.")
        }
        part.copyTo(to, overwrite = true)
        part.delete()
    }

    /** Uploads the files together. Steam keeps the old ones if any of them fails. */
    override suspend fun upload(account: Account, app: Int, files: Map<String, File>): Unit = withContext(Dispatchers.IO) {
        val cloud = cloud(account)
        val build = cloud.getAppFileListChange(app).await().appBuildIDHwm
        val batch = cloud.beginAppUploadBatch(appId = app, machineName = deviceName, filesToUpload = files.keys.toList(),
            filesToDelete = emptyList(), clientId = Random.nextLong(), appBuildId = build).await()
        var ok = false
        try {
            for ((name, file) in files) send(cloud, app, name, file, batch.batchID)
            ok = true
        } finally {
            // Steam has to hear about it even if the user stopped us
            withContext(NonCancellable) { runCatching { cloud.completeAppUploadBatch(app, batch.batchID, if (ok) EResult.OK else EResult.Fail).await() } }
        }
    }

    private suspend fun send(cloud: SteamCloud, app: Int, name: String, file: File, batch: Long) {
        val sha = Backup.sha1(file).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val size = file.length().toInt()
        val info = cloud.beginFileUpload(appId = app, fileSize = size, rawFileSize = size, fileSha = sha,
            timestamp = Date(), filename = name, canEncrypt = false, uploadBatchId = batch).await()
        var sent = false
        try {
            for (b in info.blockRequests) {
                val body = if (b.explicitBodyData.isNotEmpty()) b.explicitBodyData.toRequestBody(null)
                else FilePart(file, b.blockOffset, b.blockLength.toLong())
                val request = Request.Builder().url((if (b.useHttps) "https://" else "http://") + b.urlHost + b.urlPath)
                    .headers(headers(b.requestHeaders.map { it.name to it.value }))
                    .method(if (b.httpMethod == 3) "POST" else "PUT", body).build()
                http.newCall(request).execute().use { if (!it.isSuccessful) throw Trouble("The upload to Steam failed (${it.code}). Try again.") }
            }
            sent = true
        } finally {
            val kept = withContext(NonCancellable) { runCatching { cloud.commitFileUpload(sent, app, sha, name).await() }.getOrDefault(false) }
            if (sent && !kept) throw Trouble("Steam didn't accept the upload. The game's cloud space may be full.")
        }
    }

    private fun headers(list: List<Pair<String, String>>) =
        Headers.Builder().apply { list.forEach { (k, v) -> addUnsafeNonAscii(k, v) } }.build()

    /** Sends part of a file without loading all of it. */
    private class FilePart(val file: File, val from: Long, val length: Long) : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            RandomAccessFile(file, "r").use { f ->
                f.seek(from)
                val buf = ByteArray(1 shl 16)
                var left = length
                while (left > 0) {
                    val n = f.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n < 0) break
                    sink.write(buf, 0, n)
                    left -= n
                }
            }
        }
    }

    /** Finds a game's Steam number by name, from the public store. */
    suspend fun searchGames(name: String): List<Pair<Int, String>> = withContext(Dispatchers.IO) {
        val url = "https://store.steampowered.com/api/storesearch/?l=english&cc=US&term=" + java.net.URLEncoder.encode(name, "UTF-8")
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val items = org.json.JSONObject(r.body.string()).optJSONArray("items") ?: return@use emptyList()
                (0 until items.length()).map { items.getJSONObject(it) }.map { it.getInt("id") to it.getString("name") }
            }
        } catch (e: Exception) {
            throw Trouble("Couldn't search the Steam store. Check your internet connection.")
        }
    }
}
