package com.gavinsilas.messagehub.agent

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class SyncRetryTest {
    @Test fun retryOnlyTransientNetworkAndHttpErrors() {
        for (code in listOf(408,429,500,502,503,504))
            assertTrue(SyncHttpError(code).transientSyncFailure())
        for (code in listOf(401,403,409,413,422,507))
            assertFalse(SyncHttpError(code).transientSyncFailure())
        assertTrue(SocketTimeoutException().transientSyncFailure())
        assertTrue(UnknownHostException().transientSyncFailure())
        for (message in listOf("large","unreadable","receipt","paused"))
            assertFalse(IOException(message).transientSyncFailure())
    }

    @Test fun retriesStopAfterThreeOrWhenComplete() {
        assertTrue(retrySync(true,0))
        assertTrue(retrySync(true,2))
        assertFalse(retrySync(true,3))
        assertFalse(retrySync(false,0))
    }

    @Test fun oneSuccessfulScanCannotMaskTheOtherFailure() {
        assertEquals("SMS",syncError("SMS",""))
        assertEquals("MMS",syncError(null,"MMS"))
        assertEquals("SMS · MMS",syncError("SMS","MMS"))
        assertEquals("",syncError("",null))
        assertEquals(100,syncError("a".repeat(100),"b").length)
    }
}

class RecoveryTest {
    @Test fun coldStartAndDuplicateCallbacksAreNotRecoveries() {
        assertFalse(shouldWake(initialLink(true),Link.WIFI,false))
        assertTrue(shouldWake(initialLink(false),Link.WIFI,false))
        assertFalse(shouldWake(Link.DOWN,Link.DOWN,false))
        assertTrue(shouldWake(Link.DOWN,Link.MOBILE,false))
        assertFalse(shouldWake(Link.MOBILE,Link.MOBILE,false))
        assertFalse(shouldWake(Link.WIFI,Link.WIFI,true))
    }

    @Test fun wifiOnlyUsesMobileForHeartbeatAndWakesAgainOnWifi() {
        assertTrue(shouldWake(Link.DOWN,Link.MOBILE,true))
        assertTrue(shouldWake(Link.MOBILE,Link.WIFI,true))
        assertFalse(shouldWake(Link.MOBILE,Link.WIFI,false))
    }

    @Test fun offlineCursorSurvivesRestartButPauseResetsScope() {
        val activation = 1000000L
        val persistedThrough = 2000000L
        val offlineArrival = 2100000L
        assertTrue(syncStart(activation,persistedThrough) <= offlineArrival)
        assertEquals("permission",smsMode(true,true,true,false))
        assertEquals("off",smsMode(false,true,true,true))
        assertEquals("off",smsMode(true,false,true,true))
        assertTrue(syncStart(2200000L,0) > offlineArrival)
    }

    @Test fun permanentErrorsAreActionable() {
        assertEquals("服务器空间不足",SyncHttpError(507).syncReason(""))
        assertEquals("数据校验失败",SyncHttpError(422).syncReason(""))
        assertEquals("权限受限",SecurityException().syncReason(""))
        assertEquals("回执不匹配",IOException("receipt").syncReason(""))
    }
}
