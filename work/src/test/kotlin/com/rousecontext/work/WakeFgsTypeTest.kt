package com.rousecontext.work

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The type a wake starts the tunnel service as (#921): `shortService` only where
 * the long-run type is the time-limited `dataSync` (API 35+) AND the app holds
 * the battery-optimization exemption, which is what guarantees the later
 * upgrade to `dataSync` is allowed from the background. Every other
 * combination starts exactly as before.
 */
class WakeFgsTypeTest {

    private val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    private val specialUse = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    private val short = ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE

    @Test
    fun `exempt dataSync on API 35 and later starts as shortService`() {
        for (sdk in listOf(Build.VERSION_CODES.VANILLA_ICE_CREAM, 36, 37)) {
            assertEquals("sdk=$sdk", short, WakeFgsType.startType(dataSync, sdk, true))
        }
    }

    @Test
    fun `non-exempt dataSync keeps starting as dataSync`() {
        for (sdk in listOf(Build.VERSION_CODES.VANILLA_ICE_CREAM, 36, 37)) {
            assertEquals("sdk=$sdk", dataSync, WakeFgsType.startType(dataSync, sdk, false))
        }
    }

    @Test
    fun `below API 35 dataSync has no limit to avoid, so the type is unchanged`() {
        for (sdk in listOf(24, 29, 31, 33, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)) {
            assertEquals("sdk=$sdk", dataSync, WakeFgsType.startType(dataSync, sdk, true))
        }
    }

    @Test
    fun `foss specialUse opt-in has no limit and is never shortened`() {
        assertEquals(specialUse, WakeFgsType.startType(specialUse, 35, true))
        assertEquals(specialUse, WakeFgsType.startType(specialUse, 37, false))
    }

    @Test
    fun `a due platform reset makes an exempt wake a real dataSync start`() {
        assertEquals(dataSync, WakeFgsType.startType(dataSync, 35, true, realStartDue = true))
    }

    @Test
    fun `isShort recognises only the shortService type`() {
        assertEquals(true, WakeFgsType.isShort(short))
        assertEquals(false, WakeFgsType.isShort(dataSync))
        assertEquals(false, WakeFgsType.isShort(specialUse))
        assertEquals(false, WakeFgsType.isShort(null))
    }
}
