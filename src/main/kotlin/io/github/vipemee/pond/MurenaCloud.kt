package io.github.vipemee.pond

import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * [Cloud] over WebDAV and the sharing API of Murena Workspace / Nextcloud. Every request goes through
 * [Confinement]; redirects are not followed, so a request never leaves the server it was built for.
 */
class MurenaCloud(
    server: String,
    private val login: String,
    appPassword: String,
    private val guard: Confinement,
    /** Read at each request: it is a user setting. */
    private val timeoutMs: () -> Long,
    private val userAgent: String,
    /** Its interceptors are kept: an app may count its requests. */
    http: OkHttpClient = OkHttpClient(),
) : Cloud {
    private val base: HttpUrl = LoginFlow.normalizeServerUrl(server).toHttpUrl()
    private val auth = Credentials.basic(login, appPassword, Charsets.UTF_8)
    private val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    /** Shares the connections of [client]. */
    private fun http(): OkHttpClient = timeoutMs().let {
        client.newBuilder().connectTimeout(it, TimeUnit.MILLISECONDS)
            .readTimeout(it, TimeUnit.MILLISECONDS).writeTimeout(it, TimeUnit.MILLISECONDS).build()
    }

    @Volatile private var id: String? = null
    private var asked = false
    private val asking = Any()

    override var knownUserId: String?
        get() = id
        set(value) {
            if (value != null && isUserId(value)) id = value
        }

    override fun userId(): String? = id ?: synchronized(asking) {
        if (id == null && !asked) {
            val url = base.newBuilder().addPathSegments("ocs/v2.php/cloud/user").addQueryParameter("format", "json").build()
            id = try {
                call(request(url).header("OCS-APIRequest", "true").get()) { resp ->
                    if (resp.code >= 500 || resp.code == 429) fail("account", resp) // for now only: asked again next time
                    if (!resp.isSuccessful) null
                    else runCatching { JSONObject(resp.body!!.string()).getJSONObject("ocs").getJSONObject("data").getString("id") }.getOrNull()
                }
            } catch (e: Cloud.Denied) {
                null // the request that needs it will tell
            }?.takeIf { isUserId(it) }
            asked = true
            if (id == null) PondLog.log("http", "the server does not tell the account's id")
        }
        id
    }

    /** The account's own folder. Only [checkAccount] asks for it, and only whether it is there. */
    private fun home(): HttpUrl.Builder {
        val user = userId() ?: login
        if (!isUserId(user)) throw IOException("unusable account name")
        return base.newBuilder().addPathSegments("remote.php/dav/files").addPathSegment(user)
    }

    override fun checkAccount() = call(request(home().build()).method("PROPFIND", null).header("Depth", "0")) { resp ->
        if (resp.code != 207) fail("account", resp)
    }

    private fun url(path: String, write: Boolean = false): HttpUrl {
        guard.check(path, write)
        val b = home()
        path.trim('/').split('/').forEach { b.addPathSegment(it) }
        return b.build()
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url).header("Authorization", auth).header("User-Agent", userAgent)

    private fun <T> call(r: Request.Builder, read: (Response) -> T): T = http().newCall(r.build()).execute().use { resp ->
        // Changes, sharing calls and failures are logged; routine reads that worked are not.
        val method = resp.request.method
        if (resp.code >= 400 || method !in ROUTINE || "dav" !in resp.request.url.pathSegments) PondLog.log("http", "$method ${shortPath(resp.request.url)} -> ${resp.code}")
        if (resp.code == 401 || resp.code == 403) throw Cloud.Denied("HTTP ${resp.code}")
        read(resp)
    }

    private fun fail(what: String, resp: Response): Nothing = throw IOException("$what: HTTP ${resp.code}")

    override fun list(path: String): List<Cloud.Entry> {
        val folder = url(path)
        return call(request(folder).method("PROPFIND", null).header("Depth", "1")) { resp ->
            when (resp.code) {
                404 -> emptyList()
                207 -> parseList(resp.body!!.string(), folder.pathSegments.size)
                else -> fail("list", resp)
            }
        }
    }

    override fun get(path: String): ByteArray = call(request(url(path)).get()) { resp ->
        when (resp.code) {
            200 -> resp.body!!.bytes()
            404 -> throw Cloud.NotFound("not found")
            else -> fail("get", resp)
        }
    }

    override fun put(path: String, data: ByteArray) = call(request(url(path, write = true)).put(data.toRequestBody())) { resp ->
        if (resp.code == 404 || resp.code == 409) throw Cloud.NotFound("no such folder")
        if (!resp.isSuccessful) fail("put", resp)
    }

    override fun get(path: String, maxBytes: Int): ByteArray = call(request(url(path)).get()) { resp ->
        when (resp.code) {
            200 -> resp.body!!.source().let {
                if (it.request(maxBytes + 1L)) throw Cloud.TooLarge()
                it.readByteArray()
            }
            404 -> throw Cloud.NotFound("not found")
            else -> fail("get", resp)
        }
    }

    override fun putIf(path: String, data: ByteArray, tag: String?): String? {
        val request = request(url(path, write = true)).put(data.toRequestBody())
        if (tag == null) request.header("If-None-Match", "*") else request.header("If-Match", "\"$tag\"")
        return call(request) { resp ->
            if (resp.code == 412) throw Cloud.Changed()
            if (resp.code == 404 || resp.code == 409) throw Cloud.NotFound("no such folder")
            if (!resp.isSuccessful) fail("put", resp)
            (resp.header("OC-ETag") ?: resp.header("ETag"))?.trim('"', ' ')?.ifEmpty { null }
        }
    }

    override fun checkOwn(path: String) {
        val segs = path.trim('/').split('/')
        for (n in 1..segs.size) {
            val body = OWNER.toRequestBody("application/xml".toMediaType())
            val there = call(request(url(segs.take(n).joinToString("/"))).method("PROPFIND", body).header("Depth", "0")) { resp ->
                if (resp.code == 404) return@call false
                if (resp.code != 207) fail("owner", resp)
                val xml = resp.body!!.string()
                val owner = OWNER_ID.find(xml)?.groupValues?.get(1)?.trim()
                if (!owner.equals(escaped(userId() ?: login), ignoreCase = true) || SHARED in xml) throw Cloud.NotOwn()
                true
            }
            if (!there) return
        }
    }

    override fun move(from: String, to: String) {
        // Both ends are checked before anything goes out: the source disappears, the destination appears.
        val source = url(from, write = true)
        val destination = url(to, write = true)
        val request = request(source).method("MOVE", null).header("Destination", destination.toString()).header("Overwrite", "F")
        call(request) { resp ->
            if (resp.code == 412) throw Cloud.Changed()
            if (resp.code == 404 || resp.code == 409) throw Cloud.NotFound("nothing to move, or no such folder")
            if (resp.code != 201 && resp.code != 204) fail("move", resp)
        }
    }

    override fun mkdir(path: String) = call(request(url(path, write = true)).method("MKCOL", null)) { resp ->
        if (resp.code != 201 && resp.code != 405) fail("mkdir", resp)
    }

    override fun delete(path: String) = call(request(url(path, write = true)).delete()) { resp ->
        if (!resp.isSuccessful && resp.code != 404) fail("delete", resp)
    }

    private fun sharing(suffix: String = ""): HttpUrl.Builder =
        base.newBuilder().addPathSegments("ocs/v2.php/apps/files_sharing/api/v1/shares$suffix").addQueryParameter("format", "json")

    private fun ocs(r: Request.Builder, what: String): JSONObject = call(r.header("OCS-APIRequest", "true")) { resp ->
        val root = runCatching { JSONObject(resp.body!!.string()).getJSONObject("ocs") }.getOrNull() ?: fail(what, resp)
        val meta = root.getJSONObject("meta")
        if (!resp.isSuccessful || meta.optString("status") == "failure") {
            throw Cloud.Refused("$what: HTTP ${resp.code}", meta.optString("message"))
        }
        root
    }

    override fun resolve(typed: String): String? {
        val q = typed.trim()
        val url = base.newBuilder().addPathSegments("ocs/v2.php/core/autocomplete/get")
            .addQueryParameter("format", "json").addQueryParameter("search", q)
            .addQueryParameter("itemType", "file").addQueryParameter("shareTypes[]", "0")
            .addQueryParameter("limit", "8").build()
        val data = call(request(url).header("OCS-APIRequest", "true").get()) { resp ->
            if (!resp.isSuccessful) fail("account search", resp)
            JSONObject(resp.body!!.string()).getJSONObject("ocs").getJSONArray("data")
        }
        return (0 until data.length()).map { data.getJSONObject(it) }
            .filter { s -> s.optString("source") == "users" }
            .filter { s -> listOf("id", "label", "shareWithDisplayNameUnique").any { s.optString(it).trim().equals(q, ignoreCase = true) } }
            .map { it.getString("id") }.distinct().singleOrNull()
    }

    override fun share(path: String, account: String, note: String): Long {
        guard.checkShare(path)
        val form = FormBody.Builder()
            .add("path", "/" + path.trim('/'))
            .add("shareType", "0") // one account, never a public link
            .add("shareWith", account.trim())
            .add("permissions", MEMBER.toString())
            .add("note", note)
            .build()
        return ocs(request(sharing().build()).post(form), "share").getJSONObject("data").getLong("id")
    }

    override fun unshare(shareId: Long) = call(request(sharing("/$shareId").build()).delete().header("OCS-APIRequest", "true")) { resp ->
        // 404: already revoked, which is what was wanted.
        if (!resp.isSuccessful && resp.code != 404) fail("unshare", resp)
    }

    override fun given(path: String): List<Cloud.Given> {
        guard.checkShare(path)
        val url = sharing().addQueryParameter("path", "/" + path.trim('/')).addQueryParameter("reshares", "true").build()
        val data = ocs(request(url).get(), "shares").getJSONArray("data")
        return (0 until data.length()).map { data.getJSONObject(it) }.filter { it.optInt("share_type") == 0 }
            .map { Cloud.Given(it.getLong("id"), it.getString("share_with"), it.optInt("permissions") and MAY_SHARE != 0) }
    }

    override fun allowSharing(shareId: Long, allowed: Boolean) {
        val form = FormBody.Builder().add("permissions", (if (allowed) MEMBER or MAY_SHARE else MEMBER).toString()).build()
        ocs(request(sharing("/$shareId").build()).put(form), "share")
    }

    override fun received(): List<Cloud.Received> {
        val data = ocs(request(sharing().addQueryParameter("shared_with_me", "true").build()).get(), "shares")
            .getJSONArray("data")
        // The server lists every share of the account: all but the app's own are dropped here, unlogged.
        val found = (0 until data.length()).map { data.getJSONObject(it) }
            .filter { it.optInt("share_type") == 0 && it.optString("item_type", "folder") == "folder" }
            .filter { guard.isGroupFolder(it.optString("path")) && guard.isGroupFolder(it.optString("file_target")) }
            .map {
                val sharer = it.optString("uid_owner")
                Cloud.Received(it.getString("path"), it.getString("file_target").trim('/'), sharer, it.optString("note"), it.optLong("id"), it.optString("uid_file_owner").ifEmpty { sharer })
            }
        PondLog.log("state", "shares received: ${data.length()} in all, ${found.size} look like group folders")
        return found
    }

    /** What a log may show of a URL: no server, no account name, no query. */
    private fun shortPath(url: HttpUrl): String {
        val segs = url.pathSegments
        val files = segs.indexOf("files")
        return if ("dav" in segs && files >= 0) segs.drop(files + 2).joinToString("/") else segs.takeLast(2).joinToString("/")
    }

    companion object {
        /** Permissions of a share: read, change, create and delete; then sharing in turn. */
        private const val MEMBER = 15
        private const val MAY_SHARE = 16

        private val ROUTINE = setOf("GET", "PROPFIND")

        private const val OWNER =
            """<?xml version="1.0"?><d:propfind xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns"><d:prop><oc:owner-id/><oc:share-types/></d:prop></d:propfind>"""
        private val OWNER_ID = Regex("(?is)<(?:\\w+:)?owner-id>([^<]+)</")
        /** With any content; the element alone is there, empty, for a folder that is not shared. */
        private val SHARED = Regex("(?i)<(?:\\w+:)?share-type>")

        private fun escaped(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /** The id comes from the server and goes in an address: it must stay one plain part of it. */
        internal fun isUserId(id: String) =
            id.isNotBlank() && id.length <= 255 && id != "." && id != ".." && id.none { it == '/' || it == '\\' || it.isISOControl() }

        private val RESPONSE = Regex("(?is)<(?:\\w+:)?response>(.*?)</(?:\\w+:)?response>")
        private val HREF = Regex("(?is)<(?:\\w+:)?href>([^<]+)</(?:\\w+:)?href>")
        private val ETAG = Regex("(?is)<(?:\\w+:)?getetag>([^<]+)</(?:\\w+:)?getetag>")
        private val MODIFIED = Regex("(?is)<(?:\\w+:)?getlastmodified>([^<]+)</(?:\\w+:)?getlastmodified>")
        private val COLLECTION = Regex("(?i)<(?:\\w+:)?collection\\s*/?>")

        /** "Sun, 06 Nov 1994 08:49:37 GMT"; 0 for anything else. */
        private fun httpDate(text: String): Long =
            runCatching { SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(text)!!.time }.getOrDefault(0)

        /** Children in a PROPFIND answer; [depth] is the number of path segments of the folder asked. */
        fun parseList(xml: String, depth: Int): List<Cloud.Entry> = RESPONSE.findAll(xml).mapNotNull { m ->
            val block = m.groupValues[1]
            val href = HREF.find(block)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
            val path = if ("://" in href) "/" + href.substringAfter("://").substringAfter('/') else href
            val segs = path.trim('/').split('/')
            if (segs.size <= depth) return@mapNotNull null // the folder itself
            Cloud.Entry(
                name = URLDecoder.decode(segs.last().replace("+", "%2B"), "UTF-8"),
                tag = ETAG.find(block)?.groupValues?.get(1)?.replace("&quot;", "")?.trim('"', ' ') ?: "",
                isFolder = COLLECTION.containsMatchIn(block),
                modified = MODIFIED.find(block)?.groupValues?.get(1)?.let { httpDate(it.trim()) } ?: 0,
            )
        }.toList()
    }
}
