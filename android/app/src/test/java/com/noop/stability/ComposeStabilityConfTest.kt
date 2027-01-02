package com.noop.stability

import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D37 B4: every class `compose-stability.conf` declares stable is immutable all the way down, so the declaration never
 * hides a mutation from Compose. Checked by reflection over the compiled classes (Kotlin `val` = final field):
 * no non-final instance field, no array, and every field type (generic arguments included) is a primitive, String,
 * enum, read-only collection interface, range, Pair/Triple or another listed class.
 */
class ComposeStabilityConfTest {

    private val conf = File("compose-stability.conf")

    private val entries: List<String> = conf.readLines().map { it.substringBefore("//").trim() }.filter { it.isNotEmpty() }

    private val allowedTypes: Set<Class<*>> = setOf(
        String::class.java, java.lang.Boolean::class.java, java.lang.Integer::class.java, java.lang.Long::class.java,
        java.lang.Double::class.java, java.lang.Float::class.java, java.lang.Short::class.java, java.lang.Byte::class.java,
        java.lang.Character::class.java, java.util.List::class.java, java.util.Map::class.java, java.util.Set::class.java,
        java.util.Collection::class.java, kotlin.Pair::class.java, kotlin.Triple::class.java,
        kotlin.ranges.ClosedFloatingPointRange::class.java, kotlin.ranges.ClosedRange::class.java,
        kotlin.ranges.IntRange::class.java, kotlin.ranges.LongRange::class.java,
    )

    /** `a.b.Outer.Inner` -> the class `a.b.Outer$Inner`. */
    private fun load(fqName: String): Class<*> {
        var name = fqName
        while (true) {
            runCatching { return Class.forName(name, false, javaClass.classLoader) }
            val dot = name.lastIndexOf('.')
            check(dot > 0) { "no class for $fqName" }
            name = name.substring(0, dot) + "$" + name.substring(dot + 1)
        }
    }

    private fun instanceFields(c: Class<*>): List<Field> =
        generateSequence(c) { it.superclass }.takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .toList()

    private fun problems(type: Type, listed: Set<Class<*>>, where: String): List<String> = when (type) {
        is Class<*> -> when {
            type.isArray -> listOf("$where is an array (${type.simpleName})")
            type.isPrimitive || type.isEnum || type in allowedTypes || type in listed -> emptyList()
            else -> listOf("$where has type ${type.name}, neither immutable by rule nor listed")
        }
        is ParameterizedType -> problems(type.rawType, listed, where) +
            type.actualTypeArguments.flatMap { problems(it, listed, "$where<…>") }
        is WildcardType -> type.upperBounds.flatMap { problems(it, listed, where) }
        else -> listOf("$where has unresolvable type $type")
    }

    @Test
    fun everyListedClassIsImmutableAllTheWayDown() {
        assertTrue("compose-stability.conf lists nothing", entries.isNotEmpty())
        assertEquals("duplicate entries", entries.size, entries.toSet().size)
        assertTrue("only :biohack-core types belong here", entries.all { it.startsWith("com.noop.biohack.") && '*' !in it })
        val listed = entries.map(::load).toSet()
        val found = listed.flatMap { c ->
            val fields = instanceFields(c)
            fields.filter { !Modifier.isFinal(it.modifiers) }.map { "${c.name}.${it.name} is mutable (var)" } +
                fields.flatMap { problems(it.genericType, listed, "${c.name}.${it.name}") }
        }
        assertEquals("non-immutable stability entries:\n" + found.joinToString("\n"), emptyList<String>(), found)
    }

    /** Every class compiled into `:biohack-core` (the jar or class directory the listed classes load from). */
    private fun biohackCoreClasses(): List<Class<*>> {
        val root = java.io.File(com.noop.biohack.pk.PkCompoundSpec::class.java.protectionDomain.codeSource.location.toURI())
        val names = if (root.isDirectory) {
            root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                .map { it.relativeTo(root).path.replace(java.io.File.separatorChar, '.').removeSuffix(".class") }.toList()
        } else {
            java.util.zip.ZipFile(root).use { zip ->
                zip.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }
                    .map { it.replace('/', '.').removeSuffix(".class") }.toList()
            }
        }
        return names.filter { it.startsWith("com.noop.biohack.") && !it.endsWith("module-info") }
            .mapNotNull { runCatching { Class.forName(it, false, javaClass.classLoader) }.getOrNull() }
    }

    private fun supertypes(c: Class<*>): Set<Class<*>> {
        val out = HashSet<Class<*>>()
        val queue = ArrayDeque(listOfNotNull(c.superclass) + c.interfaces)
        while (queue.isNotEmpty()) {
            val t = queue.removeFirst()
            if (out.add(t)) queue.addAll(listOfNotNull(t.superclass) + t.interfaces)
        }
        return out
    }

    /**
     * Subtypes in [universe] of a listed abstract type (a sealed class or interface such as `KineticModel`) that are not
     * listed themselves, direct or transitive. Compose would treat such a subtype as stable through its listed parent,
     * so an unlisted one, `var`s and all, would escape [everyListedClassIsImmutableAllTheWayDown] (review R6-02c-1 N-2).
     */
    private fun unlistedSubtypes(listed: Set<Class<*>>, universe: List<Class<*>>): List<String> {
        val roots = listed.filter { it.isInterface || Modifier.isAbstract(it.modifiers) }.toSet()
        return universe.filter { it !in listed && !it.isSynthetic && !it.isAnonymousClass }
            .mapNotNull { c -> supertypes(c).firstOrNull { it in roots }?.let { "${c.name} extends listed ${it.name} but is not listed" } }
    }

    @Test
    fun everySubtypeOfAListedSealedTypeIsListedToo() {
        val listed = entries.map(::load).toSet()
        val universe = biohackCoreClasses()
        assertTrue("found no :biohack-core classes to check", universe.size > 50)
        val sealedRoots = listOf(com.noop.biohack.pk.KineticModel::class.java, com.noop.biohack.pk.PkCurveResult::class.java)
        for (root in sealedRoots) {
            assertTrue("${root.name} must be listed for this check to bite", root in listed)
            assertEquals("${root.name} subtypes", 0, universe.count { it != root && root.isAssignableFrom(it) && it !in listed })
            assertTrue("${root.name} has listed subtypes", universe.any { it != root && root.isAssignableFrom(it) })
        }
        val missing = unlistedSubtypes(listed, universe)
        assertEquals("unlisted subtypes of listed sealed types:\n" + missing.joinToString("\n"), emptyList<String>(), missing)
        // Negative probe: drop one sealed subclass from the list and the check names it.
        val withoutOne = listed - com.noop.biohack.pk.KineticModel.TissueStore::class.java
        assertEquals(
            listOf("com.noop.biohack.pk.KineticModel\$TissueStore extends listed com.noop.biohack.pk.KineticModel but is not listed"),
            unlistedSubtypes(withoutOne, universe),
        )
    }

    @Test
    fun theCheckRejectsAMutableClass() {
        class Mutable(var count: Int, val values: DoubleArray)
        val fields = instanceFields(Mutable::class.java)
        assertTrue(fields.any { !Modifier.isFinal(it.modifiers) })
        assertTrue(fields.flatMap { problems(it.genericType, emptySet(), it.name) }.any { "array" in it })
        assertTrue(problems(java.util.ArrayList::class.java, emptySet(), "x").isNotEmpty())
    }
}
