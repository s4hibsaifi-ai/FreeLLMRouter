package com.freellmrouter.app

import org.junit.Assert.assertEquals
import org.junit.Test

class SanityTest {
    @Test
    fun packageConfigured() {
        assertEquals("com.freellmrouter.app", SanityCheck.PACKAGE)
    }
}
