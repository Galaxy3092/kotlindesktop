package me.enivzoy.anilife.app.data

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.enivzoy.anilife.mpv.Event
import me.enivzoy.anilife.mpv.Mpv

class MenuAmbienceTest {
	private class FakePlayer : AmbiencePlayer {
		val ended = CompletableDeferred<Unit>()
		val volumes = CopyOnWriteArrayList<Int>()
		@Volatile var started = false
		@Volatile var paused = false
		@Volatile var closed = false
		override fun start(path: Path) { started = true }
		override fun volume(value: Int) { volumes.add(value) }
		override fun pause() { paused = true }
		override suspend fun awaitEnd() { ended.await() }
		override fun close() { closed = true }
	}

	private suspend fun until(condition: () -> Boolean) = withTimeout(3_000) {
		while (!condition()) delay(5)
	}

	@Test
	fun settingDefaultsOffPersistsAndUsesExperimentalDiagnostics() {
		val root = Files.createTempDirectory("ambience-settings")
		try {
			val file = root.resolve("settings.properties").toFile()
			val store = AppSettingsStore(file)
			assertFalse(store.settings.value.expMenuAmbience)
			store.update { it.copy(expMenuAmbience = true) }
			val restored = AppSettingsStore(file).settings.value
			assertTrue(restored.expMenuAmbience)
			assertTrue(restored.diagnosticsLocked)
			assertTrue("menu-ambience" in restored.experimentalFeatureNames)
			store.update { it.copy(expMenuAmbience = false) }
			assertFalse(AppSettingsStore(file).settings.value.diagnosticsLocked)
		} finally {
			root.toFile().deleteRecursively()
		}
	}

	@Test
	fun choosesDifferentTrackAfterEachCompletion() {
		val random = Random(53)
		val tracks = listOf("a", "b", "c")
		var previous: String? = null
		repeat(1000) {
			val next = nextAmbienceTrack(tracks, previous, random)
			assertNotEquals(previous, next)
			assertTrue(next in tracks)
			previous = next
		}
		assertEquals(15_000L, AMBIENCE_RESUME_DELAY_MS)
	}

	@Test
	fun defaultResumeWaitsFifteenSeconds() = runBlocking {
		val players = CopyOnWriteArrayList<FakePlayer>()
		val ambience = MenuAmbience(
			listOf("a", "b", "c"),
			openTrack = { Files.createTempFile("ambience-test-", ".mp3") },
			playerFactory = { FakePlayer().also { players.add(it) } },
			fadeStepMs = 1,
		)
		try {
			ambience.update(true, true, false)
			val leftVideo = System.nanoTime()
			ambience.update(true, false, false)
			delay(14_500)
			assertTrue(players.isEmpty())
			withTimeout(5_000) { while (players.isEmpty()) delay(10) }
			assertTrue(System.nanoTime() - leftVideo >= 15_000_000_000L)
		} finally {
			ambience.close()
		}
		until { players.all { it.closed } }
	}

	@Test
	fun playbackStopsImmediatelyForVideoAndResumesAfterDelayWithFade() = runBlocking {
		val players = CopyOnWriteArrayList<FakePlayer>()
		val selected = CopyOnWriteArrayList<String>()
		val ambience = MenuAmbience(
			listOf("a", "b", "c"),
			openTrack = { name -> selected.add(name); Files.createTempFile("ambience-test-", ".mp3") },
			playerFactory = { FakePlayer().also { players.add(it) } },
			resumeDelayMs = 250,
			fadeStepMs = 2,
		)
		try {
			ambience.update(enabled = false, video = false, otherAudio = false)
			delay(40)
			assertTrue(players.isEmpty())
			ambience.update(enabled = true, video = false, otherAudio = false)
			until { players.firstOrNull()?.volumes?.size == 10 }
			val first = players.first()
			assertEquals(25, first.volumes.last())
			assertTrue(first.volumes.zipWithNext().all { (a, b) -> a <= b })
			first.ended.complete(Unit)
			until { players.size >= 2 && players[1].started }
			assertNotEquals(selected[0], selected[1])
			val second = players[1]
			ambience.stopForVideo()
			assertTrue(second.paused)
			ambience.update(enabled = true, video = true, otherAudio = false)
			delay(300)
			assertEquals(2, players.size)
			ambience.update(enabled = true, video = false, otherAudio = false)
			delay(100)
			assertEquals(2, players.size)
			until { players.size >= 3 && players[2].volumes.size == 10 }
			assertNotEquals(selected[1], selected[2])
			val third = players[2]
			ambience.update(enabled = true, video = false, otherAudio = true)
			assertTrue(third.paused)
			delay(40)
			assertEquals(3, players.size)
			ambience.update(enabled = false, video = false, otherAudio = false)
			delay(40)
			assertEquals(3, players.size)
		} finally {
			ambience.close()
		}
		until { players.all { it.closed } }
	}

