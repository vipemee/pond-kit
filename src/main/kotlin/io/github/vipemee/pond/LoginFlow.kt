package io.github.vipemee.pond

import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit

/** Nextcloud Login Flow v2, from HopMap: the app never sees the account password. HTTPS only. */
class LoginFlow(timeoutMs: Long, private val userAgent: String) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    class Start(val loginUrl: String, val pollEndpoint: String, val pollToken: String)

    class Account(val server: String, val login: String, val appPassword: String)

    fun start(server: String): Start {
        val req = Request.Builder().url("${normalizeServerUrl(server)}/index.php/login/v2")
            .post(ByteArray(0).toRequestBody()).header("User-Agent", userAgent).build()
        http.newCall(req).execute().use { resp ->
            if (resp.code != 200) throw IOException("sign-in start: HTTP ${resp.code}")
            val o = JSONObject(resp.body!!.string())
            val poll = o.getJSONObject("poll")
            val start = Start(o.getString("login"), poll.getString("endpoint"), poll.getString("token"))
            // Both addresses come from the server: they must stay on HTTPS.
            normalizeServerUrl(start.loginUrl)
            normalizeServerUrl(start.pollEndpoint)
            return start
        }
    }

    /** Null while the user has not approved yet. */
    fun poll(start: Start): Account? {
        val body = "token=" + java.net.URLEncoder.encode(start.pollToken, "UTF-8")
        val req = Request.Builder().url(start.pollEndpoint).header("User-Agent", userAgent)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post(body.toRequestBody()).build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            if (resp.code != 200) throw IOException("sign-in: HTTP ${resp.code}")
            val o = JSONObject(resp.body!!.string())
            return Account(normalizeServerUrl(o.getString("server")), o.getString("loginName"), o.getString("appPassword"))
        }
    }

    /** Revokes the app password on the server. False when it could not be done. */
    fun revoke(account: Account): Boolean = try {
        val req = Request.Builder().url("${account.server}/ocs/v2.php/core/apppassword").delete()
            .header("OCS-APIRequest", "true").header("User-Agent", userAgent)
            .header("Authorization", Credentials.basic(account.login, account.appPassword, Charsets.UTF_8)).build()
        http.newCall(req).execute().use { it.isSuccessful }
    } catch (e: IOException) {
        false
    }

    companion object {
        fun normalizeServerUrl(input: String): String {
            var url = input.trim()
            if (url.isEmpty()) throw IOException("empty server address")
            if ("://" !in url) url = "https://$url"
            val u = try {
                URL(url)
            } catch (e: Exception) {
                throw IOException("invalid address")
            }
            if (!"https".equals(u.protocol, ignoreCase = true)) throw IOException("HTTPS is mandatory")
            return u.toString().trimEnd('/')
        }

        /**
         * May the sign-in window go to [host]? The server itself and its domain (single sign-on portal),
         * and the [extra] ones a user added: "sso.example.org", or ".example.org" for a whole domain.
         */
        fun isAllowedLoginHost(host: String?, serverHost: String, extra: Collection<String> = emptyList()): Boolean {
            if (host.isNullOrEmpty() || serverHost.isEmpty()) return false
            val h = host.lowercase()
            val s = serverHost.lowercase()
            val labels = s.split('.')
            val domain = if (labels.size >= 2) labels.takeLast(2).joinToString(".") else s
            return h == s || h == domain || h.endsWith(".$domain") ||
                extra.any { if (it.startsWith(".")) h.endsWith(it) || h == it.drop(1) else h == it }
        }
    }
}
