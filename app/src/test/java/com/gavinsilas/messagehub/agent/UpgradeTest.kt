package com.gavinsilas.messagehub.agent

import org.junit.Assert.assertThrows
import org.junit.Test

class UpgradeTest {
    private val task = Upgrade("a".repeat(32),"1.2.3",BuildConfig.VERSION_CODE+1,"b".repeat(64))

    @Test fun requireHigherBuild() {
        for (code in listOf(BuildConfig.VERSION_CODE,BuildConfig.VERSION_CODE-1)) {
            assertThrows(IllegalArgumentException::class.java) { task.copy(code=code) }
        }
    }

    @Test fun rejectPathsAndInvalidHashes() {
        for (tag in listOf("1.2.3/../../x","https://example.com","1.2.3?url=x")) {
            assertThrows(IllegalArgumentException::class.java) { task.copy(version=tag) }
        }
        assertThrows(IllegalArgumentException::class.java) { task.copy(digest="g".repeat(64)) }
        assertThrows(IllegalArgumentException::class.java) { task.copy(digest="a".repeat(63)) }
    }
}
