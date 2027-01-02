package com.noop.ui.goose

import com.noop.ui.biohack.*

import android.app.Application
import androidx.compose.runtime.saveable.SaverScope
import com.noop.biohack.pk.ClinicalCatalog
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A directly logged dose carries the form's occurrence id, and the form's saved state keeps that id, so a retry after
 * the activity is recreated submits the same occurrence instead of a second one. Reached through the live
 * [DoseLoggerController] saver and [buildStagedDose] the capture sheet logs with.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoseImmediateRecreationTest {
    @Test fun immediateDoseRetryReusesTheAcceptedOccurrenceAfterRecreation() {
        val spec = ClinicalCatalog.CAFFEINE
        val form = DoseLoggerController.decodeState("{}", spec, 60780L)
        val accepted = buildStagedDose(form, resolveDoseFormValues(form)).occurrenceId
        assertEquals(form.immediateOccurrenceId, accepted)

        val saver = DoseLoggerController.saver(spec, 60780L)
        val saved = requireNotNull(with(saver) { SaverScope { true }.save(form) })
        val restored = requireNotNull(saver.restore(saved))
        assertEquals(
            "Retrying the same directly submitted form must keep its ID",
            accepted,
            buildStagedDose(restored, resolveDoseFormValues(restored)).occurrenceId,
        )
    }
}
