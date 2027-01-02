package com.noop.ble.offload

/** The attributed MG read head is (capacity, trim). Growth at the write end cannot move it. */
internal class MgHistoryHead {
    private data class Head(val capacity: Long?, val trim: Long?)
    enum class Coverage { EMPTY, PARTIAL, DISCARDED_TAIL, SAMPLED, STORE_FAILURE }
    private data class Observation(val head: Head?, val coverage: Coverage, val link: Int, val withheldInAckMode: Boolean, val replacementRequested: Boolean = false)
    private val retriedHeads = mutableMapOf<String, Head>()
    private val observations = mutableMapOf<String, Observation>()

    private fun RangeSnapshot?.head() = this?.takeIf { it.isValidStructuredRing() }?.let {
        Head(it.capacityPages, it.trimPage)
    }

    fun remember(device: String, range: RangeSnapshot?, coverage: Coverage, link: Int, withheldInAckMode: Boolean) {
        val head = range.head()
        if (head != null && retriedHeads[device] != head) retriedHeads.remove(device)
        observations[device] = Observation(head, coverage, link, withheldInAckMode)
    }

    fun claimPartialRetry(device: String, range: RangeSnapshot): Boolean {
        val head = range.head() ?: return false
        val prior = observations[device] ?: return false
        if (prior.coverage != Coverage.PARTIAL || head != prior.head ||
            prior.replacementRequested || range.newestValidity != "VALID" || (range.backlogPages ?: 0) <= 0 || retriedHeads[device] == head) return false
        // Debounce this observation even if the replacement closes before sending history.
        observations[device] = prior.copy(replacementRequested = true)
        return true
    }

    /** Only an accepted history write spends the same-head retry budget. */
    fun acceptedKick(device: String, range: RangeSnapshot?, replacement: Boolean) {
        val head = range.head() ?: return
        val prior = observations[device] ?: return
        if (prior.head == head && (replacement || prior.coverage == Coverage.DISCARDED_TAIL)) {
            retriedHeads[device] = head
        }
    }

    fun matchesPendingHead(original: RangeSnapshot, fresh: RangeSnapshot?): Boolean =
        fresh?.newestValidity == "VALID" && (fresh.backlogPages ?: 0) > 0 &&
            original.head() != null && fresh.head() == original.head()

    fun alreadySampled(device: String, range: RangeSnapshot?): Boolean {
        val head = range.head() ?: return false
        val prior = observations[device]
        return retriedHeads[device] == head || (prior?.head == head && prior.coverage == Coverage.SAMPLED)
    }

    fun admit(device: String, range: RangeSnapshot?, manual: Boolean, peek: Boolean, link: Int): Boolean {
        val prior = observations[device] ?: return true
        if (manual) {
            retriedHeads.remove(device)
            observations.remove(device)
            return true
        }
        if (!peek && !prior.withheldInAckMode && prior.coverage != Coverage.DISCARDED_TAIL) return true
        val head = range.head() ?: return false
        if (retriedHeads[device] == head) return false
        // COMPLETE settles the wire even when it discards an unterminated tail. That tail can
        // use the next ordinary same-link opportunity. The accepted kick spends its budget.
        return head != prior.head || prior.coverage == Coverage.DISCARDED_TAIL ||
            (prior.coverage != Coverage.SAMPLED && link != prior.link)
    }
}
