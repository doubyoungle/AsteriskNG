// Copyright 2026, AsteriskBOX contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateMirrorTest {
    private val releaseUrl =
        "https://github.com/example/AsteriskBOX/releases/download/v1.2.1-r.1/AsteriskBOX_1.2.1-r.1-660-arm64-v8a.apk"

    @Test
    fun keepsCanonicalUrlWhenDisabled() {
        assertEquals(listOf(releaseUrl), UpdateMirror.candidates(releaseUrl, false))
    }

    @Test
    fun prefixesEveryMirrorWhenEnabled() {
        val candidates = UpdateMirror.candidates(releaseUrl, true)
        assertEquals(UpdateMirror.Sites.size + 1, candidates.size)
        assertEquals(UpdateMirror.Sites.map { "$it/$releaseUrl" } + releaseUrl, candidates)
    }

    @Test
    fun ignoresUrlsOutsideGithubReleaseDownloads() {
        assertTrue(
            UpdateMirror.isMirroredReleaseUrl(
                "https://github.com/example/AsteriskBOX/releases/latest/download/update-manifest.json",
            ),
        )
        assertFalse(
            UpdateMirror.isMirroredReleaseUrl(
                "https://api.github.com/repos/example/AsteriskBOX/releases/latest",
            ),
        )
        assertFalse(
            UpdateMirror.isMirroredReleaseUrl(
                "https://example.com/AsteriskBOX/releases/download/v1.0.0-r.1/AsteriskBOX_1.0.0-r.1-1-arm64-v8a.apk",
            ),
        )
        assertEquals(
            listOf("https://example.com/file.apk"),
            UpdateMirror.candidates("https://example.com/file.apk", true),
        )
    }

    @Test
    fun allowsCanonicalAndMirrorHosts() {
        assertTrue(UpdateMirror.isAllowedHost("github.com"))
        assertTrue(UpdateMirror.isAllowedHost("api.github.com"))
        assertTrue(UpdateMirror.isAllowedHost("release-assets.githubusercontent.com"))
        assertTrue(UpdateMirror.isAllowedHost("gh-proxy.com"))
        assertFalse(UpdateMirror.isAllowedHost("evil.example.com"))
        assertFalse(UpdateMirror.isAllowedHost(null))
    }
}
