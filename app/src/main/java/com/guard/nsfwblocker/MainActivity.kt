package com.guard.nsfwblocker

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AUTO_CAPTURE = "auto_capture"
    }

    private data class AppPickerItem(
        val packageName: String,
        val label: String,
        val isAutoRisky: Boolean,
        val isLockedSelected: Boolean,
        var isChecked: Boolean
    )

    private lateinit var tvLockStatus: TextView
    private lateinit var layoutSetupWizard: LinearLayout
    private lateinit var tvSetupStepBattery: TextView
    private lateinit var tvSetupStepAdmin: TextView
    private lateinit var tvSetupStepAccessibility: TextView
    private lateinit var tvSetupStepCapture: TextView
    private lateinit var btnStartAutoSetup: Button
    private lateinit var layoutMainDashboard: LinearLayout
    private lateinit var tvSelectedAppsSummary: TextView
    private lateinit var tvFooterDeviceOwner: TextView
    private lateinit var switchMonitoringEnabled: Switch
    private lateinit var switchSmartWhitelist: Switch
    private lateinit var switchStrictMode: Switch
    private lateinit var switchAntiTamper: Switch

    private var isUpdatingUi = false
    private var autoSetupRunning = false
    private var batteryStepAttempted = false
    private var pendingLockDurationMs = 0L
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private val batteryLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        batteryStepAttempted = true
        if (autoSetupRunning) advanceAutoSetup() else updateUI()
    }

    private val adminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (autoSetupRunning) {
            if (isDeviceAdminActive()) {
                advanceAutoSetup()
            } else {
                autoSetupRunning = false
                Toast.makeText(this, "برای ادامه، مجوز Device Admin را تایید کنید", Toast.LENGTH_SHORT).show()
                updateUI()
            }
        } else {
            updateUI()
        }
    }

    private val accessibilityLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (autoSetupRunning) {
            if (isAccessibilityEnabled()) {
                advanceAutoSetup()
            } else {
                autoSetupRunning = false
                Toast.makeText(this, "لطفاً سرویس سپر هوشمند را در دسترس‌پذیری فعال کنید", Toast.LENGTH_SHORT).show()
                updateUI()
            }
        } else {
            updateUI()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        autoSetupRunning = false
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            GuardPrefs.setMonitoringEnabled(this, true)
            val serviceIntent = Intent(this, LegacyScreenCaptureService::class.java).apply {
                putExtra(LegacyScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(LegacyScreenCaptureService.EXTRA_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            if (pendingLockDurationMs > 0L) {
                val dur = pendingLockDurationMs
                pendingLockDurationMs = 0L
                GuardPrefs.lockForDuration(this, dur)
                DeviceOwnerHelper.syncPolicies(this, force = true)
                Toast.makeText(this, "اسکن صفحه و قفل زمان‌دار فعال شدند 🔒", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "اسکن صفحه اندروید ۱۰ فعال شد ✓", Toast.LENGTH_SHORT).show()
            }
        } else {
            pendingLockDurationMs = 0L
            if (!GuardPrefs.isLocked(this)) {
                GuardPrefs.setMonitoringEnabled(this, false)
            }
            Toast.makeText(this, "مجوز اسکن صفحه اندروید ۱۰ داده نشد", Toast.LENGTH_SHORT).show()
        }
        updateUI()
    }

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvLockStatus = findViewById(R.id.tvLockStatus)
        layoutSetupWizard = findViewById(R.id.layoutSetupWizard)
        tvSetupStepBattery = findViewById(R.id.tvSetupStepBattery)
        tvSetupStepAdmin = findViewById(R.id.tvSetupStepAdmin)
        tvSetupStepAccessibility = findViewById(R.id.tvSetupStepAccessibility)
        tvSetupStepCapture = findViewById(R.id.tvSetupStepCapture)
        btnStartAutoSetup = findViewById(R.id.btnStartAutoSetup)
        layoutMainDashboard = findViewById(R.id.layoutMainDashboard)
        tvSelectedAppsSummary = findViewById(R.id.tvSelectedAppsSummary)
        tvFooterDeviceOwner = findViewById(R.id.tvFooterDeviceOwner)
        switchMonitoringEnabled = findViewById(R.id.switchMonitoringEnabled)
        switchSmartWhitelist = findViewById(R.id.switchSmartWhitelist)
        switchStrictMode = findViewById(R.id.switchStrictMode)
        switchAntiTamper = findViewById(R.id.switchAntiTamper)

        tvSetupStepCapture.visibility =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) View.VISIBLE else View.GONE

        btnStartAutoSetup.setOnClickListener {
            batteryStepAttempted = false
            autoSetupRunning = true
            advanceAutoSetup()
        }

        findViewById<TextView>(R.id.tvSetupDeviceOwnerLink).setOnClickListener {
            showDeviceOwnerDialog()
        }

        tvFooterDeviceOwner.setOnClickListener {
            showDeviceOwnerDialog()
        }

        findViewById<Button>(R.id.btnManageApps).setOnClickListener {
            openAppPickerDialog()
        }

        switchMonitoringEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            if (GuardPrefs.isLocked(this) && !isChecked) {
                isUpdatingUi = true
                switchMonitoringEnabled.isChecked = true
                isUpdatingUi = false
                Toast.makeText(this, "در حالت قفل امکان خاموش کردن پایش وجود ندارد 🔒", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }

            if (isChecked && Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !LegacyScreenCaptureService.isRunning) {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            } else {
                GuardPrefs.setMonitoringEnabled(this, isChecked)
                if (!isChecked) {
                    LegacyScreenCaptureService.stopService(this)
                }
                GuardAccessibilityService.instance?.refreshCaptureState()
                updateUI()
            }
        }

        switchSmartWhitelist.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            GuardPrefs.setSmartWhitelist(this, isChecked)
            GuardAccessibilityService.instance?.refreshCaptureState()
        }

        switchStrictMode.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            if (GuardPrefs.isLocked(this) && !isChecked) {
                isUpdatingUi = true
                switchStrictMode.isChecked = true
                isUpdatingUi = false
                Toast.makeText(this, "در حالت قفل، کاهش حساسیت مجاز نیست 🔒", Toast.LENGTH_SHORT).show()
            } else {
                GuardPrefs.setStrictMode(this, isChecked)
            }
        }

        switchAntiTamper.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            if (GuardPrefs.isLocked(this) && !isChecked) {
                isUpdatingUi = true
                switchAntiTamper.isChecked = true
                isUpdatingUi = false
                Toast.makeText(this, "تا پایان زمان قفل امکان خاموش کردن وجود ندارد 🔒", Toast.LENGTH_SHORT).show()
            } else {
                GuardPrefs.setAntiTamperEnabled(this, isChecked)
                DeviceOwnerHelper.syncPolicies(this, force = true)
            }
        }

        findViewById<Button>(R.id.btnLock1Hour).setOnClickListener {
            activateLock(60 * 60 * 1000L)
        }
        findViewById<Button>(R.id.btnLock24Hours).setOnClickListener {
            activateLock(24 * 60 * 60 * 1000L)
        }
        findViewById<Button>(R.id.btnLock7Days).setOnClickListener {
            activateLock(7 * 24 * 60 * 60 * 1000L)
        }
        findViewById<Button>(R.id.btnLockCustomDate).setOnClickListener {
            openCustomDateLockPicker()
        }

        handleAutoCaptureIntent(intent)

        val p = getSharedPreferences("guard_prefs", Context.MODE_PRIVATE)
        val firstAutoDone = p.getBoolean("first_auto_prompt_done", false)
        if (!firstAutoDone && !areSetupWizardPermissionsReady()) {
            p.edit().putBoolean("first_auto_prompt_done", true).apply()
            tvLockStatus.postDelayed({
                if (!isFinishing && !areSetupWizardPermissionsReady()) {
                    batteryStepAttempted = false
                    autoSetupRunning = true
                    advanceAutoSetup()
                }
            }, 350L)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoCaptureIntent(intent)
    }

    private fun handleAutoCaptureIntent(inIntent: Intent?) {
        if (inIntent?.getBooleanExtra(EXTRA_AUTO_CAPTURE, false) == true) {
            inIntent.removeExtra(EXTRA_AUTO_CAPTURE)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !LegacyScreenCaptureService.isRunning) {
                tvLockStatus.postDelayed({
                    if (!isFinishing && !LegacyScreenCaptureService.isRunning) {
                        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
                    }
                }, 250L)
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun advanceAutoSetup() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !batteryStepAttempted) {
            batteryStepAttempted = true
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            batteryLauncher.launch(intent)
            return
        }

        if (!isDeviceAdminActive()) {
            val compName = ComponentName(this, GuardDeviceAdminReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, compName)
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "فعال‌سازی برای جلوگیری از حذف خودسرانه برنامه"
                )
            }
            adminLauncher.launch(intent)
            return
        }

        if (!isAccessibilityEnabled()) {
            Toast.makeText(
                this,
                "سرویس «سپر هوشمند» را فعال کنید و برگردید",
                Toast.LENGTH_LONG
            ).show()
            accessibilityLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            GuardPrefs.isMonitoringEnabled(this) &&
            !LegacyScreenCaptureService.isRunning
        ) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            return
        }

        autoSetupRunning = false
        updateUI()
    }

    private fun areSetupWizardPermissionsReady(): Boolean {
        val acc = isAccessibilityEnabled()
        val admin = isDeviceAdminActive()
        val needsCapture = Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            GuardPrefs.isMonitoringEnabled(this) &&
            !LegacyScreenCaptureService.isRunning
        return acc && admin && !needsCapture
    }

    private fun openCustomDateLockPicker() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_custom_lock, null)
        val btnPickDate = view.findViewById<Button>(R.id.btnPickDate)
        val btnPickTime = view.findViewById<Button>(R.id.btnPickTime)
        val tvSelectedDate = view.findViewById<TextView>(R.id.tvSelectedDate)
        val tvSelectedTime = view.findViewById<TextView>(R.id.tvSelectedTime)
        val etDays = view.findViewById<EditText>(R.id.etDays)
        val etHours = view.findViewById<EditText>(R.id.etHours)
        val etMinutes = view.findViewById<EditText>(R.id.etMinutes)
        val tvLockPreview = view.findViewById<TextView>(R.id.tvLockPreview)

        val targetCal = Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, 1)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        var isUpdatingFields = false

        fun refreshPreview(updateInputs: Boolean) {
            val nowMs = System.currentTimeMillis()
            val diff = (targetCal.timeInMillis - nowMs).coerceAtLeast(0L)
            val days = diff / (1000L * 60 * 60 * 24)
            val hours = (diff / (1000L * 60 * 60)) % 24
            val mins = (diff / (1000L * 60)) % 60

            tvSelectedDate.text = "تاریخ: ${formatPersianDateOnly(targetCal.timeInMillis)}"
            tvSelectedTime.text = String.format(
                Locale.US,
                "ساعت: %02d:%02d",
                targetCal.get(Calendar.HOUR_OF_DAY),
                targetCal.get(Calendar.MINUTE)
            )
            tvLockPreview.text = if (diff < 60_000L) {
                "خطا: زمان انتخابی باید حداقل ۱ دقیقه از الان جلوتر باشد."
            } else {
                "پایان قفل: ${formatPersianDateTime(targetCal.timeInMillis)}\nمدت: $days روز، $hours ساعت و $mins دقیقه"
            }

            if (updateInputs) {
                isUpdatingFields = true
                etDays.setText(days.toString())
                etHours.setText(hours.toString())
                etMinutes.setText(mins.toString())
                isUpdatingFields = false
            }
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isUpdatingFields) return
                val d = etDays.text.toString().toLongOrNull() ?: 0L
                val h = etHours.text.toString().toLongOrNull() ?: 0L
                val m = etMinutes.text.toString().toLongOrNull() ?: 0L
                val totalMs = ((d * 24L * 60L) + (h * 60L) + m) * 60_000L
                targetCal.timeInMillis = System.currentTimeMillis() + totalMs
                targetCal.set(Calendar.SECOND, 0)
                targetCal.set(Calendar.MILLISECOND, 0)
                refreshPreview(updateInputs = false)
            }
        }

        etDays.addTextChangedListener(watcher)
        etHours.addTextChangedListener(watcher)
        etMinutes.addTextChangedListener(watcher)

        btnPickDate.setOnClickListener {
            val dp = DatePickerDialog(
                this,
                { _, year, month, dayOfMonth ->
                    targetCal.set(Calendar.YEAR, year)
                    targetCal.set(Calendar.MONTH, month)
                    targetCal.set(Calendar.DAY_OF_MONTH, dayOfMonth)
                    refreshPreview(updateInputs = true)
                },
                targetCal.get(Calendar.YEAR),
                targetCal.get(Calendar.MONTH),
                targetCal.get(Calendar.DAY_OF_MONTH)
            )
            dp.datePicker.minDate = System.currentTimeMillis() - 1000L
            dp.show()
        }

        btnPickTime.setOnClickListener {
            TimePickerDialog(
                this,
                { _, hourOfDay, minute ->
                    targetCal.set(Calendar.HOUR_OF_DAY, hourOfDay)
                    targetCal.set(Calendar.MINUTE, minute)
                    targetCal.set(Calendar.SECOND, 0)
                    refreshPreview(updateInputs = true)
                },
                targetCal.get(Calendar.HOUR_OF_DAY),
                targetCal.get(Calendar.MINUTE),
                true
            ).show()
        }

        refreshPreview(updateInputs = true)

        val dialog = AlertDialog.Builder(this)
            .setTitle("تنظیم تاریخ، ساعت و دقیقه قفل")
            .setView(view)
            .setPositiveButton("شروع قفل زمان‌دار 🔒", null)
            .setNegativeButton("انصراف", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val diff = targetCal.timeInMillis - System.currentTimeMillis()
                if (diff < 60_000L) {
                    tvLockPreview.text = "خطا: زمان انتخابی باید حداقل ۱ دقیقه از الان جلوتر باشد!"
                    Toast.makeText(
                        this,
                        "لطفاً زمانی حداقل ۱ دقیقه جلوتر انتخاب کنید",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                val existingUntil = GuardPrefs.getLockUntilMillis(this)
                if (existingUntil > 0L && targetCal.timeInMillis <= existingUntil) {
                    tvLockPreview.text = "خطا: در حالت قفل فقط می‌توانید زمان را به بعد از قفل فعلی منتقل کنید!"
                    Toast.makeText(
                        this,
                        "زمان جدید باید بیشتر از قفل فعلی باشد!",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                if (activateLock(diff)) {
                    dialog.dismiss()
                }
            }
        }

        dialog.show()
    }

    private fun openAppPickerDialog() {
        Toast.makeText(this, "در حال بررسی لیست برنامه‌ها...", Toast.LENGTH_SHORT).show()
        bgExecutor.execute {
            val pm = packageManager
            val browsers = AppClassifier.getBrowserPackages(pm)
            val savedSet = GuardPrefs.getSelectedPackages(this)
            val editLocked = GuardPrefs.isAppListEditLocked(this)
            val hasCustom = GuardPrefs.isUseCustomAppList(this)

            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { app ->
                    val pkg = app.packageName
                    if (pkg == packageName || pkg == "com.android.systemui") return@filter false
                    val isUserApp = (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                        (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    val isRisky = AppClassifier.isRiskyPackage(this, app, browsers)
                    isUserApp || isRisky || (pkg in savedSet)
                }
                .map { app ->
                    val pkg = app.packageName
                    val label = pm.getApplicationLabel(app)?.toString() ?: pkg
                    val isRisky = AppClassifier.isRiskyPackage(this, app, browsers)
                    val checked = if (hasCustom) (pkg in savedSet) else false
                    val locked = editLocked && (pkg in savedSet)
                    AppPickerItem(pkg, label, isRisky, locked, checked)
                }
                .sortedWith(
                    compareByDescending<AppPickerItem> { it.isChecked }
                        .thenByDescending { it.isAutoRisky }
                        .thenBy { it.label.lowercase() }
                )

            runOnUiThread {
                showAppPickerUi(apps, editLocked)
            }
        }
    }

    private fun showAppPickerUi(items: List<AppPickerItem>, editLocked: Boolean) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_app_picker, null)
        val tvNotice = dialogView.findViewById<TextView>(R.id.tvPickerNotice)
        val lvApps = dialogView.findViewById<ListView>(R.id.lvApps)
        val switchAutoNew = dialogView.findViewById<Switch>(R.id.switchAutoNewApps)

        switchAutoNew.isChecked = GuardPrefs.isAutoDetectNewApps(this)
        switchAutoNew.isEnabled = !editLocked

        tvNotice.text = if (editLocked) {
            "پایش فعال است: فقط می‌توانید برنامه جدید اضافه کنید. برای حذف از لیست، ابتدا در صفحه اصلی پایش را خاموش کنید."
        } else {
            "پایش غیرفعال است: می‌توانید برنامه‌های لیست را آزادانه ویرایش (اضافه یا حذف) کنید."
        }

        val adapter = object : ArrayAdapter<AppPickerItem>(this, 0, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: LayoutInflater.from(context)
                    .inflate(R.layout.item_app_picker, parent, false)
                val item = items[position]
                val tvName = view.findViewById<TextView>(R.id.tvAppName)
                val tvMeta = view.findViewById<TextView>(R.id.tvAppMeta)
                val cb = view.findViewById<CheckBox>(R.id.cbAppSelected)

                tvName.text = item.label
                tvMeta.text = when {
                    item.isLockedSelected -> "🔒 در حال پایش (برای حذف، پایش را خاموش کنید)"
                    item.isAutoRisky -> "پیشنهادی (مرورگر / شبکه اجتماعی / ویدیو)"
                    else -> item.packageName
                }
                cb.isChecked = item.isChecked
                cb.isEnabled = !item.isLockedSelected
                return view
            }
        }

        lvApps.adapter = adapter
        lvApps.setOnItemClickListener { _, _, position, _ ->
            val item = items[position]
            if (item.isLockedSelected && item.isChecked) {
                Toast.makeText(
                    this,
                    "تا وقتی پایش یا قفل فعال است قابل حذف نیست (ابتدا پایش را خاموش کنید)",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                item.isChecked = !item.isChecked
                adapter.notifyDataSetChanged()
            }
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("برنامه‌های تحت پایش")
            .setView(dialogView)
            .setPositiveButton("ذخیره تغییرات ✓") { _, _ ->
                val chosen = items.filter { it.isChecked }.map { it.packageName }.toSet()
                if (chosen.isEmpty()) {
                    Toast.makeText(this, "حداقل یک برنامه انتخاب کنید", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (!editLocked) {
                    GuardPrefs.setAutoDetectNewApps(this, switchAutoNew.isChecked)
                }
                GuardPrefs.saveSelectedPackages(this, chosen)
                AppClassifier.clearCache()
                GuardAccessibilityService.instance?.refreshCaptureState()
                updateUI()
                Toast.makeText(this, "لیست برنامه‌های تحت پایش ذخیره شد ✓", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("بستن", null)

        if (!editLocked && GuardPrefs.isUseCustomAppList(this)) {
            builder.setNeutralButton("بازگشت به حالت عمومی") { _, _ ->
                GuardPrefs.clearCustomAppListIfAllowed(this)
                GuardAccessibilityService.instance?.refreshCaptureState()
                updateUI()
            }
        }

        builder.show()
    }

    private fun formatPersianDateOnly(timeMillis: Long): String {
        return try {
            val uLocale = android.icu.util.ULocale("fa_IR@calendar=persian")
            val sdf = android.icu.text.SimpleDateFormat("yyyy/MM/dd", uLocale)
            sdf.format(Date(timeMillis))
        } catch (_: Throwable) {
            SimpleDateFormat("yyyy/MM/dd", Locale.getDefault()).format(Date(timeMillis))
        }
    }

    private fun formatPersianDateTime(timeMillis: Long): String {
        return try {
            val uLocale = android.icu.util.ULocale("fa_IR@calendar=persian")
            val sdf = android.icu.text.SimpleDateFormat("yyyy/MM/dd - HH:mm", uLocale)
            sdf.format(Date(timeMillis))
        } catch (_: Throwable) {
            SimpleDateFormat("yyyy/MM/dd - HH:mm", Locale.getDefault()).format(Date(timeMillis))
        }
    }

    private fun showDeviceOwnerDialog() {
        val cmd = DeviceOwnerHelper.getAdbCommand(this)
        val isOwner = DeviceOwnerHelper.isDeviceOwner(this)

        val msg = if (isOwner) {
            "حالت Device Owner فعال است! حذف برنامه، Force Stop، Safe Mode و تغییر ساعت سیستم‌عامل هنگام قفل مسدود می‌شوند."
        } else {
            "برای فعال‌سازی ضدحذف مطلق، اکانت‌های گوشی را موقتاً بردارید و دستور زیر را یک‌بار در ADB اجرا کنید:\n\n$cmd"
        }

        AlertDialog.Builder(this)
            .setTitle("وضعیت Device Owner")
            .setMessage(msg)
            .setPositiveButton("کپی دستور ADB") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("ADB Command", cmd))
                Toast.makeText(this, "دستور کپی شد", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("بستن", null)
            .show()
    }

    private fun activateLock(durationMillis: Long): Boolean {
        if (!isAccessibilityEnabled() || !isDeviceAdminActive()) {
            updateUI()
            Toast.makeText(this, "ابتدا مجوزهای لازم را تکمیل کنید", Toast.LENGTH_SHORT).show()
            return false
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !LegacyScreenCaptureService.isRunning) {
            pendingLockDurationMs = durationMillis
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            return true
        }

        GuardPrefs.lockForDuration(this, durationMillis)
        DeviceOwnerHelper.syncPolicies(this, force = true)
        GuardAccessibilityService.instance?.refreshCaptureState()
        updateUI()
        Toast.makeText(this, "قفل زمان‌دار و محافظ ضدتغییر قفل شدند 🔒", Toast.LENGTH_SHORT).show()
        return true
    }

    override fun onResume() {
        super.onResume()
        if (GuardPrefs.checkTimerExpiration(this)) {
            LegacyScreenCaptureService.stopService(this)
        }
        if (!GuardPrefs.isLocked(this) && !GuardPrefs.isAntiTamperEnabled(this)) {
            GuardPrefs.clearSettingsLock(this)
        }
        DeviceOwnerHelper.syncPolicies(this, force = true)
        updateUI()
    }

    private fun updateUI() {
        val accEnabled = isAccessibilityEnabled()
        val adminEnabled = isDeviceAdminActive()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryIgnored = pm.isIgnoringBatteryOptimizations(packageName)
        val monitoring = GuardPrefs.isMonitoringEnabled(this)
        val needsCaptureNow = Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            monitoring &&
            !LegacyScreenCaptureService.isRunning

        val allReady = accEnabled && adminEnabled && !needsCaptureNow

        if (allReady) {
            layoutSetupWizard.visibility = View.GONE
            layoutMainDashboard.visibility = View.VISIBLE
        } else {
            layoutSetupWizard.visibility = View.VISIBLE
            layoutMainDashboard.visibility = View.GONE

            tvSetupStepBattery.text = if (batteryIgnored) {
                "✓ معافیت بهینه‌سازی باتری: فعال"
            } else {
                "• معافیت بهینه‌سازی باتری: در انتظار"
            }
            tvSetupStepAdmin.text = if (adminEnabled) {
                "✓ محافظ ضدحذف (Device Admin): فعال"
            } else {
                "• محافظ ضدحذف (Device Admin): در انتظار"
            }
            tvSetupStepAccessibility.text = if (accEnabled) {
                "✓ سرویس اسکن و محافظ (Accessibility): فعال"
            } else {
                "• سرویس اسکن و محافظ (Accessibility): در انتظار"
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                tvSetupStepCapture.text = if (LegacyScreenCaptureService.isRunning) {
                    "✓ اسکن صفحه اندروید ۱۰: فعال"
                } else {
                    "• اسکن صفحه اندروید ۱۰: در انتظار"
                }
            }
        }

        val isOwner = DeviceOwnerHelper.isDeviceOwner(this)
        tvFooterDeviceOwner.text = if (isOwner) {
            "✓ محافظت سخت‌افزاری Device Owner فعال است"
        } else {
            "تنظیم پیشرفته ضدحذف Device Owner (اختیاری با ADB)"
        }

        if (!monitoring) {
            tvSelectedAppsSummary.text = "⏸️ پایش متوقف است — لیست برنامه‌ها آزادانه قابل ویرایش است"
        } else if (GuardPrefs.isUseCustomAppList(this)) {
            val count = GuardPrefs.getSelectedPackages(this).size
            val autoText = if (GuardPrefs.isAutoDetectNewApps(this)) " + برنامه‌های پرخطر جدید" else ""
            tvSelectedAppsSummary.text = "حالت کم‌مصرف: فقط $count برنامه انتخاب‌شده 🔒$autoText"
        } else {
            tvSelectedAppsSummary.text = "حالت عمومی: اسکن همه برنامه‌ها (به جز برنامه‌های امن سیستمی)"
        }

        val locked = GuardPrefs.isLocked(this)
        if (locked) {
            val until = GuardPrefs.getLockUntilMillis(this)
            val rem = GuardPrefs.getLockRemainingMillis(this)
            val remDays = rem / (1000 * 60 * 60 * 24)
            val remHours = (rem / (1000 * 60 * 60)) % 24
            val remMins = (rem / (1000 * 60)) % 60
            val remSecs = (rem / 1000) % 60
            val endStr = formatPersianDateTime(until)
            tvLockStatus.text = "🔒 قفل فعال تا $endStr\n(باقی‌مانده: $remDays روز، $remHours ساعت، $remMins دقیقه و $remSecs ثانیه)"
        } else {
            tvLockStatus.text = if (!allReady) {
                "در انتظار تکمیل راه‌اندازی اولیه"
            } else if (monitoring) {
                "✓ سپر هوشمند در حال پایش است"
            } else {
                "⏸️ پایش متوقف است (MediaProjection خاموش)"
            }
        }

        isUpdatingUi = true
        switchMonitoringEnabled.isChecked = monitoring
        switchMonitoringEnabled.isEnabled = !locked
        switchMonitoringEnabled.alpha = if (locked) 0.65f else 1.0f

        switchSmartWhitelist.isChecked = GuardPrefs.isSmartWhitelist(this)
        switchSmartWhitelist.isEnabled = true

        switchStrictMode.isChecked = GuardPrefs.isStrictMode(this)
        switchStrictMode.isEnabled = !locked
        switchStrictMode.alpha = if (locked) 0.65f else 1.0f

        switchAntiTamper.isChecked = GuardPrefs.isAntiTamperEnabled(this)
        switchAntiTamper.isEnabled = !locked
        switchAntiTamper.alpha = if (locked) 0.65f else 1.0f
        isUpdatingUi = false
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "$packageName/${GuardAccessibilityService::class.java.name}"
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.contains(expected, ignoreCase = true) ||
            enabledServices.contains(GuardAccessibilityService::class.java.simpleName)
    }

    private fun isDeviceAdminActive(): Boolean {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val compName = ComponentName(this, GuardDeviceAdminReceiver::class.java)
        return dpm.isAdminActive(compName)
    }

    override fun onDestroy() {
        super.onDestroy()
        bgExecutor.shutdown()
    }
}
