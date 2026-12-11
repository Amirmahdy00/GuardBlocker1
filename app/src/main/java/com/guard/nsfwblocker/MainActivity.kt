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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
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

    private data class AppPickerItem(
        val packageName: String,
        val label: String,
        val isAutoRisky: Boolean,
        val isLockedSelected: Boolean,
        var isChecked: Boolean
    )

    private lateinit var tvLockStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvAdminStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var tvDeviceOwnerStatus: TextView
    private lateinit var layoutAndroid10Capture: LinearLayout
    private lateinit var tvMediaProjectionStatus: TextView
    private lateinit var tvSelectedAppsSummary: TextView
    private lateinit var switchMonitoringEnabled: Switch
    private lateinit var switchSmartWhitelist: Switch
    private lateinit var switchStrictMode: Switch
    private lateinit var switchAntiTamper: Switch

    private val bgExecutor = Executors.newSingleThreadExecutor()

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, LegacyScreenCaptureService::class.java).apply {
                putExtra(LegacyScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(LegacyScreenCaptureService.EXTRA_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "اسکن صفحه اندروید ۱۰ فعال شد", Toast.LENGTH_SHORT).show()
            updateUI()
        } else {
            Toast.makeText(this, "مجوز اسکن صفحه داده نشد", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvLockStatus = findViewById(R.id.tvLockStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvAdminStatus = findViewById(R.id.tvAdminStatus)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        tvDeviceOwnerStatus = findViewById(R.id.tvDeviceOwnerStatus)
        layoutAndroid10Capture = findViewById(R.id.layoutAndroid10Capture)
        tvMediaProjectionStatus = findViewById(R.id.tvMediaProjectionStatus)
        tvSelectedAppsSummary = findViewById(R.id.tvSelectedAppsSummary)
        switchMonitoringEnabled = findViewById(R.id.switchMonitoringEnabled)
        switchSmartWhitelist = findViewById(R.id.switchSmartWhitelist)
        switchStrictMode = findViewById(R.id.switchStrictMode)
        switchAntiTamper = findViewById(R.id.switchAntiTamper)

        layoutAndroid10Capture.visibility =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) View.VISIBLE else View.GONE

        findViewById<Button>(R.id.btnEnableAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnEnableAdmin).setOnClickListener {
            val compName = ComponentName(this, GuardDeviceAdminReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, compName)
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "فعال‌سازی برای جلوگیری از حذف خودسرانه برنامه"
                )
            }
            startActivity(intent)
        }

        findViewById<Button>(R.id.btnIgnoreBattery).setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "معافیت باتری از قبل فعال است ✓", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnDeviceOwnerGuide).setOnClickListener {
            showDeviceOwnerDialog()
        }

        findViewById<Button>(R.id.btnEnableMediaProjection).setOnClickListener {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        }

        findViewById<Button>(R.id.btnManageApps).setOnClickListener {
            openAppPickerDialog()
        }

        switchMonitoringEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (GuardPrefs.isLocked(this) && !isChecked) {
                switchMonitoringEnabled.isChecked = true
                Toast.makeText(this, "در حالت قفل امکان خاموش کردن پایش وجود ندارد 🔒", Toast.LENGTH_SHORT).show()
            } else {
                GuardPrefs.setMonitoringEnabled(this, isChecked)
                GuardAccessibilityService.instance?.refreshCaptureState()
                updateUI()
            }
        }

        switchSmartWhitelist.setOnCheckedChangeListener { _, isChecked ->
            GuardPrefs.setSmartWhitelist(this, isChecked)
            GuardAccessibilityService.instance?.refreshCaptureState()
        }

        switchStrictMode.setOnCheckedChangeListener { _, isChecked ->
            if (GuardPrefs.isLocked(this) && !isChecked) {
                switchStrictMode.isChecked = true
                Toast.makeText(this, "در حالت قفل، کاهش حساسیت مجاز نیست", Toast.LENGTH_SHORT).show()
            } else {
                GuardPrefs.setStrictMode(this, isChecked)
            }
        }

        switchAntiTamper.setOnCheckedChangeListener { _, isChecked ->
            if (GuardPrefs.isLocked(this) && !isChecked) {
                switchAntiTamper.isChecked = true
                Toast.makeText(this, "تا پایان زمان قفل امکان خاموش کردن وجود ندارد", Toast.LENGTH_SHORT).show()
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
    }

    private fun openCustomDateLockPicker() {
        val nowCal = Calendar.getInstance()
        val datePicker = DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val timePicker = TimePickerDialog(
                    this,
                    { _, hourOfDay, minute ->
                        val targetCal = Calendar.getInstance().apply {
                            set(year, month, dayOfMonth, hourOfDay, minute, 0)
                            set(Calendar.MILLISECOND, 0)
                        }
                        val diff = targetCal.timeInMillis - System.currentTimeMillis()
                        if (diff < 5 * 60 * 1000L) {
                            Toast.makeText(
                                this,
                                "لطفاً زمانی حداقل ۵ دقیقه جلوتر از الان انتخاب کنید",
                                Toast.LENGTH_LONG
                            ).show()
                            return@TimePickerDialog
                        }

                        val existingUntil = GuardPrefs.getLockUntilMillis(this)
                        if (existingUntil > 0L && targetCal.timeInMillis <= existingUntil) {
                            Toast.makeText(
                                this,
                                "در حالت قفل فقط می‌توانید تاریخ را جلوتر ببرید!",
                                Toast.LENGTH_LONG
                            ).show()
                            return@TimePickerDialog
                        }

                        val formatted = formatPersianDateTime(targetCal.timeInMillis)
                        val days = diff / (1000 * 60 * 60 * 24)
                        val hours = (diff / (1000 * 60 * 60)) % 24
                        AlertDialog.Builder(this)
                            .setTitle("تایید قفل زمان‌دار")
                            .setMessage("برنامه تا تاریخ زیر قفل خواهد ماند ($days روز و $hours ساعت):\n\n$formatted\n\nتوجه: پس از تایید امکان لغو قفل وجود ندارد.")
                            .setPositiveButton("تایید و قفل 🔒") { _, _ ->
                                activateLock(diff)
                            }
                            .setNegativeButton("انصراف", null)
                            .show()
                    },
                    nowCal.get(Calendar.HOUR_OF_DAY),
                    nowCal.get(Calendar.MINUTE),
                    true
                )
                timePicker.show()
            },
            nowCal.get(Calendar.YEAR),
            nowCal.get(Calendar.MONTH),
            nowCal.get(Calendar.DAY_OF_MONTH)
        )
        datePicker.datePicker.minDate = System.currentTimeMillis()
        datePicker.show()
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
                    val checked = if (hasCustom) (pkg in savedSet) else isRisky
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
        val btnAutoSelect = dialogView.findViewById<Button>(R.id.btnAutoSelectRisky)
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
                    item.isAutoRisky -> "⚠️ پرخطر پیشنهادی (مرورگر / شبکه اجتماعی / ویدیو)"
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

        btnAutoSelect.setOnClickListener {
            for (item in items) {
                if (!item.isLockedSelected) {
                    item.isChecked = item.isAutoRisky
                }
            }
            adapter.notifyDataSetChanged()
            Toast.makeText(this, "برنامه‌های پرخطر خودکار انتخاب شدند ✓", Toast.LENGTH_SHORT).show()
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

    private fun activateLock(durationMillis: Long) {
        val needsLegacyCapture = Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            !LegacyScreenCaptureService.isRunning

        if (!isAccessibilityEnabled() || !isDeviceAdminActive() || needsLegacyCapture) {
            Toast.makeText(
                this,
                "ابتدا مجوزهای Accessibility و Device Admin (و در اندروید ۱۰ اسکن صفحه) را فعال کنید!",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        GuardPrefs.lockForDuration(this, durationMillis)
        DeviceOwnerHelper.syncPolicies(this, force = true)
        GuardAccessibilityService.instance?.refreshCaptureState()
        updateUI()
        Toast.makeText(this, "قفل زمان‌دار و سیاست‌های ضدحذف فعال شدند!", Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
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
        val isOwner = DeviceOwnerHelper.isDeviceOwner(this)
        val locked = GuardPrefs.isLocked(this)
        val engineStatus = GuardPrefs.getEngineStatus(this)

        tvAccessibilityStatus.text = if (accEnabled) {
            "۱. سرویس اسکن و محافظ (Accessibility): فعال ✓\n($engineStatus)"
        } else {
            "۱. سرویس اسکن و محافظ (Accessibility): غیرفعال ✗"
        }

        tvAdminStatus.text = if (adminEnabled) {
            "۲. محافظ جلوگیری از حذف (Device Admin): فعال ✓"
        } else {
            "۲. محافظ جلوگیری از حذف (Device Admin): غیرفعال ✗"
        }

        tvBatteryStatus.text = if (batteryIgnored) {
            "۳. معافیت بهینه‌سازی باتری: فعال ✓"
        } else {
            "۳. معافیت بهینه‌سازی باتری: غیرفعال (توصیه می‌شود)"
        }

        tvDeviceOwnerStatus.text = if (isOwner) {
            "۴. حالت ضدحذف مطلق (Device Owner): فعال ✓"
        } else {
            "۴. حالت ضدحذف مطلق (Device Owner): غیرفعال (اختیاری با ADB)"
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            tvMediaProjectionStatus.text = if (LegacyScreenCaptureService.isRunning) {
                "۵. اسکن صفحه مخصوص اندروید ۱۰: فعال ✓"
            } else {
                "۵. اسکن صفحه مخصوص اندروید ۱۰: غیرفعال ✗"
            }
        }

        val monitoring = GuardPrefs.isMonitoringEnabled(this)
        if (!monitoring) {
            tvSelectedAppsSummary.text = "⏸️ پایش متوقف است — لیست برنامه‌ها آزادانه قابل ویرایش است"
        } else if (GuardPrefs.isUseCustomAppList(this)) {
            val count = GuardPrefs.getSelectedPackages(this).size
            val autoText = if (GuardPrefs.isAutoDetectNewApps(this)) " + برنامه‌های پرخطر جدید" else ""
            tvSelectedAppsSummary.text = "حالت کم‌مصرف: فقط $count برنامه انتخاب‌شده 🔒$autoText"
        } else {
            tvSelectedAppsSummary.text = "حالت عمومی: اسکن همه برنامه‌ها (به جز برنامه‌های امن سیستمی)"
        }

        if (locked) {
            val until = GuardPrefs.getLockUntilMillis(this)
            val rem = GuardPrefs.getLockRemainingMillis(this)
            val remDays = rem / (1000 * 60 * 60 * 24)
            val remHours = (rem / (1000 * 60 * 60)) % 24
            val remMins = (rem / (1000 * 60)) % 60
            val endStr = formatPersianDateTime(until)
            tvLockStatus.text = "🔒 قفل فعال تا $endStr\n(باقی‌مانده: $remDays روز، $remHours ساعت و $remMins دقیقه)"
        } else {
            tvLockStatus.text = "وضعیت قفل: آزاد (آماده تنظیم)"
        }

        switchMonitoringEnabled.isChecked = monitoring
        switchSmartWhitelist.isChecked = GuardPrefs.isSmartWhitelist(this)
        switchStrictMode.isChecked = GuardPrefs.isStrictMode(this)
        switchAntiTamper.isChecked = GuardPrefs.isAntiTamperEnabled(this)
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
