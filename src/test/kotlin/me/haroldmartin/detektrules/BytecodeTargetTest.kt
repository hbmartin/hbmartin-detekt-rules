package me.haroldmartin.detektrules

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.DataInputStream

private const val CLASS_FILE_MAGIC = 0xCAFEBABE.toInt()
private const val JAVA_17_MAJOR_VERSION = 61

internal class BytecodeTargetTest {
    @Test
    fun `rules are compiled to Java 17 bytecode so JDK 17 consumers can load them`() {
        val stream = checkNotNull(javaClass.getResourceAsStream("NoNotNullOperator.class"))
        DataInputStream(stream).use { input ->
            input.readInt() shouldBe CLASS_FILE_MAGIC
            input.readUnsignedShort() // minor version
            input.readUnsignedShort() shouldBe JAVA_17_MAJOR_VERSION
        }
    }
}
