package me.enivzoy.anilife.app.data

import kotlinx.coroutines.CoroutineScope
import me.enivzoy.anilife.core.model.AnimeCard
import java.nio.file.Path

internal class CaveDownloads(
	scope: CoroutineScope,
	private val store: LocalDownloadsStore = LocalDownloadsStore.cave(),
	download: DownloadRunner = TurboDownloadRunner(),
) {
	val episodes = store.entries
	val queue = DownloadQueueManager(repository = null, scope = scope, concurrency = 2, runner = DownloadRunner { job, url, headers, progress ->
		val anime = requireNotNull(job.anime) { "A Cave download must have an anime." }
		val root = requireNotNull(job.downloadRoot) { "A Cave download must have a destination." }
		val result = download.run(job, url, headers, progress)
		require(result.path.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) {
			"The downloaded episode is outside the Cave download folder."
		}
		val scoped = result.copy(anime = anime, episode = job.episode, audio = job.audio)
		store.addAll(listOf(scoped))
		scoped
	})

	fun enqueue(
		anime: AnimeCard,
		episode: Double,
		audio: String,
		normalDownloadRoot: Path,
		maxHeight: Int,
		resolve: suspend (DownloadSourceExclusions) -> AnimeVideoSource?,
		episodeTitle: String? = null,
		batchSize: Int = 1,
	): String {
		require(anime.isAdult) { "Only Cave titles can be added to the Cave download queue." }
		require(episode > 0.0 && episode.isFinite()) { "Enter a valid episode number." }
		val caveRoot = CaveDownloadArea.prepare(normalDownloadRoot)
		return queue.enqueue(
			title = anime.title,
			episode = episode,
			url = "",
			audio = audio,
			downloadRoot = caveRoot,
			anime = anime,
			episodeTitle = episodeTitle,
			maxHeight = maxHeight,
			batchSize = batchSize,
			resolve = resolve,
		)
	}

	fun remove(episode: LocalEpisode) = store.remove(episode)

	fun setTitleLanguage(language: String) = store.setTitleLanguage(language)
}
