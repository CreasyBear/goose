package com.noop.sample

import com.noop.NoopApplication

/**
 * Whether this is the sample: the app on the sample person, in a process of its own. It is the one question to ask before
 * something leaves the app or reaches a part of the phone (a notice, an alarm, a file the user chose, a camera, the
 * network), and before a page offers it.
 *
 * `GooseSampleSandbox.isSampleActive` and `ProcessWriterAdmission.isSampleMode` are another question: whether a page
 * draws the old stand-in for the stores. Nothing starts that stand-in any more, so in the sample they answer no.
 */
internal fun inSample(): Boolean = NoopApplication.instanceOrNull()?.isSampleProcess == true

/** What a row says when what it offers is off in the sample. */
internal const val NOT_IN_SAMPLE = "Not in sample data"
