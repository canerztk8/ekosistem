package com.caner.ekosistem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesTest {
    @Test
    fun comparesVersionsNumerically() {
        assertTrue(Updates.isNewer("v0.1.1", "0.1.0"))
        assertTrue(Updates.isNewer("0.2", "0.1.9"))
        assertTrue(Updates.isNewer("1.0.0", "0.9.9"))
        assertFalse(Updates.isNewer("0.1.0", "0.1.0"))
        assertFalse(Updates.isNewer("v0.1.0", "0.1.1"))
        assertEquals(0, Updates.compare("v1.2", "1.2.0"))
    }

    @Test
    fun readsLatestRelease() {
        val json = """
            {"tag_name":"v0.2.0","html_url":"https://github.com/canerztk8/ekosistem/releases/tag/v0.2.0",
             "body":" - Faster transfers - Bug fixes ",
             "assets":[
               {"name":"Ekosistem_0.2.0_x64-setup.exe","browser_download_url":"https://x/setup.exe"},
               {"name":"app-release.apk","browser_download_url":"https://x/app-release.apk","digest":"sha256:ab12"}
             ]}
        """.trimIndent()
        val release = Updates.parse(json)!!
        assertEquals("0.2.0", release.version)
        assertTrue(release.notes.startsWith("- Faster transfers"))
        assertEquals("https://x/app-release.apk", release.apkUrl)
        assertEquals("sha256:ab12", release.apkSha256)
    }

    @Test
    fun releaseWithoutApkOrWithTagIsHandled() {
        val noApk = Updates.parse("""{"tag_name":"v0.2.0","assets":[{"name":"notes.txt"}]}""")!!
        assertNull(noApk.apkUrl)
        assertNull(noApk.apkSha256)
        assertNull(Updates.parse("""{"message":"Not Found"}"""))
        assertNull(Updates.parse("not json"))
    }
}
