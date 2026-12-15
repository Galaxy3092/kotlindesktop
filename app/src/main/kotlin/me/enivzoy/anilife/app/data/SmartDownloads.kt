package me.enivzoy.anilife.app.data

import java.nio.file.Files

internal fun shouldFastUpscaleSmartDownload(
    settings: AppSettings,
    job: DownloadJob,
    entry: LocalEpisode,
    owned: Boolean,
    localEpisodes: List<LocalEpisode>,
): Boolean = settings.expSmartDownloads && settings.expSmartDownloadsFast4K && owned &&
    job.status == DownloadStatus.Done && job.localEpisode == entry && !entry.isUpscaled() &&
    localEpisodes.none {
        it.anime.id == entry.anime.id && it.episode == entry.episode && it.isUpscaled()
    }

internal data class SmartDeletePlan(
    val downloadIds: Set<String>,
    val originalFiles: List<LocalEpisode>,
)

internal class SmartDownloadTracker {
    private val lock = Any()
    private val claimedKeys = mutableSetOf<String>()
    private val downloadIdsByKey = mutableMapOf<String, MutableSet<String>>()
    private val keyByDownloadId = mutableMapOf<String, String>()
    private val cancelledDownloadIds = mutableSetOf<String>()
    private val filesByDownloadId = mutableMapOf<String, LocalEpisode>()
    private val upscaledDownloadIds = mutableSetOf<String>()
    private val visitedByAnime = mutableMapOf<Long, MutableList<Double>>()

    private fun key(animeId: Long, episode: Double): String = "$animeId:$episode"

    fun tryClaim(animeId: Long, episode: Double): Boolean = synchronized(lock) {
        claimedKeys.add(key(animeId, episode))
    }

    fun isClaimed(animeId: Long, episode: Double): Boolean = synchronized(lock) {
        key(animeId, episode) in claimedKeys
    }

    fun releaseClaim(animeId: Long, episode: Double) {
        synchronized(lock) {
            claimedKeys.remove(key(animeId, episode))
        }
    }

    fun registerDownload(animeId: Long, episode: Double, downloadId: String): Boolean = synchronized(lock) {
        val k = key(animeId, episode)
        if (k !in claimedKeys || downloadId in cancelledDownloadIds) return@synchronized false
        downloadIdsByKey.getOrPut(k) { mutableSetOf() }.add(downloadId)
        keyByDownloadId[downloadId] = k
        true
    }

    fun recordFile(downloadId: String, entry: LocalEpisode) {
        synchronized(lock) {
            if (downloadId !in cancelledDownloadIds) {
                filesByDownloadId[downloadId] = entry
            }
        }
    }

    fun shouldStartFastUpscale(
        settings: AppSettings,
        job: DownloadJob,
        entry: LocalEpisode,
        localEpisodes: List<LocalEpisode>,
    ): Boolean = synchronized(lock) {
        val key = keyByDownloadId[job.id] ?: return@synchronized false
        if (job.id in cancelledDownloadIds || key !in claimedKeys) return@synchronized false
        if (!shouldFastUpscaleSmartDownload(settings, job, entry, owned = true, localEpisodes = localEpisodes)) {
            return@synchronized false
        }
        if (!Files.isRegularFile(entry.path)) return@synchronized false
        upscaledDownloadIds.add(job.id)
    }

    fun consumeForDelete(animeId: Long, episode: Double): SmartDeletePlan? = synchronized(lock) {
        val k = key(animeId, episode)
        val removedClaim = claimedKeys.remove(k)
        val ids = downloadIdsByKey.remove(k).orEmpty().toSet()
        if (!removedClaim && ids.isEmpty()) return@synchronized null
        cancelledDownloadIds.addAll(ids)
        val originals = ids.mapNotNull { id ->
            keyByDownloadId.remove(id)
            upscaledDownloadIds.remove(id)
            filesByDownloadId.remove(id)
        }
        SmartDeletePlan(ids, originals)
    }

    fun recordVisit(animeId: Long, episode: Double, keep: Int): List<Double> = synchronized(lock) {
        val history = visitedByAnime.getOrPut(animeId) { mutableListOf() }
        if (history.lastOrNull() == episode) return@synchronized emptyList()
        history += episode
        if (keep <= 0 || history.size <= keep) return@synchronized emptyList()
        val kept = history.takeLast(keep)
        val dropped = history.dropLast(keep).distinct().filterNot { it in kept }
        history.clear()
        history.addAll(kept)
        dropped
    }

    fun clearHistory(animeId: Long) {
        synchronized(lock) {
            visitedByAnime.remove(animeId)
        }
    }
}
