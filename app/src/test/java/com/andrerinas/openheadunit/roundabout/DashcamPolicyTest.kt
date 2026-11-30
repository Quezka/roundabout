package com.andrerinas.openheadunit.roundabout

import com.andrerinas.openheadunit.roundabout.dashcam.Clip
import com.andrerinas.openheadunit.roundabout.dashcam.ClipFilter
import com.andrerinas.openheadunit.roundabout.dashcam.DashcamPolicy
import com.andrerinas.openheadunit.roundabout.dashcam.ImpactDetector
import com.andrerinas.openheadunit.roundabout.dashcam.Lens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashcamPolicyTest {
    @Test fun loopDeletesOldestOnly() {
        val mb = 1024L * 1024
        val clips = (1..40).map { Clip("c$it", 60 * mb, it.toLong()) }
        val del = DashcamPolicy.toDelete(clips, free = 10_000 * mb)
        assertTrue(del.isNotEmpty())
        assertEquals(clips.take(del.size).map { it.name }, del.map { it.name })
        assertTrue(clips.sumOf { it.bytes } - del.sumOf { it.bytes } + 56 * mb <= DashcamPolicy.MAX_BYTES)
        assertTrue(DashcamPolicy.toDelete(clips.take(3), free = 10_000 * mb).isEmpty())
        // disk almost full -> delete even under cap
        assertTrue(DashcamPolicy.toDelete(clips.take(3), free = 100 * mb).isNotEmpty())
    }

    @Test fun rearOnly() {
        assertEquals(Lens.ROAD, DashcamPolicy.nextLens(null, true))
        assertEquals(Lens.ROAD, DashcamPolicy.nextLens(Lens.ROAD, true))
        assertEquals(Lens.ROAD, DashcamPolicy.nextLens(Lens.CABIN, true))
        assertTrue(DashcamPolicy.durationMs(Lens.ROAD) > DashcamPolicy.durationMs(Lens.CABIN))
    }

    @Test fun filterAndLens() {
        val a = Clip("20261119_090000_road.mp4", 1, 1)
        val b = Clip("20261119_090300_cabin.mp4", 1, 2)
        val c = Clip("20261119_090400_road.mp4", 1, 3, saved = true)
        assertEquals(Lens.ROAD, a.lens)
        assertEquals(Lens.CABIN, b.lens)
        assertEquals(listOf(c, b, a), ClipFilter.ALL.apply(listOf(a, b, c)))
        assertEquals(listOf(c), ClipFilter.SAVED.apply(listOf(a, b, c)))
    }

    @Test fun impactNeedsBigJolt() {
        assertFalse(ImpactDetector.isImpact(0f, 0f, 9.81f))
        // hard brake ~0.6g
        assertFalse(ImpactDetector.isImpact(5.9f, 0f, 9.81f))
        // crash ~3g
        assertTrue(ImpactDetector.isImpact(29f, 0f, 9.81f))
        // free fall
        assertTrue(ImpactDetector.isImpact(0f, 0f, 0f))
    }

    @Test fun clipNameSortsByTime() =
        assertEquals("20261119_090507_cabin.mp4", DashcamPolicy.clipName(Lens.CABIN, 2026, 11, 19, 9, 5, 7))
}
