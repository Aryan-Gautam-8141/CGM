package com.ddr.cgmautomation

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.ddr.cgmautomation.browser.PortalScripts
import com.ddr.cgmautomation.databinding.ActivityMainBinding
import com.ddr.cgmautomation.databinding.DialogVehicleRegBinding
import com.ddr.cgmautomation.model.DeviceEntry
import com.ddr.cgmautomation.model.VehicleEntry
import com.ddr.cgmautomation.network.CgmPortalClient
import com.ddr.cgmautomation.network.Ipv4TunnelProxy
import com.ddr.cgmautomation.network.PortalSubmitResult
import com.ddr.cgmautomation.parser.GpsBullParser
import com.ddr.cgmautomation.parser.RtoMapping
import com.ddr.cgmautomation.storage.AppPrefs
import com.ddr.cgmautomation.update.UpdateInfo
import com.ddr.cgmautomation.update.UpdateManager
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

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
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var webUserAgent: String = MOBILE_CHROME_UA
    private var isPortalLoggedIn: Boolean = false
    private var lastMainFrameError: String = ""
    private var ipv4RelayApplied: Boolean = false
    private var pendingResumeKind: PendingResumeKind = PendingResumeKind.NONE
    private var pendingDevices: MutableList<DeviceEntry> = mutableListOf()
    private var pendingVehicleOnlyImei: String = ""
    private var pendingVehicleOnlyReg: String = ""
    private var activeBatchRunning: Boolean = false

    private val persistentAlertItems: MutableList<String> = mutableListOf()
    private var nextPersistentNotifId: Int = 2001

    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            if (isPortalLoggedIn) {
                binding.webView.evaluateJavascript(PortalScripts.keepSessionAliveJs(), null)
                CookieManager.getInstance().flush()
                refreshSessionStatusAsync(quiet = true)
            }
            handler.postDelayed(this, 60_000L)
        }
    }

    companion object {
        private const val ALERT_CHANNEL_ID = "cgm_already_added_alerts"
        private const val REQ_POST_NOTIFICATIONS = 1001
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ensureAlertNotificationChannel()
        requestNotificationPermissionIfNeeded()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.toolbar.setPadding(0, bars.top, 0, 0)
            binding.bottomNav.setPadding(0, 0, 0, bars.bottom)
            v.setPadding(bars.left, 0, bars.right, 0)
            insets
        }

        prefs = AppPrefs(this)
        rtoMapping = RtoMapping.fromAssets(this)

        setupWebView()
        setupUi()
        setupBackNavigation()
        refreshAuditLogs()
        handler.postDelayed(keepAliveRunnable, 60_000L)
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
        binding.webView.resumeTimers()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(binding.webView, true)

        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            loadsImagesAutomatically = true
            allowContentAccess = true
            allowFileAccess = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            useWideViewPort = true
            loadWithOverviewMode = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = MOBILE_CHROME_UA
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        webUserAgent = binding.webView.settings.userAgentString ?: MOBILE_CHROME_UA
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(binding.webView.settings, false)
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme == "http" || scheme == "https") {
                    return false
                }
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                lastMainFrameError = ""
                binding.browserProgressBar.visibility = View.VISIBLE
                binding.browserProgressBar.progress = 15
                updateBrowserStatus("Loading ${shortUrl(url)}...")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                binding.browserProgressBar.visibility = View.GONE
                val lowerUrl = url?.lowercase().orEmpty()
                if (!lowerUrl.startsWith("http")) return
                if (lastMainFrameError.isNotEmpty()) {
                    return
                }
                CookieManager.getInstance().flush()

                if (lowerUrl.contains("/devicemaster/") || lowerUrl.contains("/vehiclemaster/")) {
                    val dates = GpsBullParser.computeInstallAndWarrantyDates()
                    binding.webView.evaluateJavascript(PortalScripts.installManualAutoDefaultsHookJs(dates), null)
                }

                binding.webView.evaluateJavascript(PortalScripts.checkLoginStateJs()) { raw ->
                    val json = parseJsJsonResult(raw)
                    val loggedIn = json.optBoolean("loggedIn", false)
                    val hasLogin = json.optBoolean("hasLogin", false)
                    updateSessionBadge(loggedIn)
                    if (loggedIn) {
                        updateBrowserStatus("Logged in (${shortUrl(url)}). Ready for instant automation!")
                        ioExecutor.execute { CgmPortalClient.ensureDepotMap(webUserAgent) }
                        if (pendingResumeKind != PendingResumeKind.NONE) {
                            resumePendingWorkflowAfterLogin()
                        }
                    } else if (hasLogin) {
                        updateBrowserStatus("Enter credentials + CAPTCHA and tap Login.")
                    } else {
                        updateBrowserStatus("Loaded ${shortUrl(url)}")
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    binding.browserProgressBar.visibility = View.GONE
                    val code = error?.errorCode ?: 0
                    val desc = error?.description?.toString().orEmpty().ifEmpty { "Network error" }
                    lastMainFrameError = "Browser error ($code): $desc"
                    updateBrowserStatus("$lastMainFrameError — recovering...")

                    val isConnAbort = desc.contains("ABORTED", ignoreCase = true) ||
                        desc.contains("RESET", ignoreCase = true) ||
                        desc.contains("TIMED_OUT", ignoreCase = true) ||
                        desc.contains("UNREACHABLE", ignoreCase = true) ||
                        desc.contains("FAILED", ignoreCase = true) ||
                        code == ERROR_CONNECT || code == ERROR_TIMEOUT || code == ERROR_IO || code == ERROR_HOST_LOOKUP

                    if (isConnAbort && !ipv4RelayApplied && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                        enableIpv4ProxyAndReload(request.url?.toString() ?: PortalScripts.BASE_URL)
                    } else {
                        ioExecutor.execute {
                            val diag = CgmPortalClient.testPortalReachability(webUserAgent)
                            runOnUiThread {
                                updateBrowserStatus("$lastMainFrameError | $diag")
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
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: 0
                    updateBrowserStatus("Portal returned HTTP $code — tap Login or Reload.")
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
                lastMainFrameError = "SSL error (${error?.primaryError})"
                binding.browserProgressBar.visibility = View.GONE
                updateBrowserStatus("$lastMainFrameError: certificate check failed.")
            }
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    binding.browserProgressBar.visibility = View.VISIBLE
                    binding.browserProgressBar.progress = newProgress
                } else if (newProgress >= 100) {
                    binding.browserProgressBar.visibility = View.GONE
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val m = consoleMessage.message().orEmpty()
                    if (m.isNotBlank() && !isPortalLoggedIn) {
                        updateBrowserStatus("Page script note: ${m.take(80)}")
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("CGM Portal")
                    .setMessage(message.orEmpty())
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("CGM Portal")
                    .setMessage(message.orEmpty())
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }

        binding.webView.post {
            if (binding.webView.url.isNullOrBlank()) {
                binding.webView.loadUrl(PortalScripts.BASE_URL)
            }
        }
    }

    private fun setupUi() {
        val currentVersion = getAppVersionName()
        binding.tvAppVersion.text = "App Updates (v$currentVersion)"
        binding.etGithubToken.setText(prefs.githubToken)
        binding.switchAutoSubmit.isChecked = prefs.autoSubmit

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

        binding.btnOpenLoginBrowser.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_browser
        }

        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (clipText.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            } else {
                binding.etGpsBullInput.setText(clipText)
            }
        }

        binding.btnClear.setOnClickListener {
            binding.etGpsBullInput.setText("")
            binding.etVehicleRegMain.setText("")
        }

        val refreshInputPreview = {
            updateParsedPreview(binding.etGpsBullInput.text?.toString().orEmpty())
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
                refreshInputPreview()
            }
        })

        binding.btnStartWorkflow.setOnClickListener {
            startDeviceToVehicleWorkflow()
        }

        binding.btnVehicleOnly.setOnClickListener {
            showVehicleRegDialog(
                prefillImei = "",
                allowEditImei = true,
                headerNote = "Enter Vehicle Reg No and Device IMEI."
            )
        }

        binding.btnBrowserBack.setOnClickListener {
            if (binding.webView.canGoBack()) binding.webView.goBack()
        }

        binding.btnBrowserForward.setOnClickListener {
            if (binding.webView.canGoForward()) binding.webView.goForward()
        }

        binding.btnBrowserHome.setOnClickListener {
            lastMainFrameError = ""
            binding.webView.clearCache(false)
            binding.webView.loadUrl(PortalScripts.BASE_URL)
        }

        binding.btnBrowserReload.setOnClickListener {
            if (lastMainFrameError.isNotEmpty() && !ipv4RelayApplied && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                enableIpv4ProxyAndReload(PortalScripts.BASE_URL)
            } else if (lastMainFrameError.isNotEmpty()) {
                lastMainFrameError = ""
                binding.webView.loadUrl(PortalScripts.BASE_URL)
            } else {
                binding.webView.reload()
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
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateManager.GITHUB_RELEASES_WEB_URL)))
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
                if (binding.tabBrowser.visibility == View.VISIBLE && binding.webView.canGoBack()) {
                    binding.webView.goBack()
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
                binding.webView.onResume()
                binding.webView.resumeTimers()
                binding.webView.requestFocus()
                if (binding.webView.url.isNullOrBlank()) {
                    binding.webView.loadUrl(PortalScripts.BASE_URL)
                }
            }
            R.id.nav_settings -> {
                binding.tabSettings.bringToFront()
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
                    sb.append("Vehicle Section  : ${GpsBullParser.normalizeVehicleReg(mainReg)}\n")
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

    private fun startDeviceToVehicleWorkflow() {
        val rawText = binding.etGpsBullInput.text?.toString().orEmpty()
        val parsed = runCatching { GpsBullParser.parseDevices(rawText) }
        if (parsed.isFailure) {
            showErrorDialog("Invalid GPSBull Details", parsed.exceptionOrNull()?.message ?: "Unable to parse input")
            return
        }

        val list = parsed.getOrThrow().toMutableList()
        val mainRegRaw = binding.etVehicleRegMain.text?.toString().orEmpty().trim()
        if (mainRegRaw.isNotEmpty()) {
            val normalizedReg = runCatching {
                val r = GpsBullParser.normalizeVehicleReg(mainRegRaw)
                rtoMapping.resolveFromReg(r)
                r
            }.getOrElse {
                showErrorDialog("Invalid Vehicle Reg", it.message ?: "Invalid Vehicle Reg No")
                return
            }
            if (list.size == 1 && list[0].vehicleReg.isEmpty()) {
                list[0] = list[0].copy(vehicleReg = normalizedReg)
            }
        }
        pendingDevices = list
        activeBatchRunning = true
        setLastStatus("Checking portal session...")
        setActionButtonsEnabled(false)

        ioExecutor.execute {
            val sessionCheck = CgmPortalClient.fetchUnassignedDevices(webUserAgent)
            runOnUiThread {
                setActionButtonsEnabled(true)
                if (sessionCheck.sessionExpired) {
                    updateSessionBadge(false)
                    promptLoginAndResume(PendingResumeKind.DEVICE_QUEUE)
                } else {
                    updateSessionBadge(true)
                    processNextDevice()
                }
            }
        }
    }

    private fun promptLoginAndResume(kind: PendingResumeKind) {
        pendingResumeKind = kind
        updateBrowserStatus("Please solve CAPTCHA & Login — automation runs right after!")
        setLastStatus("Login + CAPTCHA required. Switched to Portal Browser.")
        binding.bottomNav.selectedItemId = R.id.nav_browser
        val cur = binding.webView.url.orEmpty()
        if (!cur.contains("vtmscgm.gujarat.gov.in")) {
            binding.webView.loadUrl(PortalScripts.BASE_URL)
        }
        Toast.makeText(this, "Enter CAPTCHA & tap Login. Automation will resume automatically.", Toast.LENGTH_LONG).show()
    }

    private fun resumePendingWorkflowAfterLogin() {
        val kind = pendingResumeKind
        if (kind == PendingResumeKind.NONE) return
        pendingResumeKind = PendingResumeKind.NONE

        ioExecutor.execute {
            val sessionCheck = CgmPortalClient.fetchUnassignedDevices(webUserAgent)
            runOnUiThread {
                if (sessionCheck.sessionExpired) {
                    pendingResumeKind = kind
                    updateSessionBadge(false)
                    return@runOnUiThread
                }
                updateSessionBadge(true)
                binding.bottomNav.selectedItemId = R.id.nav_automation
                when (kind) {
                    PendingResumeKind.DEVICE_QUEUE -> processNextDevice()
                    PendingResumeKind.VEHICLE_PREFLIGHT ->
                        runVehiclePreflight(pendingVehicleOnlyImei, pendingVehicleOnlyReg)
                    PendingResumeKind.NONE -> Unit
                }
            }
        }
    }

    private fun processNextDevice() {
        val next = pendingDevices.removeFirstOrNull()
        if (next == null) {
            activeBatchRunning = false
            setActionButtonsEnabled(true)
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
        val msg = """
            Device Id / IMEI : ${dev.imei}
            ICCID            : ${dev.iccid}
            Model            : ${dev.modelName}
            Type             : ${dev.typeName}
            Serial No        : (blank)
            IMEI No.         : ${dev.imei}
            Billing Network  : ${dev.billingNetwork}
            E SIM 1          : ${dev.esim1Number} (${dev.esim1ProviderName})
            E SIM 2          : ${dev.esim2Number} (${dev.esim2ProviderName})
            ${if (dev.vehicleReg.isNotEmpty()) "Vehicle Reg      : ${dev.vehicleReg}" else ""}
        """.trimIndent().trim()

        AlertDialog.Builder(this)
            .setTitle("Verify Device Master")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("Submit Device") { _, _ ->
                submitDeviceFast(dev)
            }
            .setNeutralButton("Skip Device") { _, _ ->
                prefs.appendLog("DEVICE", dev.imei, "SKIPPED", "Skipped by user")
                refreshAuditLogs()
                runVehiclePreflight(dev.imei, dev.vehicleReg)
            }
            .setNegativeButton("Stop Batch") { _, _ ->
                pendingDevices.clear()
                activeBatchRunning = false
                setLastStatus("Stopped by user.")
            }
            .show()
    }

    private fun submitDeviceFast(dev: DeviceEntry) {
        setActionButtonsEnabled(false)
        setLastStatus("Submitting Device ${dev.imei}...")

        ioExecutor.execute {
            val res = CgmPortalClient.submitDevice(dev, webUserAgent)
            runOnUiThread {
                setActionButtonsEnabled(true)
                when (res.status) {
                    PortalSubmitResult.Status.SUBMITTED -> {
                        prefs.appendLog("DEVICE", dev.imei, "SUBMITTED", res.message)
                        refreshAuditLogs()
                        setLastStatus("Device ${dev.imei} added! Checking Vehicle Master...")
                        Toast.makeText(this, "Device ${dev.imei} added!", Toast.LENGTH_SHORT).show()
                        runVehiclePreflight(dev.imei, dev.vehicleReg)
                    }
                    PortalSubmitResult.Status.ALREADY_EXISTS -> {
                        prefs.appendLog("DEVICE", dev.imei, "ALREADY_EXISTS", res.message)
                        refreshAuditLogs()
                        showPersistentAlreadyAddedBanner(
                            "Device Already Added",
                            "IMEI ${dev.imei} — ${res.message}"
                        )
                        setLastStatus("Notice: Device ${dev.imei} already added. Checking Vehicle Master...")
                        runVehiclePreflight(dev.imei, dev.vehicleReg)
                    }
                    PortalSubmitResult.Status.SESSION_EXPIRED -> {
                        pendingDevices.add(0, dev)
                        updateSessionBadge(false)
                        promptLoginAndResume(PendingResumeKind.DEVICE_QUEUE)
                    }
                    else -> {
                        activeBatchRunning = false
                        prefs.appendLog("DEVICE", dev.imei, "ERROR", res.message)
                        refreshAuditLogs()
                        setLastStatus("Device ${dev.imei} error: ${res.message}")
                        showErrorDialog("Device Submission Error", res.message)
                    }
                }
            }
        }
    }

    private fun runVehiclePreflight(imei: String, prefilledReg: String) {
        val cleanImei = imei.trim()
        pendingVehicleOnlyImei = cleanImei
        pendingVehicleOnlyReg = prefilledReg.trim()
        setActionButtonsEnabled(false)
        setLastStatus("Checking IMEI $cleanImei availability in Vehicle Master...")

        ioExecutor.execute {
            val devListRes = CgmPortalClient.fetchUnassignedDevices(webUserAgent)
            if (devListRes.sessionExpired) {
                runOnUiThread {
                    setActionButtonsEnabled(true)
                    updateSessionBadge(false)
                    promptLoginAndResume(PendingResumeKind.VEHICLE_PREFLIGHT)
                }
                return@execute
            }
            if (!devListRes.ok) {
                runOnUiThread {
                    setActionButtonsEnabled(true)
                    activeBatchRunning = false
                    showErrorDialog("Vehicle Check Failed", devListRes.error)
                }
                return@execute
            }

            val deviceSrNoVal = devListRes.imeiToDeviceSrNo[cleanImei]
            if (deviceSrNoVal.isNullOrEmpty()) {
                val msg = "Vehicle is already registered — IMEI $cleanImei is already assigned to another vehicle (not in ${devListRes.imeiToDeviceSrNo.size} unassigned devices). Stopped."
                runOnUiThread {
                    setActionButtonsEnabled(true)
                    activeBatchRunning = false
                    prefs.appendLog("VEHICLE", cleanImei, "ALREADY_REGISTERED", msg)
                    refreshAuditLogs()
                    setLastStatus(msg)
                    showPersistentAlreadyAddedBanner("Vehicle Already Registered", msg)
                    showErrorDialog("Vehicle Already Registered", msg)
                }
                return@execute
            }

            val depotRes = CgmPortalClient.ensureDepotMap(webUserAgent)
            if (depotRes.sessionExpired) {
                runOnUiThread {
                    setActionButtonsEnabled(true)
                    updateSessionBadge(false)
                    promptLoginAndResume(PendingResumeKind.VEHICLE_PREFLIGHT)
                }
                return@execute
            }

            runOnUiThread {
                setActionButtonsEnabled(true)
                if (!depotRes.ok) {
                    activeBatchRunning = false
                    showErrorDialog("District List Error", depotRes.error)
                    return@runOnUiThread
                }

                if (pendingVehicleOnlyReg.isEmpty()) {
                    showVehicleRegDialog(
                        prefillImei = cleanImei,
                        allowEditImei = false,
                        headerNote = "IMEI $cleanImei is available!\nFixed Vehicle fields & dates are auto-filled.\nEnter Vehicle Reg No:",
                        title = "Add Vehicle",
                        preloadedDeviceSrNo = deviceSrNoVal,
                        preloadedDepotMap = depotRes.depotMap
                    )
                } else {
                    proceedWithVehicleEntry(
                        vehicleReg = pendingVehicleOnlyReg,
                        imei = cleanImei,
                        deviceSrNoVal = deviceSrNoVal,
                        depotMap = depotRes.depotMap
                    )
                }
            }
        }
    }

    private fun proceedWithVehicleEntry(
        vehicleReg: String,
        imei: String,
        deviceSrNoVal: String,
        depotMap: Map<String, Pair<String, String>>
    ) {
        val entry = runCatching { GpsBullParser.buildVehicleEntry(vehicleReg, imei, rtoMapping) }
            .getOrElse {
                activeBatchRunning = false
                showErrorDialog("Invalid Vehicle Input", it.message ?: "Invalid Vehicle Reg or IMEI")
                return
            }

        val resolvedDepot = CgmPortalClient.resolveDepot(entry, depotMap)
        if (resolvedDepot == null) {
            activeBatchRunning = false
            showErrorDialog(
                "District Not Found",
                "District '${entry.districtName}' (${entry.rtoCode}) was not found in the portal list."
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

        AlertDialog.Builder(this)
            .setTitle("Verify Vehicle Master")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("Submit Vehicle") { _, _ ->
                submitVehicleFast(entry, deviceSrNoVal, depotId, depotDisplay)
            }
            .setNegativeButton("Skip Vehicle") { _, _ ->
                prefs.appendLog("VEHICLE", "${entry.vehicleReg} (${entry.imei})", "SKIPPED", "Skipped by user")
                refreshAuditLogs()
                processNextDevice()
            }
            .show()
    }

    private fun submitVehicleFast(
        entry: VehicleEntry,
        deviceSrNoVal: String,
        depotId: String,
        depotDisplay: String
    ) {
        setActionButtonsEnabled(false)
        setLastStatus("Submitting Vehicle ${entry.vehicleReg} ($depotDisplay)...")

        ioExecutor.execute {
            val res = CgmPortalClient.submitVehicle(entry, deviceSrNoVal, depotId, webUserAgent)
            runOnUiThread {
                setActionButtonsEnabled(true)
                when (res.status) {
                    PortalSubmitResult.Status.SUBMITTED -> {
                        prefs.appendLog("VEHICLE", "${entry.vehicleReg} (${entry.imei})", "SUBMITTED", "$depotDisplay — ${res.message}")
                        refreshAuditLogs()
                        setLastStatus("Vehicle ${entry.vehicleReg} ($depotDisplay) saved!")
                        Toast.makeText(this, "Vehicle ${entry.vehicleReg} saved!", Toast.LENGTH_LONG).show()
                        processNextDevice()
                    }
                    PortalSubmitResult.Status.ALREADY_REGISTERED -> {
                        activeBatchRunning = false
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
                        updateSessionBadge(false)
                        promptLoginAndResume(PendingResumeKind.VEHICLE_PREFLIGHT)
                    }
                    else -> {
                        activeBatchRunning = false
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
        preloadedDepotMap: Map<String, Pair<String, String>>? = null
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

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(dialogBinding.root)
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ ->
                val reg = dialogBinding.etVehicleReg.text?.toString().orEmpty().trim()
                val imei = if (allowEditImei) {
                    dialogBinding.etDialogImei.text?.toString().orEmpty().trim()
                } else {
                    prefillImei
                }
                if (preloadedDeviceSrNo != null && preloadedDepotMap != null) {
                    proceedWithVehicleEntry(reg, imei, preloadedDeviceSrNo, preloadedDepotMap)
                } else {
                    runVehiclePreflight(imei, reg)
                }
            }
            .setNegativeButton("Skip") { _, _ ->
                if (activeBatchRunning) {
                    processNextDevice()
                } else {
                    setLastStatus("Vehicle skipped.")
                }
            }
            .show()
    }

    private fun refreshSessionStatusAsync(quiet: Boolean) {
        ioExecutor.execute {
            val res = CgmPortalClient.fetchUnassignedDevices(webUserAgent)
            runOnUiThread {
                updateSessionBadge(!res.sessionExpired && res.ok)
                if (!quiet && res.sessionExpired) {
                    setLastStatus("Session expired — open Portal Browser to solve CAPTCHA.")
                }
            }
        }
    }

    private fun updateSessionBadge(loggedIn: Boolean) {
        isPortalLoggedIn = loggedIn
        if (loggedIn) {
            binding.tvSessionBadge.setTextColor(getColor(R.color.cgm_success))
            binding.tvSessionBadge.text = "Portal Logged In (Fast Direct Mode)"
        } else {
            binding.tvSessionBadge.setTextColor(getColor(R.color.cgm_warning))
            binding.tvSessionBadge.text = "CAPTCHA Login Required (tap Open Browser)"
        }
    }

    private fun setActionButtonsEnabled(enabled: Boolean) {
        binding.btnStartWorkflow.isEnabled = enabled
        binding.btnVehicleOnly.isEnabled = enabled
    }

    private fun getAppVersionName(): String {
        return runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "2.1.0"
        }.getOrDefault("2.1.0")
    }

    private fun checkForUpdatesFromUi() {
        val token = binding.etGithubToken.text?.toString().orEmpty().trim()
        prefs.githubToken = token
        val currentVersion = getAppVersionName()

        binding.btnCheckUpdates.isEnabled = false
        binding.tvUpdateStatus.text = "Checking for updates..."

        ioExecutor.execute {
            val info = UpdateManager.checkForUpdates(currentVersion, token)
            runOnUiThread {
                binding.btnCheckUpdates.isEnabled = true
                binding.tvUpdateStatus.text = info.message
                when (info.status) {
                    UpdateInfo.Status.UPDATE_AVAILABLE -> showUpdateAvailableDialog(info, token)
                    UpdateInfo.Status.UP_TO_DATE ->
                        Toast.makeText(this, info.message, Toast.LENGTH_SHORT).show()
                    UpdateInfo.Status.MANUAL_BROWSER_NEEDED -> {
                        AlertDialog.Builder(this)
                            .setTitle("Check for Updates")
                            .setMessage(info.message)
                            .setPositiveButton("Open GitHub Releases") { _, _ ->
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateManager.GITHUB_RELEASES_WEB_URL)))
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                    UpdateInfo.Status.ERROR ->
                        showErrorDialog("Update Check Failed", info.message)
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(info: UpdateInfo, token: String) {
        val msg = "New version v${info.latestVersion} found via ${info.source} (current v${info.currentVersion}).\n\n${info.releaseNotes.take(400)}"
        AlertDialog.Builder(this)
            .setTitle("Update Available (v${info.latestVersion})")
            .setMessage(msg)
            .setPositiveButton("Download & Install") { _, _ ->
                binding.tvUpdateStatus.text = "Downloading v${info.latestVersion}..."
                binding.btnCheckUpdates.isEnabled = false
                ioExecutor.execute {
                    val dl = runCatching { UpdateManager.downloadApkFile(this, info.downloadUrl, token) }
                    runOnUiThread {
                        binding.btnCheckUpdates.isEnabled = true
                        dl.onSuccess { file ->
                            binding.tvUpdateStatus.text = "Downloaded v${info.latestVersion}. Launching installer..."
                            UpdateManager.launchApkInstaller(this, file)
                        }.onFailure { err ->
                            binding.tvUpdateStatus.text = "Download failed: ${err.message}"
                            showErrorDialog("Download Failed", err.message ?: "Unable to download APK")
                        }
                    }
                }
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun parseJsJsonResult(raw: String?): JSONObject {
        if (raw.isNullOrBlank() || raw == "null") return JSONObject()
        val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            JSONObject("{\"v\":$raw}").optString("v", "{}")
        } else {
            raw
        }
        return runCatching { JSONObject(unquoted) }.getOrElse { JSONObject() }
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

    private fun ensureAlertNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Already Added Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Persistent notifications when a device or vehicle is already registered in CGM."
        }
        nm.createNotificationChannel(channel)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
            }
        }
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
            "Notice: Already Added in CGM"
        } else {
            "Notices: Already Added in CGM (${persistentAlertItems.size})"
        }
        binding.tvPersistentAlertBody.text = persistentAlertItems.joinToString("\n")
        binding.persistentAlertBanner.visibility = View.VISIBLE

        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (canNotify) {
            runCatching {
                val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(title)
                    .setContentText(detail)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .build()
                NotificationManagerCompat.from(this).notify(nextPersistentNotifId++, notification)
            }
        }
    }

    private fun showErrorDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun enableIpv4ProxyAndReload(targetUrl: String) {
        if (ipv4RelayApplied) return
        ipv4RelayApplied = true
        updateBrowserStatus("Switching WebView to direct IPv4 tunnel...")

        ioExecutor.execute {
            runCatching {
                val port = Ipv4TunnelProxy.ensureStarted()
                val cfg = ProxyConfig.Builder()
                    .addProxyRule("127.0.0.1:$port")
                    .build()
                runOnUiThread {
                    ProxyController.getInstance().setProxyOverride(
                        cfg,
                        ContextCompat.getMainExecutor(this)
                    ) {
                        lastMainFrameError = ""
                        binding.webView.loadUrl(targetUrl)
                    }
                }
            }.onFailure { err ->
                runOnUiThread {
                    updateBrowserStatus("IPv4 tunnel setup failed: ${err.message}")
                }
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(keepAliveRunnable)
        Ipv4TunnelProxy.stop()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
