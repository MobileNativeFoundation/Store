package org.mobilenativefoundation.store6.core

import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Runs classes that were compiled against an earlier shape of [StoreTelemetry].
 *
 * Each test compiles an implementation against a stub of the interface, then loads only the
 * implementation next to the real interface. That is what happens when an app updates Store
 * without recompiling a library that implements one of its interfaces.
 */
@OptIn(ExperimentalStoreApi::class)
class InterfaceDefaultFunctionsTest {
    private lateinit var directory: Path

    @BeforeTest
    fun createDirectory() {
        directory = Files.createTempDirectory("earlier-implementation")
    }

    @AfterTest
    fun deleteDirectory() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun callToAFunctionAddedAfterCompilation_doesNotThrow() {
        val telemetry = compileAgainst(
            stub = "public interface StoreTelemetry {}",
            implementation = "public class EarlierTelemetry implements StoreTelemetry {}",
        )

        telemetry.onCleared(TestKey("1"))
    }

    @Test
    fun implementationThatCallsDefaultImpls_stillLinks() {
        val telemetry = compileAgainst(
            stub = """
                public interface StoreTelemetry {
                    void onCleared(StoreKey key);
                    final class DefaultImpls {
                        public static void onCleared(StoreTelemetry telemetry, StoreKey key) {}
                    }
                }
            """,
            implementation = """
                public class EarlierTelemetry implements StoreTelemetry {
                    public int calls = 0;
                    public void onCleared(StoreKey key) {
                        StoreTelemetry.DefaultImpls.onCleared(this, key);
                        calls++;
                    }
                }
            """,
        )

        telemetry.onCleared(TestKey("1"))

        assertEquals(1, telemetry.javaClass.getField("calls").getInt(telemetry))
    }

    private fun compileAgainst(
        stub: String,
        implementation: String,
    ): StoreTelemetry {
        val seam = "package org.mobilenativefoundation.store6.core.seam;"
        val key = "import org.mobilenativefoundation.store6.core.StoreKey;"
        val sources = mapOf(
            "StoreKey" to "package org.mobilenativefoundation.store6.core; public interface StoreKey {}",
            "StoreTelemetry" to "$seam $key $stub",
            "EarlierTelemetry" to
                "package earlier; $key import org.mobilenativefoundation.store6.core.seam.StoreTelemetry; $implementation",
        ).map { (name, source) ->
            directory.resolve("$name.java").also { Files.write(it, source.toByteArray()) }.toString()
        }
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "This test needs a JDK" }
        val exitCode = compiler.run(
            null,
            null,
            null,
            "-proc:none",
            // An empty class path keeps the real interface out of the compilation.
            "-classpath",
            directory.resolve("empty").toString(),
            "-d",
            directory.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(0, exitCode, "The stub sources must compile")

        val bytes = Files.readAllBytes(directory.resolve("earlier/EarlierTelemetry.class"))
        val loader = object : ClassLoader(StoreTelemetry::class.java.classLoader) {
            fun define(): Class<*> = defineClass("earlier.EarlierTelemetry", bytes, 0, bytes.size)
        }
        return loader.define().getDeclaredConstructor().newInstance() as StoreTelemetry
    }
}