	@Test
	fun failedTrackIsSkippedAndAnotherTrackStarts() = runBlocking {
		val players = CopyOnWriteArrayList<FakePlayer>()
		val selected = CopyOnWriteArrayList<String>()
		val ambience = MenuAmbience(
			listOf("a", "b", "c"),
			openTrack = { name -> selected.add(name); Files.createTempFile("ambience-test-", ".mp3") },
			playerFactory = { FakePlayer().also { players.add(it) } },
			fadeStepMs = 1,
		)
		try {
			ambience.update(true, false, false)
			until { players.firstOrNull()?.volumes?.size == 10 }
			players.first().ended.completeExceptionally(IllegalStateException("Test decoding failure"))
			until { players.size >= 2 && players[1].started }
			assertNotEquals(selected[0], selected[1])
			assertTrue(players.first().closed)
		} finally {
			ambience.close()
		}
		until { players.all { it.closed } }
	}

	@Test
	fun bundledTracksLoadInMpvWhenAvailable() {
		val library = Mpv.defaultLibraryPath()
		if (library == null || !java.io.File(library).isFile) {
			println("libmpv not found; skipping ambience decoding test")
			return
		}
		val minimumSeconds = listOf(110.0, 160.0, 350.0)
		menuAmbienceTracks.zip(minimumSeconds).forEach { (track, minimum) ->
			val file = extractAmbienceTrack(track)
			val events = CopyOnWriteArrayList<Event>()
			val player = Mpv(libraryPath = library, initialOptions = listOf("vo" to "null", "video" to "no", "ao" to "null", "pause" to "yes"))
			try {
				player.startEvents { events.add(it) }
				player.loadfile(file.toString())
				val deadline = System.nanoTime() + 10_000_000_000L
				while (events.none { it is Event.FileLoaded || it is Event.EndFile } && System.nanoTime() < deadline) Thread.sleep(10)
				assertTrue(events.any { it is Event.FileLoaded }, "$track did not load: $events")
				val duration = player.getDoubleProperty("duration") ?: 0.0
				assertTrue(duration >= minimum, "$track duration was $duration seconds")
				player.play()
				val playDeadline = System.nanoTime() + 5_000_000_000L
				var position = player.getDoubleProperty("time-pos") ?: 0.0
				while (position <= 0.1 && System.nanoTime() < playDeadline) {
					Thread.sleep(10)
					position = player.getDoubleProperty("time-pos") ?: 0.0
				}
				assertTrue(position > 0.1, "$track did not decode audio: $events")
			} finally {
				player.shutdown()
				Files.deleteIfExists(file)
			}
		}
	}

	@Test
	fun disabledAndOtherAudioCancelPendingVideoResume() = runBlocking {
		val players = CopyOnWriteArrayList<FakePlayer>()
		val ambience = MenuAmbience(
			listOf("a", "b", "c"),
			openTrack = { Files.createTempFile("ambience-test-", ".mp3") },
			playerFactory = { FakePlayer().also { players.add(it) } },
			resumeDelayMs = 200,
			fadeStepMs = 1,
		)
		try {
			ambience.update(true, true, false)
			ambience.update(true, false, false)
			delay(30)
			ambience.update(false, false, false)
			delay(250)
			assertTrue(players.isEmpty())
			ambience.update(true, true, false)
			ambience.update(true, false, false)
			delay(30)
			ambience.update(true, false, true)
			delay(250)
			assertTrue(players.isEmpty())
		} finally {
			ambience.close()
		}
	}

	@Test
	fun immediateDispatcherStillTracksSessionJobAndStartsCleanly() = runBlocking {
		val players = CopyOnWriteArrayList<FakePlayer>()
		val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
		val ambience = MenuAmbience(
			listOf("a", "b"),
			openTrack = { Files.createTempFile("ambience-test-", ".mp3") },
			playerFactory = { FakePlayer().also { players.add(it) } },
			resumeDelayMs = 0,
			fadeStepMs = 1,
			scope = scope,
		)
		try {
			ambience.update(enabled = true, video = false, otherAudio = false)
			until { players.firstOrNull()?.started == true }
			assertEquals(1, players.size)
			ambience.update(enabled = false, video = false, otherAudio = false)
			assertTrue(players.first().paused)
			until { players.first().closed }
		} finally {
			ambience.close()
		}
	}
}
