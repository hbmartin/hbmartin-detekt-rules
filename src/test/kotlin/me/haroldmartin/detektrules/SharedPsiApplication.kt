package me.haroldmartin.detektrules

import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.utils.compileContentForTest
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.util.concurrent.atomic.AtomicBoolean

// `lintWithContext` closes its analysis session when it returns. If that session created the IntelliJ application,
// closing it disposes the application, and reading a finding's PSI (`entity.ktElement.text`) then fails. Parsing
// one file through detekt's shared test compiler first creates an application that lasts the whole test run.
// Registered in META-INF/services, with autodetection enabled in both build.gradle.kts and junit-platform.properties.
class SharedPsiApplication : BeforeAllCallback {
    override fun beforeAll(context: ExtensionContext) {
        val isTypedTest = context.testClass
            .map { it.isAnnotationPresent(KotlinCoreEnvironmentTest::class.java) }
            .orElse(false)
        if (!isTypedTest || initialized.get()) return
        synchronized(initialized) {
            if (initialized.compareAndSet(false, true)) {
                compileContentForTest("")
            }
        }
    }

    private companion object {
        val initialized = AtomicBoolean(false)
    }
}
