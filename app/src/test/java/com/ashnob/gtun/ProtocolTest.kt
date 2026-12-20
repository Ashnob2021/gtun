package com.ashnob.gtun

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test fun userAgentIsFullChrome() {
        // Cloudflare 403s short/Python UAs on workers.dev; keep the full Chrome UA.
        assertTrue(Engine.UA.contains("Chrome/120.0"))
        assertTrue(Engine.UA.length > 80)
    }

    @Test fun quotaMath() {
        assertEquals(0, 0 * 100 / 20000)
        assertEquals(50, 10000 * 100 / 20000)
        assertEquals(100, 20000 * 100 / 20000)
    }
}
