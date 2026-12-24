package org.aw.agent

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class KeepAliveActivity : AppCompatActivity() {

    private companion object {
        const val PERMISSION_REQUEST_CODE = 101
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_keep_alive)
        AppSettings.applyRootBackground(this)

        findViewById<View>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<TextView>(R.id.oemGuideText).text = KeepAliveHelper.guideText()
    }

    override fun onResume() {
        super.onResume()
        renderPermissions()
    }

    private enum class StateKind { GRANTED, DENIED, WARN, NEUTRAL }

    private data class PermissionItem(
        val rowId: Int,
        val title: String,
        val kind: StateKind,
        val valueText: String? = null,
        val action: () -> Unit
    )

    private fun renderPermissions() {
        val items = listOf(
            PermissionItem(
                R.id.permNotificationRow,
                getString(R.string.row_notification),
                if (LegacyCompat.areNotificationsEnabled(this)) StateKind.GRANTED else StateKind.DENIED
            ) { safeStart(KeepAliveHelper.notificationSettingsIntent(this)) },

            PermissionItem(
                R.id.permBatteryRow,
                getString(R.string.row_battery),
                if (LegacyCompat.isIgnoringBatteryOptimizations(this)) StateKind.GRANTED else StateKind.DENIED
            ) { openBatterySettings() },

            PermissionItem(
                R.id.permAutoStartRow,
                getString(R.string.row_auto_start, KeepAliveHelper.manufacturerName()),
                StateKind.WARN,
                getString(R.string.manual_confirm)
            ) { openAutoStart() },

            PermissionItem(
                R.id.permRuntimeRow,
                getString(R.string.permission_runtime_sensors),
                if (coreRuntimeGranted()) StateKind.GRANTED else StateKind.DENIED
            ) { requestRuntimePermissions() },

            PermissionItem(
                R.id.permLocationRow,
                getString(R.string.background_location),
                if (backgroundLocationGranted()) StateKind.GRANTED else StateKind.DENIED
            ) { openAppDetailsSettings() },

            PermissionItem(
                R.id.permOverlayRow,
                getString(R.string.permission_overlay),
                if (LegacyCompat.canDrawOverlays(this)) StateKind.GRANTED else StateKind.DENIED
            ) { openOverlaySettings() },

            PermissionItem(
                R.id.permWriteRow,
                getString(R.string.permission_write_settings),
                if (LegacyCompat.canWriteSettings(this)) StateKind.GRANTED else StateKind.DENIED
            ) { openWriteSettings() },

            PermissionItem(
                R.id.permDndRow,
                getString(R.string.permission_dnd),
                if (LegacyCompat.hasNotificationPolicyAccess(this)) StateKind.GRANTED else StateKind.DENIED
            ) { openDndSettings() },

            PermissionItem(
                R.id.permAdminRow,
                getString(R.string.permission_device_admin),
                if (isDeviceAdminActive()) StateKind.GRANTED else StateKind.DENIED
            ) { activateDeviceAdmin() },

            PermissionItem(
                R.id.permAccessibilityRow,
                getString(R.string.permission_accessibility),
                if (AwAccessibilityService.isReady()) StateKind.GRANTED else StateKind.DENIED
            ) { openAccessibilitySettings() },

            PermissionItem(
                R.id.permDetailsRow,
                getString(R.string.permission_app_details),
                StateKind.NEUTRAL,
                "›"
            ) { openAppDetailsSettings() }
        )

        items.forEach { item ->
            val value = item.valueText ?: when (item.kind) {
                StateKind.GRANTED -> getString(R.string.permission_granted)
                StateKind.DENIED -> getString(R.string.permission_not_granted)
                StateKind.WARN -> getString(R.string.manual_confirm)
                StateKind.NEUTRAL -> "›"
            }
            bindRow(item.rowId, item.title, value, item.kind)
            findViewById<View>(item.rowId).setOnClickListener { item.action() }
        }
    }

    private fun bindRow(rowId: Int, title: String, value: String, kind: StateKind) {
        val row = findViewById<View>(rowId)
        row.findViewById<TextView>(R.id.statusTitle).text = title
        val valueView = row.findViewById<TextView>(R.id.statusValue)
        valueView.text = value
        val colorRes = when (kind) {
            StateKind.GRANTED -> R.color.status_ok
            StateKind.DENIED -> R.color.status_bad
            StateKind.WARN -> R.color.status_warning
            StateKind.NEUTRAL -> R.color.text_secondary
        }
        runCatching { valueView.setTextColor(ContextCompat.getColor(this, colorRes)) }
    }

    private fun coreRuntimeGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) return false

        if (ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) return false

        return ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun backgroundLocationGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return

        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(android.Manifest.permission.BLUETOOTH_CONNECT)
        }
        permissions.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        permissions.add(android.Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            permissions.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            permissions.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissions.toTypedArray(), PERMISSION_REQUEST_CODE)
        }
    }

    private fun openAutoStart() {
        val openedSpecial = KeepAliveHelper.openAutoStartOrDetails(this)
        toast(
            if (openedSpecial) getString(R.string.autostart_opened)
            else getString(R.string.autostart_details)
        )
    }

    private fun isDeviceAdminActive(): Boolean {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
        val component = android.content.ComponentName(this, AwDeviceAdminReceiver::class.java)
        return dpm?.isAdminActive(component) == true
    }

    private fun activateDeviceAdmin() {
        if (isDeviceAdminActive()) {
            toast(getString(R.string.device_admin_active))
            return
        }
        try {
            val component = android.content.ComponentName(this, AwDeviceAdminReceiver::class.java)
            val intent = Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
                putExtra(
                    android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    getString(R.string.device_admin_explanation)
                )
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast(getString(R.string.cannot_open_device_admin, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun openBatterySettings() {
        if (LegacyCompat.isIgnoringBatteryOptimizations(this)) {
            toast(getString(R.string.battery_allowed))
            return
        }
        // 部分 ROM 上“直接弹授权框”会一闪而过，优先打开可停留的电池优化应用列表。
        val listOpened = try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            true
        } catch (_: Exception) {
            false
        }
        if (listOpened) {
            toast(getString(R.string.battery_list_hint))
            return
        }
        try {
            startActivity(KeepAliveHelper.batteryOptimizationIntent(this))
            toast(getString(R.string.battery_list_hint))
        } catch (e: Exception) {
            openAppDetailsSettings()
            toast(getString(R.string.battery_background_hint, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            toast(getString(R.string.cannot_open_app_details, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            toast(getString(R.string.cannot_open_overlay, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun openWriteSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            toast(getString(R.string.cannot_open_system_settings, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun openDndSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        } catch (e: Exception) {
            toast(getString(R.string.cannot_open_dnd, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun openAccessibilitySettings() {
        val directOpened = try {
            val intent = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").apply {
                putExtra(
                    "android.intent.extra.COMPONENT_NAME",
                    android.content.ComponentName(this@KeepAliveActivity, AwAccessibilityService::class.java)
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }

        if (!directOpened) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                toast(getString(R.string.cannot_open_accessibility, e.message ?: e.javaClass.simpleName))
                return
            }
        }
        toast(getString(R.string.find_app_accessibility))
    }

    private fun safeStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(KeepAliveHelper.appDetailsIntent(this))
            } catch (_: Exception) {
                toast(getString(R.string.no_system_settings))
            }
        } catch (e: Exception) {
            toast(getString(R.string.open_settings_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
