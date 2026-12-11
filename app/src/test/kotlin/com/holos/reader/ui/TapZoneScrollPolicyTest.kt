package com.holos.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TapZoneScrollPolicyTest {
    @Test
    fun respectsDisabledDefaultEdgeGuttersSelectionAndOverlapDelta() {
        assertEquals(TapZoneAction.TOGGLE_CHROME, TapZoneScrollPolicy.classify(false, 500f, 100f, 1000, 2000))
        assertEquals(TapZoneAction.PAGE_UP, TapZoneScrollPolicy.classify(true, 500f, 200f, 1000, 2000))
        assertEquals(TapZoneAction.TOGGLE_CHROME, TapZoneScrollPolicy.classify(true, 500f, 1000f, 1000, 2000))
        assertEquals(TapZoneAction.PAGE_DOWN, TapZoneScrollPolicy.classify(true, 500f, 1800f, 1000, 2000))
        assertEquals(TapZoneAction.NONE, TapZoneScrollPolicy.classify(true, 20f, 1800f, 1000, 2000))
        assertEquals(TapZoneAction.NONE, TapZoneScrollPolicy.classify(true, 500f, 1800f, 1000, 2000, hasActiveSelection = true))
        assertEquals(1760, TapZoneScrollPolicy.scrollDeltaPx(2000, TapZoneAction.PAGE_DOWN))
        assertEquals(-1760, TapZoneScrollPolicy.scrollDeltaPx(2000, TapZoneAction.PAGE_UP))
    }
}
