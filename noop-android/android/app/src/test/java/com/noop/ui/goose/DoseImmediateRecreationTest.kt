package com.noop.ui.goose

import com.noop.ui.biohack.*

import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import com.noop.biohack.pk.PkCompoundCatalog
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class SavedImmediateDoseActivity : ComponentActivity() {
    lateinit var submittedId: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val spec = PkCompoundCatalog.CAFFEINE
            val form = rememberSaveable(saver = DoseLoggerController.saver(spec, 60780L)) {
                DoseLoggerController.decodeState("{}", spec, 60780L)
            }
            GooseTheme {
                DoseStepperActions(form, null, 5.0, null, false, false,
                    onStageToTray = {}, onLogSingleImmediate = { submittedId = it.occurrenceId },
                    onSaveEditedDose = {}, onDeleteEditedDose = {})
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoseImmediateRecreationTest {
    @Test fun immediateDoseRetryReusesTheAcceptedOccurrenceAfterRecreation() {
        val activity = Robolectric.buildActivity(SavedImmediateDoseActivity::class.java).setup()
        fun submit(): String {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val root = activity.get().window.decorView.allViews.filterIsInstance<RootForTest>().single()
            fun visit(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::visit)
            val button = visit(root.semanticsOwner.rootSemanticsNode).single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith("Log Caffeine") } == true &&
                    node.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
            return activity.get().submittedId
        }
        try {
            val accepted = submit()
            activity.recreate()
            assertEquals("Retrying the same directly submitted form must keep its ID", accepted, submit())
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
