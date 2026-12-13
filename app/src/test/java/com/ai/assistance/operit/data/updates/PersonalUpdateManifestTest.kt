package com.ai.assistance.operit.data.updates

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class PersonalUpdateManifestTest {
    @Test fun checkOnlyTheNewestManifestInEachPreviewLine() {
        val tags = (1..100).map { "shared-v1.12.2-pc.1+$it" }.reversed() +
            listOf("shared-v1.13.0-pc.1+2", "v9+999", "shared-vbad+invalid")
        assertEquals(setOf("shared-v1.12.2-pc.1+100", "shared-v1.13.0-pc.1+2"),
            PersonalUpdateManifest.heads(tags))
    }

    @Test
    fun `release list order cannot hide build 12 behind build 9`() {
        val build9 = PersonalUpdateManifest("1.12.2-pc.1+9", 5300009)
        val build12 = PersonalUpdateManifest("1.12.2-pc.1+12", 5300012)
        val standalone118 = PersonalUpdateManifest("1.12.2-pc.1+118", 5200118)
        val newest = PersonalUpdateManifest.newest(listOf(build9, standalone118, build12))!!
        assertEquals(build12, newest)
        assertTrue(newest.isNewerThan(5300011))
        assertFalse(newest.isNewerThan(5300012))
    }

    @Test
    fun `shared build 8 updates standalone build 118 using Android version code`() {
        val release = PersonalUpdateManifest.parse(
            """{"version":"1.12.2-pc.1+8","version_code":5300008,"android":"https://github.com/example/app-debug.apk","protocol":1}"""
        )
        assertEquals("1.12.2-pc.1+8", release.version)
        assertTrue(release.isNewerThan(5200118))
        assertFalse(release.isNewerThan(5300008))
        assertFalse(release.isNewerThan(5300009))
    }

    @Test
    fun `old standalone 114 cannot replace installed shared build 8`() {
        val release = PersonalUpdateManifest(
            version = "1.12.2-pc.1+114",
            versionCode = 5200114
        )
        assertFalse(release.isNewerThan(5300008))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `missing usable version code is rejected`() {
        PersonalUpdateManifest.parse(
            """{"version":"1.12.2-pc.1+9","version_code":0,"android":"https://github.com/example/app-debug.apk"}"""
        )
    }
}

