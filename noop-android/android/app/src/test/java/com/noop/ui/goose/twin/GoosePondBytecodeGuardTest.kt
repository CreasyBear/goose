package com.noop.ui.goose.twin

import java.io.File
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
        val appClasses = File(android, "app/build/tmp/kotlin-classes").listFiles().orEmpty()
            .filterNot { it.name.endsWith("Test") }.map { File(it, "com/noop/ui/goose/twin") }
        val coreClasses = File(android, "biohack-core/build/classes/kotlin/main/com/noop/biohack/twin")
        val classes = (appClasses + coreClasses).flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && (it.name.startsWith("Goose") || it.name.startsWith("PondSceneProjection")) && it.extension == "class" }.toList()
        }
        assumeTrue("No compiled Goose twin classes. Compile the app and biohack-core first.", classes.isNotEmpty())

        var maximum = 0
        var maxMethod = ""
        val violations = mutableListOf<String>()
        for (file in classes) {
            val newClass = listOf("GoosePondScene", "GoosePondHud", "GoosePondBackdropRaster", "PondSceneProjection")
                .any { file.name.startsWith(it) }
            val limit = if (newClass) 150 else 200
            ClassReader(file.readBytes()).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?,
                    exceptions: Array<out String>?): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMaxs(maxStack: Int, maxLocals: Int) {
                        val method = "${file.name}.$name$descriptor"
                        if (maxLocals >= limit) violations += "$method ($maxLocals >= $limit)"
                        if (maxLocals > maximum) {
                            maximum = maxLocals
                            maxMethod = method
                        }
                    }
                }
            }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        println("Pond max_locals $maximum in $maxMethod across ${classes.size} classes")
        assertTrue(violations.joinToString("\n"), violations.isEmpty())
    }
}
