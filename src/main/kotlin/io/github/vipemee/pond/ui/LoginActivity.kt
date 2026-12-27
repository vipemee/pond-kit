package io.github.vipemee.pond.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.vipemee.pond.LoginFlow
import io.github.vipemee.pond.R
import io.github.vipemee.pond.pond
import java.net.URL
import kotlin.concurrent.thread

/**
 * Murena sign-in: an isolated WebView with fresh cookies, HTTPS only, restricted to the server's
 * domain, everything erased on exit. The app gets an app password, never the password. With
 * [EXTRA_SIGN_UP], the server's page to create an account comes first.
 */
class LoginActivity : AppCompatActivity() {
    private var web: WebView? = null
    private lateinit var host: TextView
    private lateinit var status: TextView
    private var signingIn = false
    @Volatile private var cancelled = false

    /** Scrolls when the text is large or the window low, rather than leave no room for the page. */
    private class Header(context: Context) : ScrollView(context) {
        override fun onMeasure(width: Int, height: Int) =
            super.onMeasure(width, MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(height) * 2 / 5, MeasureSpec.AT_MOST))
    }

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
        val signUp = intent.getBooleanExtra(EXTRA_SIGN_UP, false)
        val title = label(getString(if (signUp) R.string.pond_sign_up_title else R.string.pond_login_title, serverHost))
        // The WebView has no address bar: always show which site the page comes from.
        host = label(getString(R.string.pond_login_page, serverHost), muted = true, size = 13f)
        status = label("", muted = true, size = 13f)
        val header = padded(button(getString(R.string.pond_cancel), outlined = true) { finish() }, host, title, status)
        if (signUp) {
            lateinit var done: View
            done = button(getString(R.string.pond_sign_up_done)) {
                header.removeView(done)
                title.text = getString(R.string.pond_login_title, serverHost)
                signIn(server)
            }
            header.addView(done, 1)
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(Header(this).apply { addView(header) }, LinearLayout.LayoutParams(-1, -2))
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
        view.settings.useWideViewPort = false
        view.settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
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
                status.setText(R.string.pond_login_loading)
            }

            override fun onPageFinished(v: WebView, url: String?) {
                status.setText(if (signUp && !signingIn) R.string.pond_sign_up_hint else R.string.pond_login_hint)
                v.evaluateJavascript(FIT_WIDTH, null)
            }
        }
        web = view
        if (signUp) view.loadUrl("$server/signup/") else signIn(server)
    }

    private fun signIn(server: String) {
        signingIn = true
        status.setText(R.string.pond_login_loading)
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
        const val EXTRA_SIGN_UP = "sign_up"
        private const val MURENA = "https://murena.io"

        /**
         * Murena's page is a little wider than its window, which cuts the text at the right edge: every box is
         * made to fit. A style, so that what the page adds later is covered too.
         */
        private val FIT_WIDTH = """
            (function () {
              if (document.getElementById('pond-fit')) return;
              var s = document.createElement('style');
              s.id = 'pond-fit';
              s.textContent = 'html,body{max-width:100vw;overflow-x:hidden}' +
                '*{box-sizing:border-box;max-width:100%;min-width:0;overflow-wrap:anywhere}' +
                'svg,img,.material-design-icon{flex-shrink:0;min-width:auto}' +
                'button,button *{white-space:normal!important;text-overflow:clip!important;height:auto}';
              document.head.appendChild(s);
            })()
        """.trimIndent()

        /** Asks for the server, then opens the window to sign in or to create an account. */
        fun ask(context: Context) {
            val server = context.input(context.getString(R.string.pond_server), MURENA, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            fun open(signUp: Boolean) = context.startActivity(
                Intent(context, LoginActivity::class.java).putExtra(EXTRA_SERVER, server.text.toString()).putExtra(EXTRA_SIGN_UP, signUp),
            )
            MaterialAlertDialogBuilder(context).setTitle(R.string.pond_sign_in).setView(context.padded(server))
                .setPositiveButton(R.string.pond_ok) { _, _ -> open(signUp = false) }
                .setNeutralButton(R.string.pond_sign_up) { _, _ -> open(signUp = true) }
                .setNegativeButton(R.string.pond_cancel, null).show()
        }
    }
}
