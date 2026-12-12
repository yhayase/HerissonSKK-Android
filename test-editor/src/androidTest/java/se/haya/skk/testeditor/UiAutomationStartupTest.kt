package se.haya.skk.testeditor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiAutomationStartupTest {
    @Test fun observesLateConnectionWithoutRepeatingTestActions() {
        var time = 0L
        var attempts = 0
        val reports = mutableListOf<String>()
        val startup = UiAutomationStartup({ time }, { time += it }, {
            when (++attempts) {
                1 -> {
                    time += 5_000
                    throw RuntimeException("Error while connecting UiAutomation@fixture")
                }
                in 2..4 -> throw IllegalStateException("UiAutomation not connected, fixture")
                else -> "接続"
            }
        }, reports::add)

        assertEquals("接続", startup.await(20_000))
        assertEquals(5, attempts)
        assertTrue(reports.single().contains("試行=5、経過=5400ms"))
    }

    @Test fun stopsAtDeadlineAndPreservesOriginalAndLastFailures() {
        var time = 0L
        val first = RuntimeException("Error while connecting UiAutomation@first")
        val last = IllegalStateException("UiAutomation not connected, last")
        var attempts = 0
        val startup = UiAutomationStartup<Unit>({ time }, { time += it }, {
            if (++attempts == 1) {
                time += 5_000
                throw first
            }
            throw last
        }, {})

        val failure = assertThrows(AssertionError::class.java) { startup.await(5_300) }
        assertSame(first, failure.cause)
        assertSame(last, failure.suppressed.single())
        assertEquals(5_300L, time)
        assertEquals(3, attempts)
        assertTrue(failure.message.orEmpty().contains("最終観測=UiAutomation not connected, last"))
    }

    @Test fun reportsAConnectionObservedAfterTheDeadline() {
        var time = 0L
        val startup = UiAutomationStartup({ time }, { error("待機しません") }, {
            time = 20_001
            "接続"
        }, {})

        val failure = assertThrows(AssertionError::class.java) { startup.await(20_000) }
        assertTrue(failure.message.orEmpty().contains("最終観測=20001ms に接続を確認しました"))
    }

    @Test fun propagatesUnrelatedFailuresWithoutWaitingOrRetrying() {
        val permissionError = SecurityException("権限なし")
        var attempts = 0
        val startup = UiAutomationStartup<Unit>({ 0 }, { error("待機しません") }, {
            attempts++
            throw permissionError
        }, {})

        assertSame(permissionError, assertThrows(SecurityException::class.java) { startup.await(20_000) })
        assertEquals(1, attempts)
    }
}
