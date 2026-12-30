package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import java.io.File
import java.security.MessageDigest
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
import androidx.core.content.FileProvider
import androidx.core.location.LocationManagerCompat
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
    private const val DIAG_BUILD_VERSION = "ReStore-GS-20261224-b7"
  }

  private data class PendingGoogleAuthResult(
    val idToken: String?,
    val errorMsg: String?,
    val errorCode: String?,
    val diagJson: String?
  )

  private var pendingGeoOrigin: String? = null
  private var pendingGeoCallback: GeolocationPermissions.Callback? = null
  private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
  private var pendingCameraImageUri: Uri? = null
  private var webViewInstance: WebView? = null
  private var pendingGoogleAuthResult: PendingGoogleAuthResult? = null
  private var isLocationPermissionInFlight = false
  private val mainHandler = Handler(Looper.getMainLooper())
  private var activeLocationListener: LocationListener? = null
  private var activeLocationTimeoutRunnable: Runnable? = null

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

  private fun isLocationServiceEnabled(): Boolean {
    return try {
      val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
      LocationManagerCompat.isLocationEnabled(lm)
    } catch (_: Exception) {
      false
    }
  }

  private fun launchLocationPermissionPrompt() {
    if (isLocationPermissionInFlight) return
    isLocationPermissionInFlight = true
    try {
      locationPermissionLauncher.launch(
        arrayOf(
          Manifest.permission.ACCESS_FINE_LOCATION,
          Manifest.permission.ACCESS_COARSE_LOCATION
        )
      )
    } catch (_: Exception) {
      isLocationPermissionInFlight = false
      pendingGeoCallback?.invoke(pendingGeoOrigin ?: "", false, false)
      pendingGeoOrigin = null
      pendingGeoCallback = null
      notifyWebLocationPermission(false)
    }
  }

  private fun notifyWebLocationPermission(granted: Boolean) {
    webViewInstance?.post {
      webViewInstance?.evaluateJavascript(
        "window.onAndroidLocationPermissionResult && window.onAndroidLocationPermissionResult($granted);",
        null
      )
    }
  }

  private fun notifyWebNativeLocation(
    lat: Double?,
    lng: Double?,
    errorCode: String?,
    errorMsg: String?
  ) {
    val latJs = if (lat != null && lat.isFinite()) lat.toString() else "null"
    val lngJs = if (lng != null && lng.isFinite()) lng.toString() else "null"
    val codeJs = if (errorCode != null) JSONObject.quote(errorCode) else "null"
    val msgJs = if (errorMsg != null) JSONObject.quote(errorMsg) else "null"
    runOnUiThread {
      webViewInstance?.post {
        webViewInstance?.evaluateJavascript(
          "window.onAndroidNativeLocationResult && window.onAndroidNativeLocationResult($latJs, $lngJs, $codeJs, $msgJs);",
          null
        )
      }
    }
  }

  @SuppressLint("MissingPermission")
  private fun stopActiveNativeLocationUpdates() {
    activeLocationTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
    activeLocationTimeoutRunnable = null
    val listener = activeLocationListener
    activeLocationListener = null
    if (listener != null) {
      try {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        lm?.removeUpdates(listener)
      } catch (_: Exception) {}
    }
  }

  @SuppressLint("MissingPermission")
  private fun getBestRecentLocation(lm: LocationManager, maxAgeMs: Long): Location? {
    if (!hasLocationPermission()) return null
    val now = System.currentTimeMillis()
    val providers = buildList {
      add(LocationManager.GPS_PROVIDER)
      add(LocationManager.NETWORK_PROVIDER)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(LocationManager.FUSED_PROVIDER)
      }
      add(LocationManager.PASSIVE_PROVIDER)
    }
    var best: Location? = null
    for (provider in providers) {
      val loc = try {
        lm.getLastKnownLocation(provider)
      } catch (_: Exception) {
        null
      } ?: continue
      if (!loc.latitude.isFinite() || !loc.longitude.isFinite()) continue
      if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
      val ageMs = now - loc.time
      if (ageMs > maxAgeMs) continue
      if (best == null) {
        best = loc
      } else {
        val bestAge = now - best.time
        val isNewer = ageMs + 15_000L < bestAge
        val isMoreAccurate = loc.hasAccuracy() && (!best.hasAccuracy() || loc.accuracy < best.accuracy)
        if (isNewer || (kotlin.math.abs(ageMs - bestAge) <= 15_000L && isMoreAccurate)) {
          best = loc
        }
      }
    }
    return best
  }

  @SuppressLint("MissingPermission")
  private fun startNativeLocationRequest() {
    runOnUiThread {
      stopActiveNativeLocationUpdates()
      if (!hasLocationPermission()) {
        notifyWebNativeLocation(
          null,
          null,
          "PERMISSION_DENIED",
          "Location permission denied. Enable Location in Settings → Apps → ReStore → Permissions, or choose your city manually."
        )
        return@runOnUiThread
      }
      if (!isLocationServiceEnabled()) {
        notifyWebNativeLocation(
          null,
          null,
          "LOCATION_DISABLED",
          "Device Location (GPS) is turned off. Turn on Location in Quick Settings or choose your city manually."
        )
        return@runOnUiThread
      }

      val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
      if (lm == null) {
        notifyWebNativeLocation(null, null, "UNAVAILABLE", "Location service is unavailable on this device.")
        return@runOnUiThread
      }

      // If a fresh, reasonably accurate location (< 2 min, <= 250m) is already cached, use it immediately
      val recent = getBestRecentLocation(lm, maxAgeMs = 120_000L)
      if (recent != null && (!recent.hasAccuracy() || recent.accuracy <= 250f)) {
        notifyWebNativeLocation(recent.latitude, recent.longitude, null, null)
        return@runOnUiThread
      }

      val candidateProviders = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
      }.filter { provider ->
        try {
          lm.isProviderEnabled(provider)
        } catch (_: Exception) {
          false
        }
      }

      if (candidateProviders.isEmpty()) {
        val fallback = getBestRecentLocation(lm, maxAgeMs = 15 * 60_000L)
        if (fallback != null) {
          notifyWebNativeLocation(fallback.latitude, fallback.longitude, null, null)
        } else {
          notifyWebNativeLocation(
            null,
            null,
            "LOCATION_DISABLED",
            "No GPS or Network location provider is enabled. Turn on Device Location or select your city manually."
          )
        }
        return@runOnUiThread
      }

      var completed = false
      val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
          if (completed) return
          if (!location.latitude.isFinite() || !location.longitude.isFinite()) return
          if (location.latitude == 0.0 && location.longitude == 0.0) return
          completed = true
          stopActiveNativeLocationUpdates()
          notifyWebNativeLocation(location.latitude, location.longitude, null, null)
        }

        @Deprecated("Deprecated in Android API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
      }

      val timeoutRunnable = Runnable {
        if (completed) return@Runnable
        completed = true
        stopActiveNativeLocationUpdates()
        val fallback = getBestRecentLocation(lm, maxAgeMs = 15 * 60_000L)
        if (fallback != null) {
          notifyWebNativeLocation(fallback.latitude, fallback.longitude, null, null)
        } else {
          notifyWebNativeLocation(
            null,
            null,
            "TIMEOUT",
            "GPS location request timed out. Turn on High Accuracy Location or pick your city manually."
          )
        }
      }

      activeLocationListener = listener
      activeLocationTimeoutRunnable = timeoutRunnable
      mainHandler.postDelayed(timeoutRunnable, 9_000L)

      var registeredAny = false
      for (provider in candidateProviders) {
        try {
          lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
          registeredAny = true
        } catch (_: Exception) {}
      }

      if (!registeredAny) {
        completed = true
        stopActiveNativeLocationUpdates()
        val fallback = getBestRecentLocation(lm, maxAgeMs = 15 * 60_000L)
        if (fallback != null) {
          notifyWebNativeLocation(fallback.latitude, fallback.longitude, null, null)
        } else {
          notifyWebNativeLocation(
            null,
            null,
            "UNAVAILABLE",
            "Could not start GPS updates. Please select your city manually."
          )
        }
      }
    }
  }

  private data class ApkSigningDiagnostics(
    val sha1: String,
    val sha256: String,
    val certSource: String
  )

  private fun getRawStringResource(resName: String): String {
    return try {
      val resId = resources.getIdentifier(resName, "string", packageName)
      if (resId != 0) getString(resId).trim() else "(missing)"
    } catch (e: Exception) {
      "(error: ${e::class.java.simpleName}: ${e.message})"
    }
  }

  private fun formatCertDigest(certBytes: ByteArray, algorithm: String): String {
    val digest = MessageDigest.getInstance(algorithm).digest(certBytes)
    return digest.joinToString(":") { "%02X".format(it) }
  }

  private fun getInstalledApkSigningDiagnostics(): ApkSigningDiagnostics {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val pkgInfo = packageManager.getPackageInfo(
          packageName,
          PackageManager.GET_SIGNING_CERTIFICATES
        )
        val signingInfo = pkgInfo.signingInfo
        if (signingInfo == null) {
          return ApkSigningDiagnostics(
            sha1 = "(signingInfo null)",
            sha256 = "(signingInfo null)",
            certSource = "API${Build.VERSION.SDK_INT}:null"
          )
        }
        val signatures = if (signingInfo.hasMultipleSigners()) {
          signingInfo.apkContentsSigners
        } else {
          signingInfo.apkContentsSigners?.takeIf { it.isNotEmpty() }
            ?: signingInfo.signingCertificateHistory
        }
        val activeSignatures = signatures?.filterNotNull().orEmpty()
        if (activeSignatures.isEmpty()) {
          return ApkSigningDiagnostics(
            sha1 = "(no signing certificates)",
            sha256 = "(no signing certificates)",
            certSource = "API${Build.VERSION.SDK_INT}:empty"
          )
        }
        val sha1List = activeSignatures.map { formatCertDigest(it.toByteArray(), "SHA-1") }
        val sha256List = activeSignatures.map { formatCertDigest(it.toByteArray(), "SHA-256") }
        val source = if (signingInfo.hasMultipleSigners()) {
          "signingInfo.apkContentsSigners(multi=${activeSignatures.size})"
        } else if (!signingInfo.apkContentsSigners.isNullOrEmpty()) {
          "signingInfo.apkContentsSigners(pastSigners=${signingInfo.hasPastSigningCertificates()})"
        } else {
          "signingInfo.signingCertificateHistory"
        }
        ApkSigningDiagnostics(
          sha1 = sha1List.joinToString(" | "),
          sha256 = sha256List.joinToString(" | "),
          certSource = source
        )
      } else {
        @Suppress("DEPRECATION")
        val pkgInfo = packageManager.getPackageInfo(
          packageName,
          PackageManager.GET_SIGNATURES
        )
        @Suppress("DEPRECATION")
        val signatures = pkgInfo.signatures?.filterNotNull().orEmpty()
        if (signatures.isEmpty()) {
          return ApkSigningDiagnostics(
            sha1 = "(no legacy signatures)",
            sha256 = "(no legacy signatures)",
            certSource = "API${Build.VERSION.SDK_INT}:legacy_empty"
          )
        }
        ApkSigningDiagnostics(
          sha1 = signatures.joinToString(" | ") { formatCertDigest(it.toByteArray(), "SHA-1") },
          sha256 = signatures.joinToString(" | ") { formatCertDigest(it.toByteArray(), "SHA-256") },
          certSource = "legacy.GET_SIGNATURES"
        )
      }
    } catch (e: Exception) {
      val err = "(error: ${e::class.java.simpleName}: ${e.message})"
      ApkSigningDiagnostics(sha1 = err, sha256 = err, certSource = "error")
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

  private fun maskClientId(clientId: String): String {
    if (clientId.length <= 28) return clientId
    return "${clientId.take(16)}...${clientId.takeLast(28)}"
  }

  private fun verifyGoogleIdTokenAudience(
    idToken: String,
    expectedClientId: String,
    diag: JSONObject
  ): String? {
    return try {
      val parts = idToken.split(".")
      if (parts.size < 2) {
        diag.put("audienceValidationPassed", false)
        return "Google ID token format is invalid (segments=${parts.size})."
      }
      val payloadBytes = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
      val payloadJson = JSONObject(String(payloadBytes, Charsets.UTF_8))
      val aud = payloadJson.optString("aud", "")
      val azp = payloadJson.optString("azp", "")
      val iss = payloadJson.optString("iss", "")
      val emailVerified = payloadJson.optBoolean("email_verified", false)
      val exp = payloadJson.optLong("exp", 0L)
      val matches = aud == expectedClientId
      diag.put("tokenAudMasked", maskClientId(aud))
      diag.put("tokenAzpMasked", maskClientId(azp))
      diag.put("tokenIss", iss)
      diag.put("tokenEmailVerified", emailVerified)
      diag.put("audienceValidationPassed", matches)
      Log.i(
        TAG,
        "Decoded Google ID token claims: iss=$iss aud=$aud azp=$azp email_verified=$emailVerified exp=$exp matches=$matches"
      )
      if (!matches) {
        "Google ID token audience mismatch (aud=${maskClientId(aud)}, expected=${maskClientId(expectedClientId)})."
      } else {
        null
      }
    } catch (e: Exception) {
      diag.put("audienceValidationPassed", false)
      Log.e(TAG, "Failed to inspect Google ID token payload", e)
      "Unable to inspect Google ID token claims: ${e.message ?: "decode error"}"
    }
  }

  private fun isGenuineUserCancellation(e: GetCredentialCancellationException): Boolean {
    val detail = (e.errorMessage?.toString() ?: e.message ?: "").trim().lowercase()
    if (detail.isEmpty()) return false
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
    val exClass = e::class.java.simpleName
    val type = e.type
    val detail = (e.errorMessage?.toString() ?: e.message ?: "").trim()
    val causeText = e.cause?.let { "${it::class.java.simpleName}: ${it.message}" } ?: "none"
    val combined = "${detail.lowercase()} ${causeText.lowercase()}"
    if (combined.contains("timeout") || combined.contains("timed out") || combined.contains("deadline") || combined.contains("15:")) {
      return "ANDROID_GOOGLE_TIMEOUT" to
        "Google Sign-In timed out [$exClass | errorMessage=${detail.ifEmpty { "(empty)" }}]"
    }
    if (combined.contains("network") || combined.contains("unable to resolve") || combined.contains("unreachable") || combined.contains("no internet") || combined.contains("connection") || combined.contains("7:")) {
      return "ANDROID_GOOGLE_NETWORK_ERROR" to
        "Network error during Google Sign-In [$exClass | errorMessage=${detail.ifEmpty { "(empty)" }}]"
    }
    return when (e) {
      is GetCredentialCancellationException -> {
        if (isGenuineUserCancellation(e)) {
          "ANDROID_CREDENTIAL_CANCELLATION" to
            "Google Sign-In was cancelled [$exClass | errorMessage=${detail.ifEmpty { "(empty)" }}]"
        } else {
          "ANDROID_GOOGLE_PLAY_SERVICES_ERROR" to
            "Play Services Google Sign-In error [$exClass | type=$type | errorMessage=${detail.ifEmpty { "(empty)" }} | cause=$causeText]"
        }
      }
      is NoCredentialException -> {
        "ANDROID_NO_CREDENTIAL" to
          "No eligible Google credential [$exClass | type=$type | errorMessage=${detail.ifEmpty { "(empty)" }}]"
      }
      is GetCredentialInterruptedException -> {
        "ANDROID_CREDENTIAL_INTERRUPTED" to
          "Google Sign-In interrupted [$exClass | type=$type | errorMessage=${detail.ifEmpty { "(empty)" }}]"
      }
      is GetCredentialProviderConfigurationException -> {
        "ANDROID_PROVIDER_CONFIG_ERROR" to
          "Google Credential Provider misconfigured [$exClass | type=$type | errorMessage=${detail.ifEmpty { "(empty)" }}]"
      }
      is GetCredentialUnsupportedException -> {
        "ANDROID_CREDENTIAL_UNSUPPORTED" to
          "Credential Manager unsupported [$exClass | type=$type | errorMessage=${detail.ifEmpty { "(empty)" }}]"
      }
      is GetCredentialCustomException -> {
        "ANDROID_CREDENTIAL_CUSTOM_ERROR" to
          "Custom credential error [$exClass | type=$type | errorMessage=${detail.ifEmpty { "(empty)" }}]"
      }
      else -> {
        "ANDROID_CREDENTIAL_ERROR" to
          "Credential Manager failed [$exClass | type=$type | errorMessage=${detail.ifEmpty { "(empty)" }} | cause=$causeText]"
      }
    }
  }

  private fun notifyWebGoogleSignInResult(
    idToken: String?,
    errorMsg: String?,
    errorCode: String? = null,
    diagJson: String? = null
  ) {
    val tokenJs = if (idToken != null) JSONObject.quote(idToken) else "null"
    val errorJs = if (errorMsg != null) JSONObject.quote(errorMsg) else "null"
    val codeJs = if (errorCode != null) JSONObject.quote(errorCode) else "null"
    val diagJs = if (diagJson != null) JSONObject.quote(diagJson) else "null"

    runOnUiThread {
      val view = webViewInstance
      if (view == null) {
        Log.w(TAG, "WebView is null; queueing Google Sign-In result until WebView is attached.")
        pendingGoogleAuthResult = PendingGoogleAuthResult(idToken, errorMsg, errorCode, diagJson)
        return@runOnUiThread
      }

      val script = """
        (function() {
          if (typeof window.onAndroidGoogleSignInResult === 'function') {
            window.onAndroidGoogleSignInResult($tokenJs, $errorJs, $codeJs, $diagJs);
            return 'dispatched';
          }
          return 'missing_handler';
        })();
      """.trimIndent()

      view.post {
        view.evaluateJavascript(script) { evalResult ->
          Log.i(TAG, "evaluateJavascript(onAndroidGoogleSignInResult) -> $evalResult (hasToken=${!idToken.isNullOrEmpty()}, errorCode=$errorCode)")
          if (evalResult == "\"missing_handler\"" || evalResult == "null") {
            pendingGoogleAuthResult = PendingGoogleAuthResult(idToken, errorMsg, errorCode, diagJson)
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
    fun getDiagnosticBuildVersion(): String {
      return DIAG_BUILD_VERSION
    }

    @JavascriptInterface
    fun shareText(title: String?, text: String?) {
      val safeTitle = (title ?: "").trim().ifEmpty { "ReStore" }
      val safeText = (text ?: "").trim()
      if (safeText.isEmpty()) {
        runOnUiThread {
          webViewInstance?.evaluateJavascript(
            "window.showToast && window.showToast('Nothing to share for this listing.', 'error');",
            null
          )
        }
        return
      }
      runOnUiThread {
        try {
          val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, safeTitle)
            putExtra(Intent.EXTRA_TEXT, safeText)
          }
          val chooser = Intent.createChooser(sendIntent, "Share via")
          startActivity(chooser)
        } catch (e: Exception) {
          val msg = JSONObject.quote("Unable to share: ${e.message ?: "No compatible app found"}")
          webViewInstance?.evaluateJavascript(
            "window.showToast && window.showToast($msg, 'error');",
            null
          )
        }
      }
    }

    @JavascriptInterface
    fun hasLocationPermission(): Boolean {
      return this@MainActivity.hasLocationPermission()
    }

    @JavascriptInterface
    fun isLocationServiceEnabled(): Boolean {
      return this@MainActivity.isLocationServiceEnabled()
    }

    @JavascriptInterface
    fun requestLocationPermission() {
      runOnUiThread {
        if (this@MainActivity.hasLocationPermission()) {
          notifyWebLocationPermission(true)
        } else {
          launchLocationPermissionPrompt()
        }
      }
    }

    @JavascriptInterface
    fun requestCurrentLocation() {
      startNativeLocationRequest()
    }

    @JavascriptInterface
    fun signInWithGoogle() {
      runOnUiThread {
        if (isGoogleSignInRunning) {
          Log.w(TAG, "signInWithGoogle ignored: request already in flight.")
          return@runOnUiThread
        }
        val runtimeDefaultWebClientId = getRawStringResource("default_web_client_id")
        val runtimeGoogleWebClientId = getRawStringResource("google_web_client_id")
        val signingDiag = getInstalledApkSigningDiagnostics()
        val webClientId = resolveGoogleWebClientId()
        val diag = JSONObject().apply {
          put("nativeBuildVersion", DIAG_BUILD_VERSION)
          put("packageName", packageName)
          put("runtimePackageName", packageName)
          put("runtimeAndroidSdkInt", Build.VERSION.SDK_INT)
          put("runtimeApkSha1", signingDiag.sha1)
          put("runtimeApkSha256", signingDiag.sha256)
          put("runtimeSigningCertSource", signingDiag.certSource)
          put("runtimeDefaultWebClientId", runtimeDefaultWebClientId)
          put("runtimeGoogleWebClientId", runtimeGoogleWebClientId)
          put("webClientIdPresent", webClientId.isNotEmpty())
          put("webClientIdMasked", maskClientId(webClientId))
          put("primaryOption", "GetGoogleIdOption(filterByAuthorized=false)")
          put("fallbackAttempted", false)
          put("credentialOptionUsed", "not_started")
          put("credentialFlow", "not_started")
          put("getCredentialResponseReceived", false)
          put("idTokenReceived", false)
          put("audienceValidationPassed", false)
        }
        Log.i(
          TAG,
          "WebAppBridge.signInWithGoogle() build=$DIAG_BUILD_VERSION package=$packageName sdk=${Build.VERSION.SDK_INT} sha1=${signingDiag.sha1} sha256=${signingDiag.sha256} certSource=${signingDiag.certSource} default_web_client_id=$runtimeDefaultWebClientId google_web_client_id=$runtimeGoogleWebClientId"
        )
        if (webClientId.isEmpty()) {
          diag.put("nativeErrorCode", "ANDROID_MISSING_WEB_CLIENT_ID")
          diag.put("nativeErrorMessage", "Web Client ID resource missing or empty.")
          notifyWebGoogleSignInResult(
            null,
            "Android Google Sign-In needs your Firebase Web Client ID. Enable Google Sign-In in Firebase Console -> Authentication -> Sign-in method -> Google, then add app/google-services.json or set google_web_client_id in strings.xml.",
            "ANDROID_MISSING_WEB_CLIENT_ID",
            diag.toString()
          )
          return@runOnUiThread
        }

        isGoogleSignInRunning = true
        lifecycleScope.launch {
          try {
            val credentialManager = CredentialManager.create(this@MainActivity)
            var fallbackAttempted = false
            diag.put("credentialOptionUsed", "GetGoogleIdOption")
            diag.put("credentialFlow", "GetGoogleIdOption(filterByAuthorized=false)")

            val result: GetCredentialResponse = try {
              requestCredentialWithGoogleIdOption(credentialManager, webClientId)
            } catch (primaryErr: GetCredentialException) {
              val isUserCanceledType =
                primaryErr is GetCredentialCancellationException ||
                  primaryErr.type == "android.credentials.GetCredentialException.TYPE_USER_CANCELED"
              val primaryDetail = (primaryErr.errorMessage?.toString() ?: primaryErr.message ?: "(empty)").trim()
              val primaryCause = primaryErr.cause?.let { "${it::class.java.simpleName}: ${it.message}" } ?: "none"
              val primarySummary =
                "${primaryErr::class.java.simpleName} | type=${primaryErr.type} | msg=$primaryDetail | cause=$primaryCause"
              diag.put("primaryFlowError", primarySummary)

              val isGenuineCancel =
                primaryErr is GetCredentialCancellationException && isGenuineUserCancellation(primaryErr)
              val shouldFallback = !fallbackAttempted && !isGenuineCancel && (
                primaryErr is GetCredentialCancellationException ||
                  primaryErr is NoCredentialException ||
                  primaryErr is GetCredentialInterruptedException ||
                  primaryErr is GetCredentialCustomException ||
                  primaryErr is GetCredentialProviderConfigurationException ||
                  primaryErr is GetCredentialUnsupportedException
                )

              if (!shouldFallback) {
                throw primaryErr
              }

              fallbackAttempted = true
              diag.put("fallbackAttempted", true)
              diag.put("credentialOptionUsed", "GetSignInWithGoogleOption(fallback)")
              diag.put(
                "credentialFlow",
                "GetGoogleIdOption(${primaryErr::class.java.simpleName}) -> GetSignInWithGoogleOption(single-fallback)"
              )
              Log.w(
                TAG,
                "Primary GetGoogleIdOption failed ($primarySummary); attempting GetSignInWithGoogleOption fallback ONCE (isUserCanceledType=$isUserCanceledType).",
                primaryErr
              )
              requestCredentialWithButtonOption(credentialManager, webClientId)
            }

            diag.put("getCredentialResponseReceived", true)
            val credential = result.credential
            diag.put("credentialClass", credential::class.java.name)
            diag.put("credentialType", credential.type)
            Log.i(
              TAG,
              "GetCredentialResponse received via ${diag.optString("credentialOptionUsed")} (fallbackAttempted=$fallbackAttempted): class=${credential::class.java.name}, type=${credential.type}"
            )

            if (credential is CustomCredential &&
              credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
              val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
              val idToken = googleCred.idToken
              diag.put("idTokenReceived", idToken.isNotBlank())
              diag.put("idTokenLength", idToken.length)
              Log.i(TAG, "GoogleIdTokenCredential parsed: id=${googleCred.id}, tokenLen=${idToken.length}")
              if (idToken.isBlank()) {
                diag.put("nativeErrorCode", "ANDROID_EMPTY_ID_TOKEN")
                notifyWebGoogleSignInResult(null, "Google returned an empty ID token.", "ANDROID_EMPTY_ID_TOKEN", diag.toString())
                return@launch
              }
              val audienceError = verifyGoogleIdTokenAudience(idToken, webClientId, diag)
              if (audienceError != null) {
                Log.e(TAG, audienceError)
                diag.put("nativeErrorCode", "ANDROID_TOKEN_AUDIENCE_MISMATCH")
                diag.put("nativeErrorMessage", audienceError)
                notifyWebGoogleSignInResult(null, audienceError, "ANDROID_TOKEN_AUDIENCE_MISMATCH", diag.toString())
                return@launch
              }
              notifyWebGoogleSignInResult(idToken, null, null, diag.toString())
            } else {
              val msg = "Unexpected credential returned: ${credential::class.java.simpleName} (${credential.type})"
              Log.e(TAG, msg)
              diag.put("nativeErrorCode", "ANDROID_UNEXPECTED_CREDENTIAL_TYPE")
              diag.put("nativeErrorMessage", msg)
              notifyWebGoogleSignInResult(null, msg, "ANDROID_UNEXPECTED_CREDENTIAL_TYPE", diag.toString())
            }
          } catch (e: GetCredentialException) {
            Log.e(
              TAG,
              "CredentialManager GetCredentialException: class=${e::class.java.simpleName}, type=${e.type}, errorMessage=${e.errorMessage}, message=${e.message}",
              e
            )
            val (code, userMsg) = formatCredentialException(e)
            diag.put("nativeErrorClass", e::class.java.name)
            diag.put("nativeErrorType", e.type)
            diag.put("nativeErrorCode", code)
            diag.put("nativeErrorMessage", (e.errorMessage?.toString() ?: e.message ?: "(empty)").trim())
            diag.put("nativeErrorCause", e.cause?.let { "${it::class.java.simpleName}: ${it.message}" } ?: "none")
            notifyWebGoogleSignInResult(null, userMsg, code, diag.toString())
          } catch (e: GoogleIdTokenParsingException) {
            Log.e(TAG, "GoogleIdTokenParsingException: ${e.message}", e)
            diag.put("nativeErrorClass", e::class.java.name)
            diag.put("nativeErrorCode", "ANDROID_ID_TOKEN_PARSE_ERROR")
            diag.put("nativeErrorMessage", e.message ?: "parse error")
            notifyWebGoogleSignInResult(
              null,
              "Invalid Google ID token received: ${e.message ?: "parse error"}",
              "ANDROID_ID_TOKEN_PARSE_ERROR",
              diag.toString()
            )
          } catch (e: Exception) {
            Log.e(TAG, "Unexpected Google Sign-In failure: ${e::class.java.simpleName}: ${e.message}", e)
            diag.put("nativeErrorClass", e::class.java.name)
            diag.put("nativeErrorCode", "ANDROID_GOOGLE_UNEXPECTED_ERROR")
            diag.put("nativeErrorMessage", e.message ?: "Unknown error")
            diag.put("nativeErrorCause", e.cause?.let { "${it::class.java.simpleName}: ${it.message}" } ?: "none")
            notifyWebGoogleSignInResult(
              null,
              "Google sign-in failed (${e::class.java.simpleName}): ${e.message ?: "Unknown error"}",
              "ANDROID_GOOGLE_UNEXPECTED_ERROR",
              diag.toString()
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
    isLocationPermissionInFlight = false
    val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
      permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    pendingGeoCallback?.invoke(pendingGeoOrigin ?: "", granted, false)
    pendingGeoOrigin = null
    pendingGeoCallback = null
    notifyWebLocationPermission(granted)
  }

  private fun createCameraOutputUri(): Uri {
    val dir = File(cacheDir, "camera").apply { mkdirs() }
    val photoFile = File(dir, "restore_photo_${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)
  }

  private fun launchCameraCaptureIntent() {
    val photoUri = try {
      createCameraOutputUri()
    } catch (e: Exception) {
      pendingCameraImageUri = null
      pendingFileCallback?.onReceiveValue(null)
      pendingFileCallback = null
      webViewInstance?.post {
        webViewInstance?.evaluateJavascript(
          "window.showToast && window.showToast('Unable to prepare camera file.', 'error');",
          null
        )
      }
      return
    }
    pendingCameraImageUri = photoUri
    val captureIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
      putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
      addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
      cameraCaptureLauncher.launch(captureIntent)
    } catch (_: Exception) {
      pendingCameraImageUri = null
      pendingFileCallback?.onReceiveValue(null)
      pendingFileCallback = null
      webViewInstance?.post {
        webViewInstance?.evaluateJavascript(
          "window.showToast && window.showToast('Camera app unavailable on this device. Please choose from Gallery.', 'error');",
          null
        )
      }
    }
  }

  private val cameraPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { granted ->
    if (granted) {
      launchCameraCaptureIntent()
    } else {
      pendingCameraImageUri = null
      pendingFileCallback?.onReceiveValue(null)
      pendingFileCallback = null
      webViewInstance?.post {
        webViewInstance?.evaluateJavascript(
          "window.showToast && window.showToast('Camera permission denied. Enable Camera in Settings or choose from Gallery.', 'error');",
          null
        )
      }
    }
  }

  private val cameraCaptureLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
  ) { result ->
    val callback = pendingFileCallback
    val capturedUri = pendingCameraImageUri
    pendingFileCallback = null
    pendingCameraImageUri = null
    if (callback == null) return@registerForActivityResult
    if (result.resultCode == Activity.RESULT_OK && capturedUri != null) {
      callback.onReceiveValue(arrayOf(capturedUri))
    } else {
      callback.onReceiveValue(null)
    }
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
        BackHandler(enabled = true) {
          val wv = webViewRef
          if (wv == null) {
            finish()
            return@BackHandler
          }
          wv.evaluateJavascript(
            "(typeof window.handleAndroidBackPress === 'function' ? window.handleAndroidBackPress() : 'unhandled')"
          ) { result ->
            val handled = result?.contains("handled") == true
            if (!handled) {
              if (wv.canGoBack()) {
                wv.goBack()
              } else {
                finish()
              }
            }
          }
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
                      launchLocationPermissionPrompt()
                    }
                  }

                  override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                  ): Boolean {
                    pendingFileCallback?.onReceiveValue(null)
                    pendingCameraImageUri = null
                    pendingFileCallback = filePathCallback

                    val isCapture = fileChooserParams?.isCaptureEnabled == true
                    if (isCapture) {
                      val hasCameraPermission = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.CAMERA
                      ) == PackageManager.PERMISSION_GRANTED
                      if (hasCameraPermission) {
                        launchCameraCaptureIntent()
                      } else {
                        try {
                          cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        } catch (_: Exception) {
                          pendingFileCallback?.onReceiveValue(null)
                          pendingFileCallback = null
                          return false
                        }
                      }
                      return true
                    }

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
                    if (url.startsWith("geo:")) {
                      val launched = try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        true
                      } catch (_: Exception) {
                        false
                      }
                      if (!launched) {
                        val coords = url.removePrefix("geo:").substringBefore("?").trim()
                        if (coords.isNotEmpty()) {
                          val webUrl = "https://www.google.com/maps/dir/?api=1&destination=${Uri.encode(coords)}"
                          try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)))
                          } catch (_: Exception) {
                            view?.post {
                              view.evaluateJavascript(
                                "window.showToast && window.showToast('Unable to open Maps navigation on this device.', 'error');",
                                null
                              )
                            }
                          }
                        }
                      }
                      return true
                    }
                    if (
                      url.startsWith("tel:") ||
                      url.startsWith("mailto:") ||
                      url.startsWith("https://wa.me/") ||
                      url.startsWith("https://www.google.com/maps") ||
                      url.startsWith("https://maps.google.com")
                    ) {
                      try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                      } catch (_: Exception) {
                        view?.post {
                          view.evaluateJavascript(
                            "window.showToast && window.showToast('Unable to open external navigation app.', 'error');",
                            null
                          )
                        }
                      }
                      return true
                    }
                    return false
                  }

                  override fun onPageFinished(view: WebView?, url: String?) {
                    val queued = pendingGoogleAuthResult
                    if (queued != null) {
                      pendingGoogleAuthResult = null
                      notifyWebGoogleSignInResult(queued.idToken, queued.errorMsg, queued.errorCode, queued.diagJson)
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

  override fun onDestroy() {
    stopActiveNativeLocationUpdates()
    super.onDestroy()
  }
}
