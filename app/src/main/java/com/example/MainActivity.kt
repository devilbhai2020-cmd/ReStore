package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.util.Log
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
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCustomException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.lifecycleScope
import com.example.ui.theme.MyApplicationTheme
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : ComponentActivity() {

  companion object {
    private const val TAG = "ReStoreGoogleAuth"
  }

  private data class PendingGoogleAuthResult(
    val idToken: String?,
    val errorMsg: String?,
    val errorCode: String?
  )

  private var pendingGeoOrigin: String? = null
  private var pendingGeoCallback: GeolocationPermissions.Callback? = null
  private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
  private var webViewInstance: WebView? = null
  private var pendingGoogleAuthResult: PendingGoogleAuthResult? = null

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

  private fun verifyGoogleIdTokenAudience(idToken: String, expectedClientId: String): String? {
    return try {
      val parts = idToken.split(".")
      if (parts.size < 2) {
        return "Google ID token format is invalid (segments=${parts.size})."
      }
      val payloadBytes = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
      val payloadJson = JSONObject(String(payloadBytes, Charsets.UTF_8))
      val aud = payloadJson.optString("aud", "")
      val azp = payloadJson.optString("azp", "")
      val iss = payloadJson.optString("iss", "")
      val emailVerified = payloadJson.optBoolean("email_verified", false)
      val exp = payloadJson.optLong("exp", 0L)
      Log.i(
        TAG,
        "Decoded Google ID token claims: iss=$iss aud=$aud azp=$azp email_verified=$emailVerified exp=$exp"
      )
      if (aud != expectedClientId) {
        "Google ID token audience mismatch (aud=$aud, expected=$expectedClientId)."
      } else {
        null
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to inspect Google ID token payload", e)
      "Unable to inspect Google ID token claims: ${e.message ?: "decode error"}"
    }
  }

  private fun isGenuineUserCancellation(e: GetCredentialCancellationException): Boolean {
    val detail = (e.errorMessage?.toString() ?: e.message ?: "").trim().lowercase()
    if (detail.isEmpty()) return true
    val nonCancelMarkers = listOf(
      "sync account",
      "developer",
      "28444",
      "16:",
      "10:",
      "not authorized",
      "configured",
      "configuration",
      "sha",
      "client",
      "oauth",
      "consent",
      "network",
      "timeout",
      "internal error",
      "failed"
    )
    if (nonCancelMarkers.any { detail.contains(it) }) {
      return false
    }
    return detail.contains("cancel") || detail.contains("dismiss")
  }

  private fun formatCredentialException(e: GetCredentialException): Pair<String, String> {
    val type = e.type
    val detail = (e.errorMessage?.toString() ?: e.message ?: "").trim()
    return when (e) {
      is GetCredentialCancellationException -> {
        if (isGenuineUserCancellation(e)) {
          "ANDROID_GOOGLE_CANCELLED" to "Google sign-in was cancelled."
        } else {
          "ANDROID_GOOGLE_PLAY_SERVICES_ERROR" to
            "Google Sign-In failed in Play Services ($type): ${detail.ifEmpty { "Unknown Play Services error" }}"
        }
      }
      is NoCredentialException -> {
        "ANDROID_NO_CREDENTIAL" to
          "No eligible Google account/credential found (${detail.ifEmpty { type }}). Check device Google account, Play Services, and Firebase SHA-1."
      }
      is GetCredentialInterruptedException -> {
        "ANDROID_CREDENTIAL_INTERRUPTED" to
          "Google Sign-In was interrupted (${detail.ifEmpty { type }}). Please tap Continue with Google again."
      }
      is GetCredentialProviderConfigurationException -> {
        "ANDROID_PROVIDER_CONFIG_ERROR" to
          "Google Credential Provider is misconfigured (${detail.ifEmpty { type }})."
      }
      is GetCredentialUnsupportedException -> {
        "ANDROID_CREDENTIAL_UNSUPPORTED" to
          "Credential Manager is unsupported on this device (${detail.ifEmpty { type }})."
      }
      is GetCredentialCustomException -> {
        "ANDROID_CREDENTIAL_CUSTOM_ERROR" to
          "Google Sign-In error [$type]: ${detail.ifEmpty { "Custom credential error" }}"
      }
      else -> {
        "ANDROID_CREDENTIAL_ERROR" to
          "Google Credential Manager failed (${e::class.java.simpleName}, $type): ${detail.ifEmpty { "Unknown error" }}"
      }
    }
  }

  private fun notifyWebGoogleSignInResult(idToken: String?, errorMsg: String?, errorCode: String? = null) {
    val tokenJs = if (idToken != null) JSONObject.quote(idToken) else "null"
    val errorJs = if (errorMsg != null) JSONObject.quote(errorMsg) else "null"
    val codeJs = if (errorCode != null) JSONObject.quote(errorCode) else "null"

    runOnUiThread {
      val view = webViewInstance
      if (view == null) {
        Log.w(TAG, "WebView is null; queueing Google Sign-In result until WebView is attached.")
        pendingGoogleAuthResult = PendingGoogleAuthResult(idToken, errorMsg, errorCode)
        return@runOnUiThread
      }

      val script = """
        (function() {
          if (typeof window.onAndroidGoogleSignInResult === 'function') {
            window.onAndroidGoogleSignInResult($tokenJs, $errorJs, $codeJs);
            return 'dispatched';
          }
          return 'missing_handler';
        })();
      """.trimIndent()

      view.post {
        view.evaluateJavascript(script) { evalResult ->
          Log.i(TAG, "evaluateJavascript(onAndroidGoogleSignInResult) -> $evalResult (hasToken=${!idToken.isNullOrEmpty()}, errorCode=$errorCode)")
          if (evalResult == "\"missing_handler\"" || evalResult == "null") {
            pendingGoogleAuthResult = PendingGoogleAuthResult(idToken, errorMsg, errorCode)
          }
        }
      }
    }
  }

  private var isGoogleSignInRunning = false

  private suspend fun requestCredentialWithGoogleIdOption(
    credentialManager: CredentialManager,
    webClientId: String
  ): GetCredentialResponse {
    val googleIdOption = GetGoogleIdOption.Builder()
      .setFilterByAuthorizedAccounts(false)
      .setServerClientId(webClientId)
      .setAutoSelectEnabled(false)
      .build()
    val request = GetCredentialRequest.Builder()
      .addCredentialOption(googleIdOption)
      .build()
    Log.i(TAG, "Launching CredentialManager with GetGoogleIdOption (filterByAuthorizedAccounts=false)")
    return credentialManager.getCredential(
      context = this@MainActivity,
      request = request
    )
  }

  private suspend fun requestCredentialWithButtonOption(
    credentialManager: CredentialManager,
    webClientId: String
  ): GetCredentialResponse {
    val signInWithGoogleOption = GetSignInWithGoogleOption.Builder(webClientId).build()
    val request = GetCredentialRequest.Builder()
      .addCredentialOption(signInWithGoogleOption)
      .build()
    Log.i(TAG, "Launching CredentialManager fallback with GetSignInWithGoogleOption")
    return credentialManager.getCredential(
      context = this@MainActivity,
      request = request
    )
  }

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
          Log.w(TAG, "signInWithGoogle ignored: request already in flight.")
          return@runOnUiThread
        }
        val webClientId = resolveGoogleWebClientId()
        Log.i(TAG, "WebAppBridge.signInWithGoogle() called; package=$packageName, webClientIdPresent=${webClientId.isNotEmpty()}")
        if (webClientId.isEmpty()) {
          notifyWebGoogleSignInResult(
            null,
            "Android Google Sign-In needs your Firebase Web Client ID. Enable Google Sign-In in Firebase Console -> Authentication -> Sign-in method -> Google, then add app/google-services.json or set google_web_client_id in strings.xml.",
            "ANDROID_MISSING_WEB_CLIENT_ID"
          )
          return@runOnUiThread
        }

        isGoogleSignInRunning = true
        lifecycleScope.launch {
          try {
            val credentialManager = CredentialManager.create(this@MainActivity)
            val result: GetCredentialResponse = try {
              requestCredentialWithGoogleIdOption(credentialManager, webClientId)
            } catch (primaryErr: NoCredentialException) {
              Log.w(
                TAG,
                "GetGoogleIdOption returned NoCredentialException (${primaryErr.errorMessage}); falling back to GetSignInWithGoogleOption.",
                primaryErr
              )
              requestCredentialWithButtonOption(credentialManager, webClientId)
            } catch (primaryErr: GetCredentialException) {
              if (primaryErr is GetCredentialCancellationException) {
                throw primaryErr
              }
              Log.w(
                TAG,
                "GetGoogleIdOption failed (${primaryErr::class.java.simpleName}, type=${primaryErr.type}, msg=${primaryErr.errorMessage}); trying GetSignInWithGoogleOption fallback.",
                primaryErr
              )
              requestCredentialWithButtonOption(credentialManager, webClientId)
            }

            val credential = result.credential
            Log.i(TAG, "GetCredentialResponse received: class=${credential::class.java.name}, type=${credential.type}")
            if (credential is CustomCredential &&
              credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
              val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
              val idToken = googleCred.idToken
              Log.i(TAG, "GoogleIdTokenCredential parsed: id=${googleCred.id}, tokenLen=${idToken.length}")
              if (idToken.isBlank()) {
                notifyWebGoogleSignInResult(null, "Google returned an empty ID token.", "ANDROID_EMPTY_ID_TOKEN")
                return@launch
              }
              val audienceError = verifyGoogleIdTokenAudience(idToken, webClientId)
              if (audienceError != null) {
                Log.e(TAG, audienceError)
                notifyWebGoogleSignInResult(null, audienceError, "ANDROID_TOKEN_AUDIENCE_MISMATCH")
                return@launch
              }
              notifyWebGoogleSignInResult(idToken, null, null)
            } else {
              val msg = "Unexpected credential returned: ${credential::class.java.simpleName} (${credential.type})"
              Log.e(TAG, msg)
              notifyWebGoogleSignInResult(null, msg, "ANDROID_UNEXPECTED_CREDENTIAL_TYPE")
            }
          } catch (e: GetCredentialException) {
            Log.e(
              TAG,
              "CredentialManager GetCredentialException: class=${e::class.java.simpleName}, type=${e.type}, errorMessage=${e.errorMessage}, message=${e.message}",
              e
            )
            val (code, userMsg) = formatCredentialException(e)
            notifyWebGoogleSignInResult(null, userMsg, code)
          } catch (e: GoogleIdTokenParsingException) {
            Log.e(TAG, "GoogleIdTokenParsingException: ${e.message}", e)
            notifyWebGoogleSignInResult(
              null,
              "Invalid Google ID token received: ${e.message ?: "parse error"}",
              "ANDROID_ID_TOKEN_PARSE_ERROR"
            )
          } catch (e: Exception) {
            Log.e(TAG, "Unexpected Google Sign-In failure: ${e::class.java.simpleName}: ${e.message}", e)
            notifyWebGoogleSignInResult(
              null,
              "Google sign-in failed (${e::class.java.simpleName}): ${e.message ?: "Unknown error"}",
              "ANDROID_GOOGLE_UNEXPECTED_ERROR"
            )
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
          Log.i(TAG, "Cleared Android CredentialManager credential state.")
        } catch (e: Exception) {
          Log.w(TAG, "clearGoogleCredentialState notice: ${e.message}")
        }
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
                    val queued = pendingGoogleAuthResult
                    if (queued != null) {
                      pendingGoogleAuthResult = null
                      notifyWebGoogleSignInResult(queued.idToken, queued.errorMsg, queued.errorCode)
                    }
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
