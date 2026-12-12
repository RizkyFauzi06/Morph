package com.morph.app

import com.morph.app.core.ReleaseInfo
import com.morph.app.core.UpdateCheckResult
import com.morph.app.core.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun testVersionComparison() {
        assertTrue(UpdateChecker.isNewerVersion("v1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isNewerVersion("v1.1.0", "1.0.1"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0.0", "1.0.1"))
    }

    @Test
    fun testParseReleaseFromRedirectLocation() {
        val parsed = UpdateChecker.parseReleaseFromRedirectLocation(
            "https://github.com/RizkyFauzi06/Morph/releases/tag/v1.2.0?utm_source=test"
        )
        assertEquals("v1.2.0", parsed?.tagName)
        assertEquals("https://github.com/RizkyFauzi06/Morph/releases/tag/v1.2.0", parsed?.htmlUrl)

        val encoded = UpdateChecker.parseReleaseFromRedirectLocation(
            "/RizkyFauzi06/Morph/releases/tag/v1.2.0%2B1"
        )
        assertEquals("v1.2.0+1", encoded?.tagName)
        assertEquals("https://github.com/RizkyFauzi06/Morph/releases/tag/v1.2.0%2B1", encoded?.htmlUrl)

        assertNull(UpdateChecker.parseReleaseFromRedirectLocation("https://github.com/RizkyFauzi06/Morph/releases"))
        assertNull(UpdateChecker.parseReleaseFromRedirectLocation("https://github.com/RizkyFauzi06/Morph/releases/tag/"))
        assertNull(UpdateChecker.parseReleaseFromRedirectLocation(null))
    }

    @Test
    fun testEvaluateReleaseClearsStateWhenSameOrOlderVersion() {
        val release = ReleaseInfo("v1.2.0", "v1.2.0", "", "https://github.com/RizkyFauzi06/Morph/releases/tag/v1.2.0")

        val newer = UpdateChecker.evaluateRelease(release, "1.1.1")
        assertTrue(newer is UpdateCheckResult.UpdateAvailable)
        assertEquals("v1.2.0", UpdateChecker.availableRelease.value?.tagName)

        // Same version must report UpToDate and clear any stale Home card state
        val same = UpdateChecker.evaluateRelease(release, "1.2.0")
        assertTrue(same is UpdateCheckResult.UpToDate)
        assertNull(UpdateChecker.availableRelease.value)

        UpdateChecker.evaluateRelease(release, "1.1.1")
        UpdateChecker.dismissUpdate("v1.2.0")
        assertNull(UpdateChecker.availableRelease.value)
    }
}
