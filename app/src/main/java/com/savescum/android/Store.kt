package com.savescum.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What this phone knows about one game. */
data class Link(
    val places: List<Place> = emptyList(),
    val lastPhone: String? = null,
    val lastCloud: String? = null,
    val synced: Long = 0,
    val app: String = "",
    val name: String = "",
)

/** Settings, saved as one small file in the app's private storage. */
class Store(context: Context) {
    private val file = File(context.filesDir, "state.json")
    private val json = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    @Synchronized private fun save() {
        val part = File(file.path + ".part")
        part.writeText(json.toString())
        part.renameTo(file)
    }

    init {
        // The default used to be Just Cause. Move over once, and it can still be picked again
        if (!json.has("leftJustCause")) {
            json.put("leftJustCause", true)
            if (json.optInt("host", 6880) == 6880) {
                json.remove("host")
                json.remove("hostName")
                forgetSyncs()
            }
            save()
        }
    }

    var hostApp: Int
        get() = json.optInt("host", 1110960)
        set(v) { json.put("host", v); save() }

    var hostName: String
        get() = json.optString("hostName", "Cosmoteer Demo")
        set(v) { json.put("hostName", v); save() }

    /** Where backups are kept: steam, google, dropbox or onedrive. */
    var where: String
        get() = json.optString("where", "steam")
        set(v) { json.put("where", v); save() }

    var sort: String
        get() = json.optString("sort")
        set(v) { json.put("sort", v); save() }

    var groupBy: String
        get() = json.optString("groupBy").takeIf { it in Shelf.GROUPS }.orEmpty()
        set(v) { json.put("groupBy", v); save() }

    /** The user's own IDs for the other services. */
    fun id(name: String): String = json.optJSONObject("ids")?.optString(name).orEmpty()
    fun setId(name: String, value: String) {
        json.put("ids", (json.optJSONObject("ids") ?: JSONObject()).put(name, value.filterNot { it.isWhitespace() }))
        save()
    }

    /** Takes over IDs that were filled in on the PC, which shares them along with the game list. */
    fun learnIds(library: JSONObject) {
        for (name in listOf("google_id", "google_secret", "dropbox_id", "onedrive_id"))
            if (id(name).isEmpty() && library.optString(name).isNotEmpty()) setId(name, library.getString(name))
    }

    fun keyring(service: String) = object : Keyring {
        override fun id(name: String) = this@Store.id(name)
        override var login: JSONObject
            get() = runCatching { JSONObject(unlock(json.getJSONObject("logins").getString(service))) }.getOrDefault(JSONObject())
            set(v) {
                json.put("logins", (json.optJSONObject("logins") ?: JSONObject()).apply { if (v.length() == 0) remove(service) else put(service, lock(v.toString())) })
                save()
            }
    }

    /** The game that was started from here, to back up when the user comes back, even if Android closed us meanwhile. */
    var playing: String?
        get() = json.optString("playing").ifEmpty { null }
        set(v) { json.put("playing", v ?: ""); save() }

    /** Games left out of the list on this phone, such as ones that only run on a PC. */
    var hidden: Set<String>
        get() = json.optJSONArray("hidden")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
        set(v) { json.put("hidden", JSONArray(v.toList())); save() }

    /** Hidden on the PC, but wanted on this phone anyway. */
    var unhidden: Set<String>
        get() = json.optJSONArray("unhidden")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
        set(v) { json.put("unhidden", JSONArray(v.toList())); save() }

    /** The app that plays each game, where one was chosen. */
    val apps: Map<String, String> get() = linkedGames.associateWith { link(it).app }.filterValues { it.isNotEmpty() }

    var account: Account?
        get() = runCatching {
            Account(json.getString("account"), unlock(json.getString("token")))
        }.getOrNull()
        set(v) {
            if (v == null) { json.remove("account"); json.remove("token") }
            else json.put("account", v.name).put("token", lock(v.token))
            save()
        }

    fun link(game: String): Link {
        val o = json.optJSONObject("games")?.optJSONObject(game) ?: return Link()
        val p = o.optJSONArray("places") ?: JSONArray()
        return Link((0 until p.length()).map { p.getJSONObject(it) }.map { Place(it.getString("root"), it.getString("path")) },
            o.optString("lastPhone").takeIf { o.has("lastPhone") }, o.optString("lastCloud").takeIf { o.has("lastCloud") },
            o.optLong("synced"), o.optString("app"), o.optString("name"))
    }

    fun setLink(game: String, l: Link?) {
        val all = json.optJSONObject("games") ?: JSONObject().also { json.put("games", it) }
        if (l == null) all.remove(game) else all.put(game, JSONObject()
            .put("places", JSONArray(l.places.map { JSONObject().put("root", it.root).put("path", it.path) }))
            .put("lastPhone", l.lastPhone).put("lastCloud", l.lastCloud).put("synced", l.synced)
            .put("app", l.app).put("name", l.name))
        save()
    }

    val linkedGames: Set<String> get() = json.optJSONObject("games")?.keys()?.asSequence()?.toSet() ?: emptySet()

    /** Another cloud game holds a different backup, so "last sync" no longer means anything. */
    fun forgetSyncs() = linkedGames.forEach { setLink(it, link(it).copy(lastPhone = null, lastCloud = null)) }

    // Sign-ins are encrypted with a key that never leaves this phone's secure storage
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("savescum", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("savescum", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun lock(text: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun unlock(text: String): String {
        val raw = Base64.decode(text, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12)) }
        return c.doFinal(raw, 12, raw.size - 12).decodeToString()
    }
}
