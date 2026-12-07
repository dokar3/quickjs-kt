package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * An error that comes out of a script becomes an instance of the Java class its name gives, so
 * that an exception a host function threw arrives as what it was. The name is text the script
 * chooses, so only classes of errors may be created from it.
 */
class ErrorNameJvmTest {
    @Test
    fun errorNamedAfterAClassThatIsNoErrorDoesNotCreateThatClass() = runTest {
        // java.io.PrintWriter(String) creates the file its string names, or empties it
        val file = File.createTempFile("quickjs-error-name", ".txt")
        try {
            file.writeText("kept")
            // The path as it stands between the quotes of a script, whatever is in its name
            val path = file.absolutePath.replace("\\", "\\\\").replace("'", "\\'")
            val error = "Object.assign(new Error('$path'), { name: 'java.io.PrintWriter' })"
            quickJs {
                val result = evaluate<Any?>(error)
                assertTrue(result is Throwable, "the error arrived as ${result?.let { it::class }}")

                val thrown = assertFailsWith<QuickJsException> { evaluate<Any?>("throw $error") }
                assertContains(thrown.message!!, "java.io.PrintWriter")
            }
            assertEquals("kept", file.readText())
        } finally {
            file.delete()
        }
    }

    @Test
    fun errorNamedAfterAnErrorClassIsStillOfThatClass() = runTest {
        quickJs {
            function<Any?>("fail") { throw IllegalArgumentException("from a host function") }

            val thrown = assertFailsWith<IllegalArgumentException> { evaluate<Any?>("fail()") }
            assertContains(thrown.message!!, "from a host function")

            assertFailsWith<IllegalStateException> {
                evaluate<Any?>(
                    "throw Object.assign(new Error('from a script'), { name: 'java.lang.IllegalStateException' })"
                )
            }
        }
    }
}
