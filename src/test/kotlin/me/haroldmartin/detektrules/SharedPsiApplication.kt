package me.haroldmartin.detektrules

import dev.detekt.test.utils.compileContentForTest
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext

// `lintWithContext` closes its analysis session when it returns. If that session created the IntelliJ application,
// closing it disposes the application, and reading a finding's PSI (`entity.ktElement.text`) then fails. Parsing
// one file through detekt's shared test compiler first creates an application that lasts the whole test run.
// Registered for every test class in META-INF/services, with autodetection turned on in the build script.
internal class SharedPsiApplication : BeforeAllCallback {
    override fun beforeAll(context: ExtensionContext) {
        compileContentForTest("")
    }
}
