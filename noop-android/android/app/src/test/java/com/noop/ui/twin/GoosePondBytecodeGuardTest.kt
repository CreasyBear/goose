package com.noop.ui.twin

import java.io.File
import java.util.jar.JarFile
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

class GoosePondBytecodeGuardTest {
    @Test fun pondMethodsStayWithinLocalSlotBudgets() {
        val android = listOf(File(".."), File("."), File("noop-android/android")).first { File(it, "app").isDirectory }
        val appDirs = File(android, "app/build/tmp/kotlin-classes").listFiles().orEmpty()
            .filterNot { it.name.endsWith("Test") }.map { File(it, "com/noop/ui/twin") }
        val coreDir = File(android, "biohack-core/build/classes/kotlin/main/com/noop/biohack/twin")
        val classBytes = LinkedHashMap<String, ByteArray>()

        for (dir in appDirs + coreDir) {
            if (!dir.isDirectory) continue
            dir.walkTopDown()
                .filter { it.isFile && (it.name.startsWith("Goose") || it.name.startsWith("Pond")) && it.extension == "class" }
                .forEach { file -> classBytes[file.name] = file.readBytes() }
        }

        val jarDir = File(android, "app/build/intermediates/compile_app_classes_jar")
        if (jarDir.isDirectory) {
            jarDir.walkTopDown().filter { it.isFile && it.name == "classes.jar" }.forEach { jarFile ->
                JarFile(jarFile).use { jar ->
                    val entries = jar.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (!entry.isDirectory && entry.name.startsWith("com/noop/ui/twin/") && entry.name.endsWith(".class")) {
                            val simpleName = entry.name.substringAfterLast('/')
                            if (simpleName.startsWith("Goose") || simpleName.startsWith("Pond")) {
                                classBytes.putIfAbsent(simpleName, jar.getInputStream(entry).use { it.readBytes() })
                            }
                        }
                    }
                }
            }
        }

        assumeTrue("No compiled Goose twin classes. Compile the app and biohack-core first.", classBytes.isNotEmpty())
        assertTrue("Expected compiled GoosePondScene classes", classBytes.keys.any { it.startsWith("GoosePondScene") })
        assertTrue("Expected compiled GoosePondHud classes", classBytes.keys.any { it.startsWith("GoosePondHud") })

        var maximum = 0
        var maxMethod = ""
        val violations = mutableListOf<String>()
        for ((fileName, bytes) in classBytes) {
            val newClass = listOf("GoosePondScene", "GoosePondHud", "GoosePondBackdropRaster", "PondSceneProjection")
                .any { fileName.startsWith(it) }
            val limit = if (newClass) 150 else 200
            ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMaxs(maxStack: Int, maxLocals: Int) {
                        val method = "$fileName.$name$descriptor"
                        if (maxLocals >= limit) violations += "$method ($maxLocals >= $limit)"
                        if (maxLocals > maximum) {
                            maximum = maxLocals
                            maxMethod = method
                        }
                    }
                }
            }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        println("Pond max_locals $maximum in $maxMethod across ${classBytes.size} classes")
        assertTrue(violations.joinToString("\n"), violations.isEmpty())
    }
}
