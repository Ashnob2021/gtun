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

    @Test fun pollPolicyLightTrafficStaysCheap() {
        // Light Telegram: many connections but few bytes -> at most 2 in
        // flight, 1 poller, 5s poll wait. Build-6 allowed 8 pollers here.
        assertEquals(2, PollPolicy.maxInFlight(pending = 1024, down10s = 4096, active = true))
        assertEquals(1, PollPolicy.maxPollers(pending = 1024, down10s = 4096))
        assertEquals(5000, PollPolicy.pollWaitMs(1024, 4096, active = true, idleStreak = 0))
        assertEquals(1000L, PollPolicy.emptyPauseMs(1024, 4096))
    }

    @Test fun pollPolicyIdleBacksOff() {
        assertEquals(1, PollPolicy.maxInFlight(0, 0, active = false))
        assertEquals(4000, PollPolicy.pollWaitMs(0, 0, active = false, idleStreak = 0))
        assertEquals(8000, PollPolicy.pollWaitMs(0, 0, active = false, idleStreak = 1))
        assertEquals(15000, PollPolicy.pollWaitMs(0, 0, active = false, idleStreak = 5))
    }

    @Test fun pollPolicyBulkEarnsFullPool() {
        assertEquals(8, PollPolicy.maxInFlight(pending = 200000, down10s = 0, active = true))
        assertEquals(8, PollPolicy.maxInFlight(pending = 0, down10s = 300000, active = true))
        assertEquals(4, PollPolicy.maxInFlight(pending = 40000, down10s = 0, active = true))
    }
}
