package com.com.visualizer.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PcmWindowAccumulatorTest {

	@Test
	fun `constant samples fill each window with their rms`() {
		val points = mutableListOf<Float>()
		val accumulator = PcmWindowAccumulator(timePerPointMs = 100) { points += it }

		// 100 Hz and a 100 ms window is 10 frames. Two windows of a 0.5 sample.
		val sample = (0.5 * 32_768).toInt().toShort()
		accumulator.append(
			buffer = mono16(List(20) { sample }),
			offset = 0,
			size = 40,
			presentationTimeUs = 0,
			sampleRate = 100,
			channelCount = 1,
			encoding = PcmSampleEncoding.SIGNED_16,
		)

		assertEquals(2, points.size)
		assertClose(0.5f, points[0])
		assertClose(0.5f, points[1])
	}

	@Test
	fun `a partial last window is emitted when the stream finishes`() {
		val points = mutableListOf<Float>()
		val accumulator = PcmWindowAccumulator(timePerPointMs = 100) { points += it }

		val sample = (0.5 * 32_768).toInt().toShort()
		accumulator.append(
			buffer = mono16(List(5) { sample }),
			offset = 0,
			size = 10,
			presentationTimeUs = 0,
			sampleRate = 100,
			channelCount = 1,
			encoding = PcmSampleEncoding.SIGNED_16,
		)
		assertTrue(points.isEmpty())

		accumulator.finish()

		assertEquals(1, points.size)
		assertClose(0.5f, points[0])
	}

	@Test
	fun `an incomplete trailing frame is dropped`() {
		val points = mutableListOf<Float>()
		val accumulator = PcmWindowAccumulator(timePerPointMs = 100) { points += it }

		val sample = (0.5 * 32_768).toInt().toShort()
		val buffer = mono16(List(11) { sample })
		accumulator.append(
			buffer = buffer,
			offset = 0,
			size = 21,
			presentationTimeUs = 0,
			sampleRate = 100,
			channelCount = 1,
			encoding = PcmSampleEncoding.SIGNED_16,
		)

		assertEquals(1, points.size)
		assertClose(0.5f, points[0])
	}

	@Test
	fun `stereo frames are mixed to mono before the rms`() {
		val points = mutableListOf<Float>()
		val accumulator = PcmWindowAccumulator(timePerPointMs = 100) { points += it }

		val left = (0.5 * 32_768).toInt().toShort()
		val right = 0.toShort()
		val interleaved = List(10) { listOf(left, right) }.flatten()
		accumulator.append(
			buffer = mono16(interleaved),
			offset = 0,
			size = interleaved.size * 2,
			presentationTimeUs = 0,
			sampleRate = 100,
			channelCount = 2,
			encoding = PcmSampleEncoding.SIGNED_16,
		)

		assertEquals(1, points.size)
		assertClose(0.25f, points[0])
	}

	private fun mono16(samples: List<Short>): ByteBuffer {
		val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
		samples.forEach { buffer.putShort(it) }
		buffer.flip()
		return buffer
	}

	private fun assertClose(expected: Float, actual: Float) {
		assertTrue(abs(expected - actual) < 0.001f, "expected $expected but was $actual")
	}
}
