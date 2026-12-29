package com.talosross.summaryyou.llm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelFallbackTest {

    private fun busy() = Exception("Error from client: GoogleLLMClient\nStatus code: 503\nUNAVAILABLE")

    @Test
    fun `a busy model is replaced by the next one`() = runBlocking {
        val asked = mutableListOf<String?>()
        val answer = withModelFallback(listOf(null, "b"), pause = 0) {
            asked.add(it)
            if (it == null) throw busy() else "ok"
        }
        assertEquals("ok", answer)
        assertEquals(listOf(null, "b"), asked)
    }

    @Test
    fun `all models are tried twice before giving up`() {
        var count = 0
        assertThrows(Exception::class.java) {
            runBlocking { withModelFallback<String>(listOf("a", "b"), pause = 0) { count++; throw busy() } }
        }
        assertEquals(4, count)
    }

    @Test
    fun `a wrong key is reported at once`() {
        var count = 0
        assertThrows(Exception::class.java) {
            runBlocking {
                withModelFallback<String>(listOf("a", "b"), pause = 0) {
                    count++
                    throw Exception("Status code: 403 API key not valid")
                }
            }
        }
        assertEquals(1, count)
    }
}
