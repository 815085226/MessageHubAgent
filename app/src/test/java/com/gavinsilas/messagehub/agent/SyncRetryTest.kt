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
