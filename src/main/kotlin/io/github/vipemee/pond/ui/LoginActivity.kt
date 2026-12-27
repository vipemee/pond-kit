package io.github.vipemee.pond.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.vipemee.pond.LoginFlow
import io.github.vipemee.pond.R
import io.github.vipemee.pond.pond
import java.net.URL
import kotlin.concurrent.thread

/**
 * Murena sign-in: an isolated WebView with fresh cookies, HTTPS only, restricted to the server's
 * domain, everything erased on exit. The app gets an app password, never the password.
 */
class LoginActivity : AppCompatActivity() {
    private var web: WebView? = null
    private lateinit var host: TextView
    @Volatile private var cancelled = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val server = try {
            LoginFlow.normalizeServerUrl(intent.getStringExtra(EXTRA_SERVER).orEmpty())
        } catch (e: Exception) {
            fail(e.message)
            return
        }
        val serverHost = URL(server).host
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(button(getString(R.string.pond_cancel), outlined = true) { finish() })
        root.addView(label(getString(R.string.pond_login_title, serverHost)))
        // The WebView has no address bar: always show which site the page comes from.
        host = label(getString(R.string.pond_login_page, serverHost), muted = true, size = 13f)
        root.addView(host)
        val view = WebView(this)
        root.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)

        view.settings.javaScriptEnabled = true // the Murena sign-in page needs it
        view.settings.domStorageEnabled = true
        view.settings.allowFileAccess = false
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        val extraHosts = pond.host.loginExtraHosts
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.scheme == "https" && LoginFlow.isAllowedLoginHost(url.host, serverHost, extraHosts)) return false
                Toast.makeText(this@LoginActivity, getString(R.string.pond_login_blocked, url.host ?: url.scheme), Toast.LENGTH_LONG).show()
                return true
            }

            override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                runCatching { URL(url).host }.getOrNull()?.let { host.text = getString(R.string.pond_login_page, it) }
            }
        }
        web = view
        signIn(server)
    }

    private fun signIn(server: String) {
        val pond = pond
        val interval = pond.host.loginPollMs
        val attempts = pond.host.loginAttempts
        val ui = Handler(Looper.getMainLooper())
        thread {
            try {
                val flow = LoginFlow(pond.host.httpTimeoutMs, pond.host.userAgent)
                val start = flow.start(server)
                ui.post { web?.loadUrl(start.loginUrl) }
                var account: LoginFlow.Account? = null
                var i = 0
                while (account == null && !cancelled && i++ < attempts) {
                    Thread.sleep(interval)
                    account = runCatching { flow.poll(start) }.getOrNull()
                }
                ui.post {
                    if (cancelled) return@post
                    val approved = account
                    if (approved == null) {
                        fail(getString(R.string.pond_login_failed))
                    } else {
                        pond.signedIn(approved)
                        setResult(RESULT_OK)
                        finish()
                    }
                }
            } catch (e: Exception) {
                ui.post { if (!cancelled) fail(e.message) }
            }
        }
    }

    private fun fail(message: String?) {
        Toast.makeText(this, getString(R.string.pond_error, message ?: ""), Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        cancelled = true
        web?.apply {
            stopLoading()
            clearHistory()
            clearCache(true)
            destroy()
        }
        web = null
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SERVER = "server"
        private const val MURENA = "https://murena.io"

        /** Asks for the server, then opens the sign-in window. */
        fun ask(context: Context) = context.ask(
            context.getString(R.string.pond_sign_in), context.getString(R.string.pond_server), MURENA,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        ) { context.startActivity(Intent(context, LoginActivity::class.java).putExtra(EXTRA_SERVER, it)) }
    }
}
