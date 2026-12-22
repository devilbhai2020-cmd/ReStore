package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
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
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.lifecycleScope
import com.example.ui.theme.MyApplicationTheme
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : ComponentActivity() {

  private var pendingGeoOrigin: String? = null
  private var pendingGeoCallback: GeolocationPermissions.Callback? = null
  private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
  private var webViewInstance: WebView? = null

  private fun hasLocationPermission(): Boolean {
    val hasFine = ContextCompat.checkSelfPermission(
      this,
      Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    val hasCoarse = ContextCompat.checkSelfPermission(
      this,
      Manifest.permission.ACCESS_COARSE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    return hasFine || hasCoarse
  }

  private fun notifyWebLocationPermission(granted: Boolean) {
    webViewInstance?.post {
      webViewInstance?.evaluateJavascript(
        "window.onAndroidLocationPermissionResult && window.onAndroidLocationPermissionResult($granted);",
        null
      )
    }
  }

  private fun resolveGoogleWebClientId(): String {
    val resNames = listOf("default_web_client_id", "google_web_client_id")
    for (name in resNames) {
      val resId = resources.getIdentifier(name, "string", packageName)
      if (resId != 0) {
        val value = getString(resId).trim()
        if (value.isNotEmpty() && !value.startsWith("YOUR_") && value.contains(".apps.googleusercontent.com")) {
          return value
        }
      }
    }
    return ""
  }

  private fun notifyWebGoogleSignInResult(idToken: String?, errorMsg: String?) {
    val tokenJs = if (idToken != null) JSONObject.quote(idToken) else "null"
    val errorJs = if (errorMsg != null) JSONObject.quote(errorMsg) else "null"
    webViewInstance?.post {
      webViewInstance?.evaluateJavascript(
        "window.onAndroidGoogleSignInResult && window.onAndroidGoogleSignInResult($tokenJs, $errorJs);",
        null
      )
    }
  }

  private var isGoogleSignInRunning = false

  inner class WebAppBridge {
    @JavascriptInterface
    fun hasLocationPermission(): Boolean {
      return this@MainActivity.hasLocationPermission()
    }

    @JavascriptInterface
    fun requestLocationPermission() {
      runOnUiThread {
        if (this@MainActivity.hasLocationPermission()) {
          notifyWebLocationPermission(true)
        } else {
          locationPermissionLauncher.launch(
            arrayOf(
              Manifest.permission.ACCESS_FINE_LOCATION,
              Manifest.permission.ACCESS_COARSE_LOCATION
            )
          )
        }
      }
    }

    @JavascriptInterface
    fun signInWithGoogle() {
      runOnUiThread {
        if (isGoogleSignInRunning) {
          return@runOnUiThread
        }
        val webClientId = resolveGoogleWebClientId()
        if (webClientId.isEmpty()) {
          notifyWebGoogleSignInResult(
            null,
            "Android Google Sign-In needs your Firebase Web Client ID. Enable Google Sign-In in Firebase Console -> Authentication -> Sign-in method -> Google, then add app/google-services.json or set google_web_client_id in strings.xml."
          )
          return@runOnUiThread
        }

        isGoogleSignInRunning = true
        lifecycleScope.launch {
          try {
            val credentialManager = CredentialManager.create(this@MainActivity)
            val signInWithGoogleOption = GetSignInWithGoogleOption.Builder(webClientId).build()
            val request = GetCredentialRequest.Builder()
              .addCredentialOption(signInWithGoogleOption)
              .build()

            val result = credentialManager.getCredential(
              context = this@MainActivity,
              request = request
            )
            val credential = result.credential
            if (credential is CustomCredential &&
              credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
              val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
              notifyWebGoogleSignInResult(googleCred.idToken, null)
            } else {
              notifyWebGoogleSignInResult(null, "Unexpected Google credential type returned.")
            }
          } catch (_: GetCredentialCancellationException) {
            notifyWebGoogleSignInResult(null, "Google sign-in was cancelled.")
          } catch (_: NoCredentialException) {
            notifyWebGoogleSignInResult(
              null,
              "No Google account is signed in on this device/emulator, or Web Client ID / SHA-1 is not configured in Firebase Console."
            )
          } catch (e: GoogleIdTokenParsingException) {
            notifyWebGoogleSignInResult(null, "Invalid Google ID token received: ${e.message ?: "parse error"}")
          } catch (e: GetCredentialException) {
            notifyWebGoogleSignInResult(null, e.message ?: "Google Credential Manager failed.")
          } catch (e: Exception) {
            notifyWebGoogleSignInResult(null, e.message ?: "Google sign-in failed on Android.")
          } finally {
            isGoogleSignInRunning = false
          }
        }
      }
    }

    @JavascriptInterface
    fun clearGoogleCredentialState() {
      lifecycleScope.launch {
        try {
          val credentialManager = CredentialManager.create(this@MainActivity)
          credentialManager.clearCredentialState(ClearCredentialStateRequest())
        } catch (_: Exception) {}
      }
    }
  }

  private val locationPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
  ) { permissions ->
    val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
      permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    pendingGeoCallback?.invoke(pendingGeoOrigin ?: "", granted, false)
    pendingGeoOrigin = null
    pendingGeoCallback = null
    notifyWebLocationPermission(granted)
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

                addJavascriptInterface(WebAppBridge(), "AndroidBridge")

                webChromeClient = object : WebChromeClient() {
                  override fun onGeolocationPermissionsShowPrompt(
                    origin: String,
                    callback: GeolocationPermissions.Callback
                  ) {
                    if (hasLocationPermission()) {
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
                webViewInstance = this
              }
            },
            update = { view ->
              webViewRef = view
              webViewInstance = view
            }
          )
        }
      }
    }
  }
}
