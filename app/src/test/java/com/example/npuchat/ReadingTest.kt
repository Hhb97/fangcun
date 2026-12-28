package com.example.npuchat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingTest {
    @Test
    fun neverReachesTheEndBeforeItIsDone() {
        val reading = Reading(startedAt = 1000, expectedMs = 2000)
        assertEquals(0f, reading.progress(1000), 0.001f)
        assertEquals(0.5f, reading.progress(2000), 0.001f)
        val steps = (0..100).map { reading.progress(1000L + it * 200) }
        assertEquals(steps.sorted(), steps)
        assertTrue(steps.last() in 0.9f..0.98f)
    }

    @Test
    fun learnsFromActualTime() {
        assertEquals(2.0, Reading.calibrate(null, 1000.0, 2000), 0.001)
        assertEquals(1.5, Reading.calibrate(2.0, 1000.0, 1000), 0.001)
        assertEquals(10.0, Reading.calibrate(null, 100.0, 60_000), 0.001)
    }

    @Test
    fun longerConversationsTakeLonger() {
        for (accelerator in Accelerator.entries - Accelerator.CLOUD) assertTrue(Reading.estimateMs(accelerator, 2000) > Reading.estimateMs(accelerator, 500))
        assertTrue(Reading.estimateMs(Accelerator.CPU, 1000) > Reading.estimateMs(Accelerator.GPU, 1000))
    }
}
