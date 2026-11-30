package eu.kanade.tachiyomi.extension

import eu.kanade.tachiyomi.extension.model.Extension
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExtensionInstallerJobTest {
    private val info = ExtensionManager.ExtensionInfo("a.apk", "eu.pkg", "Pkg", versionCode = 5, libVersion = 1.4)

    private fun installed(versionCode: Long, libVersion: Double) = Extension.Installed(
        name = "Pkg", pkgName = "eu.pkg", versionName = "1", versionCode = versionCode, libVersion = libVersion,
        lang = "en", isNsfw = false, pkgFactory = null, sources = emptyList(), icon = null, isShared = true,
    )

    @Test
    fun `an extension that is not installed yet is installed`() = assertTrue(info.needsInstall(null))

    @Test
    fun `an older installed extension is updated`() = assertTrue(info.needsInstall(installed(4, 1.4)))

    @Test
    fun `an up to date extension is left alone`() = assertFalse(info.needsInstall(installed(5, 1.4)))
}
