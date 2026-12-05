package com.example.util

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.security.MessageDigest

object DeviceUtils {

    private const val PREFS_NAME = "device_security_prefs"
    private const val KEY_DEVICE_ID = "hardware_device_id"

    /**
     * Retrieves or generates a unique, persistent Hardware Device ID bound to this physical phone.
     * Survives app uninstall & reinstall identically on the same device:
     * - Primary: `DEV-AND-<Settings.Secure.ANDROID_ID>` (persists across uninstall/reinstall for the app signing key)
     * - Fallback: `DEV-HW-<deterministic SHA-256 hardware fingerprint>` (never uses a random UUID that would change on reinstall)
     */
    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_DEVICE_ID, null)

        val androidId = getValidAndroidId(context)
        val deterministicId = if (androidId != null) {
            "DEV-AND-$androidId"
        } else {
            getPhysicalModelFingerprint()
        }

        // If cached is missing or was a legacy random DEV-UUID-*, upgrade to the deterministic hardware ID
        if (cached.isNullOrBlank() || cached.startsWith("DEV-UUID-")) {
            prefs.edit().putString(KEY_DEVICE_ID, deterministicId).apply()
            return deterministicId
        }

        return cached
    }

    @SuppressLint("HardwareIds")
    fun getValidAndroidId(context: Context): String? {
        return try {
            val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)?.trim()
            if (!id.isNullOrBlank() && id != "9774d56d682e549c") id else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Deterministic physical hardware fingerprint (`DEV-HW-<16-hex>`) derived from the device's
     * SoC board, brand, model, device, hardware, and ANDROID_ID.
     */
    fun getHardwareFingerprint(context: Context): String {
        val androidId = getValidAndroidId(context) ?: "no-ssaid"
        val raw = "${Build.MANUFACTURER}|${Build.BRAND}|${Build.MODEL}|${Build.DEVICE}|${Build.HARDWARE}|${Build.BOARD}|$androidId"
        return "DEV-HW-${sha256Hex(raw).take(16)}"
    }

    /**
     * Pure hardware build-board-model fingerprint (`DEV-MOD-<12-hex>`) that remains identical
     * on the same physical phone even if the APK signing certificate changes across reinstalls.
     */
    fun getPhysicalModelFingerprint(): String {
        val raw = "${Build.MANUFACTURER}|${Build.BRAND}|${Build.MODEL}|${Build.DEVICE}|${Build.HARDWARE}|${Build.BOARD}|${Build.PRODUCT}"
        return "DEV-MOD-${sha256Hex(raw).take(12)}"
    }

    /**
     * Determines whether a user reinstalling the app and logging back in with [phoneNumber]
     * is on the same authorized physical device that originally registered the account.
     */
    fun isAuthorizedDeviceForRelogin(
        context: Context,
        remoteRegisteredDeviceId: String,
        remoteHardwareFingerprint: String = "",
        phoneNumber: String = ""
    ): Boolean {
        val currentDeviceId = getDeviceId(context)
        val currentHwFp = getHardwareFingerprint(context)
        val currentModelFp = getPhysicalModelFingerprint()
        val detectedSim = detectSimPhoneNumber(context)
        return isAuthorizedDeviceForReloginPure(
            currentDeviceId = currentDeviceId,
            currentHardwareFingerprint = currentHwFp,
            currentModelFingerprint = currentModelFp,
            remoteRegisteredDeviceId = remoteRegisteredDeviceId,
            remoteHardwareFingerprint = remoteHardwareFingerprint,
            phoneNumber = phoneNumber,
            detectedSimNumber = detectedSim
        )
    }

    internal fun isAuthorizedDeviceForReloginPure(
        currentDeviceId: String,
        currentHardwareFingerprint: String,
        currentModelFingerprint: String,
        remoteRegisteredDeviceId: String,
        remoteHardwareFingerprint: String = "",
        phoneNumber: String = "",
        detectedSimNumber: String? = null
    ): Boolean {
        val remoteDev = remoteRegisteredDeviceId.trim()
        if (remoteDev.isBlank()) return true

        // 1. Exact Hardware Device ID match (standard uninstall -> reinstall with DEV-AND-<androidId>)
        if (remoteDev.equals(currentDeviceId.trim(), ignoreCase = true)) return true
        if (remoteDev.equals(currentHardwareFingerprint, ignoreCase = true)) return true
        if (remoteDev.equals(currentModelFingerprint, ignoreCase = true)) return true

        // 2. Stored hardwareFingerprint matches this physical phone's hardware or model fingerprint
        val remoteFp = remoteHardwareFingerprint.trim()
        if (remoteFp.isNotBlank() && (
                remoteFp.equals(currentHardwareFingerprint, ignoreCase = true) ||
                    remoteFp.equals(currentModelFingerprint, ignoreCase = true) ||
                    remoteFp.equals(currentDeviceId.trim(), ignoreCase = true)
                )
        ) {
            return true
        }

        // 3. Self-heal accounts whose registeredDeviceId was previously overwritten by Web companion login
        if (remoteDev.startsWith("web-device-", ignoreCase = true) ||
            remoteDev.startsWith("web-session-", ignoreCase = true)
        ) {
            return true
        }

        // 4. Physical SIM card verification: if the phone's inserted SIM card matches the phoneNumber being logged in
        if (phoneNumber.isNotBlank() && !detectedSimNumber.isNullOrBlank()) {
            if (ContactsHelper.numbersMatch(detectedSimNumber, phoneNumber)) {
                return true
            }
        }

        return false
    }

    private fun sha256Hex(input: String): String {
        return try {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            bytes.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            input.hashCode().toUInt().toString(16)
        }
    }

    /**
     * Attempts to auto-detect SIM card phone number from hardware Telephony / Subscription services.
     */
    @SuppressLint("HardwareIds", "MissingPermission")
    fun detectSimPhoneNumber(context: Context): String? {
        return try {
            val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val number = telephonyManager?.line1Number

            if (!number.isNullOrBlank()) {
                number.trim()
            } else {
                // Try SubscriptionManager on API 22+
                val subscriptionManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                val activeList = subscriptionManager?.activeSubscriptionInfoList
                val subNumber = activeList?.firstOrNull()?.number
                if (!subNumber.isNullOrBlank()) subNumber.trim() else null
            }
        } catch (e: Exception) {
            null
        }
    }

    fun formatDeviceIdForDisplay(deviceId: String): String {
        return if (deviceId.length > 14) {
            "${deviceId.take(8)}...${deviceId.takeLast(4)}"
        } else deviceId
    }
}
