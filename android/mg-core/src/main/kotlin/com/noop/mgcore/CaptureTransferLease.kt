package com.noop.mgcore

/** One capture or read series may use the selected strap. History kicks require their own ticket. */
class CaptureTransferLease {
    enum class Owner { HISTORY, ECG, IMU_SESSION }

    private var selectedDevice: String? = null
    private var history: Int? = null
    private var ecg: String? = null
    private var imu: String? = null
    private var recon: String? = null
    private var onReconRevoked: ((Long) -> Unit)? = null
    private var retiringRecon = false
    private var token = 0L

    /** Legacy transfer categories. A recon is a reader, but can never authorize a history kick. */
    val owner: Owner?
        @Synchronized get() = when {
            history != null || recon != null -> Owner.HISTORY
            ecg != null -> Owner.ECG
            imu != null -> Owner.IMU_SESSION
            else -> null
        }

    @Synchronized fun beginImu(device: String): Long? {
        if (!canAcquire(device)) return null
        imu = device
        return ++token
    }

    @Synchronized fun holdsImu(device: String, token: Long?) = imu == device && token == this.token
    @Synchronized fun endImu(device: String, token: Long?) { if (holdsImu(device, token)) imu = null }

    @Synchronized fun beginHistory(generation: Int): Boolean {
        if (owner != null) return false
        history = generation
        return true
    }

    @Synchronized fun permitsKick(generation: Int?) = generation != null && history == generation
    @Synchronized fun endHistory() { history = null }

    fun beginEcg(device: String): Boolean = beginEcgTicket(device) != null

    @Synchronized fun beginEcgTicket(device: String): Long? {
        if (!canAcquire(device)) return null
        ecg = device
        return ++token
    }

    @Synchronized fun holdsEcg(device: String, ticket: Long) = ecg == device && ticket == token
    @Synchronized fun endEcg(ticket: Long) { if (ticket == token) ecg = null }

    @Synchronized fun holdsEcg(device: String) = ecg == device
    @Synchronized fun endEcg(device: String) { if (ecg == device) ecg = null }

    fun beginRecon(device: String): Long? = beginRecon(device, null)

    /** Revocation synchronously fences queued work. The callback must not wait for transport or IO. */
    @Synchronized fun beginRecon(device: String, onRevoked: ((Long) -> Unit)?): Long? {
        if (!canAcquire(device)) return null
        recon = device
        onReconRevoked = onRevoked
        return ++token
    }

    @Synchronized fun holdsRecon(ticket: Long) = recon != null && ticket == token
    @Synchronized fun permitsRecon(ticket: Long) = holdsRecon(ticket) && !retiringRecon
    fun endRecon(ticket: Long) = endRecon(ticket, revoke = false)

    @Synchronized fun endRecon(ticket: Long, revoke: Boolean) {
        if (!permitsRecon(ticket)) return
        retiringRecon = true
        try {
            if (revoke) onReconRevoked?.invoke(ticket)
        } finally {
            onReconRevoked = null
            recon = null
            retiringRecon = false
        }
    }

    private fun canAcquire(device: String) = owner == null && (selectedDevice == null || selectedDevice == device)

    @Synchronized fun selectDevice(device: String) {
        selectedDevice = device
        if (ecg != device) ecg = null
        if (imu != device) imu = null
        if (recon != null && recon != device) endRecon(token, revoke = true)
    }

    /** Restore a pending producer in the same transition that selects its strap. */
    @Synchronized fun selectForImu(device: String, producer: String?, held: Long?): Long? {
        selectDevice(device)
        if (producer != device) return null
        return if (holdsImu(device, held)) held else beginImu(device)
    }

    /** Caller verified both identities describe the same peripheral, before publishing selection. */
    @Synchronized fun migrateOwner(oldDevice: String, newDevice: String) {
        if (selectedDevice == oldDevice) selectedDevice = newDevice
        if (imu == oldDevice) imu = newDevice
        if (ecg == oldDevice) ecg = newDevice
        if (recon == oldDevice) recon = newDevice
    }
}
