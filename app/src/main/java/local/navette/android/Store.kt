package local.navette.android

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

/** The account: a WebDAV folder (on Nextcloud, the user's files root) and a user. */
data class Account(val url: String, val user: String)

/** A local folder kept in sync with a folder under the account. */
data class SyncPair(
    val name: String,
    val local: String, // absolute path, e.g. /storage/emulated/0/Documents
    val remote: String, // relative to the account, e.g. Documents
    val interval: Int = 120, // seconds between checks for changes on the server
    val hidden: Boolean = false, // sync files and folders whose name starts with a dot
    val ignore: List<String> = emptyList(),
    val paused: Boolean = false,
)

data class Config(val account: Account? = null, val pairs: List<SyncPair> = emptyList())

/** The pair's full WebDAV address. */
fun Account.urlFor(remote: String): String =
    url.trimEnd('/') + "/" + remote.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/")

/**
 * Turns what was typed into the WebDAV address of the user's files: a bare Nextcloud server
 * (cloud.example) becomes https://cloud.example/remote.php/dav/files/USER; a full WebDAV
 * address is kept.
 */
fun webDavAddress(server: String, user: String): String {
    var url = server.trim().trimEnd('/')
    if ("://" !in url) url = "https://$url"
    val path = url.substringAfter("://").substringAfter('/', "")
    return if (path.isEmpty()) "$url/remote.php/dav/files/${android.net.Uri.encode(user)}" else url
}

/** config.json in the app's files: the account and the pairs. No password. */
object Store {
    private fun file(context: Context) = File(context.filesDir, "config.json")

    fun load(context: Context): Config {
        val file = file(context)
        if (!file.exists()) return Config()
        val root = JSONObject(file.readText())
        val account = root.optJSONObject("account")?.let { Account(it.getString("url"), it.getString("user")) }
        val pairs = root.optJSONArray("pairs") ?: JSONArray()
        return Config(account, (0 until pairs.length()).map { pairs.getJSONObject(it) }.map {
            val ignore = it.optJSONArray("ignore") ?: JSONArray()
            SyncPair(
                name = it.getString("name"),
                local = it.getString("local"),
                remote = it.getString("remote"),
                interval = it.optInt("interval", 120),
                hidden = it.optBoolean("hidden", false),
                ignore = (0 until ignore.length()).map { i -> ignore.getString(i) },
                paused = it.optBoolean("paused", false),
            )
        })
    }

    fun save(context: Context, config: Config) {
        val root = JSONObject()
        config.account?.let { root.put("account", JSONObject().put("url", it.url).put("user", it.user)) }
        root.put("pairs", JSONArray(config.pairs.map {
            JSONObject().put("name", it.name).put("local", it.local).put("remote", it.remote)
                .put("interval", it.interval).put("hidden", it.hidden).put("ignore", JSONArray(it.ignore))
                .put("paused", it.paused)
        }))
        val file = file(context)
        val temp = File(file.path + ".tmp")
        temp.writeText(root.toString(2))
        temp.renameTo(file)
    }

    /** Each pair's hashes, ETags, base copies and listing cache. */
    fun stateDir(context: Context, name: String) = File(context.filesDir, "state/$name")
}

/** The account's password, encrypted with a key that never leaves the Android Keystore. */
object Secrets {
    private const val ALIAS = "navette-account"
    private fun file(context: Context) = File(context.filesDir, "password")

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return generator.generateKey()
    }

    fun store(context: Context, password: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(password.toByteArray())
        file(context).writeText(Base64.encodeToString(sealed, Base64.NO_WRAP))
    }

    fun load(context: Context): String? {
        val file = file(context)
        if (!file.exists()) return null
        return runCatching {
            val sealed = Base64.decode(file.readText(), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12))
            String(cipher.doFinal(sealed, 12, sealed.size - 12))
        }.getOrNull()
    }
}
