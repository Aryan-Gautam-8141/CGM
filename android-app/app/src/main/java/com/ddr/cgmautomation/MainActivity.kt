package com.ddr.cgmautomation

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.ddr.cgmautomation.browser.PortalScripts
import com.ddr.cgmautomation.databinding.ActivityMainBinding
import com.ddr.cgmautomation.databinding.DialogUpdateAvailableBinding
import com.ddr.cgmautomation.databinding.DialogVehicleRegBinding
import com.ddr.cgmautomation.model.DeviceEntry
import com.ddr.cgmautomation.model.VehicleEntry
import com.ddr.cgmautomation.network.CgmPortalClient
import com.ddr.cgmautomation.network.DetectedPortalProfile
import com.ddr.cgmautomation.network.Ipv4TunnelProxy
import com.ddr.cgmautomation.network.PortalAccountModelCheck
import com.ddr.cgmautomation.network.PortalProfileIdentity
import com.ddr.cgmautomation.network.PortalSubmitResult
import com.ddr.cgmautomation.network.ProfileRouteKind
import com.ddr.cgmautomation.network.VentelAccountConfig
import com.ddr.cgmautomation.network.VentelClient
import com.ddr.cgmautomation.network.VentelTokenCache
import com.ddr.cgmautomation.network.VentelTokenStore
import com.ddr.cgmautomation.parser.GpsBullParser
import com.ddr.cgmautomation.parser.RtoMapping
import com.ddr.cgmautomation.parser.ScannedDeviceIds
import com.ddr.cgmautomation.parser.TraxSmartParser
import com.ddr.cgmautomation.parser.VentelSimLookupResult
import com.ddr.cgmautomation.scanner.QrScannerActivity
import com.ddr.cgmautomation.scanner.TraxSmartScanner
import com.ddr.cgmautomation.security.KillSwitchDecision
import com.ddr.cgmautomation.security.KillSwitchManager
import com.ddr.cgmautomation.service.GpsBullBotMatcher
import com.ddr.cgmautomation.storage.AppPrefs
import com.ddr.cgmautomation.update.UpdateInfo
import com.ddr.cgmautomation.update.UpdateManager
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private enum class PendingResumeKind {
        NONE,
        DEVICE_QUEUE,
        VEHICLE_PREFLIGHT
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var rtoMapping: RtoMapping

    private val handler = Handler(Looper.getMainLooper())
    private val ioThreadSeq = AtomicInteger(1)
    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "cgm-io-${ioThreadSeq.getAndIncrement()}").apply { isDaemon = true }
    }
    private val updateExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cgm-update").apply { isDaemon = true }
    }
    private val keepAliveScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "cgm-keepalive").apply { isDaemon = true }
    }

    private class PortalUiSession(
        val mode: String,
        val profileName: String
    ) {
        var webView: WebView? = null
        var cookieManager: CookieManager? = null
        @Volatile
        var isLoggedIn: Boolean = false
        @Volatile
        var detectedIdentity: PortalProfileIdentity? = null
        val probeInFlight = AtomicBoolean(false)
        val sessionEpoch = AtomicInteger(0)
        @Volatile
        var lastKeepAliveOkMs: Long = 0L
        var lastMainFrameError: String = ""
        var lastStatusText: String = "Log in & solve CAPTCHA here. Automation starts immediately after login."
        var progress: Int = 0
        var isLoading: Boolean = false
    }

    private var multiProfileSupported: Boolean = false
    private var sharedFallbackWebView: WebView? = null
    private val bullSession = PortalUiSession(AppPrefs.MODE_GPSBULL, "cgm_gpsbull")
    private val traxSession = PortalUiSession(AppPrefs.MODE_TRAXSMART, "cgm_traxsmart")
    private var uiInitialized: Boolean = false
    @Volatile
    private var displayedPortalMode: String = AppPrefs.MODE_GPSBULL
    @Volatile
    private var activeSlotMode: String = AppPrefs.MODE_GPSBULL
    @Volatile
    private var activeDeviceMode: String = AppPrefs.MODE_GPSBULL
    private var pendingResumeMode: String = AppPrefs.MODE_GPSBULL
    private val fallbackRestoreSeq = AtomicInteger(0)
    @Volatile
    private var fallbackCookieSwapInFlight: Boolean = false
    @Volatile
    private var isActivityVisible: Boolean = false
    @Volatile
    private var killSwitchActive: Boolean = false
    @Volatile
    private var lastKillSwitchCheckMs: Long = 0L
    private val killSwitchInFlight = AtomicBoolean(false)

    private fun normalizePortalMode(mode: String): String =
        if (mode == AppPrefs.MODE_TRAXSMART) AppPrefs.MODE_TRAXSMART else AppPrefs.MODE_GPSBULL

    private fun sessionFor(mode: String): PortalUiSession =
        if (normalizePortalMode(mode) == AppPrefs.MODE_TRAXSMART) traxSession else bullSession

    private fun otherMode(mode: String): String =
        if (normalizePortalMode(mode) == AppPrefs.MODE_TRAXSMART) AppPrefs.MODE_GPSBULL else AppPrefs.MODE_TRAXSMART

    private fun modeLabel(mode: String): String =
        if (normalizePortalMode(mode) == AppPrefs.MODE_TRAXSMART) "TraxSmart" else "GPSBull"

    private fun getWebViewForMode(mode: String): WebView? =
        if (multiProfileSupported) sessionFor(mode).webView else sharedFallbackWebView

    private val activeWebView: WebView?
        get() = getWebViewForMode(displayedPortalMode)

    private fun cookieManagerForMode(mode: String): CookieManager? {
        val norm = normalizePortalMode(mode)
        return if (multiProfileSupported) {
            sessionFor(norm).cookieManager
        } else if (norm == prefs.deviceMode) {
            runCatching { CookieManager.getInstance() }.getOrNull()
        } else {
            null
        }
    }

    private fun useGlobalCookieManagerForMode(mode: String): Boolean =
        !multiProfileSupported && normalizePortalMode(mode) == prefs.deviceMode

    private fun allLiveWebViews(): List<WebView> =
        if (multiProfileSupported) {
            listOfNotNull(bullSession.webView, traxSession.webView).distinct()
        } else {
            listOfNotNull(sharedFallbackWebView)
        }

    private fun flushAllCookieManagers() {
        val cms = if (multiProfileSupported) {
            listOfNotNull(bullSession.cookieManager, traxSession.cookieManager).distinct()
        } else {
            listOfNotNull(runCatching { CookieManager.getInstance() }.getOrNull())
        }
        cms.forEach { cm -> runCatching { cm.flush() } }
    }

    private var activeDialog: AlertDialog? = null
    private var activeJsResult: JsResult? = null
    @Volatile
    private var isActivityClosing: Boolean = false
    private val keepAliveInFlight = AtomicBoolean(false)

    private var webUserAgent: String = MOBILE_CHROME_UA
    @Volatile
    private var ipv4RelayApplied: Boolean = false
    private var pendingResumeKind: PendingResumeKind = PendingResumeKind.NONE
    private var pendingDevices: MutableList<DeviceEntry> = mutableListOf()
    private var pendingVehicleOnlyImei: String = ""
    private var pendingVehicleOnlyReg: String = ""
    @Volatile
    private var activeBatchRunning: Boolean = false
    @Volatile
    private var networkRequestInFlight: Boolean = false

    private val persistentAlertItems: MutableList<String> = mutableListOf()
    private val hideAlertBannerRunnable = Runnable { dismissTopAlertBanner() }
    private var hasAutoCheckedUpdate: Boolean = false
    private var hasShownAutoUpdateDialog: Boolean = false
    private var lastVentelResult: VentelSimLookupResult? = null
    @Volatile
    private var traxLookupInFlight: Boolean = false
    private val traxLookupSeq = AtomicInteger(0)
    private var pendingQuickLoginMode: String? = null

    private class FetchWaiter(
        val wv: WebView,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var payload: String? = null,
        @Volatile var abortedError: String? = null
    )

    private val pendingFetches = ConcurrentHashMap<String, FetchWaiter>()

    private inner class CgmFetchBridge {
        @JavascriptInterface
        fun onFetchResult(reqId: String?, payload: String?) {
            if (reqId.isNullOrBlank() || payload == null || payload.length > 2_500_000) return
            val waiter = pendingFetches.remove(reqId) ?: return
            waiter.payload = payload
            waiter.latch.countDown()
        }
    }

    private fun abortPendingFetches(reason: String, onlyForWebView: WebView? = null) {
        val it = pendingFetches.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val waiter = entry.value
            if (onlyForWebView == null || waiter.wv === onlyForWebView) {
                waiter.abortedError = reason
                waiter.latch.countDown()
                it.remove()
            }
        }
    }

    private val ventelTokenStore = object : VentelTokenStore {
        override fun loadTokens(slot: Int): VentelTokenCache =
            VentelTokenCache.fromJson(prefs.loadVentelTokens(slot))

        override fun saveTokens(slot: Int, cache: VentelTokenCache) {
            prefs.saveVentelTokens(slot, cache.toJson())
        }

        override fun clearTokens(slot: Int) {
            prefs.saveVentelTokens(slot, "")
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCameraScanInternal()
        } else {
            Toast.makeText(this, "Camera permission is required to scan TraxSmart labels.", Toast.LENGTH_SHORT).show()
        }
    }

    private val liveScannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val imei = data.getStringExtra(QrScannerActivity.EXTRA_IMEI).orEmpty().trim()
        val iccid = data.getStringExtra(QrScannerActivity.EXTRA_ICCID).orEmpty().trim().uppercase(Locale.US)
        handleScannedDeviceIds(ScannedDeviceIds(imei = imei, iccid = iccid))
    }

    private val pickGalleryLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            scanTraxSmartImage(uri, cleanupFile = null)
        }
    }

    companion object {
        private val activeActivityCount = AtomicInteger(0)
        private const val LEGACY_ALERT_CHANNEL_ID = "cgm_already_added_alerts"
        private const val ALERT_BANNER_TIMEOUT_MS = 4_000L
        private const val KEEP_ALIVE_INTERVAL_MS = 3L * 60L * 1000L
        private const val KEEP_ALIVE_RESUME_THRESHOLD_MS = 90L * 1000L
        private const val KILL_SWITCH_MIN_INTERVAL_MS = 60L * 1000L
        private const val KILL_SWITCH_PERIODIC_INTERVAL_MS = 5L * 60L * 1000L
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeActivityCount.incrementAndGet()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        clearLegacyAlreadyAddedNotifications()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.toolbar.setPadding(0, bars.top, 0, 0)
            binding.bottomNav.setPadding(0, 0, 0, bars.bottom)
            binding.mainContentRoot.setPadding(bars.left, 0, bars.right, 0)
            binding.layoutKillSwitchOverlay.setPadding(
                bars.left + (24 * resources.displayMetrics.density).toInt(),
                bars.top + (24 * resources.displayMetrics.density).toInt(),
                bars.right + (24 * resources.displayMetrics.density).toInt(),
                bars.bottom + (24 * resources.displayMetrics.density).toInt()
            )
            insets
        }

        prefs = AppPrefs(this)
        rtoMapping = RtoMapping.fromAssets(this)
        displayedPortalMode = prefs.deviceMode
        activeSlotMode = prefs.deviceMode
        activeDeviceMode = prefs.deviceMode
        multiProfileSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        }.getOrDefault(false)

        setupUi()
        setupBackNavigation()
        uiInitialized = true

        if (prefs.killSwitchLocked) {
            applyKillSwitchLock(
                title = prefs.killSwitchTitle.ifBlank { KillSwitchManager.DEFAULT_DISABLED_TITLE },
                message = prefs.killSwitchMessage.ifBlank { KillSwitchManager.DEFAULT_DISABLED_MESSAGE },
                showUninstall = prefs.killSwitchShowUninstall,
                performWipe = false,
                statusText = "App is currently disabled. Checking server..."
            )
            startKeepAliveScheduler()
            checkKillSwitchAsync(force = true, userInitiated = false)
            return
        }

        ensureWebViewForMode(prefs.deviceMode, loadInitialUrl = true)
        showWebViewForMode(prefs.deviceMode)
        updateSessionBadge()
        refreshAuditLogs()
        startKeepAliveScheduler()
        checkKillSwitchAsync(force = true, userInitiated = false)
        handler.postDelayed({ checkForUpdatesAutomatically() }, 1500L)
    }

    private val silentNavLock = Any()
    @Volatile
    private var silentNavLatch: CountDownLatch? = null
    @Volatile
    private var silentNavExpectedFragment: String = ""
    @Volatile
    private var silentNavMode: String = ""
    @Volatile
    private var silentNavResultUrl: String = ""
    @Volatile
    private var silentNavError: String = ""
    @Volatile
    private var silentNavHasLogin: Boolean = false

    private fun completeSilentNav(
        resultUrl: String = "",
        errorMsg: String = "",
        hasLogin: Boolean = false,
        forMode: String? = null
    ) {
        val latch = synchronized(silentNavLock) {
            val l = silentNavLatch ?: return
            if (forMode != null && silentNavMode.isNotEmpty() && silentNavMode != normalizePortalMode(forMode)) {
                return
            }
            silentNavResultUrl = resultUrl
            silentNavError = errorMsg
            silentNavHasLogin = hasLogin
            silentNavLatch = null
            silentNavExpectedFragment = ""
            silentNavMode = ""
            l
        }
        latch.countDown()
    }

    private enum class PageEnsureStatus {
        READY,
        SESSION_EXPIRED,
        ERROR
    }

    private data class PageEnsureResult(
        val status: PageEnsureStatus,
        val message: String = ""
    )

    private fun ensureWebViewAtPortalPage(
        mode: String,
        targetUrl: String,
        requiredPathFragment: String,
        timeoutMs: Long = 18_000L
    ): PageEnsureResult {
        val normMode = normalizePortalMode(mode)
        val checkLatch = CountDownLatch(1)
        var alreadyAtPage = false
        var hasWv = false
        handler.post {
            val wv = getWebViewForMode(normMode)
            if (isUiAlive() && wv != null) {
                hasWv = true
                val cur = runCatching { wv.url }.getOrNull().orEmpty().lowercase(Locale.US)
                if (cur.substringBefore('?').substringBefore('#').contains(requiredPathFragment.lowercase(Locale.US))) {
                    alreadyAtPage = true
                }
            }
            checkLatch.countDown()
        }
        checkLatch.await(2, TimeUnit.SECONDS)
        if (!hasWv) return PageEnsureResult(PageEnsureStatus.ERROR, "Portal browser not ready.")
        if (alreadyAtPage) return PageEnsureResult(PageEnsureStatus.READY)

        val navLatch = CountDownLatch(1)
        val superseded = synchronized(silentNavLock) {
            val prev = silentNavLatch
            if (prev != null) {
                silentNavResultUrl = ""
                silentNavError = "Superseded by new navigation."
                silentNavHasLogin = false
            }
            silentNavExpectedFragment = requiredPathFragment.lowercase(Locale.US)
            silentNavMode = normMode
            silentNavResultUrl = ""
            silentNavError = ""
            silentNavHasLogin = false
            silentNavLatch = navLatch
            prev
        }
        superseded?.countDown()

        handler.post {
            val wv = getWebViewForMode(normMode)
            if (!isUiAlive() || wv == null) {
                completeSilentNav(errorMsg = "Portal browser closed.", forMode = normMode)
                return@post
            }
            runCatching { wv.loadUrl(targetUrl) }.onFailure { err ->
                completeSilentNav(errorMsg = err.message ?: "Failed to load $requiredPathFragment", forMode = normMode)
            }
        }
        val finished = navLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        val (landedRaw, navErr, hadLogin) = synchronized(silentNavLock) {
            if (silentNavLatch === navLatch) {
                silentNavLatch = null
                silentNavExpectedFragment = ""
                silentNavMode = ""
            }
            Triple(silentNavResultUrl, silentNavError, silentNavHasLogin)
        }
        if (!finished) {
            return PageEnsureResult(PageEnsureStatus.ERROR, "Timed out opening $requiredPathFragment")
        }
        if (navErr.isNotEmpty()) {
            return PageEnsureResult(PageEnsureStatus.ERROR, navErr)
        }
        val landed = landedRaw.lowercase(Locale.US)
        return when {
            hadLogin || CgmPortalClient.isLoginRedirectUrl(landed) -> PageEnsureResult(
                PageEnsureStatus.SESSION_EXPIRED,
                "Redirected to login ($landed)"
            )
            landed.substringBefore('?').substringBefore('#').contains(requiredPathFragment.lowercase(Locale.US)) ->
                PageEnsureResult(PageEnsureStatus.READY)
            else -> PageEnsureResult(PageEnsureStatus.ERROR, "Unexpected page loaded: $landed")
        }
    }

    private data class WebFetchRes(
        val available: Boolean,
        val ajax: Boolean = true,
        val status: Int = 0,
        val finalUrl: String = "",
        val redirected: Boolean = false,
        val referer: String = "",
        val body: String = "",
        val error: String = ""
    ) {
        val sessionExpired: Boolean
            get() = (redirected && CgmPortalClient.isLoginRedirectUrl(finalUrl)) ||
                CgmPortalClient.classifySessionExpired(status, if (redirected) finalUrl else "", body, ajax = ajax)
    }

    private fun webViewSameOriginFetch(
        mode: String,
        path: String,
        method: String,
        body: String?,
        ajax: Boolean,
        timeoutMs: Long = 26_000L
    ): WebFetchRes {
        val normMode = normalizePortalMode(mode)
        val ready = CountDownLatch(1)
        var targetWv: WebView? = null
        var onPortalOrigin = false
        handler.post {
            val wv = getWebViewForMode(normMode)
            val url = runCatching { wv?.url }.getOrNull().orEmpty()
            if (isUiAlive() && wv != null && CgmPortalClient.isAllowedPortalUrl(url)) {
                targetWv = wv
                onPortalOrigin = true
            }
            ready.countDown()
        }
        ready.await(2, TimeUnit.SECONDS)
        val wv = targetWv ?: return WebFetchRes(available = false, ajax = ajax)
        if (!onPortalOrigin) return WebFetchRes(available = false, ajax = ajax)

        val reqId = "f_${UUID.randomUUID()}"
        val waiter = FetchWaiter(wv)
        pendingFetches[reqId] = waiter

        val startJs = PortalScripts.startSameOriginFetchJs(reqId, path, method, body, ajax)
        val started = CountDownLatch(1)
        var evalOk = false
        handler.post {
            if (isUiAlive() && getWebViewForMode(normMode) === wv) {
                runCatching {
                    wv.evaluateJavascript(startJs, null)
                    evalOk = true
                }
            }
            started.countDown()
        }
        started.await(2, TimeUnit.SECONDS)
        if (!evalOk) {
            pendingFetches.remove(reqId)
            return WebFetchRes(available = false, ajax = ajax)
        }

        // Instant 0ms wakeup via @JavascriptInterface CgmFetchBridge (no 60ms polling loop).
        val signaled = runCatching { waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        pendingFetches.remove(reqId)
        val payload = waiter.payload
        val abortErr = waiter.abortedError
        if (abortErr != null) {
            return WebFetchRes(available = true, ajax = ajax, status = 0, error = abortErr)
        }
        if (signaled && !payload.isNullOrBlank()) {
            val json = parseJsJsonResult(payload)
            if (json.optBoolean("done", false)) {
                runCatching { cookieManagerForMode(normMode)?.flush() }
                return WebFetchRes(
                    available = true,
                    ajax = ajax,
                    status = json.optInt("status", 0),
                    finalUrl = json.optString("url", ""),
                    redirected = json.optBoolean("redirected", false),
                    referer = json.optString("referer", ""),
                    body = json.optString("body", ""),
                    error = json.optString("error", "")
                )
            }
        }
        return WebFetchRes(available = true, ajax = ajax, status = 0, error = "WebView portal request timed out.")
    }

    private fun formatWebFetchError(prefix: String, res: WebFetchRes): String {
        val snippet = CgmPortalClient.summarizeHttpErrorBody(res.body)
        val refPart = if (res.referer.isNotBlank()) " [from ${shortUrl(res.referer)}]" else ""
        return if (snippet.isNotEmpty()) {
            "$prefix (HTTP ${res.status}$refPart): $snippet"
        } else {
            "$prefix (HTTP ${res.status}$refPart)"
        }
    }

    private fun fetchUnassignedDevicesUnified(
        mode: String,
        ensureVehiclePage: Boolean = false
    ): com.ddr.cgmautomation.network.UnassignedDevicesResult {
        val normMode = normalizePortalMode(mode)
        if (ensureVehiclePage) {
            val nav = ensureWebViewAtPortalPage(
                normMode,
                PortalScripts.VEHICLE_MASTER_URL,
                "/vehiclemaster/viewvehiclemasterlist"
            )
            if (nav.status == PageEnsureStatus.SESSION_EXPIRED) {
                return com.ddr.cgmautomation.network.UnassignedDevicesResult(
                    ok = false,
                    sessionExpired = true,
                    error = nav.message
                )
            }
            if (nav.status == PageEnsureStatus.ERROR) {
                return com.ddr.cgmautomation.network.UnassignedDevicesResult(
                    ok = false,
                    error = nav.message
                )
            }
        }
        val wvRes = webViewSameOriginFetch(normMode, "/VehicleMaster/GetDeviceIdList", "GET", null, ajax = true)
        if (wvRes.available && wvRes.status > 0) {
            if (!wvRes.sessionExpired) {
                return CgmPortalClient.parseUnassignedDevicesJson(wvRes.status, wvRes.body)
            }
            if (!ensureVehiclePage) {
                val nav = ensureWebViewAtPortalPage(
                    normMode,
                    PortalScripts.VEHICLE_MASTER_URL,
                    "/vehiclemaster/viewvehiclemasterlist"
                )
                if (nav.status == PageEnsureStatus.SESSION_EXPIRED) {
                    return com.ddr.cgmautomation.network.UnassignedDevicesResult(
                        ok = false,
                        sessionExpired = true,
                        error = nav.message
                    )
                }
                if (nav.status == PageEnsureStatus.READY) {
                    val retry = webViewSameOriginFetch(normMode, "/VehicleMaster/GetDeviceIdList", "GET", null, ajax = true)
                    if (retry.available && retry.status > 0 && !retry.sessionExpired) {
                        return CgmPortalClient.parseUnassignedDevicesJson(retry.status, retry.body)
                    }
                }
            }
            val fallback = CgmPortalClient.fetchUnassignedDevices(
                userAgent = webUserAgent,
                retryWithWarmup = false,
                mode = normMode,
                cookieManager = cookieManagerForMode(normMode),
                useGlobalCookieManager = useGlobalCookieManagerForMode(normMode)
            )
            if (fallback.ok) return fallback
            return com.ddr.cgmautomation.network.UnassignedDevicesResult(
                ok = false,
                sessionExpired = fallback.sessionExpired || wvRes.status != 403,
                error = formatWebFetchError("Device list rejected", wvRes) + " | HTTP fallback: ${fallback.error}"
            )
        }
        if (isActivityClosing || wvRes.error == "Activity closing.") {
            return com.ddr.cgmautomation.network.UnassignedDevicesResult(
                ok = false,
                error = "Activity closing."
            )
        }
        return CgmPortalClient.fetchUnassignedDevices(
            userAgent = webUserAgent,
            mode = normMode,
            cookieManager = cookieManagerForMode(normMode),
            useGlobalCookieManager = useGlobalCookieManagerForMode(normMode)
        )
    }

    private fun readDepotMapFromDomBlocking(mode: String): Map<String, Pair<String, String>> {
        val normMode = normalizePortalMode(mode)
        val latch = CountDownLatch(1)
        var arrJson = ""
        handler.post {
            val wv = getWebViewForMode(normMode)
            val url = runCatching { wv?.url }.getOrNull().orEmpty().lowercase(Locale.US)
            if (!isUiAlive() || wv == null || !url.contains("/vehiclemaster/")) {
                latch.countDown()
                return@post
            }
            runCatching {
                wv.evaluateJavascript(PortalScripts.extractDepotPairsFromDomJs()) { raw ->
                    arrJson = runCatching {
                        if (!raw.isNullOrBlank() && raw != "null" && raw.startsWith("\"") && raw.endsWith("\"")) {
                            JSONObject("{\"v\":$raw}").optString("v", "")
                        } else {
                            raw.orEmpty()
                        }
                    }.getOrDefault("")
                    latch.countDown()
                }
            }.onFailure {
                latch.countDown()
            }
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        return if (arrJson.startsWith("[")) {
            CgmPortalClient.cacheDepotJsonArray(arrJson, normMode)
        } else {
            emptyMap()
        }
    }

    private fun ensureDepotMapUnified(
        mode: String,
        sessionAlreadyVerified: Boolean = false,
        forceRefresh: Boolean = false
    ): com.ddr.cgmautomation.network.DepotMapResult {
        val normMode = normalizePortalMode(mode)
        if (!forceRefresh) {
            CgmPortalClient.getCachedDepotMapOrNull(normMode)?.let {
                return com.ddr.cgmautomation.network.DepotMapResult(ok = true, depotMap = it, fromFallback = false)
            }
            val fastDomMap = readDepotMapFromDomBlocking(normMode)
            if (fastDomMap.isNotEmpty()) {
                return com.ddr.cgmautomation.network.DepotMapResult(ok = true, depotMap = fastDomMap, fromFallback = false)
            }
        }
        val wvRes = webViewSameOriginFetch(normMode, "/VehicleMaster/ViewVehicleMasterList", "GET", null, ajax = false)
        if (wvRes.available && wvRes.status > 0) {
            if (wvRes.sessionExpired) {
                return com.ddr.cgmautomation.network.DepotMapResult(
                    ok = false,
                    sessionExpired = true,
                    error = "WebView HTTP ${wvRes.status} -> ${wvRes.finalUrl.ifBlank { "login" }}"
                )
            }
            if (wvRes.status in 200..299) {
                val parsed = CgmPortalClient.parseDepotMapFromResponse(wvRes.body, normMode)
                if (!parsed.fromFallback) return parsed
                val domMap = readDepotMapFromDomBlocking(normMode)
                if (domMap.isNotEmpty()) {
                    return com.ddr.cgmautomation.network.DepotMapResult(ok = true, depotMap = domMap, fromFallback = false)
                }
                return parsed
            }
        }
        if (isActivityClosing || wvRes.error == "Activity closing.") {
            return com.ddr.cgmautomation.network.DepotMapResult(ok = false, error = "Activity closing.")
        }
        val domMap = readDepotMapFromDomBlocking(normMode)
        if (domMap.isNotEmpty()) {
            return com.ddr.cgmautomation.network.DepotMapResult(ok = true, depotMap = domMap, fromFallback = false)
        }
        val httpRes = CgmPortalClient.ensureDepotMap(
            userAgent = webUserAgent,
            mode = normMode,
            cookieManager = cookieManagerForMode(normMode),
            useGlobalCookieManager = useGlobalCookieManagerForMode(normMode),
            forceRefresh = forceRefresh
        )
        if (httpRes.ok || httpRes.sessionExpired) return httpRes
        // Only fall back on non-auth transient errors when GetDeviceIdList just proved the session is live.
        if (sessionAlreadyVerified) {
            return com.ddr.cgmautomation.network.DepotMapResult(
                ok = true,
                depotMap = CgmPortalClient.defaultKnownDepots(),
                fromFallback = true
            )
        }
        return httpRes
    }

    private fun submitDeviceUnified(mode: String, device: DeviceEntry): PortalSubmitResult {
        val normMode = normalizePortalMode(mode)
        val nav = ensureWebViewAtPortalPage(
            normMode,
            PortalScripts.DEVICE_MASTER_URL,
            "/devicemaster/viewdevicelist"
        )
        if (nav.status == PageEnsureStatus.SESSION_EXPIRED) {
            return PortalSubmitResult(
                PortalSubmitResult.Status.SESSION_EXPIRED,
                message = nav.message
            )
        }
        if (nav.status == PageEnsureStatus.ERROR) {
            return PortalSubmitResult(
                PortalSubmitResult.Status.ERROR,
                message = nav.message
            )
        }
        val payload = CgmPortalClient.buildDeviceFormEncoded(device)
        val wvRes = webViewSameOriginFetch(normMode, "/DeviceMaster/AddData", "POST", payload, ajax = true)
        if (wvRes.available) {
            if (wvRes.status == 0) {
                // Do not auto-retry POST after timeout/error to avoid duplicate creation.
                return PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = wvRes.error.ifBlank { "Network error adding device (please verify list before retrying)." }
                )
            }
            if (wvRes.sessionExpired) {
                return PortalSubmitResult(
                    PortalSubmitResult.Status.SESSION_EXPIRED,
                    message = "WebView HTTP ${wvRes.status} -> ${wvRes.finalUrl.ifBlank { "login" }}"
                )
            }
            if (wvRes.status !in 200..299) {
                return PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = formatWebFetchError("Device submit blocked", wvRes)
                )
            }
            return CgmPortalClient.parseDeviceResponse(wvRes.body)
        }
        return CgmPortalClient.submitDevice(
            device = device,
            userAgent = webUserAgent,
            mode = normMode,
            cookieManager = cookieManagerForMode(normMode),
            useGlobalCookieManager = useGlobalCookieManagerForMode(normMode)
        )
    }

    private fun submitVehicleUnified(
        mode: String,
        vehicle: VehicleEntry,
        deviceSrNoVal: String,
        depotId: String
    ): PortalSubmitResult {
        val normMode = normalizePortalMode(mode)
        val nav = ensureWebViewAtPortalPage(
            normMode,
            PortalScripts.VEHICLE_MASTER_URL,
            "/vehiclemaster/viewvehiclemasterlist"
        )
        if (nav.status == PageEnsureStatus.SESSION_EXPIRED) {
            return PortalSubmitResult(
                PortalSubmitResult.Status.SESSION_EXPIRED,
                message = nav.message
            )
        }
        if (nav.status == PageEnsureStatus.ERROR) {
            return PortalSubmitResult(
                PortalSubmitResult.Status.ERROR,
                message = nav.message
            )
        }
        val payload = CgmPortalClient.buildVehicleFormEncoded(vehicle, deviceSrNoVal, depotId)
        val wvRes = webViewSameOriginFetch(normMode, "/VehicleMaster/AddData", "POST", payload, ajax = true)
        if (wvRes.available) {
            if (wvRes.status == 0) {
                return PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = wvRes.error.ifBlank { "Network error adding vehicle (please verify list before retrying)." }
                )
            }
            if (wvRes.sessionExpired) {
                return PortalSubmitResult(
                    PortalSubmitResult.Status.SESSION_EXPIRED,
                    message = "WebView HTTP ${wvRes.status} -> ${wvRes.finalUrl.ifBlank { "login" }}"
                )
            }
            if (wvRes.status !in 200..299) {
                return PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = formatWebFetchError("Vehicle submit blocked", wvRes)
                )
            }
            return CgmPortalClient.parseVehicleResponse(wvRes.body)
        }
        return CgmPortalClient.submitVehicle(
            vehicle = vehicle,
            deviceSrNoVal = deviceSrNoVal,
            depotId = depotId,
            userAgent = webUserAgent,
            mode = normMode,
            cookieManager = cookieManagerForMode(normMode),
            useGlobalCookieManager = useGlobalCookieManagerForMode(normMode)
        )
    }

    private fun startKeepAliveScheduler() {
        // Keeps BOTH logged-in portal sessions alive and periodically checks the remote kill-switch.
        keepAliveScheduler.scheduleWithFixedDelay(
            {
                runCatching {
                    if (isActivityClosing) return@runCatching
                    val now = System.currentTimeMillis()
                    if (now - lastKillSwitchCheckMs >= KILL_SWITCH_PERIODIC_INTERVAL_MS) {
                        checkKillSwitchAsync(force = false, userInitiated = false)
                    }
                    if (killSwitchActive || prefs.killSwitchLocked) return@runCatching
                    val anyLoggedIn = bullSession.isLoggedIn || traxSession.isLoggedIn
                    if (!anyLoggedIn || networkRequestInFlight || keepAliveInFlight.get()) {
                        return@runCatching
                    }
                    triggerKeepAlivePing(quiet = true)
                }
            },
            KEEP_ALIVE_INTERVAL_MS,
            KEEP_ALIVE_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    override fun onResume() {
        super.onResume()
        isActivityVisible = true
        checkKillSwitchAsync(force = false, userInitiated = false)
        if (killSwitchActive || prefs.killSwitchLocked) return
        allLiveWebViews().forEach { wv ->
            runCatching {
                wv.onResume()
                wv.resumeTimers()
            }
        }
        val now = System.currentTimeMillis()
        val needsKeepAlive = (bullSession.isLoggedIn && (now - bullSession.lastKeepAliveOkMs) > KEEP_ALIVE_RESUME_THRESHOLD_MS) ||
            (traxSession.isLoggedIn && (now - traxSession.lastKeepAliveOkMs) > KEEP_ALIVE_RESUME_THRESHOLD_MS)
        if (needsKeepAlive && !networkRequestInFlight && !keepAliveInFlight.get()) {
            triggerKeepAlivePing(quiet = true)
        }
    }

    override fun onPause() {
        isActivityVisible = false
        runCatching {
            allLiveWebViews().forEach { wv -> runCatching { wv.onPause() } }
            flushAllCookieManagers()
        }
        super.onPause()
    }

    private fun createNewWebView(): WebView = WebView(this).apply {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private fun ensureWebViewForMode(mode: String, loadInitialUrl: Boolean = true): WebView? {
        val normMode = normalizePortalMode(mode)
        if (!multiProfileSupported) {
            sharedFallbackWebView?.let { return it }
            val wv = createNewWebView()
            sharedFallbackWebView = wv
            bullSession.cookieManager = runCatching { CookieManager.getInstance() }.getOrNull()
            traxSession.cookieManager = bullSession.cookieManager
            binding.webViewContainer.addView(wv)
            val initUrl = if (loadInitialUrl) PortalScripts.DASHBOARD_URL else ""
            attachWebView(wv, normMode, initUrl)
            return wv
        }

        val session = sessionFor(normMode)
        session.webView?.let { return it }

        val wv = createNewWebView()
        val profileOk = runCatching {
            ProfileStore.getInstance().getOrCreateProfile(session.profileName)
            WebViewCompat.setProfile(wv, session.profileName)
            val profile = WebViewCompat.getProfile(wv)
            session.cookieManager = profile.cookieManager
            true
        }.getOrElse {
            false
        }
        if (!profileOk) {
            // OEM WebView advertised MULTI_PROFILE but failed at runtime — clean up any created profile WebView and degrade gracefully.
            multiProfileSupported = false
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
            listOf(bullSession, traxSession).forEach { s ->
                s.webView?.let { existing ->
                    runCatching {
                        existing.stopLoading()
                        existing.removeJavascriptInterface("__cgmBridge")
                        existing.webChromeClient = null
                        (existing.parent as? ViewGroup)?.removeView(existing)
                        existing.destroy()
                    }
                }
                s.webView = null
                s.cookieManager = null
            }
            return ensureWebViewForMode(normMode, loadInitialUrl)
        }

        session.webView = wv
        wv.visibility = if (normMode == displayedPortalMode) View.VISIBLE else View.INVISIBLE
        binding.webViewContainer.addView(wv)
        val initUrl = if (loadInitialUrl) PortalScripts.DASHBOARD_URL else ""
        attachWebView(wv, normMode, initUrl)
        return wv
    }

    private fun showWebViewForMode(mode: String) {
        val normMode = normalizePortalMode(mode)
        displayedPortalMode = normMode
        val session = sessionFor(normMode)
        if (multiProfileSupported) {
            bullSession.webView?.visibility = if (normMode == AppPrefs.MODE_GPSBULL) View.VISIBLE else View.INVISIBLE
            traxSession.webView?.visibility = if (normMode == AppPrefs.MODE_TRAXSMART) View.VISIBLE else View.INVISIBLE
            session.webView?.let { wv ->
                wv.bringToFront()
                if (binding.tabBrowser.visibility == View.VISIBLE) {
                    wv.requestFocus()
                }
            }
        } else {
            sharedFallbackWebView?.let { wv ->
                wv.visibility = View.VISIBLE
                wv.bringToFront()
                if (binding.tabBrowser.visibility == View.VISIBLE) {
                    wv.requestFocus()
                }
            }
        }
        binding.browserProgressBar.visibility = if (session.isLoading) View.VISIBLE else View.GONE
        binding.browserProgressBar.progress = session.progress
        updateBrowserStatus(session.lastStatusText)
    }

    private fun captureFallbackCookies(mode: String) {
        if (fallbackCookieSwapInFlight) return
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val urls = listOf(
            PortalScripts.BASE_URL,
            PortalScripts.DASHBOARD_URL,
            PortalScripts.DEVICE_MASTER_URL,
            PortalScripts.VEHICLE_MASTER_URL
        )
        val raw = urls.map { u -> runCatching { cm.getCookie(u).orEmpty() }.getOrDefault("") }
            .filter { it.isNotBlank() }
        if (raw.isEmpty()) return
        CgmPortalClient.saveCookieSnapshot(mode, raw, allowEmpty = false)
    }

    private fun restoreFallbackCookiesAndLoad(targetMode: String, targetUrl: String, clearFirstOnly: Boolean = false) {
        val wv = sharedFallbackWebView ?: return
        val seq = fallbackRestoreSeq.incrementAndGet()
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: run {
            fallbackCookieSwapInFlight = false
            wv.loadUrl(targetUrl)
            return
        }
        val pairs = if (clearFirstOnly) emptyList() else CgmPortalClient.getCookieSnapshotPairs(targetMode)
        fallbackCookieSwapInFlight = true
        val finishSwap = { shouldLoad: Boolean ->
            if (fallbackRestoreSeq.get() == seq) {
                fallbackCookieSwapInFlight = false
                if (shouldLoad && prefs.deviceMode == targetMode && sharedFallbackWebView === wv) {
                    wv.loadUrl(targetUrl)
                }
            }
        }
        runCatching {
            synchronized(CgmPortalClient.getCookieMutationLock(targetMode)) {
                cm.removeAllCookies {
                    if (fallbackRestoreSeq.get() != seq) return@removeAllCookies
                    if (pairs.isEmpty()) {
                        runCatching { cm.flush() }
                        runUi { finishSwap(true) }
                        return@removeAllCookies
                    }
                    val latch = CountDownLatch(pairs.size)
                    runIo {
                        for (pair in pairs) {
                            if (fallbackRestoreSeq.get() != seq) return@runIo
                            val header = CgmPortalClient.formatCookieForRestore(pair)
                            val queued = runCatching {
                                synchronized(CgmPortalClient.getCookieMutationLock(targetMode)) {
                                    cm.setCookie(PortalScripts.BASE_URL, header) { latch.countDown() }
                                }
                                true
                            }.getOrDefault(false)
                            if (!queued) latch.countDown()
                        }
                        runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
                        runCatching { cm.flush() }
                        runUi { finishSwap(true) }
                    }
                }
            }
        }.onFailure {
            runUi { finishSwap(true) }
        }
    }

    private fun switchPortalSessionTo(
        newMode: String,
        loadSessionUrl: Boolean = true,
        fallbackTargetUrl: String? = null
    ) {
        val normNew = normalizePortalMode(newMode)
        val oldMode = prefs.deviceMode
        if (normNew == oldMode) {
            ensureWebViewForMode(normNew, loadInitialUrl = loadSessionUrl)
            showWebViewForMode(normNew)
            updateSessionBadge()
            return
        }
        if (networkRequestInFlight || activeBatchRunning || fallbackCookieSwapInFlight) {
            Toast.makeText(this, "Wait for current portal task to finish before switching ID.", Toast.LENGTH_SHORT).show()
            val prevBtn = if (oldMode == AppPrefs.MODE_TRAXSMART) R.id.btnModeTraxSmart else R.id.btnModeGpsBull
            if (binding.toggleDeviceMode.checkedButtonId != prevBtn) {
                binding.toggleDeviceMode.check(prevBtn)
            }
            return
        }
        if (pendingResumeKind != PendingResumeKind.NONE) {
            clearPendingBatch()
        }

        prefs.deviceMode = normNew
        displayedPortalMode = normNew
        applyDeviceModeUi(normNew, resetPreview = true)

        if (multiProfileSupported) {
            val wv = ensureWebViewForMode(normNew, loadInitialUrl = loadSessionUrl)
            showWebViewForMode(normNew)
            val dates = GpsBullParser.computeInstallAndWarrantyDates()
            wv?.evaluateJavascript(
                PortalScripts.installManualAutoDefaultsHookJs(dates, isTraxSmart = normNew == AppPrefs.MODE_TRAXSMART),
                null
            )
            updateSessionBadge()
        } else {
            // Fallback for older System WebViews: snapshot outgoing cookies & restore incoming account cookies.
            captureFallbackCookies(oldMode)
            if (!loadSessionUrl) {
                fallbackRestoreSeq.incrementAndGet()
                fallbackCookieSwapInFlight = false
                showWebViewForMode(normNew)
                updateSessionBadge()
                return
            }
            val targetPairs = CgmPortalClient.getCookieSnapshotPairs(normNew)
            val hasAuth = CgmPortalClient.hasSessionLikeCookie(targetPairs)
            val targetUrl = fallbackTargetUrl ?: if (hasAuth) PortalScripts.DASHBOARD_URL else PortalScripts.BASE_URL
            sessionFor(normNew).lastStatusText = if (hasAuth) {
                "Restoring saved ${modeLabel(normNew)} session..."
            } else {
                "No saved ${modeLabel(normNew)} session — enter login & CAPTCHA."
            }
            showWebViewForMode(normNew)
            restoreFallbackCookiesAndLoad(normNew, targetUrl)
            updateSessionBadge()
        }
    }

    private fun clearCookiesForModeOnly(mode: String, onDone: () -> Unit) {
        val normMode = normalizePortalMode(mode)
        if (!multiProfileSupported) {
            fallbackRestoreSeq.incrementAndGet()
            fallbackCookieSwapInFlight = false
        }
        CgmPortalClient.clearSessionCaches(normMode)
        sessionFor(normMode).sessionEpoch.incrementAndGet()
        sessionFor(normMode).isLoggedIn = false
        sessionFor(normMode).detectedIdentity = null
        sessionFor(normMode).lastKeepAliveOkMs = 0L
        updateSessionBadge()

        val cm = if (multiProfileSupported) {
            sessionFor(normMode).cookieManager
        } else if (normMode == prefs.deviceMode) {
            runCatching { CookieManager.getInstance() }.getOrNull()
        } else {
            null
        }
        if (cm != null) {
            runCatching {
                synchronized(CgmPortalClient.getCookieMutationLock(normMode)) {
                    cm.removeAllCookies {
                        runCatching { cm.flush() }
                        runUi(onDone)
                    }
                }
            }.onFailure {
                onDone()
            }
        } else {
            onDone()
        }
    }

    private val fetchBridge = CgmFetchBridge()

    @SuppressLint("SetJavaScriptEnabled")
    private fun attachWebView(wv: WebView, boundMode: String, targetUrl: String = PortalScripts.DASHBOARD_URL) {
        val normBound = normalizePortalMode(boundMode)
        val boundSession = sessionFor(normBound)
        fun effectiveMode(): String = if (multiProfileSupported) normBound else prefs.deviceMode
        fun effectiveSession(): PortalUiSession = sessionFor(effectiveMode())
        fun isDisplayed(): Boolean = !multiProfileSupported || normBound == displayedPortalMode

        runCatching { wv.addJavascriptInterface(fetchBridge, "__cgmBridge") }
        val cm = if (multiProfileSupported) boundSession.cookieManager else runCatching { CookieManager.getInstance() }.getOrNull()
        cm?.let {
            runCatching {
                it.setAcceptCookie(true)
                it.setAcceptThirdPartyCookies(wv, true)
            }
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            loadsImagesAutomatically = true
            allowContentAccess = false
            allowFileAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            useWideViewPort = true
            loadWithOverviewMode = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = MOBILE_CHROME_UA
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webUserAgent = wv.settings.userAgentString ?: MOBILE_CHROME_UA
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(wv.settings, false)
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
                val host = uri.host?.lowercase(Locale.US).orEmpty()
                if (scheme == "https" && (host == "vtmscgm.gujarat.gov.in" || host.endsWith(".gujarat.gov.in"))) {
                    return false
                }
                if (scheme == "https" && host.isNotEmpty()) {
                    openExternalUrl(uri.toString())
                    return true
                }
                // Block insecure http://, file://, content://, javascript:, and intent:// navigations.
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!isUiAlive()) return
                val curMode = effectiveMode()
                val curSess = effectiveSession()
                abortPendingFetches("Page navigated during request.", onlyForWebView = view)
                curSess.lastMainFrameError = ""
                curSess.isLoading = true
                curSess.progress = 15
                curSess.lastStatusText = "Loading ${modeLabel(curMode)}: ${shortUrl(url)}..."
                if (isDisplayed()) {
                    binding.browserProgressBar.visibility = View.VISIBLE
                    binding.browserProgressBar.progress = 15
                    updateBrowserStatus(curSess.lastStatusText)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!isUiAlive()) return
                val curMode = effectiveMode()
                val curSess = effectiveSession()
                curSess.isLoading = false
                curSess.progress = 100
                if (isDisplayed()) {
                    binding.browserProgressBar.visibility = View.GONE
                }
                if (curSess.lastMainFrameError.isNotEmpty()) {
                    if (pendingQuickLoginMode == curMode) pendingQuickLoginMode = null
                    completeSilentNav(errorMsg = curSess.lastMainFrameError, forMode = curMode)
                    return
                }
                val lowerUrl = url?.lowercase(Locale.US).orEmpty()
                if (!lowerUrl.startsWith("http")) {
                    completeSilentNav(errorMsg = "Unexpected browser URL: $lowerUrl", forMode = curMode)
                    return
                }
                runCatching { cookieManagerForMode(curMode)?.flush() }

                if (lowerUrl.contains("/devicemaster/") || lowerUrl.contains("/vehiclemaster/")) {
                    val dates = GpsBullParser.computeInstallAndWarrantyDates()
                    view?.evaluateJavascript(
                        PortalScripts.installManualAutoDefaultsHookJs(dates, isTraxSmart = curMode == AppPrefs.MODE_TRAXSMART),
                        null
                    )
                }

                view?.evaluateJavascript(PortalScripts.checkLoginStateJs()) { raw ->
                    if (!isUiAlive()) return@evaluateJavascript
                    val json = parseJsJsonResult(raw)
                    val loggedIn = json.optBoolean("loggedIn", false)
                    val hasLogin = json.optBoolean("hasLogin", false)
                    val bannerUser = json.optString("accountUser", "").trim()
                    val wasLoggedIn = curSess.isLoggedIn
                    if (hasLogin) {
                        CgmPortalClient.clearSessionCaches(curMode)
                        curSess.sessionEpoch.incrementAndGet()
                        curSess.detectedIdentity = null
                    }
                    curSess.isLoggedIn = loggedIn
                    if (loggedIn && bannerUser.isNotBlank()) {
                        val existingId = curSess.detectedIdentity
                        val userChanged = existingId != null && (
                            (existingId.bannerUser.isNotBlank() && !existingId.bannerUser.equals(bannerUser, ignoreCase = true)) ||
                                (existingId.bannerUser.isBlank() && existingId.agencyName.isNotBlank() && !existingId.agencyName.equals(bannerUser, ignoreCase = true))
                            )
                        if (userChanged) {
                            CgmPortalClient.clearSessionCaches(curMode)
                        }
                        val modelsForClassify = if (userChanged) emptyMap() else existingId?.availableModels.orEmpty()
                        val agencyForClassify = if (userChanged) "" else existingId?.agencyName.orEmpty()
                        curSess.detectedIdentity = CgmPortalClient.classifyAccountIdentity(
                            models = modelsForClassify,
                            bannerUser = bannerUser,
                            agencyName = agencyForClassify,
                            expectedBullUser = expectedPortalUser(AppPrefs.MODE_GPSBULL),
                            expectedTraxUser = expectedPortalUser(AppPrefs.MODE_TRAXSMART)
                        )
                    }
                    if (loggedIn && !multiProfileSupported) {
                        captureFallbackCookies(curMode)
                    }
                    updateSessionBadge()

                    val navMatchesMode = synchronized(silentNavLock) {
                        silentNavLatch != null && (silentNavMode.isEmpty() || silentNavMode == curMode)
                    }
                    val shouldResumeAfterLogin = loggedIn && pendingResumeKind != PendingResumeKind.NONE && pendingResumeMode == curMode
                    val willExtractDepotFromDom = loggedIn && lowerUrl.contains("/vehiclemaster/")
                    val willExtractModelsFromDom = loggedIn && lowerUrl.contains("/devicemaster/")
                    val shouldRunAutoDepotWarm = loggedIn && !wasLoggedIn && !navMatchesMode && !shouldResumeAfterLogin &&
                        !networkRequestInFlight && !activeBatchRunning
                    val shouldRunAutoProfileProbe = loggedIn && !navMatchesMode && !shouldResumeAfterLogin &&
                        !networkRequestInFlight && !activeBatchRunning &&
                        curSess.detectedIdentity?.availableModels.isNullOrEmpty()

                    if (willExtractDepotFromDom) {
                        view.evaluateJavascript(PortalScripts.extractDepotPairsFromDomJs()) { depotRaw ->
                            var cachedFromDom = false
                            if (isUiAlive() && !depotRaw.isNullOrBlank() && depotRaw != "null") {
                                val arrJson = runCatching {
                                    if (depotRaw.startsWith("\"") && depotRaw.endsWith("\"")) {
                                        JSONObject("{\"v\":$depotRaw}").optString("v", "")
                                    } else {
                                        depotRaw
                                    }
                                }.getOrDefault("")
                                if (arrJson.startsWith("[")) {
                                    cachedFromDom = CgmPortalClient.cacheDepotJsonArray(arrJson, curMode).isNotEmpty()
                                }
                            }
                            if (!cachedFromDom && shouldRunAutoDepotWarm && isUiAlive() && !networkRequestInFlight && !activeBatchRunning) {
                                runIo { ensureDepotMapUnified(mode = curMode, sessionAlreadyVerified = true) }
                            }
                        }
                    } else if (shouldRunAutoDepotWarm) {
                        runIo { ensureDepotMapUnified(mode = curMode, sessionAlreadyVerified = true) }
                    }
                    if (willExtractModelsFromDom) {
                        view.evaluateJavascript(PortalScripts.extractDeviceModelsFromDomJs()) { modelRaw ->
                            var populated = false
                            if (isUiAlive() && !modelRaw.isNullOrBlank() && modelRaw != "null") {
                                val arrJson = runCatching {
                                    if (modelRaw.startsWith("\"") && modelRaw.endsWith("\"")) {
                                        JSONObject("{\"v\":$modelRaw}").optString("v", "")
                                    } else {
                                        modelRaw
                                    }
                                }.getOrDefault("")
                                if (arrJson.startsWith("[")) {
                                    val models = CgmPortalClient.cacheAccountModelsFromJsonArray(arrJson, accountUser = bannerUser, mode = curMode)
                                    if (models.isNotEmpty()) {
                                        val prevId = curSess.detectedIdentity
                                        val id = CgmPortalClient.classifyAccountIdentity(
                                            models = models,
                                            bannerUser = bannerUser.ifBlank { prevId?.bannerUser.orEmpty() },
                                            agencyName = prevId?.agencyName.orEmpty(),
                                            expectedBullUser = expectedPortalUser(AppPrefs.MODE_GPSBULL),
                                            expectedTraxUser = expectedPortalUser(AppPrefs.MODE_TRAXSMART)
                                        )
                                        curSess.detectedIdentity = id
                                        CgmPortalClient.cacheAccountModels(models, id.bannerUser, curMode, id.agencyName, id)
                                        populated = true
                                        updateSessionBadge()
                                    }
                                }
                            }
                            if (!populated && shouldRunAutoProfileProbe && isUiAlive() && !networkRequestInFlight && !activeBatchRunning) {
                                probeSessionProfileAsync(curMode, showToast = false)
                            }
                        }
                    } else if (shouldRunAutoProfileProbe) {
                        probeSessionProfileAsync(curMode, showToast = false)
                    }
                    if (navMatchesMode) {
                        completeSilentNav(resultUrl = url.orEmpty(), hasLogin = hasLogin, forMode = curMode)
                        return@evaluateJavascript
                    }
                    if (loggedIn) {
                        if (pendingQuickLoginMode == curMode) pendingQuickLoginMode = null
                        curSess.lastKeepAliveOkMs = System.currentTimeMillis()
                        val idSuffix = curSess.detectedIdentity?.let { id ->
                            when (id.detectedProfile) {
                                DetectedPortalProfile.GPSBULL, DetectedPortalProfile.TRAXSMART -> " — ${id.displayName}"
                                DetectedPortalProfile.CONFLICT -> " — WRONG ID (${id.displayName})!"
                                DetectedPortalProfile.UNKNOWN -> ""
                            }
                        }.orEmpty()
                        curSess.lastStatusText = "${modeLabel(curMode)} logged in$idSuffix (${shortUrl(url)})."
                        if (isDisplayed()) {
                            updateBrowserStatus(curSess.lastStatusText)
                        }
                        if (shouldResumeAfterLogin) {
                            resumePendingWorkflowAfterLogin()
                        }
                    } else if (hasLogin) {
                        if (pendingQuickLoginMode == curMode) {
                            tryApplyPendingQuickLogin(view, curMode)
                        } else {
                            curSess.lastStatusText = "${modeLabel(curMode)}: enter credentials + CAPTCHA and tap Login."
                            if (isDisplayed()) {
                                updateBrowserStatus(curSess.lastStatusText)
                            }
                        }
                    } else {
                        if (pendingQuickLoginMode == curMode) pendingQuickLoginMode = null
                        curSess.lastStatusText = "${modeLabel(curMode)}: loaded ${shortUrl(url)}"
                        if (isDisplayed()) {
                            updateBrowserStatus(curSess.lastStatusText)
                        }
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (!isUiAlive()) return
                if (request?.isForMainFrame == true) {
                    val curMode = effectiveMode()
                    val curSess = effectiveSession()
                    curSess.isLoading = false
                    if (isDisplayed()) {
                        binding.browserProgressBar.visibility = View.GONE
                    }
                    val code = error?.errorCode ?: 0
                    val desc = error?.description?.toString().orEmpty().ifEmpty { "Network error" }
                    curSess.lastMainFrameError = "Browser error ($code): $desc"
                    curSess.lastStatusText = "${curSess.lastMainFrameError} — recovering..."
                    if (isDisplayed()) {
                        updateBrowserStatus(curSess.lastStatusText)
                    }

                    val isConnAbort = desc.contains("ABORTED", ignoreCase = true) ||
                        desc.contains("RESET", ignoreCase = true) ||
                        desc.contains("TIMED_OUT", ignoreCase = true) ||
                        desc.contains("UNREACHABLE", ignoreCase = true) ||
                        desc.contains("FAILED", ignoreCase = true) ||
                        code == ERROR_CONNECT || code == ERROR_TIMEOUT || code == ERROR_IO || code == ERROR_HOST_LOOKUP

                    if (isConnAbort && !ipv4RelayApplied && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                        enableIpv4ProxyAndReload(curMode, request.url?.toString() ?: PortalScripts.BASE_URL)
                    } else {
                        completeSilentNav(errorMsg = curSess.lastMainFrameError, forMode = curMode)
                        runIo {
                            val diag = CgmPortalClient.testPortalReachability(
                                userAgent = webUserAgent,
                                mode = curMode,
                                cookieManager = cookieManagerForMode(curMode),
                                useGlobalCookieManager = useGlobalCookieManagerForMode(curMode)
                            )
                            runUi {
                                curSess.lastStatusText = "${curSess.lastMainFrameError} | $diag"
                                if (isDisplayed()) {
                                    updateBrowserStatus(curSess.lastStatusText)
                                }
                            }
                        }
                    }
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (!isUiAlive()) return
                if (request?.isForMainFrame == true) {
                    val curMode = effectiveMode()
                    val curSess = effectiveSession()
                    val code = errorResponse?.statusCode ?: 0
                    if (code >= 400) {
                        curSess.lastMainFrameError = "Portal returned HTTP $code"
                        completeSilentNav(errorMsg = curSess.lastMainFrameError, forMode = curMode)
                    }
                    curSess.lastStatusText = "${modeLabel(curMode)}: HTTP $code — tap Login or Reload."
                    if (isDisplayed()) {
                        updateBrowserStatus(curSess.lastStatusText)
                    }
                }
            }

            override fun onReceivedClientCertRequest(view: WebView?, request: ClientCertRequest?) {
                request?.ignore()
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                if (!isUiAlive()) return
                val curMode = effectiveMode()
                val curSess = effectiveSession()
                curSess.lastMainFrameError = "SSL error (${error?.primaryError})"
                if (pendingQuickLoginMode == curMode) pendingQuickLoginMode = null
                completeSilentNav(errorMsg = curSess.lastMainFrameError, forMode = curMode)
                curSess.isLoading = false
                curSess.lastStatusText = "${curSess.lastMainFrameError}: certificate check failed."
                if (isDisplayed()) {
                    binding.browserProgressBar.visibility = View.GONE
                    updateBrowserStatus(curSess.lastStatusText)
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val crashed = view
                if (!isUiAlive()) return true
                runOnUiThread {
                    if (!isUiAlive()) return@runOnUiThread
                    val curMode = effectiveMode()
                    val curSess = effectiveSession()
                    val rawUrl = runCatching { crashed?.url }.getOrNull().orEmpty()
                    val resumeUrl = if (CgmPortalClient.isAllowedPortalUrl(rawUrl)) rawUrl else PortalScripts.DASHBOARD_URL
                    runCatching {
                        crashed?.stopLoading()
                        crashed?.removeJavascriptInterface("__cgmBridge")
                        crashed?.webChromeClient = null
                        (crashed?.parent as? ViewGroup)?.removeView(crashed)
                        crashed?.destroy()
                    }
                    if (multiProfileSupported) {
                        curSess.webView = null
                        curSess.cookieManager = null
                    } else {
                        sharedFallbackWebView = null
                    }
                    curSess.sessionEpoch.incrementAndGet()
                    curSess.isLoggedIn = false
                    curSess.detectedIdentity = null
                    curSess.lastKeepAliveOkMs = 0L
                    curSess.lastMainFrameError = ""
                    if (pendingQuickLoginMode == curMode) pendingQuickLoginMode = null
                    CgmPortalClient.clearSessionCaches(curMode)
                    updateSessionBadge()
                    abortPendingFetches("Browser renderer restarted.", onlyForWebView = crashed)
                    completeSilentNav(errorMsg = "Browser renderer restarted.", forMode = curMode)
                    prefs.appendLog("BROWSER", modeLabel(curMode), "RECOVERED", "Renderer restarted (didCrash=${detail?.didCrash()})")
                    curSess.lastStatusText = "${modeLabel(curMode)} renderer recovered — reloading..."
                    ensureWebViewForMode(curMode, loadInitialUrl = false)?.let { fresh ->
                        fresh.post {
                            if (isUiAlive()) fresh.loadUrl(resumeUrl)
                        }
                    }
                    if (isDisplayed()) {
                        showWebViewForMode(curMode)
                    }
                }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (!isUiAlive()) return
                val curSess = effectiveSession()
                curSess.progress = newProgress
                curSess.isLoading = newProgress in 1..99
                if (isDisplayed()) {
                    if (newProgress in 1..99) {
                        binding.browserProgressBar.visibility = View.VISIBLE
                        binding.browserProgressBar.progress = newProgress
                    } else if (newProgress >= 100) {
                        binding.browserProgressBar.visibility = View.GONE
                    }
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (!isUiAlive()) return false
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val m = consoleMessage.message().orEmpty()
                    val curSess = effectiveSession()
                    if (m.isNotBlank() && !curSess.isLoggedIn && isDisplayed()) {
                        updateBrowserStatus("Page script note: ${m.take(80)}")
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (!isUiAlive() || !isDisplayed()) {
                    runCatching { result?.cancel() }
                    return true
                }
                showManagedDialog(result) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("CGM Portal (${modeLabel(effectiveMode())})")
                        .setMessage(message.orEmpty().take(1000))
                        .setPositiveButton("OK") { _, _ ->
                            activeJsResult = null
                            runCatching { result?.confirm() }
                        }
                        .setOnCancelListener {
                            activeJsResult = null
                            runCatching { result?.cancel() }
                        }
                        .create()
                }
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (!isUiAlive() || !isDisplayed()) {
                    runCatching { result?.cancel() }
                    return true
                }
                showManagedDialog(result) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("CGM Portal (${modeLabel(effectiveMode())})")
                        .setMessage(message.orEmpty().take(1000))
                        .setPositiveButton("OK") { _, _ ->
                            activeJsResult = null
                            runCatching { result?.confirm() }
                        }
                        .setNegativeButton("Cancel") { _, _ ->
                            activeJsResult = null
                            runCatching { result?.cancel() }
                        }
                        .setOnCancelListener {
                            activeJsResult = null
                            runCatching { result?.cancel() }
                        }
                        .create()
                }
                return true
            }
        }

        if (targetUrl.isNotBlank()) {
            wv.post {
                if (!isUiAlive() || getWebViewForMode(effectiveMode()) !== wv) return@post
                if (wv.url.isNullOrBlank()) {
                    wv.loadUrl(targetUrl)
                }
            }
        }
    }

    private fun setupUi() {
        val currentVersion = getAppVersionName()
        binding.tvAppVersion.text = "App Updates (v$currentVersion)"
        binding.etGithubToken.setText(prefs.githubToken)
        binding.switchAutoSubmit.isChecked = prefs.autoSubmit
        loadPortalLoginsIntoUi()
        loadVentelSettingsIntoUi()
        applyDeviceModeUi(prefs.deviceMode, resetPreview = true)

        binding.toggleDeviceMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || !uiInitialized) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnModeTraxSmart) AppPrefs.MODE_TRAXSMART else AppPrefs.MODE_GPSBULL
            if (prefs.deviceMode != mode) {
                switchPortalSessionTo(mode)
            }
        }

        binding.btnTraxScanCamera.setOnClickListener {
            startTraxSmartCameraScan()
        }

        binding.btnTraxImportGallery.setOnClickListener {
            runCatching {
                pickGalleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }.onFailure { err ->
                showErrorDialog("Gallery Error", err.message ?: "Unable to open gallery picker.")
            }
        }

        binding.btnTraxFetchVentel.setOnClickListener {
            fetchVentelSimDetailsAsync(onReady = null)
        }

        binding.btnTraxClear.setOnClickListener {
            traxLookupSeq.incrementAndGet()
            traxLookupInFlight = false
            if (pendingResumeKind != PendingResumeKind.NONE) {
                clearPendingBatch()
            }
            binding.etTraxImei.setText("")
            binding.etTraxIccid.setText("")
            binding.etTraxImei.error = null
            binding.etTraxIccid.error = null
            lastVentelResult = null
            binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_muted))
            binding.tvTraxLookupStatus.text = "Model: TSINDIA140-4G | Type: GPS | Serial: (blank) | Optional vehicle fields: (blank)"
            updateActionButtonsEnabled()
            updateTraxSmartPreview()
        }

        binding.btnSavePortalLogins.setOnClickListener {
            savePortalLoginsFromUi()
        }

        binding.btnAutoLoginBull.setOnClickListener {
            startQuickPortalLogin(AppPrefs.MODE_GPSBULL)
        }

        binding.btnAutoLoginTrax.setOnClickListener {
            startQuickPortalLogin(AppPrefs.MODE_TRAXSMART)
        }

        binding.btnBrowserLoginBull.setOnClickListener {
            startQuickPortalLogin(AppPrefs.MODE_GPSBULL)
        }

        binding.btnBrowserLoginTrax.setOnClickListener {
            startQuickPortalLogin(AppPrefs.MODE_TRAXSMART)
        }

        binding.btnSaveVentelAccounts.setOnClickListener {
            saveVentelSettingsFromUi()
        }

        val portalDirtyWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refreshPortalLoginStatus()
        }
        binding.etPortalUserBull.addTextChangedListener(portalDirtyWatcher)
        binding.etPortalPassBull.addTextChangedListener(portalDirtyWatcher)
        binding.etPortalUserTrax.addTextChangedListener(portalDirtyWatcher)
        binding.etPortalPassTrax.addTextChangedListener(portalDirtyWatcher)

        binding.etGithubToken.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val entered = binding.etGithubToken.text?.toString().orEmpty().trim()
                if (entered != prefs.githubToken) {
                    prefs.githubToken = entered
                }
            }
        }

        val ventelDirtyWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refreshVentelAccountStatus()
        }
        binding.etVentelPhone1.addTextChangedListener(ventelDirtyWatcher)
        binding.etVentelPass1.addTextChangedListener(ventelDirtyWatcher)
        binding.etVentelPhone2.addTextChangedListener(ventelDirtyWatcher)
        binding.etVentelPass2.addTextChangedListener(ventelDirtyWatcher)

        val traxWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (traxLookupInFlight) {
                    traxLookupSeq.incrementAndGet()
                    traxLookupInFlight = false
                    updateActionButtonsEnabled()
                }
                val curIccid = binding.etTraxIccid.text?.toString().orEmpty().trim().uppercase(Locale.US)
                val curImei = binding.etTraxImei.text?.toString().orEmpty().trim()
                val prev = lastVentelResult
                if (prev != null) {
                    val iccidChanged = curIccid.isNotEmpty() && !curIccid.equals(prev.iccid, ignoreCase = true)
                    val imeiChangedWithoutIccid = curIccid.isEmpty() && curImei.isNotEmpty() && curImei != prev.imei
                    if (iccidChanged || imeiChangedWithoutIccid) {
                        lastVentelResult = null
                    }
                }
                if (isTraxSmartMode()) {
                    updateTraxSmartPreview()
                }
            }
        }
        binding.etTraxImei.addTextChangedListener(traxWatcher)
        binding.etTraxIccid.addTextChangedListener(traxWatcher)

        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_check_updates) {
                binding.bottomNav.selectedItemId = R.id.nav_settings
                checkForUpdatesFromUi()
                true
            } else {
                false
            }
        }

        binding.switchAutoSubmit.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoSubmit = isChecked
        }

        setupSwipeToDismissAlertBanner()

        binding.btnVerifyProfiles.setOnClickListener {
            val curMode = prefs.deviceMode
            val wv = getWebViewForMode(curMode)
            if (wv == null) {
                Toast.makeText(this, "Open Portal Browser first to verify ${modeLabel(curMode)}.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!sessionFor(curMode).isLoggedIn) {
                Toast.makeText(this, "${modeLabel(curMode)} is not logged in yet.", Toast.LENGTH_SHORT).show()
                binding.bottomNav.selectedItemId = R.id.nav_browser
                return@setOnClickListener
            }
            probeSessionProfileAsync(curMode, showToast = true)
        }

        binding.btnOpenLoginBrowser.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_browser
        }

        binding.btnPaste.setOnClickListener {
            val clipText = readClipboardText()
            if (clipText.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            } else {
                binding.etGpsBullInput.setText(clipText)
            }
        }

        binding.btnClear.setOnClickListener {
            if (pendingResumeKind != PendingResumeKind.NONE) {
                clearPendingBatch()
            }
            binding.etLookupImei.setText("")
            binding.etLookupImei.error = null
            binding.etGpsBullInput.setText("")
        }

        binding.btnVehiclePaste.setOnClickListener {
            val clipText = readClipboardText().take(64).trim()
            if (clipText.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            } else {
                binding.etVehicleRegMain.setText(clipText.uppercase(Locale.US))
                binding.etVehicleRegMain.setSelection(binding.etVehicleRegMain.text?.length ?: 0)
            }
        }

        binding.btnVehicleClear.setOnClickListener {
            binding.etVehicleRegMain.setText("")
            binding.etVehicleRegMain.error = null
        }

        binding.btnCopySims.setOnClickListener {
            copyParsedSimsToClipboard()
        }

        binding.btnFetchGpsBull.setOnClickListener {
            launchGpsBullBotLookup()
        }

        val refreshInputPreview = {
            if (isTraxSmartMode()) {
                updateTraxSmartPreview()
            } else {
                updateParsedPreview(binding.etGpsBullInput.text?.toString().orEmpty())
            }
            updateVehicleSectionPreview(binding.etVehicleRegMain.text?.toString().orEmpty())
        }
        binding.etGpsBullInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                refreshInputPreview()
            }
        })
        binding.etVehicleRegMain.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (traxLookupInFlight) {
                    traxLookupSeq.incrementAndGet()
                    traxLookupInFlight = false
                    updateActionButtonsEnabled()
                }
                refreshInputPreview()
            }
        })

        binding.btnStartWorkflow.setOnClickListener {
            startDeviceToVehicleWorkflow()
        }

        binding.btnBrowserBack.setOnClickListener {
            if (activeWebView?.canGoBack() == true) activeWebView?.goBack()
        }

        binding.btnBrowserForward.setOnClickListener {
            if (activeWebView?.canGoForward() == true) activeWebView?.goForward()
        }

        binding.btnBrowserHome.setOnClickListener {
            val curMode = displayedPortalMode
            if (pendingQuickLoginMode == curMode) pendingQuickLoginMode = null
            sessionFor(curMode).lastMainFrameError = ""
            activeWebView?.clearCache(false)
            activeWebView?.loadUrl(PortalScripts.DASHBOARD_URL)
        }

        binding.btnBrowserReload.setOnClickListener {
            val curMode = displayedPortalMode
            val curSess = sessionFor(curMode)
            if (pendingQuickLoginMode == curMode) pendingQuickLoginMode = null
            if (curSess.lastMainFrameError.isNotEmpty() && !ipv4RelayApplied && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                enableIpv4ProxyAndReload(curMode, PortalScripts.BASE_URL)
            } else if (curSess.lastMainFrameError.isNotEmpty()) {
                curSess.lastMainFrameError = ""
                activeWebView?.loadUrl(PortalScripts.BASE_URL)
            } else {
                activeWebView?.reload()
            }
        }

        binding.btnBackToAutomation.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_automation
        }

        binding.btnClearLogs.setOnClickListener {
            prefs.clearLogs()
            refreshAuditLogs()
        }

        binding.btnCheckUpdates.setOnClickListener {
            checkForUpdatesFromUi()
        }

        binding.btnOpenReleases.setOnClickListener {
            openExternalUrl(UpdateManager.GITHUB_RELEASES_WEB_URL)
        }

        binding.btnKillSwitchUninstall.setOnClickListener {
            launchAppUninstallPrompt()
        }

        binding.btnKillSwitchRetry.setOnClickListener {
            checkKillSwitchAsync(force = true, userInitiated = true)
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }

        showTab(R.id.nav_automation)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (killSwitchActive || prefs.killSwitchLocked) {
                    finish()
                    return
                }
                val wv = activeWebView
                if (binding.tabBrowser.visibility == View.VISIBLE && wv?.canGoBack() == true) {
                    wv.goBack()
                } else if (binding.bottomNav.selectedItemId != R.id.nav_automation) {
                    binding.bottomNav.selectedItemId = R.id.nav_automation
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun showTab(itemId: Int) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }

        binding.tabAutomation.visibility = if (itemId == R.id.nav_automation) View.VISIBLE else View.GONE
        binding.tabSettings.visibility = if (itemId == R.id.nav_settings) View.VISIBLE else View.GONE
        binding.tabBrowser.visibility = if (itemId == R.id.nav_browser) View.VISIBLE else View.INVISIBLE

        when (itemId) {
            R.id.nav_automation -> binding.tabAutomation.bringToFront()
            R.id.nav_browser -> {
                binding.tabBrowser.bringToFront()
                val curMode = prefs.deviceMode
                val wv = ensureWebViewForMode(curMode, loadInitialUrl = true)
                showWebViewForMode(curMode)
                wv?.let {
                    runCatching {
                        it.onResume()
                        it.resumeTimers()
                        it.requestFocus()
                        if (it.url.isNullOrBlank()) {
                            it.loadUrl(PortalScripts.DASHBOARD_URL)
                        }
                    }
                }
            }
            R.id.nav_settings -> {
                binding.tabSettings.bringToFront()
                if (binding.etGithubToken.text.isNullOrBlank() && prefs.githubToken.isNotBlank()) {
                    binding.etGithubToken.setText(prefs.githubToken)
                }
                if (binding.etPortalPassBull.text.isNullOrBlank() && prefs.getPortalPassword(AppPrefs.MODE_GPSBULL).isNotBlank()) {
                    binding.etPortalPassBull.setText(prefs.getPortalPassword(AppPrefs.MODE_GPSBULL))
                }
                if (binding.etPortalPassTrax.text.isNullOrBlank() && prefs.getPortalPassword(AppPrefs.MODE_TRAXSMART).isNotBlank()) {
                    binding.etPortalPassTrax.setText(prefs.getPortalPassword(AppPrefs.MODE_TRAXSMART))
                }
                if (binding.etVentelPass1.text.isNullOrBlank() && prefs.getVentelPassword(1).isNotBlank()) {
                    binding.etVentelPass1.setText(prefs.getVentelPassword(1))
                }
                if (binding.etVentelPass2.text.isNullOrBlank() && prefs.getVentelPassword(2).isNotBlank()) {
                    binding.etVentelPass2.setText(prefs.getVentelPassword(2))
                }
                refreshPortalLoginStatus()
                refreshVentelAccountStatus()
                refreshAuditLogs()
            }
        }
    }

    private fun updateParsedPreview(rawText: String) {
        if (rawText.isBlank()) {
            binding.tvParsedPreview.setTextColor(getColor(R.color.cgm_muted))
            binding.tvParsedPreview.text = "Paste GPSBull AI details above to preview IMEI, ICCID, E SIM 1 & E SIM 2."
            return
        }
        if (rawText.length > 50_000) {
            binding.tvParsedPreview.setTextColor(getColor(R.color.cgm_error))
            binding.tvParsedPreview.text = "Input too large (max 50,000 characters)."
            return
        }
        runCatching { GpsBullParser.parseDevices(rawText) }
            .onSuccess { devices ->
                binding.tvParsedPreview.setTextColor(getColor(R.color.cgm_text))
                val sb = StringBuilder()
                devices.forEachIndexed { idx, d ->
                    if (devices.size > 1) sb.append("--- Device ${idx + 1} ---\n")
                    sb.append("Device Id / IMEI : ${d.imei}\n")
                    sb.append("ICCID            : ${d.iccid}\n")
                    sb.append("Model / Type     : ${d.modelName} / ${d.typeName}\n")
                    sb.append("Billing Network  : ${d.billingNetwork}\n")
                    sb.append("E SIM 1          : ${d.esim1Number} (${d.esim1ProviderName})\n")
                    sb.append("E SIM 2          : ${d.esim2Number} (${d.esim2ProviderName})\n")
                    if (d.vehicleReg.isNotEmpty()) {
                        sb.append("Vehicle Reg      : ${d.vehicleReg}\n")
                    }
                    if (idx < devices.lastIndex) sb.append("\n")
                }
                val mainReg = binding.etVehicleRegMain.text?.toString().orEmpty().trim()
                if (mainReg.isNotEmpty() && devices.size == 1 && devices[0].vehicleReg.isEmpty()) {
                    val normalizedPreview = runCatching { GpsBullParser.normalizeVehicleReg(mainReg) }
                        .getOrElse { mainReg.uppercase(Locale.US) }
                    sb.append("\nVehicle Section  : $normalizedPreview")
                }
                binding.tvParsedPreview.text = sb.toString().trimEnd()
            }
            .onFailure { err ->
                binding.tvParsedPreview.setTextColor(getColor(R.color.cgm_error))
                binding.tvParsedPreview.text = err.message ?: "Invalid GPSBull AI text"
            }
    }

    private fun updateVehicleSectionPreview(rawReg: String) {
        val trimmed = rawReg.trim()
        if (trimmed.isEmpty()) {
            binding.tvVehicleSectionPreview.setTextColor(getColor(R.color.cgm_muted))
            binding.tvVehicleSectionPreview.text = "Vehicle section empty — you will be asked after adding device."
            return
        }
        runCatching {
            val reg = GpsBullParser.normalizeVehicleReg(trimmed)
            val info = rtoMapping.resolveFromReg(reg)
            val dates = GpsBullParser.computeInstallAndWarrantyDates()
            "$reg -> ${info.rtoCode} (${info.district}) | ${dates.installDate} -> ${dates.warrantyEndDate}"
        }.onSuccess { text ->
            binding.tvVehicleSectionPreview.setTextColor(getColor(R.color.cgm_primary))
            binding.tvVehicleSectionPreview.text = text
        }.onFailure { err ->
            binding.tvVehicleSectionPreview.setTextColor(getColor(R.color.cgm_error))
            binding.tvVehicleSectionPreview.text = err.message ?: "Invalid Vehicle Reg"
        }
    }

    private fun isTraxSmartMode(): Boolean = prefs.deviceMode == AppPrefs.MODE_TRAXSMART

    private fun applyDeviceModeUi(mode: String, resetPreview: Boolean) {
        val isTrax = mode == AppPrefs.MODE_TRAXSMART
        val targetBtn = if (isTrax) R.id.btnModeTraxSmart else R.id.btnModeGpsBull
        if (binding.toggleDeviceMode.checkedButtonId != targetBtn) {
            binding.toggleDeviceMode.check(targetBtn)
        }
        binding.cardGpsBull.visibility = if (isTrax) View.GONE else View.VISIBLE
        binding.cardTraxSmart.visibility = if (isTrax) View.VISIBLE else View.GONE
        binding.tvSessionTitle.text = if (isTrax) {
            "Mobile Portal Session (TraxSmart / Sparkle ID)"
        } else {
            "Mobile Portal Session (GPSBull ID)"
        }
        binding.tvPreviewTitle.text = if (isTrax) {
            "TraxSmart Preview (Ventel Primary / Secondary)"
        } else {
            "Parsed Mapping Preview (Billing Network)"
        }
        if (resetPreview) {
            if (isTrax) {
                updateTraxSmartPreview()
            } else {
                updateParsedPreview(binding.etGpsBullInput.text?.toString().orEmpty())
            }
            updateVehicleSectionPreview(binding.etVehicleRegMain.text?.toString().orEmpty())
        }
    }

    private fun loadPortalLoginsIntoUi() {
        val uBull = prefs.getPortalUsername(AppPrefs.MODE_GPSBULL).ifBlank { "Proprietorship" }
        val uTrax = prefs.getPortalUsername(AppPrefs.MODE_TRAXSMART).ifBlank { "Sparkle" }
        binding.etPortalUserBull.setText(uBull)
        binding.etPortalPassBull.setText(prefs.getPortalPassword(AppPrefs.MODE_GPSBULL))
        binding.etPortalUserTrax.setText(uTrax)
        binding.etPortalPassTrax.setText(prefs.getPortalPassword(AppPrefs.MODE_TRAXSMART))
        refreshPortalLoginStatus()
    }

    private fun savePortalLoginsFromUi() {
        prefs.setPortalUsername(AppPrefs.MODE_GPSBULL, binding.etPortalUserBull.text?.toString().orEmpty())
        prefs.setPortalPassword(AppPrefs.MODE_GPSBULL, binding.etPortalPassBull.text?.toString().orEmpty())
        prefs.setPortalUsername(AppPrefs.MODE_TRAXSMART, binding.etPortalUserTrax.text?.toString().orEmpty())
        prefs.setPortalPassword(AppPrefs.MODE_TRAXSMART, binding.etPortalPassTrax.text?.toString().orEmpty())
        refreshPortalLoginStatus()
        Toast.makeText(this, "CGM portal logins saved encrypted on device!", Toast.LENGTH_SHORT).show()
    }

    private fun refreshPortalLoginStatus() {
        val savedUB = prefs.getPortalUsername(AppPrefs.MODE_GPSBULL)
        val savedPB = prefs.getPortalPassword(AppPrefs.MODE_GPSBULL)
        val savedUT = prefs.getPortalUsername(AppPrefs.MODE_TRAXSMART)
        val savedPT = prefs.getPortalPassword(AppPrefs.MODE_TRAXSMART)
        val hasBull = savedUB.isNotBlank() && savedPB.isNotBlank()
        val hasTrax = savedUT.isNotBlank() && savedPT.isNotBlank()

        val uiUB = binding.etPortalUserBull.text?.toString().orEmpty().trim()
        val uiPB = binding.etPortalPassBull.text?.toString().orEmpty().trim()
        val uiUT = binding.etPortalUserTrax.text?.toString().orEmpty().trim()
        val uiPT = binding.etPortalPassTrax.text?.toString().orEmpty().trim()
        val defaultUB = savedUB.ifBlank { "Proprietorship" }
        val defaultUT = savedUT.ifBlank { "Sparkle" }
        val hasUnsaved = uiUB != defaultUB || uiPB != savedPB || uiUT != defaultUT || uiPT != savedPT

        val sB = if (hasBull) "Saved ✓" else "Not set"
        val sT = if (hasTrax) "Saved ✓" else "Not set"
        if (hasUnsaved) {
            binding.tvPortalLoginStatus.setTextColor(getColor(R.color.cgm_warning))
            binding.tvPortalLoginStatus.text = "Unsaved changes — tap Save CGM Logins | Bull: $sB • TraxSmart: $sT"
        } else {
            binding.tvPortalLoginStatus.setTextColor(getColor(if (hasBull || hasTrax) R.color.cgm_success else R.color.cgm_warning))
            binding.tvPortalLoginStatus.text = "GPSBull: $sB | TraxSmart: $sT"
        }
    }

    private fun startQuickPortalLogin(mode: String) {
        val normMode = normalizePortalMode(mode)
        if (networkRequestInFlight || traxLookupInFlight || activeBatchRunning) {
            Toast.makeText(this, "Please wait for the current task to finish first.", Toast.LENGTH_SHORT).show()
            return
        }
        val label = modeLabel(normMode)
        val savedUser = prefs.getPortalUsername(normMode)
        val savedPass = prefs.getPortalPassword(normMode)
        if (savedUser.isBlank() || savedPass.isBlank()) {
            binding.bottomNav.selectedItemId = R.id.nav_settings
            binding.tvPortalLoginStatus.setTextColor(getColor(R.color.cgm_error))
            binding.tvPortalLoginStatus.text = "Save $label username & password here once, then tap $label Login."
            Toast.makeText(this, "Save $label login in Updates & Log first.", Toast.LENGTH_LONG).show()
            return
        }

        clearPendingBatch()
        if (prefs.deviceMode != normMode) {
            val targetToggleId = if (normMode == AppPrefs.MODE_TRAXSMART) R.id.btnModeTraxSmart else R.id.btnModeGpsBull
            // Switch without loading DASHBOARD_URL so beginFreshLoginForMode owns the navigation & cookie wipe cleanly.
            switchPortalSessionTo(normMode, loadSessionUrl = false)
            if (prefs.deviceMode != normMode) {
                return
            }
            if (binding.toggleDeviceMode.checkedButtonId != targetToggleId) {
                binding.toggleDeviceMode.check(targetToggleId)
            }
        } else {
            ensureWebViewForMode(normMode, loadInitialUrl = true)
            showWebViewForMode(normMode)
        }

        val session = sessionFor(normMode)
        val expectedProfile = if (normMode == AppPrefs.MODE_TRAXSMART) DetectedPortalProfile.TRAXSMART else DetectedPortalProfile.GPSBULL
        val curId = session.detectedIdentity
        // Offer reuse ONLY when this profile is logged in AND positively verified as the expected account.
        if (session.isLoggedIn && curId?.detectedProfile == expectedProfile) {
            val activeName = curId.displayName
            showManagedDialog {
                AlertDialog.Builder(this)
                    .setTitle("$activeName Already Logged In")
                    .setMessage(
                        "$label session is already active (no CAPTCHA needed).\n" +
                            "The other account's session will stay untouched either way."
                    )
                    .setPositiveButton("Use Current Session") { _, _ ->
                        updateSessionBadge()
                        Toast.makeText(this, "Switched to active $activeName session!", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Re-Login ($label Only)") { _, _ ->
                        beginFreshLoginForMode(normMode, forceClearCookies = true)
                    }
                    .create()
            }
            return
        }

        beginFreshLoginForMode(normMode, forceClearCookies = session.isLoggedIn)
    }

    private fun beginFreshLoginForMode(mode: String, forceClearCookies: Boolean = false) {
        val normMode = normalizePortalMode(mode)
        val label = modeLabel(normMode)
        val wv = ensureWebViewForMode(normMode, loadInitialUrl = false) ?: run {
            pendingQuickLoginMode = null
            showErrorDialog("Browser Not Ready", "Portal browser is not ready yet. Please wait a second and retry.")
            return
        }
        val curSess = sessionFor(normMode)
        pendingQuickLoginMode = normMode
        curSess.lastMainFrameError = ""
        binding.bottomNav.selectedItemId = R.id.nav_browser
        showWebViewForMode(normMode)

        if (forceClearCookies || curSess.isLoggedIn) {
            // Wipe ONLY this account's cookies so the other account's session remains logged in!
            curSess.lastStatusText = "Clearing $label slot & opening login page (other ID stays logged in)..."
            updateBrowserStatus(curSess.lastStatusText)
            clearCookiesForModeOnly(normMode) {
                if (pendingQuickLoginMode == normMode && getWebViewForMode(normMode) === wv) {
                    wv.loadUrl(PortalScripts.BASE_URL)
                }
            }
            return
        }

        wv.evaluateJavascript(PortalScripts.checkLoginStateJs()) { raw ->
            if (!isUiAlive() || pendingQuickLoginMode != normMode) return@evaluateJavascript
            val hasLogin = parseJsJsonResult(raw).optBoolean("hasLogin", false)
            if (hasLogin && !curSess.isLoggedIn) {
                tryApplyPendingQuickLogin(wv, normMode)
            } else {
                curSess.lastStatusText = "Opening fresh login page for $label (other ID stays logged in)..."
                updateBrowserStatus(curSess.lastStatusText)
                clearCookiesForModeOnly(normMode) {
                    if (pendingQuickLoginMode == normMode && getWebViewForMode(normMode) === wv) {
                        wv.loadUrl(PortalScripts.BASE_URL)
                    }
                }
            }
        }
    }

    private fun tryApplyPendingQuickLogin(view: WebView, mode: String) {
        val normMode = normalizePortalMode(mode)
        val label = modeLabel(normMode)
        val user = prefs.getPortalUsername(normMode)
        val pass = prefs.getPortalPassword(normMode)
        if (user.isBlank() || pass.isBlank()) {
            pendingQuickLoginMode = null
            return
        }
        view.evaluateJavascript(PortalScripts.fillLoginCredentialsJs(user, pass)) { raw ->
            if (!isUiAlive()) return@evaluateJavascript
            if (pendingQuickLoginMode == normMode) pendingQuickLoginMode = null
            val result = raw?.trim()?.trim('"').orEmpty()
            val curSess = sessionFor(normMode)
            if (result == "FILLED") {
                curSess.lastStatusText = "Filled $label login — enter CAPTCHA & tap Login."
                if (prefs.deviceMode == normMode) {
                    updateBrowserStatus(curSess.lastStatusText)
                }
                Toast.makeText(this, "$label credentials filled! Enter CAPTCHA & Login.", Toast.LENGTH_SHORT).show()
            } else {
                curSess.lastStatusText = "Open the CGM login page and tap $label Session."
                if (prefs.deviceMode == normMode) {
                    updateBrowserStatus(curSess.lastStatusText)
                }
            }
        }
    }

    private fun loadVentelSettingsIntoUi() {
        val p1 = prefs.getVentelPhone(1).ifBlank { "7016478441" }
        val p2 = prefs.getVentelPhone(2).ifBlank { "7046124159" }
        binding.etVentelPhone1.setText(p1)
        binding.etVentelPhone2.setText(p2)
        binding.etVentelPass1.setText(prefs.getVentelPassword(1))
        binding.etVentelPass2.setText(prefs.getVentelPassword(2))
        refreshVentelAccountStatus()
    }

    private fun saveVentelSettingsFromUi() {
        val p1 = binding.etVentelPhone1.text?.toString().orEmpty().trim()
        val pw1 = binding.etVentelPass1.text?.toString().orEmpty().trim()
        val p2 = binding.etVentelPhone2.text?.toString().orEmpty().trim()
        val pw2 = binding.etVentelPass2.text?.toString().orEmpty().trim()

        prefs.setVentelPhone(1, p1)
        prefs.setVentelPassword(1, pw1)
        prefs.setVentelPhone(2, p2)
        prefs.setVentelPassword(2, pw2)
        refreshVentelAccountStatus()
        Toast.makeText(this, "Ventel accounts saved encrypted on device!", Toast.LENGTH_SHORT).show()
    }

    private fun refreshVentelAccountStatus() {
        val savedP1 = prefs.getVentelPhone(1)
        val savedPw1 = prefs.getVentelPassword(1)
        val savedP2 = prefs.getVentelPhone(2)
        val savedPw2 = prefs.getVentelPassword(2)
        val a1 = savedP1.isNotBlank() && savedPw1.isNotBlank()
        val a2 = savedP2.isNotBlank() && savedPw2.isNotBlank()
        val c1 = VentelTokenCache.fromJson(prefs.loadVentelTokens(1)).isRefreshValid()
        val c2 = VentelTokenCache.fromJson(prefs.loadVentelTokens(2)).isRefreshValid()
        val s1 = if (!a1) "Not set" else if (c1) "Saved ✓ (token ready)" else "Saved ✓"
        val s2 = if (!a2) "Not set" else if (c2) "Saved ✓ (token ready)" else "Saved ✓"

        val uiP1 = binding.etVentelPhone1.text?.toString().orEmpty().trim()
        val uiPw1 = binding.etVentelPass1.text?.toString().orEmpty().trim()
        val uiP2 = binding.etVentelPhone2.text?.toString().orEmpty().trim()
        val uiPw2 = binding.etVentelPass2.text?.toString().orEmpty().trim()
        val defaultP1 = savedP1.ifBlank { "7016478441" }
        val defaultP2 = savedP2.ifBlank { "7046124159" }
        val hasUnsaved = uiP1 != defaultP1 || uiPw1 != savedPw1 || uiP2 != defaultP2 || uiPw2 != savedPw2

        if (hasUnsaved) {
            binding.tvVentelAccountStatus.setTextColor(getColor(R.color.cgm_warning))
            binding.tvVentelAccountStatus.text = "Unsaved changes — tap Save Ventel Accounts | A1: $s1 • A2: $s2"
        } else {
            binding.tvVentelAccountStatus.setTextColor(getColor(if (a1 || a2) R.color.cgm_success else R.color.cgm_warning))
            binding.tvVentelAccountStatus.text = "Account 1: $s1 | Account 2: $s2"
        }
    }

    private fun getConfiguredVentelAccounts(): List<VentelAccountConfig> = listOf(
        VentelAccountConfig(1, "Account 1 (4G)", prefs.getVentelPhone(1), prefs.getVentelPassword(1)),
        VentelAccountConfig(2, "Account 2 (2G)", prefs.getVentelPhone(2), prefs.getVentelPassword(2))
    )

    private fun startTraxSmartCameraScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCameraScanInternal()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchCameraScanInternal() {
        runCatching {
            liveScannerLauncher.launch(Intent(this, QrScannerActivity::class.java))
        }.onFailure { err ->
            showErrorDialog("Camera Error", err.message ?: "Unable to open live scanner.")
        }
    }

    private fun handleScannedDeviceIds(ids: ScannedDeviceIds) {
        if (ids.imei.isNotEmpty() || ids.iccid.isNotEmpty()) {
            // Reset both fields & invalidate any in-flight lookup so a partial scan never keeps stale IDs from the previous device.
            traxLookupSeq.incrementAndGet()
            traxLookupInFlight = false
            lastVentelResult = null
            binding.etTraxImei.setText(ids.imei)
            binding.etTraxIccid.setText(ids.iccid)
            updateActionButtonsEnabled()
        }
        when {
            ids.imei.isNotEmpty() && ids.iccid.isNotEmpty() -> {
                binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_success))
                binding.tvTraxLookupStatus.text = "Scanned IMEI & ICCID! Fetching SIMs from Ventel..."
                fetchVentelSimDetailsAsync(onReady = null)
            }
            ids.iccid.isNotEmpty() -> {
                binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_warning))
                binding.tvTraxLookupStatus.text = "Scanned ICCID (IMEI missing — will fetch from Ventel)..."
                fetchVentelSimDetailsAsync(onReady = null)
            }
            ids.imei.isNotEmpty() -> {
                binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_warning))
                binding.tvTraxLookupStatus.text = "Scanned IMEI (ICCID missing — will fetch from Ventel)..."
                fetchVentelSimDetailsAsync(onReady = null)
            }
            else -> {
                binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_error))
                binding.tvTraxLookupStatus.text = "Could not find IMEI or ICCID. Try scanning closer or use flash."
            }
        }
    }

    private fun scanTraxSmartImage(uri: Uri, cleanupFile: File?) {
        binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_primary))
        binding.tvTraxLookupStatus.text = "Scanning barcode & label text..."
        binding.btnTraxScanCamera.isEnabled = false
        binding.btnTraxImportGallery.isEnabled = false

        TraxSmartScanner.scanImageUri(this, uri) { result ->
            runCatching { cleanupFile?.delete() }
            runUi {
                binding.btnTraxScanCamera.isEnabled = true
                binding.btnTraxImportGallery.isEnabled = true
                result.onSuccess { ids ->
                    handleScannedDeviceIds(ids)
                }.onFailure { err ->
                    binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_error))
                    binding.tvTraxLookupStatus.text = "Scan failed: ${err.message ?: "Unable to read image"}"
                }
            }
        }
    }

    private fun fetchVentelSimDetailsAsync(onReady: ((VentelSimLookupResult) -> Unit)?) {
        val iccid = binding.etTraxIccid.text?.toString().orEmpty().trim().uppercase(Locale.US)
        val imei = binding.etTraxImei.text?.toString().orEmpty().trim()
        if (iccid.isBlank() && imei.isBlank()) {
            binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_error))
            binding.tvTraxLookupStatus.text = "Scan or enter ICCID / IMEI first."
            return
        }
        val accounts = getConfiguredVentelAccounts()
        if (accounts.none { it.phone.isNotBlank() && it.password.isNotBlank() }) {
            binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_warning))
            binding.tvTraxLookupStatus.text = "Save Ventel logins in Updates & Log -> Ventel Accounts first."
            Toast.makeText(this, "Configure Ventel accounts in Updates & Log first.", Toast.LENGTH_LONG).show()
            return
        }

        val seq = traxLookupSeq.incrementAndGet()
        traxLookupInFlight = true
        updateActionButtonsEnabled()
        binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_primary))
        binding.tvTraxLookupStatus.text = "Fetching SIM details from Ventel (both accounts in parallel)..."

        runIo(
            onError = { err ->
                runUi {
                    if (seq != traxLookupSeq.get()) return@runUi
                    traxLookupInFlight = false
                    lastVentelResult = null
                    updateActionButtonsEnabled()
                    val msg = err.message ?: "Ventel lookup error."
                    binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_error))
                    binding.tvTraxLookupStatus.text = msg
                    if (onReady != null) showErrorDialog("Ventel Lookup Failed", msg)
                }
            }
        ) {
            val res = VentelClient.lookupAcrossAccounts(accounts, ventelTokenStore, iccid, imei)
            runUi {
                if (seq != traxLookupSeq.get()) return@runUi
                traxLookupInFlight = false
                updateActionButtonsEnabled()
                refreshVentelAccountStatus()
                if (res.ok) {
                    lastVentelResult = res
                    if (imei.isBlank() && res.imei.isNotBlank()) binding.etTraxImei.setText(res.imei)
                    if (iccid.isBlank() && res.iccid.isNotBlank()) binding.etTraxIccid.setText(res.iccid)
                    binding.tvTraxLookupStatus.setTextColor(
                        getColor(if (res.isActive) R.color.cgm_success else R.color.cgm_error)
                    )
                    binding.tvTraxLookupStatus.text = if (res.isActive) {
                        "Found via ${res.accountLabel} • Status: ${res.displayStatus}"
                    } else {
                        "WARNING (${res.accountLabel}): Status is ${res.displayStatus} (not Active)"
                    }
                    updateTraxSmartPreview()
                    onReady?.invoke(res)
                } else {
                    lastVentelResult = null
                    binding.tvTraxLookupStatus.setTextColor(getColor(R.color.cgm_error))
                    binding.tvTraxLookupStatus.text = res.error
                    updateTraxSmartPreview()
                    if (onReady != null) {
                        showErrorDialog("Ventel Lookup Failed", res.error)
                    }
                }
            }
        }
    }

    private fun updateTraxSmartPreview() {
        val imei = binding.etTraxImei.text?.toString().orEmpty().trim()
        val iccid = binding.etTraxIccid.text?.toString().orEmpty().trim().uppercase(Locale.US)
        val sim = lastVentelResult
        if (imei.isEmpty() && iccid.isEmpty() && sim == null) {
            binding.tvParsedPreview.setTextColor(getColor(R.color.cgm_muted))
            binding.tvParsedPreview.text = "Scan Camera or Import Gallery to fetch TraxSmart IMEI, ICCID, Primary & Secondary SIMs."
            return
        }
        val sb = StringBuilder()
        sb.append("Device Id / IMEI : ${imei.ifBlank { sim?.imei.orEmpty().ifBlank { "(missing)" } }}\n")
        sb.append("ICCID            : ${iccid.ifBlank { sim?.iccid.orEmpty().ifBlank { "(missing)" } }}\n")
        sb.append("Model / Type     : ${TraxSmartParser.MODEL_NAME} / ${TraxSmartParser.TYPE_NAME}\n")
        sb.append("Serial No        : (blank)\n")
        if (sim != null && sim.ok) {
            sb.append("Ventel Account   : ${sim.accountLabel}\n")
            sb.append("SIM Status       : ${sim.displayStatus}\n")
            sb.append("E SIM 1 (Primary): ${sim.primaryMsisdn} (${sim.primaryProviderName})\n")
            sb.append("E SIM 2 (Fallb.) : ${sim.fallbackMsisdn} (${sim.fallbackProviderName})")
        } else {
            sb.append("Ventel SIMs      : Tap Fetch SIMs to load Primary & Secondary")
        }
        val mainReg = binding.etVehicleRegMain.text?.toString().orEmpty().trim()
        if (mainReg.isNotEmpty()) {
            val normalizedPreview = runCatching { GpsBullParser.normalizeVehicleReg(mainReg) }
                .getOrElse { mainReg.uppercase(Locale.US) }
            sb.append("\nVehicle Section  : $normalizedPreview (Optional fields blank)")
        }
        binding.tvParsedPreview.setTextColor(
            getColor(if (sim != null && !sim.isActive) R.color.cgm_error else R.color.cgm_text)
        )
        binding.tvParsedPreview.text = sb.toString()
    }

    private fun startDeviceToVehicleWorkflow() {
        if (killSwitchActive || prefs.killSwitchLocked) {
            Toast.makeText(this, "App is disabled by admin.", Toast.LENGTH_LONG).show()
            return
        }
        val mainRegRaw = binding.etVehicleRegMain.text?.toString().orEmpty().trim()
        val normalizedMainReg = if (mainRegRaw.isNotEmpty()) {
            runCatching {
                val r = GpsBullParser.normalizeVehicleReg(mainRegRaw)
                rtoMapping.resolveFromReg(r)
                r
            }.getOrElse {
                showErrorDialog("Invalid Vehicle Reg", it.message ?: "Invalid Vehicle Reg No")
                return
            }
        } else {
            ""
        }

        if (isTraxSmartMode()) {
            val imei = binding.etTraxImei.text?.toString().orEmpty().trim()
            val iccid = binding.etTraxIccid.text?.toString().orEmpty().trim().uppercase(Locale.US)
            val cachedSim = lastVentelResult
            val canReuse = cachedSim != null && cachedSim.ok && (
                (iccid.isNotBlank() && cachedSim.iccid.equals(iccid, ignoreCase = true)) ||
                    (iccid.isBlank() && imei.isNotBlank() && cachedSim.imei == imei)
                )
            if (canReuse) {
                continueTraxSmartWorkflow(cachedSim!!, imei, iccid, normalizedMainReg)
            } else {
                fetchVentelSimDetailsAsync { fetched ->
                    continueTraxSmartWorkflow(fetched, imei, iccid, normalizedMainReg)
                }
            }
            return
        }

        val rawText = binding.etGpsBullInput.text?.toString().orEmpty()
        val parsed = runCatching { GpsBullParser.parseDevices(rawText) }
        if (parsed.isFailure) {
            showErrorDialog("Invalid GPSBull Details", parsed.exceptionOrNull()?.message ?: "Unable to parse input")
            return
        }

        val list = parsed.getOrThrow().toMutableList()
        if (normalizedMainReg.isNotEmpty() && list.size == 1 && list[0].vehicleReg.isEmpty()) {
            list[0] = list[0].copy(vehicleReg = normalizedMainReg)
        }
        queueDevicesAndVerifyPortalSession(list)
    }

    private fun continueTraxSmartWorkflow(
        sim: VentelSimLookupResult,
        scannedImei: String,
        scannedIccid: String,
        vehicleReg: String
    ) {
        val device = runCatching { sim.toDeviceEntry(scannedImei, scannedIccid, vehicleReg) }.getOrElse { err ->
            showErrorDialog("Invalid TraxSmart Details", err.message ?: "Missing IMEI, ICCID, or SIM details.")
            return
        }
        if (!sim.isActive) {
            showManagedDialog {
                AlertDialog.Builder(this)
                    .setTitle("SIM Not Active Warning")
                    .setMessage(
                        "SIM status from Ventel (${sim.accountLabel}) is:\n\n" +
                            "Status: ${sim.displayStatus}\n" +
                            "IMEI: ${device.imei}\n" +
                            "ICCID: ${device.iccid}\n\n" +
                            "Do you want to continue submitting this device?"
                    )
                    .setCancelable(false)
                    .setNegativeButton("Close") { _, _ ->
                        setLastStatus("Stopped — SIM status is ${sim.displayStatus}.")
                    }
                    .setPositiveButton("Continue") { _, _ ->
                        queueDevicesAndVerifyPortalSession(mutableListOf(device))
                    }
                    .create()
            }
            return
        }
        queueDevicesAndVerifyPortalSession(mutableListOf(device))
    }

    private fun expectedPortalUser(mode: String): String =
        if (normalizePortalMode(mode) == AppPrefs.MODE_TRAXSMART) {
            prefs.getPortalUsername(AppPrefs.MODE_TRAXSMART).ifBlank { "Sparkle" }
        } else {
            prefs.getPortalUsername(AppPrefs.MODE_GPSBULL).ifBlank { "Proprietorship" }
        }

    private fun resolveRequiredModeForDevice(device: DeviceEntry, fallbackMode: String): String = when (device.modelValue) {
        "129" -> AppPrefs.MODE_TRAXSMART
        "102" -> AppPrefs.MODE_GPSBULL
        else -> normalizePortalMode(fallbackMode)
    }

    private fun probeSessionProfileAsync(mode: String, showToast: Boolean) {
        val normMode = normalizePortalMode(mode)
        val sess = sessionFor(normMode)
        if (!sess.isLoggedIn || networkRequestInFlight || activeBatchRunning) return
        if (!sess.probeInFlight.compareAndSet(false, true)) return
        updateSessionBadge()

        runIo(
            onError = {
                sess.probeInFlight.set(false)
                runUi { updateSessionBadge() }
            }
        ) {
            try {
                val res = probePortalIdentityBlocking(normMode, useCache = false)
                runUi {
                    if (res.sessionExpired) {
                        setSessionLoggedIn(normMode, false)
                        if (showToast) {
                            Toast.makeText(this, "${modeLabel(normMode)} session expired — please login.", Toast.LENGTH_SHORT).show()
                        }
                    } else if (res.identity != null) {
                        sess.detectedIdentity = res.identity
                        updateSessionBadge()
                        val expected = if (normMode == AppPrefs.MODE_TRAXSMART) DetectedPortalProfile.TRAXSMART else DetectedPortalProfile.GPSBULL
                        val isMatch = res.identity.detectedProfile == expected
                        if (showToast) {
                            val msg = if (isMatch) {
                                "${modeLabel(normMode)} verified: ${res.identity.displayName} ✓"
                            } else {
                                "WRONG ID in ${modeLabel(normMode)} slot: ${res.identity.displayName}!"
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        } else if (!isMatch && res.identity.detectedProfile != DetectedPortalProfile.UNKNOWN) {
                            showPersistentAlreadyAddedBanner(
                                "Wrong Portal Profile Open",
                                "${modeLabel(normMode)} slot has ${res.identity.displayName} logged in (expected ${expectedPortalUser(normMode)})."
                            )
                        }
                    }
                }
            } finally {
                sess.probeInFlight.set(false)
                runUi { updateSessionBadge() }
            }
        }
    }

    private data class ProfileProbeResult(
        val sessionExpired: Boolean = false,
        val identity: PortalProfileIdentity? = null,
        val error: String = ""
    )

    private fun probePortalIdentityBlocking(mode: String, useCache: Boolean): ProfileProbeResult {
        val normMode = normalizePortalMode(mode)
        if (useCache) {
            CgmPortalClient.getCachedIdentityOrNull(normMode)?.let { cached ->
                if (cached.availableModels.isNotEmpty()) {
                    return ProfileProbeResult(identity = cached)
                }
            }
        }
        val bannerUser = readAccountUserFromDomBlocking(normMode)
        val wvRes = webViewSameOriginFetch(normMode, "/DeviceMaster/ViewDeviceList", "GET", null, ajax = false, timeoutMs = 15_000L)
        if (wvRes.available && wvRes.status > 0) {
            if (wvRes.sessionExpired) {
                return ProfileProbeResult(sessionExpired = true, error = "WebView HTTP ${wvRes.status} -> ${wvRes.finalUrl.ifBlank { "login" }}")
            }
            if (wvRes.status in 200..299) {
                val htmlModels = CgmPortalClient.extractModelOptionsFromHtml(wvRes.body)
                val models = htmlModels.ifEmpty { readDeviceModelsFromDomBlocking(normMode) }
                val agency = CgmPortalClient.extractAgencyNameFromHtml(wvRes.body)
                val identity = CgmPortalClient.classifyAccountIdentity(
                    models = models,
                    bannerUser = bannerUser,
                    agencyName = agency,
                    expectedBullUser = expectedPortalUser(AppPrefs.MODE_GPSBULL),
                    expectedTraxUser = expectedPortalUser(AppPrefs.MODE_TRAXSMART)
                )
                sessionFor(normMode).detectedIdentity = identity
                CgmPortalClient.cacheAccountModels(models, identity.bannerUser, normMode, identity.agencyName, identity)
                return ProfileProbeResult(identity = identity)
            }
            return ProfileProbeResult(error = "HTTP ${wvRes.status} checking portal profile.")
        }
        val domModels = readDeviceModelsFromDomBlocking(normMode)
        if (domModels.isNotEmpty()) {
            val prevAgency = sessionFor(normMode).detectedIdentity?.agencyName.orEmpty()
            val identity = CgmPortalClient.classifyAccountIdentity(
                models = domModels,
                bannerUser = bannerUser,
                agencyName = prevAgency,
                expectedBullUser = expectedPortalUser(AppPrefs.MODE_GPSBULL),
                expectedTraxUser = expectedPortalUser(AppPrefs.MODE_TRAXSMART)
            )
            sessionFor(normMode).detectedIdentity = identity
            CgmPortalClient.cacheAccountModels(domModels, identity.bannerUser, normMode, identity.agencyName, identity)
            return ProfileProbeResult(identity = identity)
        }
        return ProfileProbeResult(error = wvRes.error.ifBlank { "Portal browser unavailable to verify active profile." })
    }

    private fun readDeviceModelsFromDomBlocking(mode: String): Map<String, String> {
        val normMode = normalizePortalMode(mode)
        val latch = CountDownLatch(1)
        var arrJson = ""
        handler.post {
            val wv = getWebViewForMode(normMode)
            val url = runCatching { wv?.url }.getOrNull().orEmpty().lowercase(Locale.US)
            if (!isUiAlive() || wv == null || !url.contains("/devicemaster/")) {
                latch.countDown()
                return@post
            }
            runCatching {
                wv.evaluateJavascript(PortalScripts.extractDeviceModelsFromDomJs()) { raw ->
                    arrJson = runCatching {
                        if (!raw.isNullOrBlank() && raw != "null" && raw.startsWith("\"") && raw.endsWith("\"")) {
                            JSONObject("{\"v\":$raw}").optString("v", "")
                        } else {
                            raw.orEmpty()
                        }
                    }.getOrDefault("")
                    latch.countDown()
                }
            }.onFailure {
                latch.countDown()
            }
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        return if (arrJson.startsWith("[")) {
            val userHint = readAccountUserFromDomBlocking(normMode)
            CgmPortalClient.cacheAccountModelsFromJsonArray(arrJson, userHint, normMode)
        } else {
            emptyMap()
        }
    }

    private fun verifyPortalAccountMatchesDevice(
        mode: String,
        device: DeviceEntry,
        useCache: Boolean = false
    ): PortalAccountModelCheck {
        val normMode = normalizePortalMode(mode)
        val probe = probePortalIdentityBlocking(normMode, useCache = useCache)
        if (probe.sessionExpired) {
            return PortalAccountModelCheck(
                ok = false,
                matches = false,
                sessionExpired = true,
                message = probe.error
            )
        }
        val id = probe.identity
            ?: return PortalAccountModelCheck(
                ok = true,
                matches = false,
                message = "Could not verify which CGM portal profile is currently open (${probe.error}).\n\nNothing was submitted. Please check your connection or open Portal Browser and retry."
            )
        val expectedUser = expectedPortalUser(normMode)
        val otherExpectedUser = expectedPortalUser(otherMode(normMode))
        return CgmPortalClient.evaluateAccountModelMatch(
            expectedModelValue = device.modelValue,
            expectedModelName = device.modelName,
            availableModels = id.availableModels,
            accountUser = id.bannerUser,
            agencyName = id.agencyName,
            expectedUser = expectedUser,
            otherExpectedUser = otherExpectedUser,
            failClosedWhenUnknown = true
        )
    }

    private fun readAccountUserFromDomBlocking(mode: String): String {
        val normMode = normalizePortalMode(mode)
        val latch = CountDownLatch(1)
        var user = ""
        handler.post {
            val wv = getWebViewForMode(normMode)
            if (!isUiAlive() || wv == null) {
                latch.countDown()
                return@post
            }
            runCatching {
                wv.evaluateJavascript(PortalScripts.extractAccountUserJs()) { raw ->
                    user = runCatching {
                        if (!raw.isNullOrBlank() && raw != "null" && raw.startsWith("\"") && raw.endsWith("\"")) {
                            JSONObject("{\"v\":$raw}").optString("v", "")
                        } else {
                            ""
                        }
                    }.getOrDefault("")
                    latch.countDown()
                }
            }.onFailure {
                latch.countDown()
            }
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        return user.trim()
    }

    private fun showAccountMismatchDialog(
        message: String,
        targetMode: String = activeSlotMode,
        offerReLogin: Boolean = true
    ) {
        val normMode = normalizePortalMode(targetMode)
        val expectedName = expectedPortalUser(normMode)
        showManagedDialog {
            val builder = AlertDialog.Builder(this)
                .setTitle("Wrong Portal ID / Mismatch")
                .setMessage(message)
                .setCancelable(false)
            if (offerReLogin) {
                builder.setPositiveButton("Re-Login as $expectedName") { _, _ ->
                    beginFreshLoginForMode(normMode, forceClearCookies = true)
                }
            } else {
                builder.setPositiveButton("Open Portal Browser") { _, _ ->
                    binding.bottomNav.selectedItemId = R.id.nav_browser
                    if (!multiProfileSupported && prefs.deviceMode != normMode) {
                        switchPortalSessionTo(normMode, loadSessionUrl = true)
                    } else {
                        showWebViewForMode(normMode)
                    }
                }
            }
            builder.setNegativeButton("Close", null).create()
        }
    }

    private fun queueDevicesAndVerifyPortalSession(list: MutableList<DeviceEntry>) {
        val expectedDevice = list.first()
        val requiredMode = resolveRequiredModeForDevice(expectedDevice, prefs.deviceMode)
        activeSlotMode = requiredMode
        activeDeviceMode = requiredMode
        pendingDevices = list
        pendingResumeKind = PendingResumeKind.NONE
        activeBatchRunning = true
        setLastStatus("Checking ${modeLabel(requiredMode)} (${expectedPortalUser(requiredMode)}) profile match...")
        updateActionButtonsEnabled()

        runIo(
            onError = { err ->
                runUi {
                    networkRequestInFlight = false
                    clearPendingBatch()
                    val msg = err.message ?: "Portal check error."
                    setLastStatus("Portal check failed: $msg")
                    showErrorDialog("Portal Connection Error", msg)
                }
            }
        ) {
            fun tryFreshOtherSlot(expiredLogReason: String) {
                val other = otherMode(requiredMode)
                if (multiProfileSupported) {
                    networkRequestInFlight = true
                    val otherCheck = try {
                        fetchUnassignedDevicesUnified(other)
                    } finally {
                        networkRequestInFlight = false
                    }
                    val otherModel = if (otherCheck.ok) {
                        networkRequestInFlight = true
                        try {
                            verifyPortalAccountMatchesDevice(other, expectedDevice, useCache = false)
                        } finally {
                            networkRequestInFlight = false
                        }
                    } else {
                        null
                    }
                    if (otherCheck.ok && otherModel?.matches == true) {
                        activeSlotMode = other
                        activeDeviceMode = requiredMode
                        sessionFor(other).lastKeepAliveOkMs = System.currentTimeMillis()
                        runUi {
                            setSessionLoggedIn(other, true)
                            updateSessionBadge()
                            updateActionButtonsEnabled()
                            Toast.makeText(this, "Auto-switched to verified ${expectedPortalUser(requiredMode)} session!", Toast.LENGTH_SHORT).show()
                            processNextDevice()
                        }
                        return
                    }
                }
                runUi {
                    prefs.appendLog("SESSION", "Precheck (${modeLabel(requiredMode)})", "EXPIRED", expiredLogReason)
                    refreshAuditLogs()
                    setSessionLoggedIn(requiredMode, false)
                    promptLoginAndResume(PendingResumeKind.DEVICE_QUEUE, requiredMode)
                }
            }

            networkRequestInFlight = true
            val sessionCheck = try {
                fetchUnassignedDevicesUnified(requiredMode)
            } finally {
                networkRequestInFlight = false
            }

            if (sessionCheck.sessionExpired) {
                tryFreshOtherSlot(sessionCheck.error)
                return@runIo
            }

            if (!sessionCheck.ok) {
                runUi {
                    clearPendingBatch()
                    setLastStatus("Portal check failed: ${sessionCheck.error}")
                    showErrorDialog("Portal Connection Error", sessionCheck.error)
                }
                return@runIo
            }

            // Always do a FRESH read-only cross-check (banner user + Agency Name + ModelId) before submitting anything.
            networkRequestInFlight = true
            val modelCheck = try {
                verifyPortalAccountMatchesDevice(requiredMode, expectedDevice, useCache = false)
            } finally {
                networkRequestInFlight = false
            }
            if (modelCheck.sessionExpired) {
                tryFreshOtherSlot(modelCheck.message)
                return@runIo
            }
            val routeDecision = CgmPortalClient.decideProfileRoute(
                requiredMode = requiredMode,
                targetSlotLoggedIn = true,
                targetSlotIdentity = sessionFor(requiredMode).detectedIdentity,
                otherSlotLoggedIn = sessionFor(otherMode(requiredMode)).isLoggedIn,
                otherSlotIdentity = sessionFor(otherMode(requiredMode)).detectedIdentity,
                expectedBullUser = expectedPortalUser(AppPrefs.MODE_GPSBULL),
                expectedTraxUser = expectedPortalUser(AppPrefs.MODE_TRAXSMART)
            )
            runUi {
                updateSessionBadge()
                when {
                    !modelCheck.matches || routeDecision.kind == ProfileRouteKind.SHOW_MISMATCH_DIALOG -> {
                        clearPendingBatch()
                        val msg = if (!modelCheck.matches && modelCheck.message.isNotBlank()) modelCheck.message else routeDecision.message
                        val detail = msg.replace("\n", " | ").take(450)
                        prefs.appendLog("MISMATCH", expectedDevice.modelName, "BLOCKED", detail)
                        refreshAuditLogs()
                        setLastStatus("Blocked: wrong CGM portal profile logged in (nothing submitted).")
                        showAccountMismatchDialog(
                            message = msg,
                            targetMode = requiredMode,
                            offerReLogin = routeDecision.kind == ProfileRouteKind.SHOW_MISMATCH_DIALOG || modelCheck.availableModels.isNotEmpty()
                        )
                    }
                    routeDecision.kind == ProfileRouteKind.BLOCK_UNVERIFIED -> {
                        clearPendingBatch()
                        prefs.appendLog("MISMATCH", expectedDevice.modelName, "UNVERIFIED", routeDecision.message)
                        refreshAuditLogs()
                        setLastStatus("Blocked: could not verify portal profile (nothing submitted).")
                        showAccountMismatchDialog(
                            message = routeDecision.message,
                            targetMode = requiredMode,
                            offerReLogin = false
                        )
                    }
                    else -> {
                        sessionFor(requiredMode).lastKeepAliveOkMs = System.currentTimeMillis()
                        setSessionLoggedIn(requiredMode, true)
                        updateActionButtonsEnabled()
                        processNextDevice()
                    }
                }
            }
        }
    }

    private fun promptLoginAndResume(
        kind: PendingResumeKind,
        mode: String = activeSlotMode,
        forceReloadLogin: Boolean = true
    ) {
        if (!isUiAlive()) return
        val normMode = normalizePortalMode(mode)
        // Release activeBatchRunning while paused on login so the UI never deadlocks if user cancels or scans anew.
        activeBatchRunning = false
        pendingResumeKind = kind
        pendingResumeMode = normMode
        updateActionButtonsEnabled()
        val targetCheckUrl = when (kind) {
            PendingResumeKind.VEHICLE_PREFLIGHT -> PortalScripts.VEHICLE_MASTER_URL
            else -> PortalScripts.DASHBOARD_URL
        }
        val curSess = sessionFor(normMode)
        curSess.lastStatusText = "Solve CAPTCHA & Login for ${modeLabel(normMode)} — automation resumes right after!"
        setLastStatus("${modeLabel(normMode)} login + CAPTCHA required. Switched to Portal Browser.")
        binding.bottomNav.selectedItemId = R.id.nav_browser
        if (!multiProfileSupported && prefs.deviceMode != normMode) {
            switchPortalSessionTo(normMode, loadSessionUrl = true, fallbackTargetUrl = targetCheckUrl)
        } else {
            val wv = ensureWebViewForMode(normMode, loadInitialUrl = false)
            showWebViewForMode(normMode)
            val cur = wv?.url.orEmpty()
            // Load an authenticated portal route instead of "/" because "/" always shows the login form
            // even when a valid session exists. If the session truly expired, the server redirects to "/".
            if (forceReloadLogin || !cur.contains("vtmscgm.gujarat.gov.in")) {
                wv?.loadUrl(targetCheckUrl)
            }
        }
        Toast.makeText(this, "Enter CAPTCHA & tap Login for ${modeLabel(normMode)}. Automation resumes automatically.", Toast.LENGTH_LONG).show()
    }

    private fun resumePendingWorkflowAfterLogin() {
        val kind = pendingResumeKind
        if (kind == PendingResumeKind.NONE) return
        val wfMode = normalizePortalMode(pendingResumeMode)
        activeSlotMode = wfMode
        pendingResumeKind = PendingResumeKind.NONE
        val expectedDevice = if (kind == PendingResumeKind.DEVICE_QUEUE) pendingDevices.firstOrNull() else null
        activeBatchRunning = (kind == PendingResumeKind.DEVICE_QUEUE && expectedDevice != null) ||
            (kind == PendingResumeKind.VEHICLE_PREFLIGHT && pendingDevices.isNotEmpty())
        updateActionButtonsEnabled()

        runIo(
            onError = { err ->
                runUi {
                    networkRequestInFlight = false
                    clearPendingBatch()
                    val msg = err.message ?: "Portal check error."
                    setLastStatus("Portal check failed: $msg")
                    showErrorDialog("Portal Connection Error", msg)
                }
            }
        ) {
            networkRequestInFlight = true
            val sessionCheck = try {
                fetchUnassignedDevicesUnified(wfMode)
            } finally {
                networkRequestInFlight = false
            }
            val modelCheck = if (sessionCheck.ok && expectedDevice != null) {
                networkRequestInFlight = true
                try {
                    verifyPortalAccountMatchesDevice(wfMode, expectedDevice, useCache = false)
                } finally {
                    networkRequestInFlight = false
                }
            } else if (sessionCheck.ok && kind == PendingResumeKind.VEHICLE_PREFLIGHT) {
                networkRequestInFlight = true
                try {
                    val vProbe = probePortalIdentityBlocking(wfMode, useCache = false)
                    val reqProfile = if (activeDeviceMode == AppPrefs.MODE_TRAXSMART) DetectedPortalProfile.TRAXSMART else DetectedPortalProfile.GPSBULL
                    when {
                        vProbe.sessionExpired -> PortalAccountModelCheck(ok = false, matches = false, sessionExpired = true, message = vProbe.error)
                        vProbe.identity == null -> PortalAccountModelCheck(ok = true, matches = false, message = "Could not verify active profile (${vProbe.error}). Nothing was submitted.")
                        vProbe.identity.detectedProfile != reqProfile -> PortalAccountModelCheck(
                            ok = true,
                            matches = false,
                            accountUser = vProbe.identity.bannerUser,
                            agencyName = vProbe.identity.agencyName,
                            detectedProfile = vProbe.identity.detectedProfile,
                            availableModels = vProbe.identity.availableModels,
                            message = "Logged in as ${vProbe.identity.displayName}, expected ${expectedPortalUser(activeDeviceMode)}.\n\nNothing was submitted."
                        )
                        else -> PortalAccountModelCheck(ok = true, matches = true, detectedProfile = vProbe.identity.detectedProfile, availableModels = vProbe.identity.availableModels)
                    }
                } finally {
                    networkRequestInFlight = false
                }
            } else {
                PortalAccountModelCheck(ok = true, matches = true)
            }
            runUi {
                updateSessionBadge()
                when {
                    sessionCheck.sessionExpired || modelCheck.sessionExpired -> {
                        activeBatchRunning = false
                        pendingResumeKind = kind
                        pendingResumeMode = wfMode
                        updateActionButtonsEnabled()
                        prefs.appendLog("SESSION", "Resume (${modeLabel(wfMode)})", "EXPIRED", sessionCheck.error.ifBlank { modelCheck.message })
                        refreshAuditLogs()
                        setSessionLoggedIn(wfMode, false)
                    }
                    !sessionCheck.ok -> {
                        clearPendingBatch()
                        setLastStatus("Portal check failed: ${sessionCheck.error}")
                        showErrorDialog("Portal Connection Error", sessionCheck.error)
                    }
                    !modelCheck.matches -> {
                        val expectedName = expectedDevice?.modelName.orEmpty().ifBlank { modeLabel(wfMode) }
                        clearPendingBatch()
                        prefs.appendLog("MISMATCH", expectedName, "BLOCKED", modelCheck.message.replace("\n", " | ").take(450))
                        refreshAuditLogs()
                        setLastStatus("Blocked: wrong CGM portal ID logged in (nothing submitted).")
                        binding.bottomNav.selectedItemId = R.id.nav_automation
                        showAccountMismatchDialog(
                            message = modelCheck.message,
                            targetMode = wfMode,
                            offerReLogin = modelCheck.availableModels.isNotEmpty() || modelCheck.accountUser.isNotBlank() || modelCheck.agencyName.isNotBlank()
                        )
                    }
                    else -> {
                        sessionFor(wfMode).lastKeepAliveOkMs = System.currentTimeMillis()
                        setSessionLoggedIn(wfMode, true)
                        updateActionButtonsEnabled()
                        binding.bottomNav.selectedItemId = R.id.nav_automation
                        when (kind) {
                            PendingResumeKind.DEVICE_QUEUE -> processNextDevice()
                            PendingResumeKind.VEHICLE_PREFLIGHT ->
                                runVehiclePreflight(pendingVehicleOnlyImei, pendingVehicleOnlyReg, wfMode = wfMode, deviceMode = activeDeviceMode)
                            PendingResumeKind.NONE -> Unit
                        }
                    }
                }
            }
        }
    }

    private fun clearPendingBatch() {
        pendingDevices.clear()
        activeBatchRunning = false
        pendingResumeKind = PendingResumeKind.NONE
        updateActionButtonsEnabled()
    }

    private fun processNextDevice() {
        val next = pendingDevices.removeFirstOrNull()
        if (next == null) {
            activeBatchRunning = false
            updateActionButtonsEnabled()
            setLastStatus("All queued devices & vehicles completed!")
            return
        }

        if (binding.switchAutoSubmit.isChecked) {
            submitDeviceFast(next)
        } else {
            showDeviceReviewDialog(next)
        }
    }

    private fun showDeviceReviewDialog(dev: DeviceEntry) {
        val networkLabel = if (activeDeviceMode == AppPrefs.MODE_TRAXSMART) "SIM Network      " else "Billing Network  "
        val msg = """
            Device Id / IMEI : ${dev.imei}
            ICCID            : ${dev.iccid}
            Model            : ${dev.modelName}
            Type             : ${dev.typeName}
            Serial No        : (blank)
            IMEI No.         : ${dev.imei}
            $networkLabel: ${dev.billingNetwork}
            E SIM 1          : ${dev.esim1Number} (${dev.esim1ProviderName})
            E SIM 2          : ${dev.esim2Number} (${dev.esim2ProviderName})
            ${if (dev.vehicleReg.isNotEmpty()) "Vehicle Reg      : ${dev.vehicleReg}" else ""}
        """.trimIndent().trim()

        var handled = false
        showManagedDialog(
            onDismiss = {
                if (!handled && activeBatchRunning) {
                    clearPendingBatch()
                }
            }
        ) {
            AlertDialog.Builder(this)
                .setTitle("Verify Device Master")
                .setMessage(msg)
                .setCancelable(false)
                .setPositiveButton("Submit Device") { _, _ ->
                    handled = true
                    submitDeviceFast(dev)
                }
                .setNeutralButton("Skip Device") { _, _ ->
                    handled = true
                    prefs.appendLog("DEVICE", dev.imei, "SKIPPED", "Skipped by user")
                    refreshAuditLogs()
                    runVehiclePreflight(dev.imei, dev.vehicleReg, wfMode = activeSlotMode, deviceMode = activeDeviceMode)
                }
                .setNegativeButton("Stop Batch") { _, _ ->
                    handled = true
                    clearPendingBatch()
                    setLastStatus("Stopped by user.")
                }
                .create()
        }
    }

    private fun submitDeviceFast(dev: DeviceEntry) {
        updateActionButtonsEnabled(forceBusy = true)
        setLastStatus("Submitting Device ${dev.imei}...")

        val wfMode = activeSlotMode
        val devMode = activeDeviceMode
        runIo(
            onError = { err ->
                runUi {
                    networkRequestInFlight = false
                    clearPendingBatch()
                    val msg = err.message ?: "Device submit error."
                    setLastStatus("Device ${dev.imei} error: $msg")
                    showErrorDialog("Device Submission Error", msg)
                }
            }
        ) {
            networkRequestInFlight = true
            val res = try {
                submitDeviceUnified(wfMode, dev)
            } finally {
                networkRequestInFlight = false
            }
            runUi {
                when (res.status) {
                    PortalSubmitResult.Status.SUBMITTED -> {
                        sessionFor(wfMode).lastKeepAliveOkMs = System.currentTimeMillis()
                        prefs.appendLog("DEVICE", dev.imei, "SUBMITTED", res.message)
                        refreshAuditLogs()
                        setLastStatus("Device ${dev.imei} added! Checking Vehicle Master...")
                        Toast.makeText(this, "Device ${dev.imei} added!", Toast.LENGTH_SHORT).show()
                        runVehiclePreflight(dev.imei, dev.vehicleReg, afterDeviceSubmit = true, wfMode = wfMode, deviceMode = devMode)
                    }
                    PortalSubmitResult.Status.ALREADY_EXISTS -> {
                        sessionFor(wfMode).lastKeepAliveOkMs = System.currentTimeMillis()
                        prefs.appendLog("DEVICE", dev.imei, "ALREADY_EXISTS", res.message)
                        refreshAuditLogs()
                        showPersistentAlreadyAddedBanner(
                            "Device Already Added",
                            "IMEI ${dev.imei} — ${res.message}"
                        )
                        setLastStatus("Notice: Device ${dev.imei} already added. Checking Vehicle Master...")
                        runVehiclePreflight(dev.imei, dev.vehicleReg, afterDeviceSubmit = false, wfMode = wfMode, deviceMode = devMode)
                    }
                    PortalSubmitResult.Status.SESSION_EXPIRED -> {
                        pendingDevices.add(0, dev)
                        prefs.appendLog("SESSION", "Device ${dev.imei} (${modeLabel(wfMode)})", "EXPIRED", res.message)
                        refreshAuditLogs()
                        setSessionLoggedIn(wfMode, false)
                        promptLoginAndResume(PendingResumeKind.DEVICE_QUEUE, wfMode)
                    }
                    else -> {
                        clearPendingBatch()
                        prefs.appendLog("DEVICE", dev.imei, "ERROR", res.message)
                        refreshAuditLogs()
                        setLastStatus("Device ${dev.imei} error: ${res.message}")
                        showErrorDialog("Device Submission Error", res.message)
                    }
                }
            }
        }
    }

    private fun runVehiclePreflight(
        imei: String,
        prefilledReg: String,
        afterDeviceSubmit: Boolean = false,
        wfMode: String = prefs.deviceMode,
        deviceMode: String = activeDeviceMode
    ) {
        val normMode = normalizePortalMode(wfMode)
        val normDeviceMode = normalizePortalMode(deviceMode)
        activeSlotMode = normMode
        activeDeviceMode = normDeviceMode
        val cleanImei = imei.trim()
        val cleanReg = prefilledReg.trim()
        if (!GpsBullParser.isValidImei(cleanImei)) {
            clearPendingBatch()
            showErrorDialog("Invalid Device IMEI", "Please enter a valid Device IMEI (7-22 digits).")
            return
        }
        if (cleanReg.isNotEmpty()) {
            val precheck = runCatching {
                GpsBullParser.buildVehicleEntry(
                    cleanReg,
                    cleanImei,
                    rtoMapping,
                    includeOptionalServiceType = normDeviceMode != AppPrefs.MODE_TRAXSMART
                )
            }
            if (precheck.isFailure) {
                clearPendingBatch()
                showErrorDialog(
                    "Invalid Vehicle Input",
                    precheck.exceptionOrNull()?.message ?: "Invalid Vehicle Reg or IMEI"
                )
                return
            }
        }
        pendingVehicleOnlyImei = cleanImei
        pendingVehicleOnlyReg = cleanReg
        updateActionButtonsEnabled(forceBusy = true)
        setLastStatus("Checking IMEI $cleanImei availability in ${modeLabel(normMode)} Vehicle Master...")

        runIo(
            onError = { err ->
                runUi {
                    networkRequestInFlight = false
                    clearPendingBatch()
                    val msg = err.message ?: "Vehicle check error."
                    showErrorDialog("Vehicle Check Failed", msg)
                }
            }
        ) {
            networkRequestInFlight = true
            var devListRes = try {
                fetchUnassignedDevicesUnified(normMode, ensureVehiclePage = true)
            } finally {
                networkRequestInFlight = false
            }
            if (afterDeviceSubmit && devListRes.ok && devListRes.imeiToDeviceSrNo[cleanImei].isNullOrEmpty()) {
                // Retry once after 500ms only if a freshly submitted device hasn't appeared yet.
                runCatching { Thread.sleep(500L) }
                networkRequestInFlight = true
                val retryRes = try {
                    fetchUnassignedDevicesUnified(normMode, ensureVehiclePage = false)
                } finally {
                    networkRequestInFlight = false
                }
                if (retryRes.ok) {
                    devListRes = retryRes
                }
            }
            if (devListRes.sessionExpired) {
                runUi {
                    prefs.appendLog("SESSION", "Vehicle preflight (${modeLabel(normMode)})", "EXPIRED", devListRes.error)
                    refreshAuditLogs()
                    setSessionLoggedIn(normMode, false)
                    promptLoginAndResume(PendingResumeKind.VEHICLE_PREFLIGHT, normMode)
                }
                return@runIo
            }
            if (!devListRes.ok) {
                runUi {
                    clearPendingBatch()
                    showErrorDialog("Vehicle Check Failed", devListRes.error)
                }
                return@runIo
            }
            sessionFor(normMode).lastKeepAliveOkMs = System.currentTimeMillis()

            val deviceSrNoVal = devListRes.imeiToDeviceSrNo[cleanImei]
            if (deviceSrNoVal.isNullOrEmpty()) {
                val msg = "Vehicle is already registered — IMEI $cleanImei is already assigned to another vehicle (not in ${devListRes.imeiToDeviceSrNo.size} unassigned devices). Stopped."
                runUi {
                    clearPendingBatch()
                    prefs.appendLog("VEHICLE", cleanImei, "ALREADY_REGISTERED", msg)
                    refreshAuditLogs()
                    setLastStatus(msg)
                    showPersistentAlreadyAddedBanner("Vehicle Already Registered", msg)
                    showErrorDialog("Vehicle Already Registered", msg)
                }
                return@runIo
            }

            networkRequestInFlight = true
            val depotRes = try {
                ensureDepotMapUnified(normMode, sessionAlreadyVerified = true)
            } finally {
                networkRequestInFlight = false
            }
            if (depotRes.sessionExpired) {
                runUi {
                    prefs.appendLog("SESSION", "District list (${modeLabel(normMode)})", "EXPIRED", depotRes.error)
                    refreshAuditLogs()
                    setSessionLoggedIn(normMode, false)
                    promptLoginAndResume(PendingResumeKind.VEHICLE_PREFLIGHT, normMode)
                }
                return@runIo
            }

            runUi {
                updateActionButtonsEnabled()
                if (!depotRes.ok) {
                    clearPendingBatch()
                    showErrorDialog("District List Error", depotRes.error)
                    return@runUi
                }

                if (pendingVehicleOnlyReg.isEmpty()) {
                    showVehicleRegDialog(
                        prefillImei = cleanImei,
                        allowEditImei = false,
                        headerNote = "IMEI $cleanImei is available!\nFixed Vehicle fields & dates are auto-filled.\nEnter Vehicle Reg No:",
                        title = "Add Vehicle",
                        preloadedDeviceSrNo = deviceSrNoVal,
                        preloadedDepotMap = depotRes.depotMap,
                        preloadedDepotFromFallback = depotRes.fromFallback
                    )
                } else {
                    proceedWithVehicleEntry(
                        vehicleReg = pendingVehicleOnlyReg,
                        imei = cleanImei,
                        deviceSrNoVal = deviceSrNoVal,
                        depotMap = depotRes.depotMap,
                        depotFromFallback = depotRes.fromFallback
                    )
                }
            }
        }
    }

    private fun proceedWithVehicleEntry(
        vehicleReg: String,
        imei: String,
        deviceSrNoVal: String,
        depotMap: Map<String, Pair<String, String>>,
        allowRefreshRetry: Boolean = true,
        depotFromFallback: Boolean = false
    ) {
        val entry = runCatching {
            GpsBullParser.buildVehicleEntry(
                vehicleReg,
                imei,
                rtoMapping,
                includeOptionalServiceType = activeDeviceMode != AppPrefs.MODE_TRAXSMART
            )
        }
            .getOrElse {
                clearPendingBatch()
                showErrorDialog("Invalid Vehicle Input", it.message ?: "Invalid Vehicle Reg or IMEI")
                return
            }

        val resolvedDepot = CgmPortalClient.resolveDepot(entry, depotMap)
        if (resolvedDepot == null) {
            if (allowRefreshRetry) {
                val wfMode = activeSlotMode
                updateActionButtonsEnabled(forceBusy = true)
                setLastStatus("Refreshing live district list for ${entry.districtName} (${entry.rtoCode})...")
                runIo(
                    onError = { err ->
                        runUi {
                            networkRequestInFlight = false
                            clearPendingBatch()
                            showErrorDialog("District Refresh Failed", err.message ?: "Unable to refresh district list.")
                        }
                    }
                ) {
                    networkRequestInFlight = true
                    val refreshed = try {
                        ensureDepotMapUnified(wfMode, sessionAlreadyVerified = true, forceRefresh = true)
                    } finally {
                        networkRequestInFlight = false
                    }
                    runUi {
                        updateActionButtonsEnabled()
                        if (refreshed.ok) {
                            proceedWithVehicleEntry(
                                vehicleReg = vehicleReg,
                                imei = imei,
                                deviceSrNoVal = deviceSrNoVal,
                                depotMap = refreshed.depotMap,
                                allowRefreshRetry = false,
                                depotFromFallback = refreshed.fromFallback
                            )
                        } else {
                            clearPendingBatch()
                            showErrorDialog("District List Error", refreshed.error)
                        }
                    }
                }
                return
            }
            val loadedCount = depotMap.keys.count { it.startsWith("EXACT:") }
            val sourceDesc = if (depotFromFallback) "fallback ($loadedCount cached)" else "live portal ($loadedCount loaded)"
            clearPendingBatch()
            showErrorDialog(
                "District Not Found",
                "District '${entry.districtName}' (${entry.rtoCode}) was not found in the portal list [$sourceDesc].\n\nPlease tap Portal Browser -> Vehicle Master and retry."
            )
            return
        }
        val (depotId, depotDisplay) = resolvedDepot

        if (binding.switchAutoSubmit.isChecked) {
            submitVehicleFast(entry, deviceSrNoVal, depotId, depotDisplay)
        } else {
            showVehicleReviewDialog(entry, deviceSrNoVal, depotId, depotDisplay)
        }
    }

    private fun showVehicleReviewDialog(
        entry: VehicleEntry,
        deviceSrNoVal: String,
        depotId: String,
        depotDisplay: String
    ) {
        val msg = """
            Vehicle Reg       : ${entry.vehicleReg}
            Vehicle Type      : ${entry.vehicleTypeName}
            Device Id (IMEI)  : ${entry.imei}
            Maker Name        : ${entry.makerName}
            Fuel Type         : ${entry.fuelTypeName}
            District (${entry.rtoCode}) : $depotDisplay
            Install Date      : ${entry.installDate}
            Warranty End Date : ${entry.warrantyEndDate}
            Service Type      : ${entry.serviceTypeName}
        """.trimIndent()

        var handled = false
        showManagedDialog(
            onDismiss = {
                if (!handled && activeBatchRunning) {
                    clearPendingBatch()
                }
            }
        ) {
            AlertDialog.Builder(this)
                .setTitle("Verify Vehicle Master")
                .setMessage(msg)
                .setCancelable(false)
                .setPositiveButton("Submit Vehicle") { _, _ ->
                    handled = true
                    submitVehicleFast(entry, deviceSrNoVal, depotId, depotDisplay)
                }
                .setNegativeButton("Skip Vehicle") { _, _ ->
                    handled = true
                    prefs.appendLog("VEHICLE", "${entry.vehicleReg} (${entry.imei})", "SKIPPED", "Skipped by user")
                    refreshAuditLogs()
                    if (activeBatchRunning) {
                        processNextDevice()
                    } else {
                        updateActionButtonsEnabled()
                        setLastStatus("Vehicle skipped.")
                    }
                }
                .create()
        }
    }

    private fun submitVehicleFast(
        entry: VehicleEntry,
        deviceSrNoVal: String,
        depotId: String,
        depotDisplay: String
    ) {
        updateActionButtonsEnabled(forceBusy = true)
        setLastStatus("Submitting Vehicle ${entry.vehicleReg} ($depotDisplay)...")

        val wfMode = activeSlotMode
        runIo(
            onError = { err ->
                runUi {
                    networkRequestInFlight = false
                    clearPendingBatch()
                    val msg = err.message ?: "Vehicle submit error."
                    setLastStatus("Vehicle ${entry.vehicleReg} error: $msg")
                    showErrorDialog("Vehicle Submission Error", msg)
                }
            }
        ) {
            networkRequestInFlight = true
            val res = try {
                submitVehicleUnified(wfMode, entry, deviceSrNoVal, depotId)
            } finally {
                networkRequestInFlight = false
            }
            runUi {
                when (res.status) {
                    PortalSubmitResult.Status.SUBMITTED -> {
                        sessionFor(wfMode).lastKeepAliveOkMs = System.currentTimeMillis()
                        prefs.appendLog("VEHICLE", "${entry.vehicleReg} (${entry.imei})", "SUBMITTED", "$depotDisplay — ${res.message}")
                        refreshAuditLogs()
                        setLastStatus("Vehicle ${entry.vehicleReg} ($depotDisplay) saved!")
                        Toast.makeText(this, "Vehicle ${entry.vehicleReg} saved!", Toast.LENGTH_LONG).show()
                        if (activeBatchRunning) {
                            processNextDevice()
                        } else {
                            updateActionButtonsEnabled()
                        }
                    }
                    PortalSubmitResult.Status.ALREADY_REGISTERED -> {
                        sessionFor(wfMode).lastKeepAliveOkMs = System.currentTimeMillis()
                        clearPendingBatch()
                        prefs.appendLog("VEHICLE", "${entry.vehicleReg} (${entry.imei})", "ALREADY_REGISTERED", res.message)
                        refreshAuditLogs()
                        setLastStatus("Vehicle ${entry.vehicleReg}: ${res.message}")
                        showPersistentAlreadyAddedBanner(
                            "Vehicle Already Added",
                            "${entry.vehicleReg} (IMEI ${entry.imei}): ${res.message}"
                        )
                        showErrorDialog("Vehicle Already Registered", res.message)
                    }
                    PortalSubmitResult.Status.SESSION_EXPIRED -> {
                        pendingVehicleOnlyImei = entry.imei
                        pendingVehicleOnlyReg = entry.vehicleReg
                        prefs.appendLog("SESSION", "Vehicle ${entry.vehicleReg} (${modeLabel(wfMode)})", "EXPIRED", res.message)
                        refreshAuditLogs()
                        setSessionLoggedIn(wfMode, false)
                        promptLoginAndResume(PendingResumeKind.VEHICLE_PREFLIGHT, wfMode)
                    }
                    else -> {
                        clearPendingBatch()
                        prefs.appendLog("VEHICLE", "${entry.vehicleReg} (${entry.imei})", "ERROR", res.message)
                        refreshAuditLogs()
                        setLastStatus("Vehicle ${entry.vehicleReg} error: ${res.message}")
                        showErrorDialog("Vehicle Submission Error", res.message)
                    }
                }
            }
        }
    }

    private fun showVehicleRegDialog(
        prefillImei: String,
        allowEditImei: Boolean,
        headerNote: String,
        title: String = "Add Vehicle",
        preloadedDeviceSrNo: String? = null,
        preloadedDepotMap: Map<String, Pair<String, String>>? = null,
        preloadedDepotFromFallback: Boolean = false
    ) {
        val dialogBinding = DialogVehicleRegBinding.inflate(LayoutInflater.from(this))
        dialogBinding.tvDialogInfo.text = headerNote

        if (allowEditImei) {
            dialogBinding.tilDialogImei.visibility = View.VISIBLE
            dialogBinding.etDialogImei.setText(prefillImei)
        } else {
            dialogBinding.tilDialogImei.visibility = View.GONE
        }

        val updatePreview = {
            val reg = dialogBinding.etVehicleReg.text?.toString().orEmpty()
            val preview = runCatching {
                val info = rtoMapping.resolveFromReg(reg)
                val dates = GpsBullParser.computeInstallAndWarrantyDates()
                "${info.rtoCode} -> ${info.district} | Install: ${dates.installDate} | Warranty: ${dates.warrantyEndDate}"
            }.getOrElse {
                if (reg.isBlank()) "Enter registration like GJ16UU5529" else it.message.orEmpty()
            }
            dialogBinding.tvDistrictPreview.text = preview
        }

        updatePreview()
        dialogBinding.etVehicleReg.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updatePreview()
            }
        })

        var handled = false
        showManagedDialog(
            onDismiss = {
                if (!handled && activeBatchRunning) {
                    clearPendingBatch()
                }
            }
        ) {
            val dlg = AlertDialog.Builder(this)
                .setTitle(title)
                .setView(dialogBinding.root)
                .setCancelable(false)
                .setPositiveButton("Continue", null)
                .setNegativeButton("Skip") { _, _ ->
                    handled = true
                    if (activeBatchRunning) {
                        processNextDevice()
                    } else {
                        updateActionButtonsEnabled()
                        setLastStatus("Vehicle skipped.")
                    }
                }
                .create()
            dlg.setOnShowListener {
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val regRaw = dialogBinding.etVehicleReg.text?.toString().orEmpty().trim()
                    val imeiRaw = if (allowEditImei) {
                        dialogBinding.etDialogImei.text?.toString().orEmpty().trim()
                    } else {
                        prefillImei.trim()
                    }
                    dialogBinding.etVehicleReg.error = null
                    dialogBinding.etDialogImei.error = null

                    if (allowEditImei && !GpsBullParser.isValidImei(imeiRaw)) {
                        dialogBinding.etDialogImei.error = "Enter valid IMEI (7-22 digits)"
                        dialogBinding.etDialogImei.requestFocus()
                        return@setOnClickListener
                    }

                    val validated = runCatching {
                        GpsBullParser.buildVehicleEntry(
                            regRaw,
                            imeiRaw,
                            rtoMapping,
                            includeOptionalServiceType = activeDeviceMode != AppPrefs.MODE_TRAXSMART
                        )
                    }.getOrElse { err ->
                        dialogBinding.etVehicleReg.error = err.message ?: "Enter valid Vehicle Reg No"
                        dialogBinding.etVehicleReg.requestFocus()
                        return@setOnClickListener
                    }

                    handled = true
                    dlg.dismiss()
                    if (preloadedDeviceSrNo != null && preloadedDepotMap != null) {
                        proceedWithVehicleEntry(
                            validated.vehicleReg,
                            validated.imei,
                            preloadedDeviceSrNo,
                            preloadedDepotMap,
                            depotFromFallback = preloadedDepotFromFallback
                        )
                    } else {
                        runVehiclePreflight(validated.imei, validated.vehicleReg)
                    }
                }
            }
            dlg
        }
    }

    private fun triggerKeepAlivePing(quiet: Boolean) {
        if (networkRequestInFlight || isActivityClosing) return
        if (!keepAliveInFlight.compareAndSet(false, true)) return
        val modesToPing = listOf(AppPrefs.MODE_GPSBULL, AppPrefs.MODE_TRAXSMART)
            .filter { sessionFor(it).isLoggedIn }
        if (modesToPing.isEmpty()) {
            keepAliveInFlight.set(false)
            return
        }
        val scheduled = runIo {
            try {
                // Lightweight single GET per logged-in profile — keeps BOTH Bull & TraxSmart sessions alive!
                val visible = isActivityVisible
                for (m in modesToPing) {
                    if (isActivityClosing || networkRequestInFlight) break
                    val epochAtStart = sessionFor(m).sessionEpoch.get()
                    val canUseWebView = visible && (multiProfileSupported || m == prefs.deviceMode)
                    val res = if (canUseWebView) {
                        val wvRes = webViewSameOriginFetch(m, "/VehicleMaster/GetDeviceIdList", "GET", null, ajax = true, timeoutMs = 10_000L)
                        if (wvRes.available && wvRes.status > 0) {
                            if (wvRes.sessionExpired) {
                                com.ddr.cgmautomation.network.UnassignedDevicesResult(
                                    ok = false,
                                    sessionExpired = true,
                                    error = formatWebFetchError("Keep-alive expired (${modeLabel(m)})", wvRes)
                                )
                            } else {
                                CgmPortalClient.parseUnassignedDevicesJson(wvRes.status, wvRes.body)
                            }
                        } else {
                            CgmPortalClient.pingKeepAlive(
                                userAgent = webUserAgent,
                                mode = m,
                                cookieManager = cookieManagerForMode(m),
                                useGlobalCookieManager = useGlobalCookieManagerForMode(m)
                            )
                        }
                    } else {
                        CgmPortalClient.pingKeepAlive(
                            userAgent = webUserAgent,
                            mode = m,
                            cookieManager = cookieManagerForMode(m),
                            useGlobalCookieManager = useGlobalCookieManagerForMode(m)
                        )
                    }
                    val stillCurrent = sessionFor(m).sessionEpoch.get() == epochAtStart && sessionFor(m).isLoggedIn
                    if (stillCurrent && res.ok) {
                        sessionFor(m).lastKeepAliveOkMs = System.currentTimeMillis()
                    }
                    runUi {
                        if (sessionFor(m).sessionEpoch.get() != epochAtStart || !sessionFor(m).isLoggedIn) {
                            return@runUi
                        }
                        if (res.ok) {
                            setSessionLoggedIn(m, true)
                        } else if (res.sessionExpired && canUseWebView && !networkRequestInFlight) {
                            setSessionLoggedIn(m, false)
                            prefs.appendLog("SESSION", "Keep-alive (${modeLabel(m)})", "EXPIRED", res.error)
                            refreshAuditLogs()
                            if (!quiet && m == prefs.deviceMode) {
                                setLastStatus("${modeLabel(m)} session expired — open Portal Browser to solve CAPTCHA.")
                            }
                        }
                    }
                }
            } finally {
                keepAliveInFlight.set(false)
            }
        }
        if (!scheduled) {
            keepAliveInFlight.set(false)
        }
    }

    private fun readClipboardText(): String {
        val clip = runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.primaryClip
        }.getOrNull()
        return if (clip != null && clip.itemCount > 0) {
            runCatching { clip.getItemAt(0)?.coerceToText(this)?.toString().orEmpty() }.getOrDefault("")
        } else {
            ""
        }
    }

    private fun copyParsedSimsToClipboard() {
        val text: String
        val msg: String
        if (isTraxSmartMode()) {
            val sim = lastVentelResult
            if (sim == null || !sim.ok) {
                Toast.makeText(this, "Fetch Ventel SIM details first", Toast.LENGTH_SHORT).show()
                return
            }
            text = "${sim.primaryMsisdn}\n${sim.fallbackMsisdn}"
            msg = "Copied SIM 1 & SIM 2: ${sim.primaryMsisdn}, ${sim.fallbackMsisdn}"
        } else {
            val rawText = binding.etGpsBullInput.text?.toString().orEmpty()
            val parsed = runCatching { GpsBullParser.parseDevices(rawText) }
            if (parsed.isFailure) {
                Toast.makeText(
                    this,
                    parsed.exceptionOrNull()?.message ?: "Paste valid GPSBull details first",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            val devices = parsed.getOrThrow()
            text = GpsBullParser.formatSimSequence(devices)
            if (text.isBlank()) {
                Toast.makeText(this, "No SIM numbers found to copy", Toast.LENGTH_SHORT).show()
                return
            }
            msg = if (devices.size == 1) {
                "Copied SIM 1 & SIM 2: ${devices[0].esim1Number}, ${devices[0].esim2Number}"
            } else {
                "Copied ${devices.size * 2} SIM numbers in sequence!"
            }
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("CGM SIM Numbers", text))
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun setSessionLoggedIn(mode: String, loggedIn: Boolean) {
        sessionFor(mode).isLoggedIn = loggedIn
        updateSessionBadge()
    }

    private fun formatSlotBadge(mode: String): String {
        val shortTag = if (mode == AppPrefs.MODE_TRAXSMART) "Trax" else "Bull"
        val sess = sessionFor(mode)
        if (!sess.isLoggedIn) return "$shortTag: Logged Out"
        if (sess.probeInFlight.get()) return "$shortTag: Checking..."
        val id = sess.detectedIdentity
        val expected = if (mode == AppPrefs.MODE_TRAXSMART) DetectedPortalProfile.TRAXSMART else DetectedPortalProfile.GPSBULL
        return when {
            id == null || id.detectedProfile == DetectedPortalProfile.UNKNOWN -> "$shortTag: Unverified"
            id.detectedProfile == expected -> "$shortTag: ${id.displayName} ✓"
            else -> "$shortTag: WRONG (${id.displayName})!"
        }
    }

    private fun updateSessionBadge() {
        val activeMode = prefs.deviceMode
        val activeSess = sessionFor(activeMode)
        val activeExpected = if (activeMode == AppPrefs.MODE_TRAXSMART) DetectedPortalProfile.TRAXSMART else DetectedPortalProfile.GPSBULL
        val activeProfile = activeSess.detectedIdentity?.detectedProfile
        val hasMismatch = bullSession.isLoggedIn && bullSession.detectedIdentity?.let {
            it.detectedProfile == DetectedPortalProfile.TRAXSMART || it.detectedProfile == DetectedPortalProfile.CONFLICT
        } == true || traxSession.isLoggedIn && traxSession.detectedIdentity?.let {
            it.detectedProfile == DetectedPortalProfile.GPSBULL || it.detectedProfile == DetectedPortalProfile.CONFLICT
        } == true

        val badgeText = "${formatSlotBadge(AppPrefs.MODE_GPSBULL)}  |  ${formatSlotBadge(AppPrefs.MODE_TRAXSMART)}"
        val colorRes = when {
            hasMismatch -> R.color.cgm_error
            activeSess.isLoggedIn && activeProfile == activeExpected -> R.color.cgm_success
            else -> R.color.cgm_warning
        }
        binding.tvSessionBadge.setTextColor(getColor(colorRes))
        binding.tvSessionBadge.text = badgeText
    }

    private fun updateActionButtonsEnabled(forceBusy: Boolean = false) {
        val enabled = !forceBusy && !(activeBatchRunning || traxLookupInFlight || networkRequestInFlight)
        binding.btnStartWorkflow.isEnabled = enabled
        binding.btnModeGpsBull.isEnabled = enabled
        binding.btnModeTraxSmart.isEnabled = enabled
        binding.btnTraxFetchVentel.isEnabled = !traxLookupInFlight
        binding.btnAutoLoginBull.isEnabled = enabled
        binding.btnAutoLoginTrax.isEnabled = enabled
        binding.btnBrowserLoginBull.isEnabled = enabled
        binding.btnBrowserLoginTrax.isEnabled = enabled
        binding.btnVerifyProfiles.isEnabled = enabled
    }

    private fun getAppVersionName(): String {
        return runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "3.8.0"
        }.getOrDefault("3.8.0")
    }

    private fun checkKillSwitchAsync(force: Boolean, userInitiated: Boolean) {
        if (isActivityClosing) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastKillSwitchCheckMs) < KILL_SWITCH_MIN_INTERVAL_MS) return
        if (!killSwitchInFlight.compareAndSet(false, true)) return
        lastKillSwitchCheckMs = now

        if (userInitiated) {
            runUi {
                binding.btnKillSwitchRetry.isEnabled = false
                binding.tvKillSwitchStatus.setTextColor(getColor(R.color.cgm_muted))
                binding.tvKillSwitchStatus.text = "Checking remote status..."
            }
        }

        val currentVersion = getAppVersionName()
        val persistedLocked = prefs.killSwitchLocked
        val persistedTitle = prefs.killSwitchTitle
        val persistedMessage = prefs.killSwitchMessage
        val persistedShowUninstall = prefs.killSwitchShowUninstall
        val persistedGrace = prefs.killSwitchOfflineGraceHours
        val lastOkMs = prefs.killSwitchLastOkMs

        val scheduled = runUpdateIo {
            try {
                val decision = KillSwitchManager.checkRemote(
                    currentVersion = currentVersion,
                    persistedLocked = persistedLocked,
                    persistedTitle = persistedTitle,
                    persistedMessage = persistedMessage,
                    persistedShowUninstall = persistedShowUninstall,
                    persistedGraceHours = persistedGrace,
                    lastOkCheckMs = lastOkMs
                )
                runUi {
                    if (decision.fromServer) {
                        prefs.killSwitchLastOkMs = System.currentTimeMillis()
                        prefs.killSwitchOfflineGraceHours = decision.offlineGraceHours
                    }
                    when (decision.status) {
                        KillSwitchDecision.Status.LOCKED -> {
                            prefs.saveKillSwitchLockState(
                                locked = true,
                                title = decision.title,
                                message = decision.message,
                                showUninstall = decision.showUninstallButton,
                                offlineGraceHours = decision.offlineGraceHours
                            )
                            val statusNote = if (decision.wipeData) {
                                "Saved logins, tokens, cookies and logs were cleared."
                            } else if (persistedLocked && !decision.fromServer) {
                                "Offline — app remains disabled until admin re-enables it."
                            } else {
                                "App access is currently blocked."
                            }
                            applyKillSwitchLock(
                                title = decision.title,
                                message = decision.message,
                                showUninstall = decision.showUninstallButton,
                                performWipe = decision.wipeData,
                                statusText = statusNote
                            )
                        }
                        KillSwitchDecision.Status.OFFLINE_LOCKED -> {
                            applyKillSwitchLock(
                                title = decision.title,
                                message = decision.message,
                                showUninstall = false,
                                performWipe = false,
                                statusText = "No local data was deleted. Reconnect and retry."
                            )
                        }
                        KillSwitchDecision.Status.ALLOWED -> {
                            if (decision.wipeData) {
                                performFullLocalWipe()
                            }
                            if (killSwitchActive || prefs.killSwitchLocked) {
                                unlockFromKillSwitch(decision.offlineGraceHours)
                            }
                        }
                    }
                }
            } finally {
                killSwitchInFlight.set(false)
                runUi {
                    binding.btnKillSwitchRetry.isEnabled = true
                }
            }
        }
        if (!scheduled) {
            killSwitchInFlight.set(false)
            runUi {
                binding.btnKillSwitchRetry.isEnabled = true
            }
        }
    }

    private fun applyKillSwitchLock(
        title: String,
        message: String,
        showUninstall: Boolean,
        performWipe: Boolean,
        statusText: String
    ) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
        killSwitchActive = true
        abortPendingFetches("App disabled by admin.")
        completeSilentNav(errorMsg = "App disabled by admin.")
        dismissActiveDialogSafely()
        clearPendingBatch()

        if (performWipe) {
            performFullLocalWipe()
        }

        binding.mainContentRoot.visibility = View.GONE
        binding.layoutKillSwitchOverlay.visibility = View.VISIBLE
        binding.layoutKillSwitchOverlay.bringToFront()
        binding.tvKillSwitchTitle.text = title.ifBlank { KillSwitchManager.DEFAULT_DISABLED_TITLE }
        binding.tvKillSwitchMessage.text = message.ifBlank { KillSwitchManager.DEFAULT_DISABLED_MESSAGE }
        binding.tvKillSwitchStatus.setTextColor(getColor(if (performWipe) R.color.cgm_error else R.color.cgm_muted))
        binding.tvKillSwitchStatus.text = statusText
        binding.btnKillSwitchUninstall.visibility = if (showUninstall) View.VISIBLE else View.GONE
        binding.btnKillSwitchRetry.isEnabled = true
    }

    private fun unlockFromKillSwitch(offlineGraceHours: Int) {
        killSwitchActive = false
        prefs.saveKillSwitchLockState(
            locked = false,
            title = "",
            message = "",
            showUninstall = true,
            offlineGraceHours = offlineGraceHours
        )
        binding.layoutKillSwitchOverlay.visibility = View.GONE
        binding.mainContentRoot.visibility = View.VISIBLE
        loadPortalLoginsIntoUi()
        loadVentelSettingsIntoUi()
        binding.etGithubToken.setText(prefs.githubToken)
        binding.switchAutoSubmit.isChecked = prefs.autoSubmit
        refreshAuditLogs()
        ensureWebViewForMode(prefs.deviceMode, loadInitialUrl = true)
        showWebViewForMode(prefs.deviceMode)
        updateSessionBadge()
        Toast.makeText(this, "App re-enabled by admin.", Toast.LENGTH_SHORT).show()
    }

    private fun performFullLocalWipe() {
        traxLookupSeq.incrementAndGet()
        traxLookupInFlight = false
        pendingQuickLoginMode = null
        lastVentelResult = null

        // Clear all UI fields so no sensitive text stays in memory or view state.
        binding.etGpsBullInput.setText("")
        binding.etLookupImei.setText("")
        binding.etTraxImei.setText("")
        binding.etTraxIccid.setText("")
        binding.etVehicleRegMain.setText("")
        binding.etPortalUserBull.setText("")
        binding.etPortalPassBull.setText("")
        binding.etPortalUserTrax.setText("")
        binding.etPortalPassTrax.setText("")
        binding.etVentelPhone1.setText("")
        binding.etVentelPass1.setText("")
        binding.etVentelPhone2.setText("")
        binding.etVentelPass2.setText("")
        binding.etGithubToken.setText("")
        binding.tvAuditLogs.text = "Cleared."

        // Destroy all WebViews and wipe cookies, cache, history, and WebStorage across all profiles.
        val profileNames = listOf(bullSession.profileName, traxSession.profileName)
        allLiveWebViews().forEach { wv ->
            runCatching {
                wv.stopLoading()
                wv.clearCache(true)
                wv.clearHistory()
                @Suppress("DEPRECATION")
                wv.clearFormData()
                wv.removeJavascriptInterface("__cgmBridge")
                wv.webChromeClient = null
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            }
        }
        listOf(bullSession, traxSession).forEach { s ->
            s.webView = null
            s.cookieManager = null
            s.sessionEpoch.incrementAndGet()
            s.isLoggedIn = false
            s.detectedIdentity = null
            s.lastKeepAliveOkMs = 0L
            s.lastMainFrameError = ""
        }
        sharedFallbackWebView = null

        runCatching { WebStorage.getInstance().deleteAllData() }
        runCatching {
            CookieManager.getInstance().apply {
                removeAllCookies(null)
                flush()
            }
        }
        if (multiProfileSupported) {
            profileNames.forEach { name ->
                runCatching {
                    val store = ProfileStore.getInstance()
                    store.getProfile(name)?.let { profile ->
                        runCatching {
                            profile.cookieManager.removeAllCookies(null)
                            profile.cookieManager.flush()
                        }
                        runCatching { profile.webStorage.deleteAllData() }
                    }
                    store.deleteProfile(name)
                }
            }
        }

        CgmPortalClient.clearSessionCaches(AppPrefs.MODE_GPSBULL)
        CgmPortalClient.clearSessionCaches(AppPrefs.MODE_TRAXSMART)
        prefs.wipeAllSensitiveData()
        clearLegacyAlreadyAddedNotifications()
    }

    private fun launchAppUninstallPrompt() {
        val opened = runCatching {
            startActivity(KillSwitchManager.buildUninstallIntent(packageName))
        }.isSuccess
        if (!opened) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            }
        }
    }

    private fun checkForUpdatesAutomatically() {
        if (hasAutoCheckedUpdate || !isUiAlive() || killSwitchActive || prefs.killSwitchLocked) return
        hasAutoCheckedUpdate = true
        val token = prefs.githubToken
        val currentVersion = getAppVersionName()

        runUpdateIo {
            val info = UpdateManager.checkForUpdates(currentVersion, token)
            runUi {
                if (info.status == UpdateInfo.Status.UPDATE_AVAILABLE || info.status == UpdateInfo.Status.UP_TO_DATE) {
                    binding.tvUpdateStatus.text = info.message
                }
                if (info.status == UpdateInfo.Status.UPDATE_AVAILABLE &&
                    !hasShownAutoUpdateDialog &&
                    activeDialog == null &&
                    !activeBatchRunning
                ) {
                    hasShownAutoUpdateDialog = true
                    showUpdateAvailableDialog(info, token)
                }
            }
        }
    }

    private fun checkForUpdatesFromUi() {
        val token = binding.etGithubToken.text?.toString().orEmpty().trim()
        prefs.githubToken = token
        val currentVersion = getAppVersionName()

        binding.btnCheckUpdates.isEnabled = false
        binding.tvUpdateStatus.text = "Checking for updates..."

        runUpdateIo(
            onError = { err ->
                runUi {
                    binding.btnCheckUpdates.isEnabled = true
                    val msg = err.message ?: "Unable to check updates."
                    binding.tvUpdateStatus.text = msg
                    showErrorDialog("Update Check Failed", msg)
                }
            }
        ) {
            val info = UpdateManager.checkForUpdates(currentVersion, token)
            runUi {
                binding.btnCheckUpdates.isEnabled = true
                binding.tvUpdateStatus.text = info.message
                when (info.status) {
                    UpdateInfo.Status.UPDATE_AVAILABLE -> showUpdateAvailableDialog(info, token)
                    UpdateInfo.Status.UP_TO_DATE ->
                        Toast.makeText(this, info.message, Toast.LENGTH_SHORT).show()
                    UpdateInfo.Status.MANUAL_BROWSER_NEEDED -> {
                        showManagedDialog {
                            AlertDialog.Builder(this)
                                .setTitle("Check for Updates")
                                .setMessage(info.message)
                                .setPositiveButton("Open GitHub Releases") { _, _ ->
                                    openExternalUrl(UpdateManager.GITHUB_RELEASES_WEB_URL)
                                }
                                .setNegativeButton("Close", null)
                                .create()
                        }
                    }
                    UpdateInfo.Status.ERROR ->
                        showErrorDialog("Update Check Failed", info.message)
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(info: UpdateInfo, token: String) {
        val dialogBinding = DialogUpdateAvailableBinding.inflate(LayoutInflater.from(this))
        dialogBinding.tvUpdateDialogTitle.text = "New Update Available"
        dialogBinding.tvUpdateDialogVersions.text = "v${info.latestVersion} available (current v${info.currentVersion})"
        dialogBinding.tvUpdateDialogSource.text = "A new version is available from ${info.source.ifBlank { "GitHub Release" }}."
        dialogBinding.tvUpdateDialogNotes.text = info.releaseNotes
            .trim()
            .take(1000)
            .ifEmpty { "Bug fixes, speed improvements, and stability updates." }

        val dialogClosed = AtomicBoolean(false)
        showManagedDialog(
            onDismiss = {
                dialogClosed.set(true)
                if (isUiAlive()) {
                    binding.btnCheckUpdates.isEnabled = true
                }
            }
        ) {
            val dlg = AlertDialog.Builder(this)
                .setView(dialogBinding.root)
                .setCancelable(true)
                .create()

            dialogBinding.btnUpdateClose.setOnClickListener {
                dialogClosed.set(true)
                dlg.dismiss()
            }

            dialogBinding.btnUpdateNow.setOnClickListener {
                dialogBinding.btnUpdateNow.isEnabled = false
                dialogBinding.pbUpdateDownload.visibility = View.VISIBLE
                dialogBinding.pbUpdateDownload.isIndeterminate = true
                dialogBinding.pbUpdateDownload.progress = 0
                dialogBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                dialogBinding.tvUpdateDialogProgress.setTextColor(getColor(R.color.cgm_muted))
                dialogBinding.tvUpdateDialogProgress.text = "Downloading v${info.latestVersion}..."
                binding.tvUpdateStatus.text = "Downloading v${info.latestVersion}..."
                binding.btnCheckUpdates.isEnabled = false

                val appCtx = applicationContext
                runUpdateIo(
                    onError = { err ->
                        runUi {
                            binding.btnCheckUpdates.isEnabled = true
                            if (!dialogClosed.get() && dlg.isShowing) {
                                dialogBinding.btnUpdateNow.isEnabled = true
                                dialogBinding.pbUpdateDownload.visibility = View.GONE
                                val msg = err.message ?: "Unable to download APK"
                                dialogBinding.tvUpdateDialogProgress.setTextColor(getColor(R.color.cgm_error))
                                dialogBinding.tvUpdateDialogProgress.text = "Download failed: $msg"
                                binding.tvUpdateStatus.text = "Download failed: $msg"
                            }
                        }
                    }
                ) {
                    val dl = runCatching {
                        UpdateManager.downloadApkFile(appCtx, info.downloadUrl, token) { pct ->
                            runUi {
                                if (!dialogClosed.get() && dlg.isShowing) {
                                    dialogBinding.pbUpdateDownload.isIndeterminate = false
                                    dialogBinding.pbUpdateDownload.progress = pct
                                    dialogBinding.tvUpdateDialogProgress.text = "Downloading v${info.latestVersion}... $pct%"
                                }
                            }
                        }
                    }
                    runUi {
                        binding.btnCheckUpdates.isEnabled = true
                        if (dialogClosed.get() || !dlg.isShowing) return@runUi
                        dl.onSuccess { file ->
                            if (!UpdateManager.canInstallPackages(appCtx)) {
                                binding.tvUpdateStatus.text = "Allow \"Install unknown apps\" permission, then tap Update Now again."
                                dialogClosed.set(true)
                                dlg.dismiss()
                                showManagedDialog {
                                    AlertDialog.Builder(this)
                                        .setTitle("Install Permission Required")
                                        .setMessage("Please allow installing unknown apps for CGM Automation to install v${info.latestVersion}.")
                                        .setPositiveButton("Open Settings") { _, _ ->
                                            runCatching { UpdateManager.openInstallPermissionSettings(appCtx) }
                                        }
                                        .setNegativeButton("Close", null)
                                        .create()
                                }
                                return@onSuccess
                            }
                            binding.tvUpdateStatus.text = "Downloaded v${info.latestVersion}. Launching installer..."
                            dialogClosed.set(true)
                            dlg.dismiss()
                            runCatching { UpdateManager.launchApkInstaller(appCtx, file) }
                                .onFailure { showErrorDialog("Installer Error", it.message ?: "Unable to launch APK installer") }
                        }.onFailure { err ->
                            dialogBinding.btnUpdateNow.isEnabled = true
                            dialogBinding.pbUpdateDownload.visibility = View.GONE
                            dialogBinding.tvUpdateDialogProgress.setTextColor(getColor(R.color.cgm_error))
                            dialogBinding.tvUpdateDialogProgress.text = "Download failed: ${err.message ?: "Unable to download APK"}"
                            binding.tvUpdateStatus.text = "Download failed: ${err.message}"
                        }
                    }
                }
            }
            dlg
        }
    }

    private fun parseJsJsonResult(raw: String?): JSONObject {
        if (raw.isNullOrBlank() || raw == "null") return JSONObject()
        return runCatching {
            val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"")) {
                JSONObject("{\"v\":$raw}").optString("v", "{}")
            } else {
                raw
            }
            JSONObject(unquoted)
        }.getOrElse { JSONObject() }
    }

    private fun shortUrl(url: String?): String {
        if (url.isNullOrBlank()) return "portal"
        return url.removePrefix("https://vtmscgm.gujarat.gov.in").ifEmpty { "/" }
    }

    private fun updateBrowserStatus(text: String) {
        binding.tvBrowserStatus.text = text
    }

    private fun setLastStatus(text: String) {
        binding.tvLastStatus.text = text
    }

    private fun refreshAuditLogs() {
        binding.tvAuditLogs.text = prefs.formatLogsText()
    }

    private fun clearLegacyAlreadyAddedNotifications() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val nmc = NotificationManagerCompat.from(this)
            for (id in 2001..2010) {
                nmc.cancel(id)
            }
            nm?.deleteNotificationChannel(LEGACY_ALERT_CHANNEL_ID)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSwipeToDismissAlertBanner() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var dragging = false
        binding.persistentAlertBanner.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    dragging = false
                    v.animate().cancel()
                    handler.removeCallbacks(hideAlertBannerRunnable)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    if (!dragging && abs(dx) > touchSlop) {
                        dragging = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        val width = v.width.coerceAtLeast(1).toFloat()
                        v.translationX = dx
                        v.alpha = (1f - abs(dx) / (width * 0.8f)).coerceIn(0f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    val dx = event.rawX - downX
                    val width = v.width.coerceAtLeast(1).toFloat()
                    if (dragging && abs(dx) > width * 0.25f) {
                        val targetX = if (dx >= 0f) width else -width
                        v.animate()
                            .translationX(targetX)
                            .alpha(0f)
                            .setDuration(180L)
                            .withEndAction { dismissTopAlertBanner() }
                            .start()
                    } else {
                        if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                            v.performClick()
                        }
                        v.animate()
                            .translationX(0f)
                            .alpha(1f)
                            .setDuration(150L)
                            .start()
                        handler.removeCallbacks(hideAlertBannerRunnable)
                        handler.postDelayed(hideAlertBannerRunnable, ALERT_BANNER_TIMEOUT_MS)
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun dismissTopAlertBanner() {
        handler.removeCallbacks(hideAlertBannerRunnable)
        binding.persistentAlertBanner.animate().cancel()
        binding.persistentAlertBanner.visibility = View.GONE
        binding.persistentAlertBanner.translationX = 0f
        binding.persistentAlertBanner.alpha = 1f
        persistentAlertItems.clear()
    }

    private fun showPersistentAlreadyAddedBanner(title: String, detail: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$ts] $title: $detail"
        if (persistentAlertItems.firstOrNull()?.endsWith("$title: $detail") != true) {
            persistentAlertItems.add(0, entry)
        }
        if (persistentAlertItems.size > 10) {
            persistentAlertItems.subList(10, persistentAlertItems.size).clear()
        }
        binding.tvPersistentAlertTitle.text = if (persistentAlertItems.size == 1) {
            "Notice: Already Added in CGM (swipe to dismiss)"
        } else {
            "Notices: Already Added in CGM (${persistentAlertItems.size}) — swipe to dismiss"
        }
        binding.tvPersistentAlertBody.text = persistentAlertItems.joinToString("\n")
        handler.removeCallbacks(hideAlertBannerRunnable)
        binding.persistentAlertBanner.animate().cancel()
        binding.persistentAlertBanner.translationX = 0f
        binding.persistentAlertBanner.alpha = 1f
        binding.persistentAlertBanner.visibility = View.VISIBLE
        handler.postDelayed(hideAlertBannerRunnable, ALERT_BANNER_TIMEOUT_MS)
    }

    private fun isUiAlive(): Boolean = !isActivityClosing && !isFinishing && !isDestroyed

    private inline fun runUi(crossinline block: () -> Unit) {
        if (!isUiAlive()) return
        runOnUiThread {
            if (!isUiAlive()) return@runOnUiThread
            block()
        }
    }

    private fun runIo(
        onError: ((Throwable) -> Unit)? = null,
        task: () -> Unit
    ): Boolean {
        if (isActivityClosing || ioExecutor.isShutdown) {
            onError?.invoke(IllegalStateException("App is closing."))
            return false
        }
        return runCatching {
            ioExecutor.execute {
                if (isActivityClosing) return@execute
                try {
                    task()
                } catch (err: Throwable) {
                    onError?.invoke(err)
                }
            }
        }.onFailure { err ->
            onError?.invoke(err)
        }.isSuccess
    }

    private fun runUpdateIo(
        onError: ((Throwable) -> Unit)? = null,
        task: () -> Unit
    ): Boolean {
        if (isActivityClosing || updateExecutor.isShutdown) {
            onError?.invoke(IllegalStateException("App is closing."))
            return false
        }
        return runCatching {
            updateExecutor.execute {
                if (isActivityClosing) return@execute
                try {
                    task()
                } catch (err: Throwable) {
                    onError?.invoke(err)
                }
            }
        }.onFailure { err ->
            onError?.invoke(err)
        }.isSuccess
    }

    private fun dismissActiveDialogSafely() {
        runCatching { activeJsResult?.cancel() }
        activeJsResult = null
        runCatching { activeDialog?.dismiss() }
        activeDialog = null
    }

    private fun showManagedDialog(
        jsResult: JsResult? = null,
        onDismiss: (() -> Unit)? = null,
        builder: () -> AlertDialog
    ) {
        if (!isUiAlive()) {
            runCatching { jsResult?.cancel() }
            return
        }
        dismissActiveDialogSafely()
        val dlg = runCatching { builder() }.getOrNull()
        if (dlg == null) {
            runCatching { jsResult?.cancel() }
            return
        }
        activeJsResult = jsResult
        activeDialog = dlg
        dlg.setOnDismissListener {
            if (activeJsResult === jsResult && jsResult != null) {
                runCatching { jsResult.cancel() }
                activeJsResult = null
            }
            if (activeDialog === dlg) {
                activeDialog = null
            }
            onDismiss?.invoke()
        }
        runCatching { dlg.show() }.onFailure {
            if (jsResult != null) {
                runCatching { jsResult.cancel() }
                activeJsResult = null
            }
            activeDialog = null
        }
    }

    private fun openExternalUrl(url: String) {
        val parsed = runCatching { Uri.parse(url) }.getOrNull()
        if (parsed == null || !parsed.scheme.equals("https", ignoreCase = true)) {
            showErrorDialog("Blocked Link", "Only HTTPS links can be opened.")
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, parsed))
        }.onFailure {
            showErrorDialog("Open Link Failed", "No browser app found to open:\n$url")
        }
    }

    private fun launchGpsBullBotLookup() {
        val rawImei = binding.etLookupImei.text?.toString().orEmpty().trim()
        if (!GpsBullParser.isValidImei(rawImei)) {
            binding.etLookupImei.error = "Enter valid IMEI (7-22 digits)"
            binding.etLookupImei.requestFocus()
            return
        }
        binding.etLookupImei.error = null
        val url = runCatching { GpsBullBotMatcher.buildWhatsAppLookupUrl(rawImei) }.getOrElse { err ->
            binding.etLookupImei.error = err.message ?: "Invalid IMEI"
            return
        }

        Toast.makeText(this, "Copy the GPSBull AI reply and tap Paste here.", Toast.LENGTH_LONG).show()

        val uri = Uri.parse(url)
        val openedBiz = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(GpsBullBotMatcher.WHATSAPP_BUSINESS_PACKAGE))
        }.isSuccess
        if (openedBiz) return

        val openedStd = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(GpsBullBotMatcher.WHATSAPP_STANDARD_PACKAGE))
        }.isSuccess
        if (openedStd) return

        openExternalUrl(url)
    }

    private fun showErrorDialog(title: String, message: String) {
        showManagedDialog {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK", null)
                .create()
        }
    }

    private fun enableIpv4ProxyAndReload(mode: String, targetUrl: String) {
        val normMode = normalizePortalMode(mode)
        if (ipv4RelayApplied || !isUiAlive()) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            updateBrowserStatus("IPv4 proxy override not supported by this WebView.")
            return
        }
        val safeTarget = if (CgmPortalClient.isAllowedPortalUrl(targetUrl)) targetUrl else PortalScripts.BASE_URL
        ipv4RelayApplied = true
        updateBrowserStatus("Switching WebView to direct IPv4 tunnel...")

        runIo {
            runCatching {
                val port = Ipv4TunnelProxy.ensureStarted()
                val cfg = ProxyConfig.Builder()
                    .addProxyRule("127.0.0.1:$port")
                    .addBypassRule("<local>")
                    .build()
                runUi {
                    runCatching {
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                            ProxyController.getInstance().setProxyOverride(
                                cfg,
                                ContextCompat.getMainExecutor(this)
                            ) {
                                if (!isUiAlive()) return@setProxyOverride
                                sessionFor(normMode).lastMainFrameError = ""
                                getWebViewForMode(normMode)?.loadUrl(safeTarget)
                            }
                        } else {
                            ipv4RelayApplied = false
                            completeSilentNav(errorMsg = "IPv4 tunnel setup unsupported.", forMode = normMode)
                        }
                    }.onFailure { err ->
                        ipv4RelayApplied = false
                        updateBrowserStatus("IPv4 tunnel setup failed: ${err.message}")
                        completeSilentNav(errorMsg = "IPv4 tunnel setup failed: ${err.message}", forMode = normMode)
                    }
                }
            }.onFailure { err ->
                ipv4RelayApplied = false
                runUi {
                    updateBrowserStatus("IPv4 tunnel setup failed: ${err.message}")
                }
                completeSilentNav(errorMsg = "IPv4 tunnel setup failed: ${err.message}", forMode = normMode)
            }
        }
    }

    override fun onDestroy() {
        isActivityClosing = true
        val remainingActivities = activeActivityCount.decrementAndGet().coerceAtLeast(0)
        abortPendingFetches("Activity closing.")
        completeSilentNav(errorMsg = "Activity closing.")
        handler.removeCallbacksAndMessages(null)
        dismissActiveDialogSafely()
        allLiveWebViews().forEach { wv ->
            runCatching {
                wv.stopLoading()
                wv.removeJavascriptInterface("__cgmBridge")
                wv.webChromeClient = null
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            }
        }
        bullSession.webView = null
        bullSession.cookieManager = null
        traxSession.webView = null
        traxSession.cookieManager = null
        sharedFallbackWebView = null
        if (isFinishing && remainingActivities == 0) {
            if (ipv4RelayApplied && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                val cleared = runCatching {
                    ProxyController.getInstance().clearProxyOverride(ContextCompat.getMainExecutor(this)) {
                        if (activeActivityCount.get() == 0) {
                            Ipv4TunnelProxy.stop()
                        }
                    }
                    true
                }.getOrDefault(false)
                if (!cleared) {
                    Ipv4TunnelProxy.stop()
                }
            } else {
                Ipv4TunnelProxy.stop()
            }
        }
        keepAliveScheduler.shutdownNow()
        updateExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
