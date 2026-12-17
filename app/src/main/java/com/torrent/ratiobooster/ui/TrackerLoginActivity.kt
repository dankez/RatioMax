package com.torrent.ratiobooster.ui

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.databinding.ActivityTrackerLoginBinding
import com.torrent.ratiobooster.network.TrackerCookies
import com.torrent.ratiobooster.rss.RssFeedFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.URL

class TrackerLoginActivity : AppCompatActivity() {
    private lateinit var binding: ActivityTrackerLoginBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTrackerLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(binding.trackerWebView, false)
        binding.trackerWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        binding.trackerWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !isAllowed(request.url)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (isAllowed(request.url)) return null
                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (!isAllowed(Uri.parse(url))) view.stopLoading()
            }

            override fun onPageFinished(view: WebView, url: String) {
                cookies.flush()
            }
        }
        binding.trackerWebView.loadUrl(LOGIN_URL)
        binding.btnDone.setOnClickListener {
            cookies.flush()
            finish()
        }
        binding.btnVerifyRss.setOnClickListener { verifyRss() }
    }

    private fun isAllowed(uri: Uri): Boolean =
        uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals("sktorrent.eu", ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443)

    private fun verifyRss() {
        val preferences = AppPreferences(applicationContext)
        val feed = try {
            URL(preferences.rssFeedUrl)
        } catch (_: Exception) {
            null
        }
        if (feed == null || !TrackerCookies.isSkTorrentHttps(feed)) {
            Toast.makeText(this, "Set an HTTPS SKTorrent RSS URL in Settings first", Toast.LENGTH_LONG).show()
            return
        }

        CookieManager.getInstance().flush()
        binding.btnVerifyRss.isEnabled = false
        lifecycleScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    RssFeedFetcher(applicationContext).fetch(preferences)
                }
                AlertDialog.Builder(this@TrackerLoginActivity)
                    .setMessage("RSS is accessible (${items.size} items). Test a torrent download separately.")
                    .setPositiveButton("OK", null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                AlertDialog.Builder(this@TrackerLoginActivity)
                    .setMessage("RSS check failed. Check the login, RSS URL, and network connection.")
                    .setPositiveButton("OK", null)
                    .show()
            } finally {
                binding.btnVerifyRss.isEnabled = true
            }
        }
    }

    override fun onDestroy() {
        binding.trackerWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val LOGIN_URL = "https://sktorrent.eu/torrent/login.php"
    }
}
