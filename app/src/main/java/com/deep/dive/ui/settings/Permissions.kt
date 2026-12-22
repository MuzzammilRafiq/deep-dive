package com.deep.dive.ui.settings

import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.i18n.tr
import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import com.deep.dive.phone.PhoneUseNotificationListener
import com.deep.dive.service.PhoneUseAccessibilityService

enum class PermissionKey { ACCESSIBILITY, ALL_FILES, NOTIFICATIONS, NOTIFICATION_ACCESS, LOCATION, CALENDAR, PHOTOS, BATTERY }

data class PermissionStatus(
    val key: PermissionKey,
    val title: String,
    /** Why the app needs it. */
    val purpose: String,
    val granted: Boolean,
    /** Extra guidance shown while not granted. */
    val hint: String?,
)

/** The permission checklist of the settings screen: what is granted, and where to grant it. */
object Permissions {
    fun check(context: Context): List<PermissionStatus> = PermissionKey.entries.map { status(context, it) }

    fun status(context: Context, key: PermissionKey): PermissionStatus = when (key) {
        PermissionKey.ACCESSIBILITY -> PermissionStatus(
            key, tr("Accessibility service", "접근성 서비스"), tr("Reads the screen and taps for you", "화면을 읽고 대신 눌러요"), accessibilityOn(context),
            tr("If $APP_NAME is greyed out in the list: Settings › Apps › $APP_NAME › top-right ⋮ › Allow restricted settings, then turn it on again.", "목록에서 ${APP_NAME}가 회색으로 막혀 있으면: 설정 › 애플리케이션 › $APP_NAME › 오른쪽 위 ⋮ › ‘제한된 설정 허용’ 후 다시 켜 주세요."),
        )
        PermissionKey.ALL_FILES -> PermissionStatus(
            key, tr("All files access", "모든 파일 접근"), tr("Tidies your Downloads and Photos folders", "다운로드·사진 폴더를 정리해요"), Environment.isExternalStorageManager(), null,
        )
        PermissionKey.NOTIFICATIONS -> PermissionStatus(
            key, tr("Notifications", "알림"), tr("Tells you the result even when the app is closed", "앱을 닫아도 작업 결과를 알려줘요"),
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true, null,
        )
        PermissionKey.NOTIFICATION_ACCESS -> PermissionStatus(
            key, tr("Notification access", "알림 읽기"), tr("Reads and clears notifications when you ask", "부탁하면 알림을 읽고 지워요"), PhoneUseNotificationListener.enabled(context),
            tr("Notification text stays on your phone for 7 days and goes to the model only when you ask for a summary.", "알림 내용은 폰 안에만 7일 동안 두고, 요약을 부탁할 때만 모델에 보내요."),
        )
        PermissionKey.LOCATION -> PermissionStatus(
            key, tr("Location", "위치"), tr("Finds places near you and directions", "가까운 곳과 길을 찾아요"),
            granted(context, Manifest.permission.ACCESS_FINE_LOCATION) || granted(context, Manifest.permission.ACCESS_COARSE_LOCATION), null,
        )
        PermissionKey.CALENDAR -> PermissionStatus(
            key, tr("Calendar", "캘린더"), tr("Reads and adds events", "일정을 보고 추가해요"),
            granted(context, Manifest.permission.READ_CALENDAR) && granted(context, Manifest.permission.WRITE_CALENDAR), null,
        )
        PermissionKey.PHOTOS -> PermissionStatus(
            key, tr("Photos", "사진"), tr("Finds photos and makes albums", "사진을 찾고 앨범을 만들어요"), granted(context, photosPermission), null,
        )
        PermissionKey.BATTERY -> PermissionStatus(
            key, tr("Battery optimization exemption", "배터리 최적화 예외"), tr("Long tasks won't be cut off midway", "긴 작업이 중간에 끊기지 않아요"),
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true,
            null,
        )
    }

    private fun accessibilityOn(context: Context): Boolean {
        if (PhoneUseAccessibilityService.connected.value) return true
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(context, PhoneUseAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private val photosPermission =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** Opens the system screen for [key]; the first intent that resolves wins. */
    fun open(context: Context, key: PermissionKey) {
        val pkg = Uri.parse("package:${context.packageName}")
        val candidates = when (key) {
            PermissionKey.ACCESSIBILITY -> listOf(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            PermissionKey.ALL_FILES -> listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
            )
            PermissionKey.NOTIFICATIONS -> listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg),
            )
            PermissionKey.NOTIFICATION_ACCESS -> listOf(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    ComponentName(context, PhoneUseNotificationListener::class.java).flattenToString(),
                ),
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
            )
            PermissionKey.LOCATION, PermissionKey.CALENDAR, PermissionKey.PHOTOS -> listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg),
            )
            PermissionKey.BATTERY -> listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
        }
        for (intent in candidates) {
            try {
                context.startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue
            }
        }
        Toast.makeText(context, tr("Couldn't open the settings screen", "설정 화면을 열 수 없어요"), Toast.LENGTH_SHORT).show()
    }
}
