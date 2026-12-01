package com.example.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

data class OemBatteryGuide(
    val brandKey: String,
    val brandDisplayName: String,
    val steps: List<String>,
)

data class BatteryOptimizationStatus(
    val isIgnoringBatteryOptimizations: Boolean,
    val manufacturerName: String,
    val detectedGuide: OemBatteryGuide,
    val allGuides: List<OemBatteryGuide>,
)

object BatteryOptimizationHelper {

    fun inspectStatus(context: Context): BatteryOptimizationStatus {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isIgnoring = runCatching {
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        }.getOrDefault(false)
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty().ifBlank { "Android" }
        val guides = allOemGuides()
        val matched = matchOemGuide(manufacturer, guides)
        return BatteryOptimizationStatus(
            isIgnoringBatteryOptimizations = isIgnoring,
            manufacturerName = manufacturer,
            detectedGuide = matched,
            allGuides = guides,
        )
    }

    fun matchOemGuide(
        manufacturer: String,
        guides: List<OemBatteryGuide> = allOemGuides(),
    ): OemBatteryGuide {
        val normalized = manufacturer.lowercase()
        val key = when {
            normalized.contains("xiaomi") || normalized.contains("redmi") || normalized.contains("poco") -> "xiaomi"
            normalized.contains("oppo") || normalized.contains("realme") -> "oppo"
            normalized.contains("vivo") || normalized.contains("iqoo") -> "vivo"
            normalized.contains("samsung") -> "samsung"
            normalized.contains("oneplus") -> "oneplus"
            normalized.contains("huawei") || normalized.contains("honor") -> "huawei"
            else -> "stock"
        }
        return guides.firstOrNull { it.brandKey == key } ?: guides.last()
    }

    fun buildRequestIgnoreIntent(context: Context): Intent {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (direct.resolveActivity(context.packageManager) != null) {
            direct
        } else {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun buildSystemBatterySettingsIntent(context: Context): Intent {
        val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return appDetails
    }

    fun allOemGuides(): List<OemBatteryGuide> = listOf(
        OemBatteryGuide(
            brandKey = "xiaomi",
            brandDisplayName = "Xiaomi / Redmi / POCO (HyperOS & MIUI)",
            steps = listOf(
                "Open Settings -> Apps -> Manage apps -> Cadence.",
                "Tap Battery saver and select \"No restrictions\".",
                "Enable \"Autostart\" if shown, and lock Cadence in the Recents tray.",
            ),
        ),
        OemBatteryGuide(
            brandKey = "oppo",
            brandDisplayName = "Oppo / Realme (ColorOS & Realme UI)",
            steps = listOf(
                "Open Settings -> Apps -> App management -> Cadence -> Battery usage.",
                "Enable \"Allow background activity\" and \"Allow auto-launch\".",
                "In the Recents switcher, tap the three dots on Cadence and choose \"Lock\".",
            ),
        ),
        OemBatteryGuide(
            brandKey = "vivo",
            brandDisplayName = "Vivo / iQOO (Funtouch OS & OriginOS)",
            steps = listOf(
                "Open Settings -> Battery -> Background power consumption management.",
                "Select Cadence and set it to \"High background power consumption\".",
            ),
        ),
        OemBatteryGuide(
            brandKey = "samsung",
            brandDisplayName = "Samsung (One UI)",
            steps = listOf(
                "Open Settings -> Apps -> Cadence -> Battery.",
                "Select \"Unrestricted\".",
                "In Settings -> Device care -> Battery -> Background usage limits, ensure Cadence is not in Sleeping apps.",
            ),
        ),
        OemBatteryGuide(
            brandKey = "oneplus",
            brandDisplayName = "OnePlus (OxygenOS)",
            steps = listOf(
                "Open Settings -> Apps -> App management -> Cadence -> Battery usage.",
                "Turn on \"Allow background activity\" and disable Sleep standby optimization if audio pauses screen-off.",
            ),
        ),
        OemBatteryGuide(
            brandKey = "huawei",
            brandDisplayName = "Huawei / Honor (EMUI & MagicOS)",
            steps = listOf(
                "Open Settings -> Battery -> App launch -> Cadence.",
                "Switch off \"Manage automatically\" and enable Auto-launch, Secondary launch, and Run in background.",
            ),
        ),
        OemBatteryGuide(
            brandKey = "stock",
            brandDisplayName = "Standard Android / Pixel",
            steps = listOf(
                "Open Settings -> Apps -> Cadence -> App battery usage.",
                "Enable \"Allow background usage\" and select \"Unrestricted\".",
            ),
        ),
    )
}
