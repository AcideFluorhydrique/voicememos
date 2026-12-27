package com.com.visualizer.data

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class FloatArrayExtTest {

	private val points = floatArrayOf(.2f, .5f, 1f)

	@Test
	fun the_part_not_decoded_yet_is_empty() =
		assertArrayEquals(floatArrayOf(.2f, .5f, 1f, 0f, 0f), points.padEnd(5), 0f)

	@Test
	fun more_points_than_expected_are_all_kept() {
		assertArrayEquals(points, points.padEnd(2), 0f)
		assertArrayEquals(points, points.padEnd(0), 0f)
	}
}
