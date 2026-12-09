package com.dokar.quickjs.test

import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs

class ErrorNameJvmTest {
    @Test
    fun errorNamedAfterAClassThatIsNoErrorDoesNotCreateThatClass() = runTest {
        quickJs {
            val error = evaluate<Any?>(
                "Object.assign(new Error('text'), { name: 'java.lang.StringBuilder' })"
            )
            assertIs<Throwable>(error)
        }
    }
}
