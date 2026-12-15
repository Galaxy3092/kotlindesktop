package me.enivzoy.anilife.app.data

import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.enivzoy.anilife.mpv.EndReason
import me.enivzoy.anilife.mpv.Event
import me.enivzoy.anilife.mpv.Mpv

private val ambienceLogger = KotlinLogging.logger {}
internal const val AMBIENCE_RESUME_DELAY_MS = 15_000L
private const val AMBIENCE_VOLUME = 25
internal val menuAmbienceTracks = listOf("mellow-chill.mp3", "real-chill-beat.mp3", "soma-terra.mp3")

internal fun nextAmbienceTrack(tracks: List<String>, previous: String?, random: Random = Random.Default): String {
	require(tracks.isNotEmpty())
	val choices = if (tracks.size > 1) tracks.filterNot { it == previous } else tracks
	return choices[random.nextInt(choices.size)]
}

internal interface AmbiencePlayer {
	fun start(path: Path)
	fun volume(value: Int)
	fun pause()
	suspend fun awaitEnd()
	fun close()
}

private class MpvAmbiencePlayer : AmbiencePlayer {
	private val player = Mpv(initialOptions = listOf(
		"vo" to "null", "video" to "no", "pause" to "yes", "volume" to "0",
		"audio-exclusive" to "no", "terminal" to "no", "loop-file" to "no",
	))
	private val ended = CompletableDeferred<Event.EndFile>()

	init {
		player.startEvents { event ->
			when (event) {
				is Event.EndFile -> ended.complete(event)
				Event.Shutdown -> ended.completeExceptionally(IllegalStateException("Menu ambience player shut down"))
				else -> Unit
			}
		}
	}

	override fun start(path: Path) {
		player.loadfile(path.toAbsolutePath().toString())
		player.play()
	}

	override fun volume(value: Int) = player.setPropertyValue("volume", value.toString())
	override fun pause() = player.pause()
	override suspend fun awaitEnd() {
		val event = ended.await()
		check(event.reason == EndReason.EOF) { event.error ?: "Soundtrack stopped: ${event.reason}" }
	}
	override fun close() = player.shutdown()
}

internal class MenuAmbience(
	private val tracks: List<String>,
	private val openTrack: (String) -> Path,
	private val playerFactory: () -> AmbiencePlayer = { MpvAmbiencePlayer() },
	private val resumeDelayMs: Long = AMBIENCE_RESUME_DELAY_MS,
	private val fadeStepMs: Long = 100L,
	private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AutoCloseable {
	private val lock = Any()
	private var job: Job? = null
	private var player: AmbiencePlayer? = null
	private var enabled = false
	private var video = false
	private var otherAudio = false
	private var resumeAtNanos = 0L
	private var previous: String? = null
	private var closed = false

	fun update(enabled: Boolean, video: Boolean, otherAudio: Boolean) {
		var toStart: Job? = null
		val detached = synchronized(lock) {
			if (closed) return@synchronized null
			if (this.video && !video) resumeAtNanos = System.nanoTime() + resumeDelayMs * 1_000_000L
			this.enabled = enabled
			this.video = video
			this.otherAudio = otherAudio
			if (!enabled || video || otherAudio) {
				detachLocked()
			} else {
				if (job == null) {
					val waitMs = ((resumeAtNanos - System.nanoTime()).coerceAtLeast(0L) + 999_999L) / 1_000_000L
					val created = scope.launch(start = CoroutineStart.LAZY) { runSession(waitMs) }
					job = created
					toStart = created
				}
				null
			}
		}
		toStart?.start()
		pauseQuietly(detached)
	}

	fun stopForVideo() {
		val detached = synchronized(lock) {
			if (closed) return@synchronized null
			video = true
			detachLocked()
		}
		pauseQuietly(detached)
	}

	/** Clears session state under [lock] and returns the player to pause. Native calls must happen outside the lock. */
	private fun detachLocked(): AmbiencePlayer? {
		val detached = player
		player = null
		job?.cancel()
		job = null
		return detached
	}

	private fun pauseQuietly(target: AmbiencePlayer?) {
		try {
			target?.pause()
		} catch (failure: Exception) {
			ambienceLogger.warn(failure) { "Could not pause menu ambience" }
		}
	}

	private suspend fun runSession(waitMs: Long) {
		val thisJob = kotlinx.coroutines.currentCoroutineContext()[Job]!!
		try {
			delay(waitMs)
			val available = tracks.toMutableList()
			while (available.isNotEmpty()) {
				kotlinx.coroutines.currentCoroutineContext().ensureActive()
				val track = synchronized(lock) { nextAmbienceTrack(available, previous) }
				var path: Path? = null
				var current: AmbiencePlayer? = null
				try {
					path = openTrack(track)
					current = playerFactory()
					synchronized(lock) {
						if (job !== thisJob || !enabled || video || otherAudio) throw CancellationException("Menu ambience stopped")
						player = current
					}
					// Native mpv calls run outside the lock so a slow audio device cannot block the UI thread.
					current.start(path)
					val stoppedWhileStarting = synchronized(lock) {
						if (job === thisJob) previous = track
						job !== thisJob
					}
					if (stoppedWhileStarting) {
						current.pause()
						throw CancellationException("Menu ambience stopped")
					}
					repeat(10) { step ->
						delay(fadeStepMs)
						synchronized(lock) {
							if (job !== thisJob) throw CancellationException("Menu ambience stopped")
						}
						current.volume(AMBIENCE_VOLUME * (step + 1) / 10)
					}
					current.awaitEnd()
				} catch (cancelled: CancellationException) {
					throw cancelled
				} catch (failure: Exception) {
					available.remove(track)
					ambienceLogger.warn(failure) { "Menu ambience track unavailable: $track" }
				} finally {
					synchronized(lock) { if (player === current) player = null }
					withContext(NonCancellable + Dispatchers.IO) {
						if (current != null) {
							try { current.close() } catch (failure: Exception) { ambienceLogger.warn(failure) { "Could not close menu ambience player" } }
						}
						if (path != null) {
							try { Files.deleteIfExists(path) } catch (failure: Exception) { ambienceLogger.warn(failure) { "Could not remove temporary ambience track" } }
						}
					}
				}
			}
			ambienceLogger.warn { "No menu ambience tracks could be played" }
		} catch (failure: LinkageError) {
			ambienceLogger.warn(failure) { "Menu ambience audio library is unavailable" }
		} finally {
			synchronized(lock) { if (job === thisJob) job = null }
		}
	}

	override fun close() {
		val detached = synchronized(lock) {
			closed = true
			val detached = detachLocked()
			scope.cancel()
			detached
		}
		pauseQuietly(detached)
	}
}

internal fun extractAmbienceTrack(name: String): Path {
	val path = Files.createTempFile("anilife-ambience-", ".mp3")
	try {
		val resource = requireNotNull(MenuAmbience::class.java.getResourceAsStream("/ambience/$name")) { "Missing bundled ambience track: $name" }
		resource.use { Files.copy(it, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
		return path
	} catch (failure: Exception) {
		Files.deleteIfExists(path)
		throw failure
	}
}
