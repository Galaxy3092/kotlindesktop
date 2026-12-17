package me.enivzoy.anilife.mpv

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class MpvLibraryPathTest {

    @Test
    fun propertyOverrideWins() {
        val dir = Files.createTempDirectory("anilife-mpv-property-")
        val library = dir.resolve("libmpv-2.dll")
        Files.writeString(library, "stub")

        val previous = System.getProperty("AniLife.mpv.library")
        System.setProperty("AniLife.mpv.library", library.toString())
        try {
            assertEquals(library.toString(), Mpv.defaultLibraryPath())
            assertEquals(library.toString(), System.getProperty("AniLife.mpv.library"))
        } finally {
            if (previous == null) {
                System.clearProperty("AniLife.mpv.library")
            } else {
                System.setProperty("AniLife.mpv.library", previous)
            }
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun findsBundledLibraryInComposeResourcesAndInstallDirectory() {
        val dir = Files.createTempDirectory("anilife-mpv-bundled-")
        val resourcesDir = dir.resolve("app/resources")
        val bundled = resourcesDir.resolve("mpv/libmpv-2.dll")
        Files.createDirectories(bundled.parent)
        Files.writeString(bundled, "stub")

        val keys = listOf("AniLife.mpv.library", "compose.application.resources.dir", "AniLife.install.dir", "jpackage.app-path")
        val saved = keys.associateWith { System.getProperty(it) }
        try {
            keys.forEach { System.clearProperty(it) }
            System.setProperty("compose.application.resources.dir", resourcesDir.toString())
            assertEquals(bundled.toAbsolutePath().toString(), Mpv.defaultLibraryPath())

            System.clearProperty("compose.application.resources.dir")
            System.setProperty("AniLife.install.dir", dir.toString())
            assertEquals(bundled.toAbsolutePath().toString(), Mpv.defaultLibraryPath())
        } finally {
            saved.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
            dir.toFile().deleteRecursively()
        }
    }
}