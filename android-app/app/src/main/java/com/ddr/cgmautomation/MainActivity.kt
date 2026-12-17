package com.ddr.cgmautomation

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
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
import com.ddr.cgmautomation.browser.PortalScripts
import com.ddr.cgmautomation.databinding.ActivityMainBinding
import com.ddr.cgmautomation.databinding.DialogVehicleRegBinding
import com.ddr.cgmautomation.model.DeviceEntry
import com.ddr.cgmautomation.model.RunMode
import com.ddr.cgmautomation.model.VehicleEntry
import com.ddr.cgmautomation.network.PcBridgeClient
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

    private enum class WorkflowState {
        IDLE,
        WAIT_LOGIN_FOR_DEVICE,
        WAIT_DEVICE_MODAL,
        WAIT_DEVICE_REVIEW,
        WAIT_DEVICE_SUBMIT_RESULT,
        PREFILL_VEHICLE_LOGIN,
        PREFILL_VEHICLE_MODAL,
        WAIT_LOGIN_FOR_VEHICLE,
        WAIT_VEHICLE_MODAL,
        WAIT_VEHICLE_REVIEW,
        WAIT_VEHICLE_SUBMIT_RESULT
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var rtoMapping: RtoMapping

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var runMode = RunMode.PHONE_WEBVIEW
    private var workflowState = WorkflowState.IDLE
    private var pendingDevices: MutableList<DeviceEntry> = mutableListOf()
    private var currentDevice: DeviceEntry? = null
    private var currentVehicle: VehicleEntry? = null
    private var vehicleModalPrefilled: Boolean = false
    private var pendingVehiclePromptTitle: String = "Add Vehicle"
    private var pendingVehiclePromptNote: String = ""
    private var stateStartMs: Long = 0L
    private var submitModalClosedAtMs: Long = 0L
    private var lastJsAlert: String = ""
    private var activePollRunnable: Runnable? = null
    private val persistentAlertItems: MutableList<String> = mutableListOf()
    private var nextPersistentNotifId: Int = 2001

    companion object {
        private const val ALERT_CHANNEL_ID = "cgm_already_added_alerts"
        private const val REQ_POST_NOTIFICATIONS = 1001
    }
    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            binding.webView.evaluateJavascript(PortalScripts.keepSessionAliveJs(), null)
            CookieManager.getInstance().flush()
            handler.postDelayed(this, 60_000L)
        }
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
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                val lowerUrl = url?.lowercase().orEmpty()
                if (lowerUrl.contains("/devicemaster/") || lowerUrl.contains("/vehiclemaster/")) {
                    val dates = GpsBullParser.computeInstallAndWarrantyDates()
                    binding.webView.evaluateJavascript(PortalScripts.installManualAutoDefaultsHookJs(dates), null)
                }
                if (workflowState == WorkflowState.WAIT_LOGIN_FOR_DEVICE ||
                    workflowState == WorkflowState.WAIT_LOGIN_FOR_VEHICLE ||
                    workflowState == WorkflowState.PREFILL_VEHICLE_LOGIN
                ) {
                    activePollRunnable?.let { handler.removeCallbacks(it) }
                    handler.post { pollWorkflowStep() }
                }
            }
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                val msg = message.orEmpty()
                if (workflowState != WorkflowState.IDLE) {
                    lastJsAlert = msg
                    result?.confirm()
                    updateBrowserStatus("Portal alert: $msg")
                    return true
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("CGM Portal")
                    .setMessage(msg)
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (workflowState != WorkflowState.IDLE) {
                    result?.confirm()
                    return true
                }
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

        binding.webView.loadUrl(PortalScripts.BASE_URL)
    }

    private fun setupUi() {
        val currentVersion = getAppVersionName()
        binding.tvAppVersion.text = "App Updates (v$currentVersion)"
        binding.etGithubToken.setText(prefs.githubToken)
        binding.switchAutoSubmit.isChecked = prefs.autoSubmit
        binding.etPcBridgeUrl.setText(prefs.pcBridgeUrl)

        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_check_updates) {
                binding.bottomNav.selectedItemId = R.id.nav_settings
                checkForUpdatesFromUi()
                true
            } else {
                false
            }
        }

        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            runMode = if (checkedId == R.id.btnModePc) RunMode.PC_BRIDGE else RunMode.PHONE_WEBVIEW
        }

        binding.switchAutoSubmit.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoSubmit = isChecked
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
            showVehicleRegDialog(prefillImei = "", allowEditImei = true, headerNote = "Enter Vehicle Reg No and Device IMEI.")
        }

        binding.btnBrowserReload.setOnClickListener {
            binding.webView.reload()
        }

        binding.btnReviewSubmit.setOnClickListener {
            triggerModalSubmit()
        }

        binding.btnReviewSkip.setOnClickListener {
            cancelModalAndHandleSkip()
        }

        binding.btnSaveBridgeUrl.setOnClickListener {
            prefs.pcBridgeUrl = binding.etPcBridgeUrl.text?.toString().orEmpty()
            Toast.makeText(this, "PC Bridge URL saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnTestBridge.setOnClickListener {
            val url = binding.etPcBridgeUrl.text?.toString().orEmpty()
            prefs.pcBridgeUrl = url
            binding.tvBridgeStatus.text = "Connecting..."
            ioExecutor.execute {
                val res = runCatching { PcBridgeClient.testHealth(url) }
                runOnUiThread {
                    res.onSuccess {
                        binding.tvBridgeStatus.text = "Connected: ${it.message}"
                    }.onFailure { err ->
                        binding.tvBridgeStatus.text = "Failed: ${err.message}"
                    }
                }
            }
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
        binding.tabAutomation.visibility = if (itemId == R.id.nav_automation) View.VISIBLE else View.GONE
        binding.tabBrowser.visibility = if (itemId == R.id.nav_browser) View.VISIBLE else View.GONE
        binding.tabSettings.visibility = if (itemId == R.id.nav_settings) View.VISIBLE else View.GONE
        if (itemId == R.id.nav_settings) {
            refreshAuditLogs()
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
                    runCatching { rtoMapping.resolveFromReg(mainReg) }
                        .onSuccess { info ->
                            val dates = GpsBullParser.computeInstallAndWarrantyDates()
                            sb.append("\nVehicle Reg      : ${GpsBullParser.normalizeVehicleReg(mainReg)} (${info.rtoCode} -> ${info.district})")
                            sb.append("\nDates            : ${dates.installDate} -> ${dates.warrantyEndDate}")
                        }
                        .onFailure { err ->
                            sb.append("\nVehicle Reg Err  : ${err.message}")
                        }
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
        if (runMode == RunMode.PC_BRIDGE) {
            runNextPcDevice()
        } else {
            runNextPhoneDevice()
        }
    }

    private fun runNextPhoneDevice() {
        val next = pendingDevices.removeFirstOrNull()
        if (next == null) {
            workflowState = WorkflowState.IDLE
            binding.reviewActionBar.visibility = View.GONE
            updateBrowserStatus("All queued devices processed.")
            setLastStatus("All queued devices processed.")
            return
        }

        currentDevice = next
        currentVehicle = null
        vehicleModalPrefilled = false
        lastJsAlert = ""
        binding.bottomNav.selectedItemId = R.id.nav_browser
        updateBrowserStatus("Opening Device Masters for IMEI ${next.imei}...")
        navigateOrReuse(PortalScripts.DEVICE_MASTER_URL, "/devicemaster/viewdevicelist", WorkflowState.WAIT_LOGIN_FOR_DEVICE)
    }

    private fun runNextPcDevice() {
        val next = pendingDevices.removeFirstOrNull()
        if (next == null) {
            setLastStatus("All queued PC tasks completed.")
            return
        }
        currentDevice = next
        val bridgeUrl = prefs.pcBridgeUrl
        val autoSubmit = binding.switchAutoSubmit.isChecked
        val blockText = next.rawBlock.ifBlank { reconstructMinimalBlock(next) }

        setLastStatus("Sending Device ${next.imei} to PC Chrome ($bridgeUrl)...")
        ioExecutor.execute {
            val res = runCatching { PcBridgeClient.sendDevice(bridgeUrl, blockText, autoSubmit) }
            runOnUiThread {
                res.onSuccess { r ->
                    prefs.appendLog("PC DEVICE", next.imei, r.status, r.message)
                    refreshAuditLogs()
                    setLastStatus("PC Device ${next.imei}: ${r.status} — ${r.message}")

                    if (r.ok) {
                        val isAlreadyAdded = r.status == "ALREADY_EXISTS"
                        if (isAlreadyAdded) {
                            showPersistentAlreadyAddedBanner(
                                "Device Already Added",
                                "IMEI ${next.imei}: ${r.message}"
                            )
                            Toast.makeText(
                                this,
                                "Notice: Device ${next.imei} is already added in Device Masters!",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        if (next.vehicleReg.isNotEmpty()) {
                            if (isAlreadyAdded) {
                                AlertDialog.Builder(this)
                                    .setTitle("Device Already Added")
                                    .setMessage("Device ${next.imei} is already added in Device Masters.\n\nContinue to Vehicle Master for ${next.vehicleReg}?")
                                    .setPositiveButton("Continue") { _, _ -> submitPcVehicle(next.vehicleReg, next.imei) }
                                    .setNegativeButton("Stop", null)
                                    .show()
                            } else {
                                submitPcVehicle(next.vehicleReg, next.imei)
                            }
                        } else {
                            showVehicleRegDialog(
                                prefillImei = next.imei,
                                allowEditImei = false,
                                title = if (isAlreadyAdded) "Device Already Added — Add Vehicle" else "Add Vehicle",
                                headerNote = if (isAlreadyAdded) {
                                    "Device ${next.imei} is already added in Device Masters.\nEnter Vehicle Reg No to continue:"
                                } else {
                                    "Device ${next.imei} ready (${r.status}). Enter Vehicle Reg No:"
                                }
                            )
                        }
                    } else {
                        showErrorDialog("PC Device Error", r.message)
                    }
                }.onFailure { err ->
                    prefs.appendLog("PC DEVICE", next.imei, "ERROR", err.message ?: "Connection failed")
                    refreshAuditLogs()
                    showErrorDialog("PC Bridge Error", err.message ?: "Could not reach PC bridge at $bridgeUrl")
                }
            }
        }
    }

    private fun submitPcVehicle(vehicleReg: String, imei: String) {
        val entry = runCatching { GpsBullParser.buildVehicleEntry(vehicleReg, imei, rtoMapping) }
            .getOrElse {
                showErrorDialog("Invalid Vehicle Input", it.message ?: "Invalid Vehicle Reg or IMEI")
                return
            }
        val bridgeUrl = prefs.pcBridgeUrl
        val autoSubmit = binding.switchAutoSubmit.isChecked
        setLastStatus("Sending Vehicle ${entry.vehicleReg} (${entry.districtName}) to PC Chrome...")

        ioExecutor.execute {
            val res = runCatching { PcBridgeClient.sendVehicle(bridgeUrl, entry.vehicleReg, entry.imei, autoSubmit) }
            runOnUiThread {
                res.onSuccess { r ->
                    prefs.appendLog("PC VEHICLE", "${entry.vehicleReg} (${entry.imei})", r.status, r.message)
                    refreshAuditLogs()
                    setLastStatus("PC Vehicle ${entry.vehicleReg}: ${r.status} — ${r.message}")
                    if (r.status == "ALREADY_REGISTERED") {
                        showPersistentAlreadyAddedBanner(
                            "Vehicle Already Registered",
                            "${entry.vehicleReg} (IMEI ${entry.imei}): ${r.message}"
                        )
                        showErrorDialog("Vehicle Already Registered", r.message)
                    } else if (!r.ok) {
                        if (r.message.contains("already", ignoreCase = true) ||
                            r.message.contains("mapped", ignoreCase = true)
                        ) {
                            showPersistentAlreadyAddedBanner(
                                "Vehicle Already Added",
                                "${entry.vehicleReg} (IMEI ${entry.imei}): ${r.message}"
                            )
                        }
                        showErrorDialog("PC Vehicle Error", r.message)
                    } else {
                        Toast.makeText(this, "PC Vehicle ${entry.vehicleReg}: ${r.status}", Toast.LENGTH_LONG).show()
                        if (pendingDevices.isNotEmpty()) runNextPcDevice()
                    }
                }.onFailure { err ->
                    prefs.appendLog("PC VEHICLE", entry.vehicleReg, "ERROR", err.message ?: "Connection failed")
                    refreshAuditLogs()
                    showErrorDialog("PC Bridge Error", err.message ?: "Failed")
                }
            }
        }
    }

    private fun startPhoneVehicleStep(vehicleReg: String, imei: String) {
        val entry = runCatching { GpsBullParser.buildVehicleEntry(vehicleReg, imei, rtoMapping) }
            .getOrElse {
                showErrorDialog("Invalid Vehicle Input", it.message ?: "Invalid Vehicle Reg or IMEI")
                return
            }

        currentVehicle = entry
        lastJsAlert = ""
        binding.bottomNav.selectedItemId = R.id.nav_browser
        if (vehicleModalPrefilled) {
            vehicleModalPrefilled = false
            updateBrowserStatus("Filling Vehicle Reg ${entry.vehicleReg} (${entry.districtName})...")
            evalJs(PortalScripts.finishVehicleWithRegJs(entry)) { fillRes ->
                handleVehicleFillResponse(entry, fillRes)
            }
            return
        }
        updateBrowserStatus("Opening Vehicle Master for ${entry.vehicleReg} (${entry.districtName})...")
        navigateOrReuse(PortalScripts.VEHICLE_MASTER_URL, "/vehiclemaster/viewvehiclemasterlist", WorkflowState.WAIT_LOGIN_FOR_VEHICLE)
    }

    private fun showVehicleRegDialog(
        prefillImei: String,
        allowEditImei: Boolean,
        headerNote: String,
        title: String = "Add Vehicle"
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
                if (runMode == RunMode.PC_BRIDGE) {
                    submitPcVehicle(reg, imei)
                } else {
                    startPhoneVehicleStep(reg, imei)
                }
            }
            .setNegativeButton("Skip") { _, _ ->
                if (runMode == RunMode.PHONE_WEBVIEW) {
                    if (vehicleModalPrefilled) {
                        vehicleModalPrefilled = false
                        evalJs(PortalScripts.clickCancelJs()) { runNextPhoneDevice() }
                    } else {
                        runNextPhoneDevice()
                    }
                } else if (pendingDevices.isNotEmpty()) {
                    runNextPcDevice()
                }
            }
            .show()
    }

    private fun navigateOrReuse(targetUrl: String, targetFragment: String, targetState: WorkflowState) {
        val currentUrl = binding.webView.url?.lowercase().orEmpty()
        if (!currentUrl.contains(targetFragment)) {
            binding.webView.loadUrl(targetUrl)
        }
        enterState(targetState)
    }

    private fun enterState(newState: WorkflowState) {
        activePollRunnable?.let { handler.removeCallbacks(it) }
        workflowState = newState
        stateStartMs = System.currentTimeMillis()
        submitModalClosedAtMs = 0L
        scheduleNextPoll(25L)
    }

    private fun scheduleNextPoll(delayMs: Long) {
        val runnable = Runnable { pollWorkflowStep() }
        activePollRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun pollWorkflowStep() {
        val state = workflowState
        if (state == WorkflowState.IDLE) return

        val elapsed = System.currentTimeMillis() - stateStartMs
        val isLoginWait = state == WorkflowState.WAIT_LOGIN_FOR_DEVICE ||
            state == WorkflowState.WAIT_LOGIN_FOR_VEHICLE ||
            state == WorkflowState.PREFILL_VEHICLE_LOGIN
        if (!isLoginWait && elapsed > 25000L) {
            workflowState = WorkflowState.IDLE
            binding.reviewActionBar.visibility = View.GONE
            updateBrowserStatus("Timed out waiting on step $state.")
            showErrorDialog("Automation Timeout", "Timed out waiting for portal modal/page ($state).")
            return
        }

        when (state) {
            WorkflowState.WAIT_LOGIN_FOR_DEVICE -> {
                handleLoginOrPageNavigation(
                    targetUrl = PortalScripts.DEVICE_MASTER_URL,
                    targetFragment = "/devicemaster/viewdevicelist",
                    statusWhenReady = "Opening Add device modal...",
                    nextModalState = WorkflowState.WAIT_DEVICE_MODAL
                )
            }

            WorkflowState.WAIT_DEVICE_MODAL -> {
                evalJs(PortalScripts.checkDeviceModalReadyJs()) { json ->
                    if (!json.optBoolean("ready", false)) {
                        scheduleNextPoll(50L)
                        return@evalJs
                    }
                    val device = currentDevice ?: return@evalJs
                    evalJs(PortalScripts.fillDeviceModalJs(device)) { fillRes ->
                        if (fillRes.optBoolean("retry", false)) {
                            scheduleNextPoll(100L)
                            return@evalJs
                        }
                        if (!fillRes.optBoolean("ok", false)) {
                            val err = fillRes.optString("error", "Device form verification failed")
                            workflowState = WorkflowState.IDLE
                            prefs.appendLog("PHONE DEVICE", device.imei, "ERROR", err)
                            showErrorDialog("Device Form Error", err)
                            return@evalJs
                        }

                        if (binding.switchAutoSubmit.isChecked) {
                            updateBrowserStatus("Device filled & verified — submitting ${device.imei}...")
                            triggerModalSubmit()
                        } else {
                            updateBrowserStatus("Device ${device.imei} filled — review & tap Submit Form.")
                            binding.reviewActionBar.visibility = View.VISIBLE
                            enterState(WorkflowState.WAIT_DEVICE_REVIEW)
                        }
                    }
                }
            }

            WorkflowState.WAIT_DEVICE_REVIEW -> {
                // Detect if user manually tapped Submit or Cancel directly inside the WebView
                evalJs(PortalScripts.checkModalStatusJs()) { json ->
                    val submitState = json.optJSONObject("submitState")
                    val dataCode = submitState?.optString("dataCode", "") ?: ""
                    val serverErr = submitState?.optString("errors", "") ?: ""
                    val httpErr = submitState?.optString("httpError", "") ?: ""
                    val sessionExpired = submitState?.optBoolean("sessionExpired", false) == true
                    val alertLower = lastJsAlert.lowercase()

                    when {
                        sessionExpired -> {
                            updateBrowserStatus("Session expired — please log in & solve CAPTCHA.")
                            binding.webView.loadUrl(PortalScripts.BASE_URL)
                            enterState(WorkflowState.WAIT_LOGIN_FOR_DEVICE)
                        }
                        httpErr.isNotEmpty() || (serverErr.isNotEmpty() && serverErr != "null") -> {
                            onDeviceSubmitError("Server error: ${httpErr.ifEmpty { serverErr }}")
                        }
                        dataCode == "5" || alertLower.contains("sim no") -> {
                            val msg = lastJsAlert.ifEmpty { "Device SIM no already exists." }
                            evalJs(PortalScripts.clickCancelJs()) { onDeviceSubmitError(msg) }
                        }
                        dataCode == "3" || dataCode == "0" || alertLower.contains("could not") || alertLower.contains("try again") -> {
                            val msg = lastJsAlert.ifEmpty { "Device could not be inserted." }
                            evalJs(PortalScripts.clickCancelJs()) { onDeviceSubmitError(msg) }
                        }
                        dataCode == "2" || alertLower.contains("already exists") -> {
                            val alertMsg = lastJsAlert.ifEmpty { "Device already exists." }
                            evalJs(PortalScripts.clickCancelJs()) {
                                onDeviceStepCompleted("ALREADY_EXISTS", alertMsg)
                            }
                        }
                        dataCode == "1" -> {
                            onDeviceStepCompleted("SUBMITTED", lastJsAlert.ifEmpty { "Device inserted successfully." })
                        }
                        !json.optBoolean("open", true) -> {
                            val msg = lastJsAlert.ifEmpty { "Submitted from browser" }
                            when {
                                msg.contains("sim no", ignoreCase = true) ||
                                    msg.contains("could not", ignoreCase = true) ||
                                    msg.contains("try again", ignoreCase = true) -> onDeviceSubmitError(msg)
                                msg.contains("already exists", ignoreCase = true) -> onDeviceStepCompleted("ALREADY_EXISTS", msg)
                                else -> onDeviceStepCompleted("SUBMITTED", msg)
                            }
                        }
                        else -> scheduleNextPoll(250L)
                    }
                }
            }

            WorkflowState.WAIT_DEVICE_SUBMIT_RESULT -> {
                evalJs(PortalScripts.checkModalStatusJs()) { json ->
                    val submitState = json.optJSONObject("submitState")
                    val dataCode = submitState?.optString("dataCode", "") ?: ""
                    val serverErr = submitState?.optString("errors", "") ?: ""
                    val httpErr = submitState?.optString("httpError", "") ?: ""
                    val sessionExpired = submitState?.optBoolean("sessionExpired", false) == true

                    if (sessionExpired) {
                        updateBrowserStatus("Session expired — please log in & solve CAPTCHA.")
                        binding.webView.loadUrl(PortalScripts.BASE_URL)
                        enterState(WorkflowState.WAIT_LOGIN_FOR_DEVICE)
                        return@evalJs
                    }
                    if (httpErr.isNotEmpty() || (serverErr.isNotEmpty() && serverErr != "null")) {
                        onDeviceSubmitError("Server error: ${httpErr.ifEmpty { serverErr }}")
                        return@evalJs
                    }

                    val alertLower = lastJsAlert.lowercase()
                    if (dataCode == "5" || alertLower.contains("sim no")) {
                        val msg = lastJsAlert.ifEmpty { "Device SIM no already exists." }
                        evalJs(PortalScripts.clickCancelJs()) { onDeviceSubmitError(msg) }
                        return@evalJs
                    }
                    if (dataCode == "3" || dataCode == "0" || alertLower.contains("could not") || alertLower.contains("try again")) {
                        val msg = lastJsAlert.ifEmpty { "Device could not be inserted." }
                        evalJs(PortalScripts.clickCancelJs()) { onDeviceSubmitError(msg) }
                        return@evalJs
                    }
                    if (dataCode == "2" || alertLower.contains("already exists")) {
                        val alertMsg = lastJsAlert.ifEmpty { "Device already exists." }
                        evalJs(PortalScripts.clickCancelJs()) {
                            onDeviceStepCompleted("ALREADY_EXISTS", alertMsg)
                        }
                        return@evalJs
                    }
                    if (dataCode == "1") {
                        onDeviceStepCompleted("SUBMITTED", lastJsAlert.ifEmpty { "Device inserted successfully." })
                        return@evalJs
                    }

                    if (!json.optBoolean("open", true)) {
                        if (lastJsAlert.isEmpty()) {
                            if (submitModalClosedAtMs == 0L) {
                                submitModalClosedAtMs = System.currentTimeMillis()
                                scheduleNextPoll(120L)
                                return@evalJs
                            }
                            if (System.currentTimeMillis() - submitModalClosedAtMs < 250L) {
                                scheduleNextPoll(80L)
                                return@evalJs
                            }
                        }
                        val msg = lastJsAlert.ifEmpty { "Submitted" }
                        when {
                            msg.contains("sim no", ignoreCase = true) ||
                                msg.contains("could not", ignoreCase = true) ||
                                msg.contains("try again", ignoreCase = true) -> onDeviceSubmitError(msg)
                            msg.contains("already exists", ignoreCase = true) -> onDeviceStepCompleted("ALREADY_EXISTS", msg)
                            else -> onDeviceStepCompleted("SUBMITTED", msg)
                        }
                    } else {
                        val errs = json.optJSONArray("errors")
                        if (errs != null && errs.length() > 0 && elapsed > 800L) {
                            binding.reviewActionBar.visibility = View.VISIBLE
                            updateBrowserStatus("Validation error: ${errs.optString(0)}")
                            workflowState = WorkflowState.WAIT_DEVICE_REVIEW
                        } else {
                            scheduleNextPoll(50L)
                        }
                    }
                }
            }

            WorkflowState.PREFILL_VEHICLE_LOGIN -> {
                handleLoginOrPageNavigation(
                    targetUrl = PortalScripts.VEHICLE_MASTER_URL,
                    targetFragment = "/vehiclemaster/viewvehiclemasterlist",
                    statusWhenReady = "Checking IMEI & pre-filling fixed Vehicle fields...",
                    nextModalState = WorkflowState.PREFILL_VEHICLE_MODAL
                )
            }

            WorkflowState.PREFILL_VEHICLE_MODAL -> {
                evalJs(PortalScripts.checkVehicleModalReadyJs()) { json ->
                    if (!json.optBoolean("ready", false)) {
                        scheduleNextPoll(30L)
                        return@evalJs
                    }
                    val dev = currentDevice ?: return@evalJs
                    val dates = GpsBullParser.computeInstallAndWarrantyDates()
                    evalJs(PortalScripts.checkImeiAndPrefillVehicleJs(dev.imei, dates)) { res ->
                        if (res.optBoolean("retry", false)) {
                            scheduleNextPoll(100L)
                            return@evalJs
                        }
                        if (res.optBoolean("alreadyRegistered", false)) {
                            val msg = "Vehicle is already registered — IMEI ${dev.imei} is already assigned to another vehicle. Stopped filling details."
                            workflowState = WorkflowState.IDLE
                            vehicleModalPrefilled = false
                            prefs.appendLog("PHONE VEHICLE", dev.imei, "ALREADY_REGISTERED", msg)
                            refreshAuditLogs()
                            updateBrowserStatus("Already Registered: ${dev.imei}")
                            setLastStatus(msg)
                            showPersistentAlreadyAddedBanner("Vehicle Already Registered", msg)
                            showErrorDialog("Vehicle Already Registered", msg)
                            return@evalJs
                        }
                        if (!res.optBoolean("ok", false)) {
                            val err = res.optString("error", "Failed to prefill Vehicle Master")
                            workflowState = WorkflowState.IDLE
                            showErrorDialog("Vehicle Prefill Error", err)
                            return@evalJs
                        }
                        vehicleModalPrefilled = true
                        workflowState = WorkflowState.IDLE
                        updateBrowserStatus("Fixed fields & IMEI ${dev.imei} pre-filled! Enter Vehicle Reg No.")
                        showVehicleRegDialog(
                            prefillImei = dev.imei,
                            allowEditImei = false,
                            title = pendingVehiclePromptTitle,
                            headerNote = pendingVehiclePromptNote
                        )
                    }
                }
            }

            WorkflowState.WAIT_LOGIN_FOR_VEHICLE -> {
                handleLoginOrPageNavigation(
                    targetUrl = PortalScripts.VEHICLE_MASTER_URL,
                    targetFragment = "/vehiclemaster/viewvehiclemasterlist",
                    statusWhenReady = "Checking Device Id availability in Add Vehicle...",
                    nextModalState = WorkflowState.WAIT_VEHICLE_MODAL
                )
            }

            WorkflowState.WAIT_VEHICLE_MODAL -> {
                evalJs(PortalScripts.checkVehicleModalReadyJs()) { json ->
                    if (!json.optBoolean("ready", false)) {
                        scheduleNextPoll(30L)
                        return@evalJs
                    }
                    val vehicle = currentVehicle ?: return@evalJs
                    evalJs(PortalScripts.checkAndFillVehicleModalJs(vehicle)) { fillRes ->
                        handleVehicleFillResponse(vehicle, fillRes)
                    }
                }
            }

            WorkflowState.WAIT_VEHICLE_REVIEW -> {
                if (lastJsAlert.contains("already used", ignoreCase = true)) {
                    val alertMsg = lastJsAlert
                    evalJs(PortalScripts.clickCancelJs()) { onVehicleAlertFailure(alertMsg) }
                    return
                }
                evalJs(PortalScripts.checkModalStatusJs()) { json ->
                    val submitState = json.optJSONObject("submitState")
                    val dataCode = submitState?.optString("dataCode", "") ?: ""
                    val serverErr = submitState?.optString("errors", "") ?: ""
                    val httpErr = submitState?.optString("httpError", "") ?: ""
                    val sessionExpired = submitState?.optBoolean("sessionExpired", false) == true
                    val alertLower = lastJsAlert.lowercase()

                    when {
                        sessionExpired -> {
                            updateBrowserStatus("Session expired — please log in & solve CAPTCHA.")
                            binding.webView.loadUrl(PortalScripts.BASE_URL)
                            enterState(WorkflowState.WAIT_LOGIN_FOR_VEHICLE)
                        }
                        httpErr.isNotEmpty() || (serverErr.isNotEmpty() && serverErr != "null") -> {
                            onVehicleSubmitError("Server error: ${httpErr.ifEmpty { serverErr }}")
                        }
                        dataCode == "2" || dataCode == "4" ||
                            alertLower.contains("already") || alertLower.contains("mapped") || alertLower.contains("used") -> {
                            val alertMsg = lastJsAlert.ifEmpty {
                                if (dataCode == "4") "DeviceId Already Mapped with other Vehicle" else "Vehicle already exists."
                            }
                            evalJs(PortalScripts.clickCancelJs()) { onVehicleAlertFailure(alertMsg) }
                        }
                        dataCode == "5" || dataCode == "3" || dataCode == "0" ||
                            alertLower.contains("wrong") || alertLower.contains("reason") || alertLower.contains("try after") -> {
                            val errMsg = lastJsAlert.ifEmpty { "Vehicle submission failed (code $dataCode)." }
                            evalJs(PortalScripts.clickCancelJs()) { onVehicleSubmitError(errMsg) }
                        }
                        dataCode == "1" -> {
                            onVehicleStepCompleted("SUBMITTED", lastJsAlert.ifEmpty { "Vehicle inserted successfully." })
                        }
                        !json.optBoolean("open", true) -> {
                            val msg = lastJsAlert.ifEmpty { "Submitted from browser" }
                            if (msg.contains("already", ignoreCase = true) || msg.contains("mapped", ignoreCase = true) || msg.contains("used", ignoreCase = true)) {
                                onVehicleAlertFailure(msg)
                            } else if (msg.contains("wrong", ignoreCase = true) || msg.contains("reason", ignoreCase = true) || msg.contains("try after", ignoreCase = true)) {
                                onVehicleSubmitError(msg)
                            } else {
                                onVehicleStepCompleted("SUBMITTED", msg)
                            }
                        }
                        else -> scheduleNextPoll(250L)
                    }
                }
            }

            WorkflowState.WAIT_VEHICLE_SUBMIT_RESULT -> {
                evalJs(PortalScripts.checkModalStatusJs()) { json ->
                    val submitState = json.optJSONObject("submitState")
                    val dataCode = submitState?.optString("dataCode", "") ?: ""
                    val serverErr = submitState?.optString("errors", "") ?: ""
                    val httpErr = submitState?.optString("httpError", "") ?: ""
                    val sessionExpired = submitState?.optBoolean("sessionExpired", false) == true

                    if (sessionExpired) {
                        updateBrowserStatus("Session expired — please log in & solve CAPTCHA.")
                        binding.webView.loadUrl(PortalScripts.BASE_URL)
                        enterState(WorkflowState.WAIT_LOGIN_FOR_VEHICLE)
                        return@evalJs
                    }
                    if (httpErr.isNotEmpty() || (serverErr.isNotEmpty() && serverErr != "null")) {
                        onVehicleSubmitError("Server error: ${httpErr.ifEmpty { serverErr }}")
                        return@evalJs
                    }

                    val alertLower = lastJsAlert.lowercase()
                    if (dataCode == "2" || dataCode == "4" ||
                        alertLower.contains("already") || alertLower.contains("mapped") || alertLower.contains("used")
                    ) {
                        val alertMsg = lastJsAlert.ifEmpty {
                            if (dataCode == "4") "DeviceId Already Mapped with other Vehicle" else "Vehicle already exists."
                        }
                        evalJs(PortalScripts.clickCancelJs()) { onVehicleAlertFailure(alertMsg) }
                        return@evalJs
                    }
                    if (dataCode == "5" || dataCode == "3" || dataCode == "0" ||
                        alertLower.contains("wrong") || alertLower.contains("reason") || alertLower.contains("try after")
                    ) {
                        val errMsg = lastJsAlert.ifEmpty { "Vehicle submission failed (code $dataCode)." }
                        evalJs(PortalScripts.clickCancelJs()) { onVehicleSubmitError(errMsg) }
                        return@evalJs
                    }
                    if (dataCode == "1") {
                        onVehicleStepCompleted("SUBMITTED", lastJsAlert.ifEmpty { "Vehicle inserted successfully." })
                        return@evalJs
                    }

                    if (!json.optBoolean("open", true)) {
                        if (lastJsAlert.isEmpty()) {
                            if (submitModalClosedAtMs == 0L) {
                                submitModalClosedAtMs = System.currentTimeMillis()
                                scheduleNextPoll(120L)
                                return@evalJs
                            }
                            if (System.currentTimeMillis() - submitModalClosedAtMs < 250L) {
                                scheduleNextPoll(80L)
                                return@evalJs
                            }
                        }
                        val msg = lastJsAlert.ifEmpty { "Submitted" }
                        when {
                            msg.contains("already", ignoreCase = true) ||
                                msg.contains("mapped", ignoreCase = true) ||
                                msg.contains("used", ignoreCase = true) -> onVehicleAlertFailure(msg)
                            msg.contains("wrong", ignoreCase = true) ||
                                msg.contains("reason", ignoreCase = true) ||
                                msg.contains("try after", ignoreCase = true) -> onVehicleSubmitError(msg)
                            else -> onVehicleStepCompleted("SUBMITTED", msg)
                        }
                    } else {
                        val errs = json.optJSONArray("errors")
                        if (errs != null && errs.length() > 0 && elapsed > 800L) {
                            binding.reviewActionBar.visibility = View.VISIBLE
                            updateBrowserStatus("Validation error: ${errs.optString(0)}")
                            workflowState = WorkflowState.WAIT_VEHICLE_REVIEW
                        } else {
                            scheduleNextPoll(50L)
                        }
                    }
                }
            }

            WorkflowState.IDLE -> Unit
        }
    }

    private fun handleLoginOrPageNavigation(
        targetUrl: String,
        targetFragment: String,
        statusWhenReady: String,
        nextModalState: WorkflowState
    ) {
        evalJs(PortalScripts.checkPageStateJs()) { json ->
            val hasLogin = json.optBoolean("hasLogin", false)
            val hasAdd = json.optBoolean("hasAddBtn", false)
            val hasLoggedInMenu = json.optBoolean("hasLoggedInMenu", false)
            val url = json.optString("url")

            when {
                url.contains(targetFragment) && hasAdd -> {
                    evalJs(PortalScripts.clickAddNewButtonJs()) { res ->
                        if (res.optBoolean("pendingClose", false)) {
                            scheduleNextPoll(40L)
                        } else if (!res.optBoolean("ok", true)) {
                            scheduleNextPoll(100L)
                        } else {
                            updateBrowserStatus(statusWhenReady)
                            enterState(nextModalState)
                        }
                    }
                }
                hasLoggedInMenu && !url.contains(targetFragment) -> {
                    binding.webView.loadUrl(targetUrl)
                    scheduleNextPoll(200L)
                }
                hasLogin -> {
                    updateBrowserStatus("Please enter credentials + CAPTCHA and tap Login.")
                    scheduleNextPoll(300L)
                }
                else -> scheduleNextPoll(200L)
            }
        }
    }

    private fun triggerModalSubmit() {
        val current = workflowState
        val nextState = when (current) {
            WorkflowState.WAIT_DEVICE_MODAL, WorkflowState.WAIT_DEVICE_REVIEW -> WorkflowState.WAIT_DEVICE_SUBMIT_RESULT
            WorkflowState.WAIT_VEHICLE_MODAL, WorkflowState.WAIT_VEHICLE_REVIEW -> WorkflowState.WAIT_VEHICLE_SUBMIT_RESULT
            else -> return
        }
        binding.reviewActionBar.visibility = View.GONE
        lastJsAlert = ""
        evalJs(PortalScripts.clickSubmitJs()) { res ->
            if (!res.optBoolean("ok", false)) {
                val err = res.optString("error", "Form validation failed before submit")
                binding.reviewActionBar.visibility = View.VISIBLE
                workflowState = if (nextState == WorkflowState.WAIT_DEVICE_SUBMIT_RESULT) {
                    WorkflowState.WAIT_DEVICE_REVIEW
                } else {
                    WorkflowState.WAIT_VEHICLE_REVIEW
                }
                updateBrowserStatus("Submit blocked: $err")
                showErrorDialog("Submission Validation Error", err)
            } else {
                enterState(nextState)
            }
        }
    }

    private fun cancelModalAndHandleSkip() {
        binding.reviewActionBar.visibility = View.GONE
        val wasDevice = workflowState == WorkflowState.WAIT_DEVICE_REVIEW
        val wasVehicle = workflowState == WorkflowState.WAIT_VEHICLE_REVIEW
        workflowState = WorkflowState.IDLE
        activePollRunnable?.let { handler.removeCallbacks(it) }

        evalJs(PortalScripts.clickCancelJs()) {
            if (wasDevice) {
                currentDevice?.let { dev ->
                    prefs.appendLog("PHONE DEVICE", dev.imei, "SKIPPED", "Cancelled by user")
                    showVehicleRegDialog(
                        prefillImei = dev.imei,
                        allowEditImei = false,
                        headerNote = "Device skipped. Still add Vehicle for IMEI ${dev.imei}?"
                    )
                }
            } else if (wasVehicle) {
                currentVehicle?.let { v ->
                    prefs.appendLog("PHONE VEHICLE", v.vehicleReg, "SKIPPED", "Cancelled by user")
                }
                runNextPhoneDevice()
            }
        }
    }

    private fun onDeviceStepCompleted(status: String, note: String) {
        activePollRunnable?.let { handler.removeCallbacks(it) }
        binding.reviewActionBar.visibility = View.GONE
        workflowState = WorkflowState.IDLE
        lastJsAlert = ""

        val dev = currentDevice ?: return
        prefs.appendLog("PHONE DEVICE", dev.imei, status, note)
        refreshAuditLogs()
        setLastStatus("Device ${dev.imei}: $status — $note")

        val isAlreadyAdded = status == "ALREADY_EXISTS"
        if (isAlreadyAdded) {
            showPersistentAlreadyAddedBanner(
                "Device Already Added",
                "IMEI ${dev.imei} — $note"
            )
            Toast.makeText(
                this,
                "Notice: Device ${dev.imei} is already added in Device Masters!",
                Toast.LENGTH_LONG
            ).show()
            updateBrowserStatus("Notice: Device ${dev.imei} is already added!")
        }

        if (dev.vehicleReg.isNotEmpty()) {
            if (isAlreadyAdded) {
                AlertDialog.Builder(this)
                    .setTitle("Device Already Added")
                    .setMessage("Device ${dev.imei} is already added in Device Masters.\n\nContinue to Vehicle Master for ${dev.vehicleReg}?")
                    .setPositiveButton("Continue") { _, _ -> startPhoneVehicleStep(dev.vehicleReg, dev.imei) }
                    .setNegativeButton("Stop", null)
                    .show()
            } else {
                startPhoneVehicleStep(dev.vehicleReg, dev.imei)
            }
        } else {
            pendingVehiclePromptTitle = if (isAlreadyAdded) "Device Already Added — Add Vehicle" else "Add Vehicle"
            pendingVehiclePromptNote = if (isAlreadyAdded) {
                "Device ${dev.imei} is already added in Device Masters.\nFixed Vehicle fields are pre-filled — enter Vehicle Reg No:"
            } else {
                "Device ${dev.imei} submitted!\nFixed Vehicle fields are pre-filled — enter Vehicle Reg No:"
            }
            vehicleModalPrefilled = false
            updateBrowserStatus(
                if (isAlreadyAdded) {
                    "Device ${dev.imei} already added! Pre-filling Vehicle Master..."
                } else {
                    "Opening Vehicle Master to prefill for ${dev.imei}..."
                }
            )
            navigateOrReuse(PortalScripts.VEHICLE_MASTER_URL, "/vehiclemaster/viewvehiclemasterlist", WorkflowState.PREFILL_VEHICLE_LOGIN)
        }
    }

    private fun handleVehicleFillResponse(vehicle: VehicleEntry, fillRes: JSONObject) {
        if (fillRes.optBoolean("retry", false)) {
            if (workflowState == WorkflowState.WAIT_VEHICLE_MODAL) {
                scheduleNextPoll(100L)
            } else {
                handler.postDelayed({
                    evalJs(PortalScripts.finishVehicleWithRegJs(vehicle)) { retryRes ->
                        handleVehicleFillResponse(vehicle, retryRes)
                    }
                }, 100L)
            }
            return
        }
        if (fillRes.optBoolean("alreadyRegistered", false)) {
            val msg = "Vehicle is already registered — IMEI ${vehicle.imei} is already assigned to another vehicle. Stopped filling details."
            workflowState = WorkflowState.IDLE
            binding.reviewActionBar.visibility = View.GONE
            prefs.appendLog("PHONE VEHICLE", "${vehicle.vehicleReg} (${vehicle.imei})", "ALREADY_REGISTERED", msg)
            refreshAuditLogs()
            updateBrowserStatus("Already Registered: ${vehicle.imei}")
            setLastStatus(msg)
            showPersistentAlreadyAddedBanner("Vehicle Already Registered", msg)
            showErrorDialog("Vehicle Already Registered", msg)
            return
        }

        if (!fillRes.optBoolean("ok", false)) {
            val err = fillRes.optString("error", "Vehicle form verification failed")
            workflowState = WorkflowState.IDLE
            prefs.appendLog("PHONE VEHICLE", vehicle.vehicleReg, "ERROR", err)
            showErrorDialog("Vehicle Form Error", err)
            return
        }

        val district = fillRes.optString("district", vehicle.districtName)
        if (binding.switchAutoSubmit.isChecked) {
            updateBrowserStatus("Vehicle ${vehicle.vehicleReg} ($district) filled — submitting...")
            triggerModalSubmit()
        } else {
            updateBrowserStatus("Vehicle ${vehicle.vehicleReg} ($district) filled — review & tap Submit Form.")
            binding.reviewActionBar.visibility = View.VISIBLE
            enterState(WorkflowState.WAIT_VEHICLE_REVIEW)
        }
    }

    private fun onDeviceSubmitError(errMsg: String) {
        activePollRunnable?.let { handler.removeCallbacks(it) }
        binding.reviewActionBar.visibility = View.GONE
        workflowState = WorkflowState.IDLE

        val dev = currentDevice ?: return
        prefs.appendLog("PHONE DEVICE", dev.imei, "ERROR", errMsg)
        refreshAuditLogs()
        setLastStatus("Device ${dev.imei} error: $errMsg")
        updateBrowserStatus("Device error: $errMsg")
        showErrorDialog("Device Submission Error", errMsg)
    }

    private fun onVehicleSubmitError(errMsg: String) {
        activePollRunnable?.let { handler.removeCallbacks(it) }
        binding.reviewActionBar.visibility = View.GONE
        workflowState = WorkflowState.IDLE

        val v = currentVehicle ?: return
        prefs.appendLog("PHONE VEHICLE", "${v.vehicleReg} (${v.imei})", "ERROR", errMsg)
        refreshAuditLogs()
        setLastStatus("Vehicle ${v.vehicleReg} error: $errMsg")
        updateBrowserStatus("Vehicle error: $errMsg")
        showErrorDialog("Vehicle Submission Error", errMsg)
    }

    private fun onVehicleAlertFailure(alertMsg: String) {
        activePollRunnable?.let { handler.removeCallbacks(it) }
        binding.reviewActionBar.visibility = View.GONE
        workflowState = WorkflowState.IDLE

        val v = currentVehicle ?: return
        prefs.appendLog("PHONE VEHICLE", "${v.vehicleReg} (${v.imei})", "ALREADY_REGISTERED", alertMsg)
        refreshAuditLogs()
        setLastStatus("Vehicle ${v.vehicleReg}: $alertMsg")
        updateBrowserStatus("Vehicle warning: $alertMsg")
        showPersistentAlreadyAddedBanner(
            "Vehicle Already Added",
            "${v.vehicleReg} (IMEI ${v.imei}): $alertMsg"
        )
        showErrorDialog("Vehicle Already Registered", alertMsg)
    }

    private fun onVehicleStepCompleted(status: String, note: String) {
        activePollRunnable?.let { handler.removeCallbacks(it) }
        binding.reviewActionBar.visibility = View.GONE
        workflowState = WorkflowState.IDLE
        lastJsAlert = ""

        val v = currentVehicle ?: return
        prefs.appendLog("PHONE VEHICLE", "${v.vehicleReg} (${v.imei})", status, note)
        refreshAuditLogs()
        setLastStatus("Vehicle ${v.vehicleReg}: $status — $note")
        updateBrowserStatus("Vehicle ${v.vehicleReg} saved!")
        Toast.makeText(this, "Vehicle ${v.vehicleReg} saved!", Toast.LENGTH_LONG).show()
        runNextPhoneDevice()
    }

    private fun getAppVersionName(): String {
        return runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.9.0"
        }.getOrDefault("1.9.0")
    }

    private fun checkForUpdatesFromUi() {
        val token = binding.etGithubToken.text?.toString().orEmpty().trim()
        prefs.githubToken = token
        val bridgeUrl = binding.etPcBridgeUrl.text?.toString().orEmpty().trim()
        prefs.pcBridgeUrl = bridgeUrl
        val currentVersion = getAppVersionName()

        binding.btnCheckUpdates.isEnabled = false
        binding.tvUpdateStatus.text = "Checking for updates..."

        ioExecutor.execute {
            val info = UpdateManager.checkForUpdates(currentVersion, bridgeUrl, token)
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
        val msg = "New version v${info.latestVersion} found via ${info.source} (installed: v${info.currentVersion}).\n\n${info.releaseNotes}".trim()
        AlertDialog.Builder(this)
            .setTitle("Update Available")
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

    private fun evalJs(script: String, onResult: (JSONObject) -> Unit) {
        binding.webView.evaluateJavascript(script) { raw ->
            val obj = parseJsJsonResult(raw)
            onResult(obj)
        }
    }

    private fun parseJsJsonResult(raw: String?): JSONObject {
        if (raw == null || raw == "null") return JSONObject()
        val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            runCatching { JSONObject("{\"v\":$raw}").getString("v") }.getOrElse { raw }
        } else {
            raw
        }
        return runCatching { JSONObject(unquoted) }.getOrElse { JSONObject() }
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

    private fun reconstructMinimalBlock(d: DeviceEntry): String = """
        UID: ${d.uid}
        Vahan: ${d.vahan}
        IMEI: ${d.imei}
        ICCID: ${d.iccid}
        Phone 1: ${if (d.esim1ProviderName == "Airtel") d.esim1Number else if (d.esim2ProviderName == "Airtel") d.esim2Number else "0000000000"}
        Phone 2: ${if (d.esim1ProviderName == "BSNL") d.esim1Number else if (d.esim2ProviderName == "BSNL") d.esim2Number else "0000000000"}
        Phone 3: ${if (d.esim1ProviderName == "Vodafone") d.esim1Number else if (d.esim2ProviderName == "Vodafone") d.esim2Number else "0000000000"}
        Billing Network: ${d.billingNetwork}
    """.trimIndent()

    override fun onDestroy() {
        handler.removeCallbacks(keepAliveRunnable)
        activePollRunnable?.let { handler.removeCallbacks(it) }
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
