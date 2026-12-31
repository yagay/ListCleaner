package com.yagay.ListCleaner.xposed

import org.junit.Assert.*
import org.junit.Test

class HookLoggerTest {
    @Test fun disabledDiagnosticsDoNotEvaluateMessage() {
        val previous = RuntimeDiagnosticState.enabled
        try {
            RuntimeDiagnosticState.enabled = false
            var evaluated = 0
            val messages = mutableListOf<String>()
            val logger = HookLogger { messages += it }
            logger.debug { evaluated++; "expensive" }
            assertEquals(0, evaluated)
            assertTrue(messages.isEmpty())
            RuntimeDiagnosticState.enabled = true
            logger.debug { evaluated++; "enabled" }
            assertEquals(1, evaluated)
            assertEquals(listOf("enabled"), messages)
        } finally {
            RuntimeDiagnosticState.enabled = previous
        }
    }
}
