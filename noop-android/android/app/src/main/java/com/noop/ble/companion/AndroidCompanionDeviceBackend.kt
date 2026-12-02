package com.noop.ble.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.BluetoothLeDeviceFilter
import android.companion.ObservingDevicePresenceRequest
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Parcelable
import androidx.annotation.RequiresApi
import java.util.Locale

/**
 * Android API 31+ [CompanionDeviceBackend] backed by [CompanionDeviceManager] (wo-cdm, #106).
 *
 * Application-scoped presence/admin calls live on instances of this class; the chooser
 * [requestAssociation] MUST obtain [CompanionDeviceManager] from an [Activity] context (never
 * [android.app.Application]) so Android 12 (API 31/32) `CallbackProxy.getActivity()` succeeds.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class AndroidCompanionDeviceBackend(
    private val cdm: CompanionDeviceManager,
    private val sdk: Int = Build.VERSION.SDK_INT,
    private val observeRequest: (ObservingDevicePresenceRequest, Boolean) -> Unit = { request, start ->
        if (start) cdm.startObservingDevicePresence(request) else cdm.stopObservingDevicePresence(request)
    },
) : CompanionDeviceBackend {

    private val cacheLock = Any()
    private val observedIds = mutableSetOf<Int>()
    /** Cached `(associationId, osMacAddress)` pairs on API 36+, refreshed on reconcile/enable/disable (T2-3). */
    private var cachedApi36Associations: List<Pair<Int, String>>? = null
    /** Cached OS address set on API 31–35, refreshed on reconcile/enable/disable (T2-3). */
    private var cachedLegacyAssociations: Set<String>? = null
    override val supported: Boolean = true

    @RequiresApi(33)
    private fun loadApi36AssociationsLocked(forceRefresh: Boolean): List<Pair<Int, String>> {
        if (!forceRefresh) cachedApi36Associations?.let { return it }
        val loaded = cdm.myAssociations.mapNotNull { info ->
            info.deviceMacAddress?.toString()?.let { mac -> info.id to mac }
        }
        cachedApi36Associations = loaded
        return loaded
    }

    @Suppress("DEPRECATION")
    private fun readAssociations(forceRefresh: Boolean): Set<String> = synchronized(cacheLock) {
        if (sdk >= 36) {
            loadApi36AssociationsLocked(forceRefresh).map { it.second }.toSet()
        } else {
            if (!forceRefresh) cachedLegacyAssociations?.let { return@synchronized it }
            cdm.associations.orEmpty().toSet().also { cachedLegacyAssociations = it }
        }
    }

    override fun associations(): Set<String> = readAssociations(forceRefresh = false)

    override fun refreshAssociations(): Set<String> = readAssociations(forceRefresh = true)

    override fun invalidateCache() = synchronized(cacheLock) {
        cachedApi36Associations = null
        cachedLegacyAssociations = null
    }

    @RequiresApi(33)
    private fun matchingIds(address: String): List<Int> = synchronized(cacheLock) {
        loadApi36AssociationsLocked(forceRefresh = false)
            .filter { (_, mac) -> mac.equals(address, ignoreCase = true) }
            .map { it.first }
            .sorted()
    }

    override fun observedAddress(id: Int): String? {
        if (sdk < 36) return null
        return synchronized(cacheLock) {
            if (id !in observedIds) return@synchronized null
            loadApi36AssociationsLocked(forceRefresh = false).firstOrNull { it.first == id }?.second
        }
    }

    @RequiresApi(36)
    private fun observeId(id: Int, start: Boolean) =
        observeRequest(ObservingDevicePresenceRequest.Builder().setAssociationId(id).build(), start)

    @Suppress("DEPRECATION")
    override fun startObserving(address: String) {
        if (sdk < 36) return cdm.startObservingDevicePresence(address)
        val ids = matchingIds(address)
        val id = ids.first()
        observeId(id, true)
        synchronized(cacheLock) {
            observedIds.removeAll(ids.toSet())
            observedIds += id
        }
    }

    @Suppress("DEPRECATION")
    override fun stopObserving(address: String) {
        if (sdk < 36) return cdm.stopObservingDevicePresence(address)
        cleanEach(address) { id ->
            synchronized(cacheLock) { observedIds.remove(id) }
            observeId(id, false)
        }
    }

    @Suppress("DEPRECATION")
    override fun disassociate(address: String) {
        try {
            if (sdk < 36) return cdm.disassociate(address)
            cleanEach(address, cdm::disassociate)
        } finally {
            invalidateCache()
        }
    }

    @RequiresApi(33)
    private fun cleanEach(address: String, operation: (Int) -> Unit) {
        val outcomes = matchingIds(address).map { runCatching { operation(it) } }
        outcomes.forEach { it.getOrThrow() }
    }

    companion object {
        @Suppress("DEPRECATION")
        fun chooserAddress(data: Intent?): String? = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Api33.chooserAddress(data)
            } else {
                when (val device = data?.getParcelableExtra<Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)) {
                    is BluetoothDevice -> device.address
                    is ScanResult -> device.device.address
                    else -> null
                }
            }
        }.getOrNull()

        /**
         * Launch a single-device CDM association request from [activity] matching [address] over
         * both classic Bluetooth and BLE scan filters. Single callback path across API 31–35.
         * Never logs [address] or OS error messages.
         */
        @RequiresApi(Build.VERSION_CODES.S)
        fun requestAssociation(
            activity: Activity,
            address: String,
            onPending: (IntentSender) -> Unit,
            onFailure: () -> Unit,
        ) {
            val activityCdm = runCatching {
                if (CompanionBackends.isPlatformSupported(activity)) {
                    activity.getSystemService(CompanionDeviceManager::class.java)
                } else null
            }.getOrNull()
            if (activityCdm == null) {
                onFailure()
                return
            }
            val normalizedAddress = address.trim().uppercase(Locale.US)
            val request = runCatching {
                val classicFilter = BluetoothDeviceFilter.Builder()
                    .setAddress(normalizedAddress)
                    .build()
                val leFilter = BluetoothLeDeviceFilter.Builder()
                    .setScanFilter(
                        ScanFilter.Builder()
                            .setDeviceAddress(normalizedAddress)
                            .build(),
                    )
                    .build()
                AssociationRequest.Builder()
                    .addDeviceFilter(classicFilter)
                    .addDeviceFilter(leFilter)
                    .setSingleDevice(true)
                    .build()
            }.getOrNull()
            if (request == null) {
                onFailure()
                return
            }
            val callback = object : CompanionDeviceManager.Callback() {
                @Deprecated("Deprecated in Java")
                @Suppress("DEPRECATION")
                override fun onDeviceFound(chooserLauncher: IntentSender) {
                    onPending(chooserLauncher)
                }

                override fun onFailure(error: CharSequence?) {
                    onFailure()
                }
            }
            runCatching {
                @Suppress("DEPRECATION")
                activityCdm.associate(request, callback, null)
            }.onFailure {
                onFailure()
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33 {
    fun chooserAddress(data: Intent?): String? =
        data?.getParcelableExtra(
            CompanionDeviceManager.EXTRA_ASSOCIATION, android.companion.AssociationInfo::class.java,
        )?.deviceMacAddress?.toString()
}

internal object CompanionBackends {
    fun isPlatformSupported(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.S && runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
        }.getOrDefault(false)

    fun chooserAddress(data: Intent?): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) AndroidCompanionDeviceBackend.chooserAddress(data)
        else null

    fun normalizedAddress(address: String?): String? =
        address?.trim()?.uppercase(Locale.US)?.takeIf(BluetoothAdapter::checkBluetoothAddress)

    @SuppressLint("MissingPermission")
    fun isBonded(context: Context, address: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return false
        return runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)
                ?.bondState == BluetoothDevice.BOND_BONDED
        }.getOrDefault(false)
    }

    fun create(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
        real: (Context) -> CompanionDeviceBackend? = ::androidBackendOrNull,
    ): CompanionDeviceBackend {
        if (!isPlatformSupported(context, sdkInt)) return UnsupportedCompanionBackend
        return runCatching { real(context) }.getOrNull() ?: UnsupportedCompanionBackend
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun androidBackendOrNull(context: Context): CompanionDeviceBackend? {
        val appCtx = context.applicationContext ?: context
        val cdm = appCtx.getSystemService(CompanionDeviceManager::class.java) ?: return null
        return AndroidCompanionDeviceBackend(cdm)
    }
}
