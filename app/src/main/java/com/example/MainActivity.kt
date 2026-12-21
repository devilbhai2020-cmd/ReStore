package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.webkit.GeolocationPermissions
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

  private var pendingGeoOrigin: String? = null
  private var pendingGeoCallback: GeolocationPermissions.Callback? = null
  private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

  private val locationPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
  ) { permissions ->
    val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
      permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    pendingGeoCallback?.invoke(pendingGeoOrigin ?: "", granted, false)
    pendingGeoOrigin = null
    pendingGeoCallback = null
  }

  private val fileChooserLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
  ) { result ->
    val callback = pendingFileCallback
    pendingFileCallback = null
    if (callback == null) return@registerForActivityResult

    if (result.resultCode != Activity.RESULT_OK || result.data == null) {
      callback.onReceiveValue(null)
      return@registerForActivityResult
    }

    val uris = mutableListOf<Uri>()
    val data = result.data
    val clipData = data?.clipData
    if (clipData != null) {
      for (i in 0 until clipData.itemCount) {
        clipData.getItemAt(i)?.uri?.let { uris.add(it) }
      }
    } else {
      data?.data?.let { uris.add(it) }
    }
    callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
  }

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      MyApplicationTheme {
        var webViewRef by remember { mutableStateOf<WebView?>(null) }
        var canGoBack by remember { mutableStateOf(false) }

        BackHandler(enabled = canGoBack) {
          webViewRef?.goBack()
        }

        Scaffold(
          modifier = Modifier.fillMaxSize(),
          contentWindowInsets = WindowInsets.safeDrawing
        ) { innerPadding ->
          AndroidView(
            modifier = Modifier
              .fillMaxSize()
              .padding(innerPadding),
            factory = { context ->
              WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.setGeolocationEnabled(true)
                settings.allowFileAccess = true
                settings.allowContentAccess = true
                settings.loadsImagesAutomatically = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true

                webChromeClient = object : WebChromeClient() {
                  override fun onGeolocationPermissionsShowPrompt(
                    origin: String,
                    callback: GeolocationPermissions.Callback
                  ) {
                    val hasFine = ContextCompat.checkSelfPermission(
                      this@MainActivity,
                      Manifest.permission.ACCESS_FINE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED
                    val hasCoarse = ContextCompat.checkSelfPermission(
                      this@MainActivity,
                      Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED

                    if (hasFine || hasCoarse) {
                      callback.invoke(origin, true, false)
                    } else {
                      pendingGeoCallback?.invoke(pendingGeoOrigin ?: "", false, false)
                      pendingGeoOrigin = origin
                      pendingGeoCallback = callback
                      locationPermissionLauncher.launch(
                        arrayOf(
                          Manifest.permission.ACCESS_FINE_LOCATION,
                          Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                      )
                    }
                  }

                  override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                  ): Boolean {
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = filePathCallback

                    val allowMultiple =
                      fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    val pickerIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                      addCategory(Intent.CATEGORY_OPENABLE)
                      type = "image/*"
                      putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                    }
                    val chooser = Intent.createChooser(pickerIntent, "Select Product Photos")
                    return try {
                      fileChooserLauncher.launch(chooser)
                      true
                    } catch (_: Exception) {
                      pendingFileCallback?.onReceiveValue(null)
                      pendingFileCallback = null
                      false
                    }
                  }
                }

                webViewClient = object : WebViewClient() {
                  override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                  ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    if (url.startsWith("file:///android_asset/")) {
                      return false
                    }
                    if (url.startsWith("tel:") || url.startsWith("mailto:") || url.startsWith("https://wa.me/")) {
                      try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                      } catch (_: Exception) {}
                      return true
                    }
                    return false
                  }

                  override fun onPageFinished(view: WebView?, url: String?) {
                    canGoBack = view?.canGoBack() == true
                  }
                }
                loadUrl("file:///android_asset/index.html")
                webViewRef = this
              }
            },
            update = { view ->
              webViewRef = view
            }
          )
        }
      }
    }
  }
}
