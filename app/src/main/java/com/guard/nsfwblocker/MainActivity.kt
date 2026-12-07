package com.guard.nsfwblocker

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvLockStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvEngineStatus: TextView
    private lateinit var tvAdminStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var tvDeviceOwnerStatus: TextView
    private lateinit var layoutAndroid10Capture: LinearLayout
    private lateinit var tvMediaProjectionStatus: TextView
    private lateinit var switchSmartWhitelist: Switch
    private lateinit var switchStrictMode: Switch
    private lateinit var switchAntiTamper: Switch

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
        tvEngineStatus = findViewById(R.id.tvEngineStatus)
        tvAdminStatus = findViewById(R.id.tvAdminStatus)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        tvDeviceOwnerStatus = findViewById(R.id.tvDeviceOwnerStatus)
        layoutAndroid10Capture = findViewById(R.id.layoutAndroid10Capture)
        tvMediaProjectionStatus = findViewById(R.id.tvMediaProjectionStatus)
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

        switchSmartWhitelist.setOnCheckedChangeListener { _, isChecked ->
            if (GuardPrefs.isLocked(this) && !isChecked) {
                GuardPrefs.setSmartWhitelist(this, false)
            } else {
                GuardPrefs.setSmartWhitelist(this, isChecked)
            }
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
        updateUI()
        Toast.makeText(this, "قفل زمان‌دار و سیاست‌های ضدحذف فعال شدند!", Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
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

        tvAccessibilityStatus.text = if (accEnabled) {
            "۱. سرویس اسکن و محافظ (Accessibility): فعال ✓"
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

        if (locked) {
            val rem = GuardPrefs.getLockRemainingMillis(this)
            val remHours = rem / (1000 * 60 * 60)
            val remMins = (rem / (1000 * 60)) % 60
            tvLockStatus.text = "وضعیت قفل: قفل‌شده (زمان باقی‌مانده: $remHours ساعت و $remMins دقیقه)"
        } else {
            tvLockStatus.text = "وضعیت قفل: آزاد"
        }

        tvEngineStatus.text = GuardPrefs.getEngineStatus(this)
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
}
