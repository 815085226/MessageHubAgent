package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest

class UpdatePolicyTest {
    private val task = Upgrade("1".repeat(32),"0.4.11",BuildConfig.VERSION_CODE+1,"b".repeat(64))

    @Test fun fixedUrlsAndRedirects() {
        assertEquals("https://sms.gavinsilas.top/agent-updates/MessageHub-Agent-v0.4.11.apk",
            ApkSource.MIRROR.url(task).toString())
        val asset = URL("https://release-assets.githubusercontent.com/file")
        assertTrue(ApkSource.GITHUB.permitsRedirect(asset))
        assertFalse(ApkSource.MIRROR.permitsRedirect(asset))
        assertFalse(ApkSource.GITHUB.permitsRedirect(URL("https://example.org/file")))
        assertFalse(ApkSource.GITHUB.permitsRedirect(URL("http://release-assets.githubusercontent.com/file")))
    }

    @Test fun primarySuccessStops() {
        val calls = mutableListOf<ApkSource>()
        downloadWithFallback { calls.add(it) }
        assertEquals(listOf(ApkSource.GITHUB),calls)
    }

    @Test fun timeoutSwitchesImmediately() {
        val calls = mutableListOf<ApkSource>()
        downloadWithFallback {
            calls.add(it)
            if (it == ApkSource.GITHUB) throw SocketTimeoutException()
        }
        assertEquals(listOf(ApkSource.GITHUB,ApkSource.MIRROR),calls)
    }

    @Test fun corruptPrimaryCannotPolluteMirror() {
        val bytes = ByteArray(190000) { it.toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val out = ByteArrayOutputStream()
        downloadWithFallback {
            out.reset()
            val input = if (it == ApkSource.GITHUB) bytes.copyOf(15) else bytes
            verifyDownload(input.inputStream(),out,digest)
        }
        assertArrayEquals(bytes,out.toByteArray())
    }

    @Test fun dualFailuresAndBackoff() {
        val ex = assertThrows(DownloadFailure::class.java) {
            downloadWithFallback { if (it==ApkSource.GITHUB) throw SyncHttpError(503) else throw SyncHttpError(404) }
        }
        assertTrue(ex.retryable)
        assertTrue(ex.detail.contains("503") && ex.detail.contains("404"))
        assertEquals(listOf(1,2,4,null,null), (0..4).map(::retryDelayMinutes))
        assertFalse(assertThrows(DownloadFailure::class.java) {
            downloadWithFallback { verifyDownload("wrong".byteInputStream(),ByteArrayOutputStream(),task.digest) }
        }.retryable)
    }

    @Test fun systemReasonsAreScoped() {
        assertTrue(installFailure(3,"Session abandoned").contains("会话已放弃"))
        assertTrue(installFailure(3,null).contains("安装中止"))
        assertFalse(installFailure(3,null).contains("用户拒绝"))
        val s=installFailure(1,"INSTALL_FAILED_UPDATE_INCOMPATIBLE: /private/app.apk")
        assertTrue(s.contains("签名不兼容"))
        assertFalse(s.contains("private"))
        assertTrue(installFailure(6,null).contains("存储"))
        assertTrue(installFailure(8,null).contains("超时"))
    }
}
