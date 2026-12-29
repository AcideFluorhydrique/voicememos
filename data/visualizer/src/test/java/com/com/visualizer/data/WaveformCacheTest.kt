package com.com.visualizer.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WaveformCacheTest {

	@get:Rule
	val folder = TemporaryFolder()

	private val directory by lazy { File(folder.root, "waveforms") }

	@Test
	fun gives_back_what_was_written() {
		val cache = WaveformCache(directory)
		val points = floatArrayOf(0f, .25f, 1f)
		cache.write("a", points)
		assertTrue(cache.contains("a"))
		assertArrayEquals(points, cache.read("a"), 0f)
		assertEquals(listOf("a"), directory.list()?.toList())
	}

	@Test
	fun an_unknown_or_empty_one_is_missing() {
		val cache = WaveformCache(directory)
		cache.write("empty", floatArrayOf())
		assertFalse(cache.contains("empty"))
		assertNull(cache.read("empty"))
		assertNull(cache.read("other"))
	}

	@Test
	fun only_the_latest_are_kept() {
		val cache = WaveformCache(directory, maxFiles = 2)
		listOf("a", "b").forEachIndexed { index, key ->
			cache.write(key, floatArrayOf(1f))
			File(directory, key).setLastModified(1_000_000L * (index + 1))
		}
		cache.write("c", floatArrayOf(1f))
		assertEquals(setOf("b", "c"), directory.list()?.toSet())
	}
}
