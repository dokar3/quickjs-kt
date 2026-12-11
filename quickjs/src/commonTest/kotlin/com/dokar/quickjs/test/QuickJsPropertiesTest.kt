package com.dokar.quickjs.test

import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuickJsPropertiesTest {
    @Test
    fun version() = runTest {
        quickJs {
            assertTrue(
                Regex("""\d{4}-\d{2}-\d{2}""").matches(version),
                "Unexpected QuickJS version: $version",
            )
        }
    }

    @Test
    fun memoryLimit() = runTest {
        quickJs {
            assertEquals(-1, memoryLimit)
            val newLimit = 10 * 1024 * 1024L
            memoryLimit = newLimit
            assertEquals(newLimit, memoryUsage.mallocLimit)
        }
    }
}