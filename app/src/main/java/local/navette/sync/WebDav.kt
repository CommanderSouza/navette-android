package local.navette.sync

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

private val XML = "application/xml; charset=utf-8".toMediaType()

private const val LIST_QUERY = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/>""" +
    """<d:getetag/><d:getcontentlength/></d:prop></d:propfind>"""

private val client: OkHttpClient by lazy {
    // Large files take as long as they take; give up only when nothing moves for a minute.
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
}

internal fun cleanEtag(etag: String) = etag.removePrefix("W/").replace("\"", "")

private class Item(val path: String, val etag: String, val size: Long, val folder: Boolean)

private data class FolderListing(
    val etag: String,
    val files: List<RemoteFile>,
    val folders: List<Pair<String, String>>, // path, etag
)

/** WebDAV, e.g. https://cloud.example/remote.php/dav/files/USER/Folder */
class WebDav(url: String, private val user: String, private val password: String, private val include: Filter) : Remote {
    private val base: HttpUrl = (if (url.endsWith("/")) url else "$url/").toHttpUrl()
    // The path part of the URL, decoded, as servers echo it back in hrefs.
    private val prefix = "/" + base.pathSegments.filter { it.isNotEmpty() }.joinToString("/")
    private var cacheFile: File? = null
    private var cacheKey = ""

    /**
     * Remember the listing in [file] and, on Nextcloud (whose folder ETags change whenever
     * anything inside changes), only look inside folders whose ETag moved: a quiet check is one
     * request instead of one per folder. [filterKey] names the rules behind `include` (hidden
     * files, ignore patterns): a listing made for another address or under other rules is never
     * reused.
     */
    fun useListingCache(file: File, filterKey: String) {
        if ("/remote.php/" in base.encodedPath) {
            cacheFile = file
            cacheKey = "$base\n$filterKey"
        }
    }

    private fun urlFor(path: String): HttpUrl {
        val builder = base.newBuilder()
        builder.removePathSegment(base.pathSize - 1) // the empty one after the trailing slash
        path.split('/').forEach { builder.addPathSegment(it) }
        return builder.build()
    }

    private fun request(method: String, path: String, body: RequestBody? = null, headers: Map<String, String> = emptyMap(),
                        transfer: Boolean = false): Response {
        val builder = Request.Builder()
            .url(if (path.isEmpty()) base else urlFor(path))
            .header("Authorization", Credentials.basic(user, password))
            .header("User-Agent", "Navette")
            .method(method, body)
        headers.forEach { (name, value) -> builder.header(name, value) }
        val call = (if (transfer) client else client.newBuilder().callTimeout(120, TimeUnit.SECONDS).build())
            .newCall(builder.build())
        val response = try {
            call.execute()
        } catch (failure: IOException) {
            throw IOException("Could not reach the server: ${failure.message ?: failure.javaClass.simpleName}", failure)
        }
        if (response.code == 401) {
            response.close()
            throw IOException("The server refused the username or password.")
        }
        return response
    }

    // Nextcloud sends the real ETag in OC-ETag when ETag is weakened by a proxy.
    private fun etagOf(response: Response) = cleanEtag(response.header("OC-ETag") ?: response.header("ETag") ?: "")

    private fun propfind(path: String, depth: String, query: String = LIST_QUERY): List<Item> {
        request("PROPFIND", path, query.toRequestBody(XML), mapOf("Depth" to depth)).use { response ->
            if (response.code == 404) {
                throw IOException(if (path.isEmpty()) "The sync folder does not exist on the server." else "“$path” is not on the server.")
            }
            if (response.code != 207) throw IOException("The server answered ${response.code} when listing files.")
            return parseMultistatus(response.body.string())
        }
    }

    private fun parseMultistatus(xml: String): List<Item> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = try {
            factory.newDocumentBuilder().parse(xml.byteInputStream())
        } catch (failure: Exception) {
            throw IOException("The server's file list could not be read: ${failure.message}")
        }
        val out = mutableListOf<Item>()
        val responses = document.getElementsByTagNameNS("*", "response")
        for (i in 0 until responses.length) {
            val element = responses.item(i) as Element
            fun text(name: String) = element.getElementsByTagNameNS("*", name).item(0)?.textContent?.trim() ?: ""
            val folder = element.getElementsByTagNameNS("*", "collection").length > 0
            // hrefs may be absolute URLs or paths, escaped; make them relative to the folder.
            val href = text("href")
            val url = if ("://" in href) href.toHttpUrlOrNull() else base.resolve(href)
            val decoded = url?.pathSegments?.joinToString("/", prefix = "/")?.trimEnd('/') ?: continue
            if (decoded != prefix && !decoded.startsWith(prefix.trimEnd('/') + "/")) continue
            val path = decoded.removePrefix(prefix).trim('/')
            out += Item(path, cleanEtag(text("getetag")), text("getcontentlength").toLongOrNull() ?: 0, folder)
        }
        return out
    }

    /** Asks the server about the folder itself: throws when the login or the address is wrong. */
    fun check() {
        propfind("", "0", """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>""")
    }

    /** The subfolders of [path], for choosing what to sync. */
    fun folders(path: String): List<String> =
        propfind(if (path.isEmpty()) "" else "$path/", "1").filter { it.folder && it.path != path && it.path.isNotEmpty() }
            .map { it.path }.sorted()

    override fun list(): List<RemoteFile> {
        val previous = loadListing()
        val current = sortedMapOf<String, FolderListing>()
        val out = mutableListOf<RemoteFile>()
        // A folder whose ETag did not move is taken whole from the last listing, subfolders included,
        // and checked against the rules again: a file left out now must never look deleted here.
        fun reuse(folder: String) {
            val entry = previous.getValue(folder)
            val files = entry.files.filter { include(it.path) }
            val folders = entry.folders.filter { include("${it.first}/") }
            current[folder] = FolderListing(entry.etag, files, folders)
            out += files
            for ((sub, _) in folders) if (sub in previous) reuse(sub)
        }
        // Depth 1, folder by folder: servers like Nextcloud refuse "infinity".
        val folders = ArrayDeque<Pair<String, String>>().apply { add("" to "") }
        while (folders.isNotEmpty()) {
            val (folder, knownEtag) = folders.removeLast()
            if (knownEtag.isNotEmpty() && previous[folder]?.etag == knownEtag) {
                reuse(folder)
                continue
            }
            var etag = ""
            val files = mutableListOf<RemoteFile>()
            val subfolders = mutableListOf<Pair<String, String>>()
            for (item in propfind(if (folder.isEmpty()) "" else "$folder/", "1")) {
                if (item.path == folder) {
                    etag = item.etag // the folder itself
                    continue
                }
                // Never a name that leads outside the folder ("..") or into a part of it not asked for.
                if (!safePath(item.path) || (folder.isNotEmpty() && !item.path.startsWith("$folder/")) ||
                    !include(if (item.folder) "${item.path}/" else item.path)) continue
                if (item.folder) {
                    subfolders += item.path to item.etag
                    folders += item.path to item.etag
                } else {
                    files += RemoteFile(item.path, item.etag, item.size)
                }
            }
            out += files
            current[folder] = FolderListing(etag, files, subfolders)
        }
        saveListing(current)
        return out
    }

    /** The listing saved for this address and these rules, or nothing (older Navette kept no key). */
    private fun loadListing(): Map<String, FolderListing> {
        val file = cacheFile ?: return emptyMap()
        if (!file.exists()) return emptyMap()
        return try {
            val top = JSONObject(file.readText())
            if (top.optInt("version") != 2 || top.optString("key") != cacheKey) return emptyMap()
            val root = top.getJSONObject("folders")
            root.keys().asSequence().associateWith { folder ->
                val entry = root.getJSONObject(folder)
                val files = entry.optJSONArray("files") ?: JSONArray()
                val folders = entry.optJSONArray("folders") ?: JSONArray()
                FolderListing(
                    entry.optString("etag"),
                    (0 until files.length()).map { files.getJSONObject(it) }
                        .map { RemoteFile(it.optString("path"), it.optString("etag"), it.optLong("size")) },
                    (0 until folders.length()).map { folders.getJSONObject(it) }
                        .map { it.optString("path") to it.optString("etag") },
                )
            }
        } catch (_: Exception) {
            emptyMap() // a damaged cache only costs a full listing
        }
    }

    private fun saveListing(listing: Map<String, FolderListing>) {
        val file = cacheFile ?: return
        val root = JSONObject()
        for ((folder, entry) in listing) {
            root.put(folder, JSONObject()
                .put("etag", entry.etag)
                .put("files", JSONArray(entry.files.map { JSONObject().put("path", it.path).put("etag", it.etag).put("size", it.size) }))
                .put("folders", JSONArray(entry.folders.map { JSONObject().put("path", it.first).put("etag", it.second) })))
        }
        writeFile(file, JSONObject().put("version", 2).put("key", cacheKey).put("folders", root).toString().toByteArray())
    }

    override fun get(path: String): Pair<ByteArray, String> {
        request("GET", path, transfer = true).use { response ->
            if (response.code != 200) throw IOException("Downloading “$path” failed (${response.code}).")
            return response.body.bytes() to etagOf(response)
        }
    }

    override fun getFile(path: String, target: File, onBytes: (Long) -> Unit): String {
        target.parentFile?.mkdirs()
        try {
            request("GET", path, transfer = true).use { response ->
                if (response.code != 200) throw IOException("Downloading “$path” failed (${response.code}).")
                target.outputStream().use { output ->
                    val input = response.body.byteStream()
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        total += count
                        onBytes(total)
                    }
                    output.fd.sync()
                }
                return etagOf(response)
            }
        } catch (failure: Exception) {
            target.delete()
            throw failure
        }
    }

    private fun makeFolders(path: String) {
        var at = path.indexOf('/')
        while (at >= 0) {
            request("MKCOL", path.substring(0, at) + "/").close() // 405 when it already exists: fine
            at = path.indexOf('/', at + 1)
        }
    }

    private fun upload(path: String, body: () -> RequestBody, ifMatch: String): String {
        val guard = if (ifMatch.isEmpty()) mapOf("If-None-Match" to "*") else mapOf("If-Match" to "\"$ifMatch\"")
        var response = request("PUT", path, body(), guard, transfer = true)
        if (response.code == 409 || response.code == 404) {
            response.close()
            makeFolders(path)
            response = request("PUT", path, body(), guard, transfer = true)
        }
        response.use {
            if (it.code == 412) throw IOException("“$path” changed on the server meanwhile; it syncs next time.")
            if (it.code !in 200..299) throw IOException("Uploading “$path” failed (${it.code}).")
            val etag = etagOf(it)
            if (etag.isNotEmpty()) return etag
        }
        return list().firstOrNull { it.path == path }?.etag ?: "" // the server did not say; ask
    }

    override fun put(path: String, data: ByteArray, ifMatch: String) = upload(path, { data.toRequestBody() }, ifMatch)

    override fun putFile(path: String, source: File, ifMatch: String, onBytes: (Long) -> Unit) =
        upload(path, { CountingBody(source, onBytes) }, ifMatch)

    override fun removeFolder(path: String): Boolean {
        // Look first, without the pair's rules: a folder that still holds anything (a file left
        // out here, another device's new file) stays. The DELETE is guarded by the folder's ETag,
        // which changes as soon as anything arrives in it.
        val query = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getetag/></d:prop></d:propfind>"""
        val items = request("PROPFIND", "$path/", query.toRequestBody(XML), mapOf("Depth" to "1")).use { response ->
            if (response.code == 404) return true
            if (response.code != 207) throw IOException("The server answered ${response.code} when looking into “$path”.")
            parseMultistatus(response.body.string())
        }
        if (items.any { it.path != path }) return false
        val etag = items.firstOrNull()?.etag ?: ""
        val guard = if (etag.isEmpty()) emptyMap() else mapOf("If-Match" to "\"$etag\"")
        request("DELETE", "$path/", headers = guard).use {
            if (it.code == 412) return false
            if (it.code != 204 && it.code != 200 && it.code != 404) {
                throw IOException("Deleting the folder “$path” on the server failed (${it.code}).")
            }
        }
        return true
    }

    override fun remove(path: String, ifMatch: String) {
        request("DELETE", path, headers = mapOf("If-Match" to "\"$ifMatch\"")).use {
            if (it.code != 204 && it.code != 200 && it.code != 404) {
                throw IOException("Deleting “$path” on the server failed (${it.code}).")
            }
        }
    }
}

/** A file as a request body, streamed from disk, reporting the bytes sent. */
private class CountingBody(private val file: File, private val onBytes: (Long) -> Unit) : RequestBody() {
    override fun contentType() = null
    override fun contentLength() = file.length()
    override fun writeTo(sink: BufferedSink) {
        file.source().use { source ->
            var total = 0L
            while (true) {
                val count = source.read(sink.buffer, 65536)
                if (count < 0) break
                sink.emit()
                total += count
                onBytes(total)
            }
        }
    }
}
