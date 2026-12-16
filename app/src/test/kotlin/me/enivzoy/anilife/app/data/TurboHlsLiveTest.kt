package me.enivzoy.anilife.app.data

import me.enivzoy.anilife.mpv.Event
import me.enivzoy.anilife.mpv.Mpv
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertTrue

class TurboHlsLiveTest {
    @Test
    fun downloadsHlsAndLoadsMergedFileInLibmpv() = runBlocking {
        if (System.getenv("ANILIFE_LIVE_TEST") != "1") return@runBlocking
        val url = System.getenv("ANILIFE_HLS_TEST_URL")
            ?: "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        val root = Files.createTempDirectory("anilife-turbo-hls")
        val job = DownloadJob(
            title = "Turbo HLS Test",
            episode = 1.0,
            url = url,
            audio = "sub",
            downloadRoot = root,
            maxHeight = 240,
        )
        val result = TurboDownloadRunner().run(job, url, emptyMap()) { _, _, _ -> }
        assertTrue(Files.isRegularFile(result.path), "expected a downloaded file at ${result.path}")
        assertTrue(result.bytes > 0L, "expected a non-empty download")
        assertTrue(DirectMediaDownloader.hasPlayableVideo(result.path.toFile()), "ffprobe found no video stream")

        val library = Mpv.defaultLibraryPath()
            ?: File(dependencyDirectory(), "mpv/libmpv-2.dll").takeIf(File::isFile)?.absolutePath
        if (library == null || !File(library).isFile) {
            println("libmpv not found; merged container not played")
            return@runBlocking
        }
        val events = CopyOnWriteArrayList<Event>()
        val mpv = Mpv(
            libraryPath = library,
            initialOptions = listOf("vo" to "null", "ao" to "null", "pause" to "yes", "idle" to "yes"),
        )
        try {
            mpv.startEvents { events.add(it) }
            mpv.loadfile(result.path.toUri().toString())
            val deadline = System.currentTimeMillis() + 20_000
            while (events.none { it is Event.FileLoaded || it is Event.EndFile } && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }
            assertTrue(events.any { it is Event.FileLoaded }, "libmpv did not load the merged HLS file: $events")
        } finally {
            mpv.shutdown()
        }
    }
}
