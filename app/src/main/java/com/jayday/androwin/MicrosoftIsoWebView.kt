package com.jayday.androwin

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

private const val MICROSOFT_ISO_PAGE = "https://www.microsoft.com/software-download/windows11arm64"

/**
 * In-app browser for the official Microsoft Windows 11 ARM64 download page.
 *
 * The page creates the ISO link only after the user picks a language, so a
 * normal user tap on the button is never a real download URL. The
 * DownloadListener catches the URL the page hands to the browser and passes it
 * to [IsoDownloadManager.captureWindowsIsoFromUrl].
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MicrosoftIsoWebView(
    onClose: () -> Unit,
    onCaptured: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var pageProgress by remember { mutableStateOf(0) }
    var pageTitle by remember { mutableStateOf("Windows 11 ARM64") }
    var statusText by remember { mutableStateOf("Pick Windows 11 (multi-edition ISO for Arm64) and a language.") }
    var capturing by remember { mutableStateOf(false) }

    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.setSupportMultipleWindows(false)
            settings.mediaPlaybackRequiresUserGesture = true

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    pageProgress = 5
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    pageProgress = 100
                    pageTitle = view?.title?.takeIf { it.isNotBlank() } ?: "Windows 11 ARM64"
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    pageProgress = newProgress
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (!title.isNullOrBlank()) pageTitle = title
                }
            }

            setDownloadListener(
                DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                    if (!isIsoLink(url, mimeType, contentDisposition)) {
                        statusText = "The page asked for a download that is not an ISO: $url"
                        return@DownloadListener
                    }
                    if (capturing) return@DownloadListener

                    capturing = true
                    statusText = "Microsoft link captured. Starting the download..."
                    scope.launch {
                        val saved = IsoDownloadManager.captureWindowsIsoFromUrl(
                            context = context,
                            url = url,
                            targetDir = AndroWinPaths.isoDir(context),
                            userAgent = userAgent
                        )
                        capturing = false
                        val message = IsoDownloadManager.status.value.message
                        if (saved) {
                            statusText = message
                            onCaptured(message)
                        } else {
                            statusText = if (message.isBlank()) "The download did not start." else message
                        }
                    }
                }
            )

            loadUrl(MICROSOFT_ISO_PAGE)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webView.stopLoading()
            webView.clearHistory()
            webView.destroy()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = pageTitle, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2
                )
            }
            if (capturing || (pageProgress in 1..99)) {
                CircularProgressIndicator(modifier = Modifier.padding(4.dp), strokeWidth = 2.dp)
            }
            OutlinedButton(onClick = onClose) {
                Text("Close")
            }
        }

        AndroidView(
            factory = { webView },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
    }
}

/** True when the WebView download is an ISO image. */
private fun isIsoLink(url: String, mimeType: String?, contentDisposition: String?): Boolean {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    if (path.endsWith(".iso")) return true
    if (mimeType?.contains("iso9660", ignoreCase = true) == true) return true
    return contentDisposition?.lowercase()?.contains(".iso") == true
}
