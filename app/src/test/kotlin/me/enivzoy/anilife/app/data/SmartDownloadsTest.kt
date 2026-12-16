package me.enivzoy.anilife.app.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.enivzoy.anilife.core.model.AnimeCard
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmartDownloadsTest {
    @TempDir
    lateinit var root: Path

    private fun entry(number: Double = 2.0, audio: String = "sub") = LocalEpisode(
        AnimeCard(21, "Smart download sample"), number, audio, root.resolve("E$number-$audio.mkv"), 10,
    )

    private fun job(entry: LocalEpisode, status: DownloadStatus = DownloadStatus.Done) = DownloadJob(
        title = entry.anime.title, episode = entry.episode, url = "https://example.test/video.mkv", audio = entry.audio,
        downloadRoot = root, anime = entry.anime, status = status, localEpisode = entry,
    )

    @Test
    fun fast4kIsOffByDefaultAndRequiresBothExperimentalToggles() {
        val entry = entry()
        val job = job(entry)
        assertFalse(AppSettings().expSmartDownloadsFast4K)
        assertFalse(shouldFastUpscaleSmartDownload(AppSettings(expSmartDownloads = true), job, entry, true, listOf(entry)))
        assertFalse(shouldFastUpscaleSmartDownload(AppSettings(expSmartDownloadsFast4K = true), job, entry, true, listOf(entry)))
        assertTrue(shouldFastUpscaleSmartDownload(AppSettings(expSmartDownloads = true, expSmartDownloadsFast4K = true), job, entry, true, listOf(entry)))
    }

    @Test
    fun manualIncompleteAndAlreadyUpscaledEpisodesNeverAutoConvert() {
        val entry = entry()
        val settings = AppSettings(expSmartDownloads = true, expSmartDownloadsFast4K = true)
        assertFalse(shouldFastUpscaleSmartDownload(settings, job(entry), entry, false, listOf(entry)))
        for (status in DownloadStatus.entries.filter { it != DownloadStatus.Done }) {
            assertFalse(shouldFastUpscaleSmartDownload(settings, job(entry, status), entry, true, listOf(entry)))
        }
        val fast = entry(audio = UpscaleMode.Fast4K.audioTag)
        assertFalse(shouldFastUpscaleSmartDownload(settings, job(fast), fast, true, listOf(fast)))
        assertFalse(shouldFastUpscaleSmartDownload(settings, job(entry), entry, true, listOf(entry, fast)))
        assertFalse(shouldFastUpscaleSmartDownload(settings, job(entry).copy(localEpisode = null), entry, true, listOf(entry)))
    }

    @Test
    fun settingPersistsAndOldOrInvalidSettingsRemainOptedOut() {
        val file = root.resolve("settings.properties").toFile()
        Files.writeString(file.toPath(), "expSmartDownloads=true\n")
        val store = AppSettingsStore(file)
        assertFalse(store.settings.value.expSmartDownloadsFast4K)
        store.update { it.copy(expSmartDownloadsFast4K = true) }
        assertTrue(AppSettingsStore(file).settings.value.expSmartDownloadsFast4K)
        store.update { it.copy(expSmartDownloadsFast4K = false) }
        assertFalse(AppSettingsStore(file).settings.value.expSmartDownloadsFast4K)
        Files.writeString(file.toPath(), "expSmartDownloads=true\nexpSmartDownloadsFast4K=invalid\n")
        assertFalse(AppSettingsStore(file).settings.value.expSmartDownloadsFast4K)
    }

    @Test
    fun onlySuccessfulDownloadsInvokeTheFollowUpAndItsFailureDoesNotLoseTheDownload() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val entry = entry()
            var calls = 0
            val queue = DownloadQueueManager(null, scope, runner = DownloadRunner { _, _, _, _ -> entry })
            queue.enqueue("Show", 2.0, "https://example.test/a.mkv", "sub", root, onDownloaded = { completed, downloaded ->
                assertEquals(DownloadStatus.Done, completed.status)
                assertEquals(entry, completed.localEpisode)
                assertEquals(entry, downloaded)
                calls++
                error("Follow-up unavailable")
            })
            assertEquals(1, calls)
            assertEquals(DownloadStatus.Done, queue.jobs.value.single().status)
            assertEquals(entry, queue.jobs.value.single().localEpisode)

            val manual = DownloadQueueManager(null, scope, runner = DownloadRunner { _, _, _, _ -> entry })
            manual.enqueue("Manual", 2.0, "https://example.test/b.mkv", "sub", root)
            assertNull(manual.jobs.value.single().onDownloaded)
            assertEquals(1, calls)

            val failure = DownloadQueueManager(null, scope, runner = DownloadRunner { _, _, _, _ -> error("Download failed") })
            failure.enqueue("Failed", 2.0, "https://example.test/c.mkv", "sub", root, onDownloaded = { _, _ -> calls++ })
            assertEquals(DownloadStatus.Failed, failure.jobs.value.single().status)
            assertEquals(1, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingADownloadNeverQueuesTheConversion() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var calls = 0
            val queue = DownloadQueueManager(null, scope, runner = DownloadRunner { _, _, _, _ -> awaitCancellation() })
            val id = queue.enqueue("Cancelled", 2.0, "https://example.test/a.mkv", "sub", root, onDownloaded = { _, _ -> calls++ })
            queue.cancel(id)
            assertEquals(DownloadStatus.Cancelled, queue.jobs.value.single().status)
            assertEquals(0, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun disablingTheToggleBeforeDownloadCompletionPreventsConversion() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var settings = AppSettings(expSmartDownloads = true, expSmartDownloadsFast4K = true)
            val finished = CompletableDeferred<LocalEpisode>()
            var conversions = 0
            val queue = DownloadQueueManager(null, scope, runner = DownloadRunner { _, _, _, _ -> finished.await() })
            queue.enqueue("Show", 2.0, "https://example.test/a.mkv", "sub", root, onDownloaded = { job, entry ->
                if (shouldFastUpscaleSmartDownload(settings, job, entry, true, listOf(entry))) conversions++
            })
            settings = settings.copy(expSmartDownloadsFast4K = false)
            finished.complete(entry())
            assertEquals(DownloadStatus.Done, queue.jobs.value.single().status)
            assertEquals(0, conversions)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun enabledSmartCompletionQueuesFast4kAndCleanupStillKnowsOutputsAfterHistoryIsCleared() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val source = entry().also { Files.writeString(it.path, "original") }
            val generated = root.resolve("E2_fast_4k.mkv")
            val modes = mutableListOf<UpscaleMode>()
            val upscales = UpscaleQueueManager(null, scope, runner = UpscaleRunner { job, _ ->
                modes += job.mode
                Files.writeString(generated, "4k")
            })
            val downloads = DownloadQueueManager(null, scope, runner = DownloadRunner { _, _, _, _ -> source })
            val id = downloads.enqueue("Show", 2.0, "https://example.test/a.mkv", "sub", root, onDownloaded = { job, entry ->
                val settings = AppSettings(expSmartDownloads = true, expSmartDownloadsFast4K = true)
                if (shouldFastUpscaleSmartDownload(settings, job, entry, true, listOf(entry))) {
                    upscales.enqueue(listOf(entry), UpscaleMode.Fast4K, sourceDownloadId = job.id)
                }
            })
            assertEquals(listOf(UpscaleMode.Fast4K), modes)
            upscales.clearFinished()
            assertTrue(upscales.jobs.value.isEmpty())
            assertEquals(listOf(generated), upscales.cancelDownloads(setOf(id)))
            assertTrue(Files.isRegularFile(source.path))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cleanupCancelsAndWaitsForOwnedConversionsWithoutTouchingManualJobs() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val cancelled = CompletableDeferred<Unit>()
        try {
            val queue = UpscaleQueueManager(null, scope, runner = UpscaleRunner { job, _ ->
                if (job.sourceDownloadId != null) {
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                } else Files.writeString(root.resolve("manual_4k.mkv"), "manual")
            })
            queue.enqueue(listOf(entry()), UpscaleMode.Fast4K, sourceDownloadId = "smart")
            queue.enqueue(listOf(entry(3.0)), UpscaleMode.AIQuality)
            assertEquals(emptyList(), queue.cancelDownloads(setOf("smart")))
            assertTrue(cancelled.isCompleted)
            assertEquals(1, queue.jobs.value.size)
            assertNull(queue.jobs.value.single().sourceDownloadId)
            assertEquals(UpscaleStatus.Completed, queue.jobs.value.single().status)
            assertTrue(Files.isRegularFile(root.resolve("manual_4k.mkv")))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun trackerPreventsStaleFastUpscaleAfterDeletionAndPreservesKeepWindow() {
        val tracker = SmartDownloadTracker()
        val file = entry(2.0).also { Files.writeString(it.path, "video") }
        val completedJob = job(file)
        val settings = AppSettings(expSmartDownloads = true, expSmartDownloadsFast4K = true)

        assertTrue(tracker.tryClaim(21L, 2.0))
        assertFalse(tracker.tryClaim(21L, 2.0))
        assertTrue(tracker.registerDownload(21L, 2.0, completedJob.id))
        tracker.recordFile(completedJob.id, file)

        val plan = tracker.consumeForDelete(21L, 2.0)!!
        assertEquals(setOf(completedJob.id), plan.downloadIds)
        assertEquals(listOf(file), plan.originalFiles)

        assertFalse(tracker.registerDownload(21L, 2.0, completedJob.id))
        assertFalse(tracker.shouldStartFastUpscale(settings, completedJob, file, listOf(file)))

        assertEquals(emptyList(), tracker.recordVisit(21L, 1.0, 2))
        assertEquals(emptyList(), tracker.recordVisit(21L, 2.0, 2))
        assertEquals(emptyList(), tracker.recordVisit(21L, 1.0, 2))
        assertEquals(listOf(2.0), tracker.recordVisit(21L, 3.0, 2))
        assertEquals(listOf(1.0), tracker.recordVisit(21L, 4.0, 2))
    }
}
