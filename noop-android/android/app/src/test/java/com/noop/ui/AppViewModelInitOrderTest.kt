package com.noop.ui

import android.app.Application
import android.app.Instrumentation
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.core.CoreDb
import com.noop.prefs.NoopPrefs
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * In-memory stub for [CoreDb] in JVM Robolectric tests (where `libNoopCore.so` is absent) so
 * background `Dispatchers.IO` collectors started by [AppViewModel] (`sourceCoordinator.start()`,
 * `recentDays`) return empty rows instead of throwing uncaught `CoreDb.SqlException`s across the
 * shared test JVM.
 */
@Implements(CoreDb::class, isInAndroidSdk = false)
class ShadowEmptyCoreDb {
    @Suppress("UNUSED_PARAMETER")
    @Implementation
    fun queryPositionalBlocking(text: String, values: List<Any?>): List<CoreDb.Row> = emptyList()

    @Implementation
    fun execPositionalBlocking(statements: List<Pair<String, List<Any?>>>): CoreDb.Written =
        CoreDb.Written(List(statements.size) { 0 }, List(statements.size) { 0L })
}

/**
 * RC-H5.1 regression guard for Kotlin `<init>` field-initialization-order NPEs in [AppViewModel]
 * and every other ViewModel under `com.noop.ui`.
 *
 * On Android, `viewModelScope` uses `Dispatchers.Main.immediate`, so `StateFlow.collect` inside
 * `init {}` executes its initial replay emission synchronously during `<init>` before any member
 * properties declared below `init {}` have been initialized. On warm-process ViewModel recreation
 * (`ActivityRelaunchItem`) where `noopApp.maintenance.completed.value > 0`, `_hcWriteback` (when
 * declared below `init {}`) was still `null`, causing a fatal `NullPointerException` on
 * `MutableStateFlow.getValue()`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [ShadowEmptyCoreDb::class])
class AppViewModelInitOrderTest {

    @Test
    fun `constructing AppViewModel after warm maintenance pass does not throw NPE with writeback off`() {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as NoopApplication
        NoopPrefs.setHcWriteback(app, false)
        seedMaintenanceCompletedPasses(app, 1L)
        assertEquals(1L, app.maintenance.completed.value)

        val store = ViewModelStore()
        try {
            val vm = createAppViewModel(store, app)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("hcWriteback should reflect persisted false without NPE", vm.hcWriteback.value)
            assertNull("activeWorkout should start null and initialized", vm.activeWorkout.value)
            assertNotNull("hcWritebackStatus should be initialized", vm.hcWritebackStatus.value)
        } finally {
            store.clear()
            cancelBackgroundScopes(app)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `constructing AppViewModel after warm maintenance pass preserves HC writeback behavior`() {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as NoopApplication
        NoopPrefs.setHcWriteback(app, true)
        seedMaintenanceCompletedPasses(app, 2L)
        assertEquals(2L, app.maintenance.completed.value)

        val store = ViewModelStore()
        try {
            val vm = createAppViewModel(store, app)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("hcWriteback should reflect persisted true without NPE", vm.hcWriteback.value)
            assertNotNull("hcWritebackStatus should be initialized", vm.hcWritebackStatus.value)
            assertNull("activeWorkout should start null and initialized", vm.activeWorkout.value)

            vm.setHcWriteback(false)
            assertFalse("setHcWriteback(false) must update state flow", vm.hcWriteback.value)
            assertFalse("setHcWriteback(false) must persist pref", NoopPrefs.hcWriteback(app))
        } finally {
            store.clear()
            cancelBackgroundScopes(app)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `no ViewModel init block under com noop ui references a backing property declared after init`() {
        val uiDir = File(repoRoot(), "android/app/src/main/java/com/noop/ui")
        assertTrue("Expected UI source directory at ${uiDir.absolutePath}", uiDir.isDirectory)

        val viewModelFiles = uiDir.walkTopDown()
            .filter { file ->
                file.isFile && file.extension == "kt" && (
                    file.name.endsWith("ViewModel.kt") ||
                        VIEW_MODEL_CLASS_RE.containsMatchIn(file.readText())
                    )
            }
            .sortedBy { it.path }
            .toList()

        val fileNames = viewModelFiles.map { it.name }.toSet()
        assertTrue("Must scan AppViewModel.kt (found $fileNames)", "AppViewModel.kt" in fileNames)
        assertTrue("Must scan CoachViewModel.kt (found $fileNames)", "CoachViewModel.kt" in fileNames)

        val violations = mutableListOf<String>()
        for (file in viewModelFiles) {
            val relPath = file.relativeTo(uiDir).path
            for (v in findInitOrderViolations(relPath, file.readText())) {
                violations += v
            }
        }

        assertTrue(
            "Found ViewModel init-order violation(s) where an init {} block (directly or via a helper) " +
                "references a backing property declared after that init {} block:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `structural guard detects both direct and transitive forward property references from init`() {
        val buggySource = """
            package com.noop.ui
            class SampleViewModel(app: Application) : AndroidViewModel(app) {
                private val safeBefore = MutableStateFlow(false)
                init {
                    if (safeBefore.value && _hcWriteback.value) {
                        refreshStatus()
                    }
                    checkActive()
                }
                private fun checkActive() {
                    val w = _activeWorkout.value
                }
                private fun refreshStatus() {
                    _hcWritebackStatus.value = "ok"
                }
                private val _activeWorkout = MutableStateFlow<String?>(null)
                private val _hcWriteback = MutableStateFlow(false)
                private val _hcWritebackStatus = MutableStateFlow("")
            }
        """.trimIndent()

        val violations = findInitOrderViolations("SampleViewModel.kt", buggySource)
        assertTrue("Should detect _hcWriteback: $violations", violations.any { "_hcWriteback " in it })
        assertTrue("Should detect _activeWorkout: $violations", violations.any { "_activeWorkout " in it })
        assertTrue("Should detect _hcWritebackStatus: $violations", violations.any { "_hcWritebackStatus " in it })
        assertFalse("Should not flag safeBefore: $violations", violations.any { "safeBefore" in it })
    }

    private fun createAppViewModel(store: ViewModelStore, app: NoopApplication): AppViewModel =
        ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]

    @Suppress("UNCHECKED_CAST")
    private fun seedMaintenanceCompletedPasses(app: NoopApplication, passes: Long) {
        val maintenance = app.maintenance
        val ticksField = maintenance.javaClass.getDeclaredField("ticks").apply { isAccessible = true }
        val ticks = ticksField.get(maintenance) as MutableStateFlow<Long>
        ticks.value = passes
    }

    private fun cancelBackgroundScopes(app: NoopApplication) {
        runCatching {
            val coord = app.sourceCoordinator
            val scopeField = coord.javaClass.getDeclaredField("scope").apply { isAccessible = true }
            (scopeField.get(coord) as? CoroutineScope)?.cancel()
        }
        runCatching {
            val ioField = NoopApplication::class.java.getDeclaredField("appIoScope").apply { isAccessible = true }
            (ioField.get(app) as? CoroutineScope)?.cancel()
        }
    }

    private fun repoRoot(): File {
        val userDir = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(userDir, File(userDir, ".."), File(userDir, "../.."))
        return candidates.firstOrNull { File(it, "android/app/src/main/java/com/noop/ui/AppViewModel.kt").isFile }
            ?: error("Could not locate noop-android root from ${userDir.absolutePath}")
    }

    private data class MemberDecl(
        val kind: Kind,
        val name: String,
        val startLine: Int,
        var endLine: Int,
        val lines: MutableList<String>,
    ) {
        enum class Kind { INIT, BACKING_PROP, COMPUTED_PROP, FUN }
    }

    private fun findInitOrderViolations(fileLabel: String, source: String): List<String> {
        val stripped = stripCommentsAndLiteralsPreservingLines(source)
        val lines = stripped.split("\n")
        val violations = mutableListOf<String>()

        var i = 0
        while (i < lines.size) {
            val classMatch = CLASS_DECL_RE.find(lines[i])
            if (classMatch == null) {
                i++
                continue
            }
            val indent = classMatch.groupValues[1]
            val className = classMatch.groupValues[2]
            val memberIndent = "$indent    "

            // Collect lines belonging to this class body.
            val classLines = mutableListOf<Pair<Int, String>>()
            var depth = 0
            var seenBrace = false
            var j = i
            while (j < lines.size) {
                val l = lines[j]
                if ('{' in l) seenBrace = true
                depth += l.count { it == '{' } - l.count { it == '}' }
                classLines += (j + 1) to l
                j++
                if (seenBrace && depth <= 0) break
            }

            if (seenBrace) {
                violations += analyzeClassMembers(fileLabel, className, memberIndent, classLines)
            }
            i++
        }
        return violations
    }

    private fun analyzeClassMembers(
        fileLabel: String,
        className: String,
        memberIndent: String,
        classLines: List<Pair<Int, String>>,
    ): List<String> {
        val members = mutableListOf<MemberDecl>()
        var cur: MemberDecl? = null
        var bodyDepth = 0

        val propRe = Regex(
            "^${Regex.escape(memberIndent)}" +
                "(?:(?:private|internal|public|protected|override|open|final|lateinit|const)\\s+)*" +
                "(val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b",
        )
        val funRe = Regex(
            "^${Regex.escape(memberIndent)}" +
                "(?:(?:private|internal|public|protected|override|open|final|suspend|inline|operator|infix)\\s+)*" +
                "fun\\s+(?:<[^>]+>\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\(",
        )

        for ((lineNo, line) in classLines) {
            if (bodyDepth == 1) {
                val trimmed = line.trim()
                if (trimmed.startsWith("companion object")) {
                    cur?.let(members::add)
                    cur = null
                    break
                }
                when {
                    trimmed == "init" || trimmed.startsWith("init {") || trimmed.startsWith("init{") -> {
                        cur?.let(members::add)
                        cur = MemberDecl(MemberDecl.Kind.INIT, "init@L$lineNo", lineNo, lineNo, mutableListOf(line))
                    }
                    propRe.containsMatchIn(line) -> {
                        cur?.let(members::add)
                        val name = propRe.find(line)!!.groupValues[2]
                        cur = MemberDecl(MemberDecl.Kind.BACKING_PROP, name, lineNo, lineNo, mutableListOf(line))
                    }
                    funRe.containsMatchIn(line) -> {
                        cur?.let(members::add)
                        val name = funRe.find(line)!!.groupValues[1]
                        cur = MemberDecl(MemberDecl.Kind.FUN, name, lineNo, lineNo, mutableListOf(line))
                    }
                    else -> {
                        cur?.let {
                            it.endLine = lineNo
                            it.lines += line
                        }
                    }
                }
            } else if (bodyDepth > 1) {
                cur?.let {
                    it.endLine = lineNo
                    it.lines += line
                }
            }

            bodyDepth += line.count { it == '{' } - line.count { it == '}' }
            if (bodyDepth == 1 && cur != null && (cur.kind == MemberDecl.Kind.INIT || cur.kind == MemberDecl.Kind.FUN)) {
                if (cur.lines.any { '{' in it }) {
                    members += cur
                    cur = null
                }
            }
        }
        cur?.let(members::add)

        // Distinguish backing properties (have `=`, `by`, or `lateinit`) from pure computed getter-only properties.
        val backingProps = mutableMapOf<String, MemberDecl>()
        val funsByName = mutableMapOf<String, MutableList<MemberDecl>>()
        val inits = mutableListOf<MemberDecl>()

        for (m in members) {
            when (m.kind) {
                MemberDecl.Kind.INIT -> inits += m
                MemberDecl.Kind.FUN -> funsByName.getOrPut(m.name) { mutableListOf() } += m
                MemberDecl.Kind.BACKING_PROP -> {
                    val joined = m.lines.joinToString("\n")
                    val beforeGet = joined.substringBefore("get()")
                    val hasGetterOnly = "get()" in joined &&
                        '=' !in beforeGet &&
                        !BY_DELEGATE_RE.containsMatchIn(beforeGet) &&
                        "lateinit " !in beforeGet
                    if (!hasGetterOnly) {
                        backingProps[m.name] = m
                    }
                }
                MemberDecl.Kind.COMPUTED_PROP -> Unit
            }
        }

        if (inits.isEmpty()) return emptyList()

        val violations = mutableListOf<String>()
        for (ini in inits) {
            val visitedFuns = mutableSetOf<String>()
            val reportedProps = mutableSetOf<String>()
            val queue = ArrayDeque<Pair<List<String>, List<String>>>()
            queue.addLast(ini.lines to listOf(ini.name))

            while (queue.isNotEmpty()) {
                val (bodyLines, path) = queue.removeFirst()
                val ids = unqualifiedIdentifiers(bodyLines)
                for (ident in ids) {
                    val prop = backingProps[ident]
                    if (prop != null && prop.startLine > ini.endLine && reportedProps.add(ident)) {
                        violations += "$fileLabel:$className ${ini.name} (L${ini.startLine}..L${ini.endLine}) " +
                            "references backing property $ident (declared at L${prop.startLine}) " +
                            "via ${path.joinToString(" -> ")}"
                    }
                    val matchingFuns = funsByName[ident]
                    if (matchingFuns != null && visitedFuns.add(ident)) {
                        for (fn in matchingFuns) {
                            queue.addLast(fn.lines to (path + "${fn.name}@L${fn.startLine}"))
                        }
                    }
                }
            }
        }
        return violations
    }

    private fun unqualifiedIdentifiers(lines: List<String>): Set<String> {
        val text = lines.joinToString("\n")
        return UNQUALIFIED_IDENT_RE.findAll(text).map { it.groupValues[1] }.toSet()
    }

    /**
     * Strips Kotlin line comments, nested block comments, raw strings, regular strings, and char
     * literals while preserving newlines so line numbers remain exact.
     */
    private fun stripCommentsAndLiteralsPreservingLines(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            val next = if (i + 1 < n) src[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && src[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    var nest = 1
                    while (i < n && nest > 0) {
                        val a = src[i]
                        val b = if (i + 1 < n) src[i + 1] else '\u0000'
                        when {
                            a == '/' && b == '*' -> {
                                nest++
                                i += 2
                            }
                            a == '*' && b == '/' -> {
                                nest--
                                i += 2
                            }
                            a == '\n' -> {
                                out.append('\n')
                                i++
                            }
                            else -> i++
                        }
                    }
                }
                c == '"' && next == '"' && i + 2 < n && src[i + 2] == '"' -> {
                    out.append(' ')
                    i += 3
                    while (i < n) {
                        if (src[i] == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"') {
                            i += 3
                            break
                        }
                        if (src[i] == '\n') out.append('\n')
                        i++
                    }
                }
                c == '"' -> {
                    out.append(' ')
                    i++
                    while (i < n) {
                        val sc = src[i]
                        if (sc == '\\' && i + 1 < n) {
                            i += 2
                            continue
                        }
                        if (sc == '"') {
                            i++
                            break
                        }
                        if (sc == '\n') out.append('\n')
                        i++
                    }
                }
                c == '\'' -> {
                    out.append(' ')
                    i++
                    while (i < n) {
                        val cc = src[i]
                        if (cc == '\\' && i + 1 < n) {
                            i += 2
                            continue
                        }
                        if (cc == '\'') {
                            i++
                            break
                        }
                        if (cc == '\n') out.append('\n')
                        i++
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private companion object {
        val VIEW_MODEL_CLASS_RE = Regex("""\bclass\s+[A-Za-z_][A-Za-z0-9_]*[^\{]*:\s*(?:Android)?ViewModel\b""")
        val CLASS_DECL_RE = Regex("""^(\s*)(?:(?:private|internal|public|protected|open|abstract|final|sealed|data)\s+)*class\s+([A-Za-z_][A-Za-z0-9_]*)\b""")
        val BY_DELEGATE_RE = Regex("""\bby\s+""")
        val UNQUALIFIED_IDENT_RE = Regex("""(?<![.\w])([A-Za-z_][A-Za-z0-9_]*)\b""")
    }
}
