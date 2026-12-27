package com.eva.recordings.data.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AdtsFramesTest {

	// AAC LC as android writes it, without a checksum
	private fun frame(size: Int, rateIndex: Int = 4, channels: Int = 1): ByteArray {
		val length = size + 7
		return byteArrayOf(
			0xFF.toByte(),
			0xF1.toByte(),
			(0x40 or (rateIndex shl 2) or (channels shr 2)).toByte(),
			((channels and 3 shl 6) or (length shr 11)).toByte(),
			(length shr 3).toByte(),
			((length and 7 shl 5) or 0x1F).toByte(),
			0xFC.toByte(),
		) + ByteArray(size) { it.toByte() }
	}

	private fun sizesIn(bytes: ByteArray): List<Int> = buildList {
		AdtsFrames(bytes.inputStream()).use { frames ->
			while (frames.next { data, offset, size ->
					// what is handed over is the audio alone
					assertEquals(0, data[offset].toInt())
					assertEquals((size - 1).toByte(), data[offset + size - 1])
					add(size)
				}) Unit
		}
	}

	@Test
	fun reads_every_frame() {
		assertEquals(listOf(200, 5, 3000), sizesIn(frame(200) + frame(5) + frame(3000)))
	}

	@Test
	fun a_frame_cut_off_anywhere_is_left_out() {
		val whole = frame(200) + frame(300)
		for (missing in 1..306) {
			assertEquals(listOf(200), sizesIn(whole.copyOf(whole.size - missing)))
		}
	}

	@Test
	fun stops_at_zeros_left_by_a_phone_that_went_off() {
		assertEquals(listOf(200, 300), sizesIn(frame(200) + frame(300) + ByteArray(4096)))
	}

	@Test
	fun tells_the_decoder_about_the_stream() {
		AdtsFrames(frame(10, rateIndex = 4, channels = 1).inputStream()).use { frames ->
			frames.next()
			assertEquals(44_100, frames.sampleRate)
			assertEquals(1, frames.channelCount)
			assertArrayEquals(byteArrayOf(0x12, 0x08), frames.decoderConfig)
		}
		AdtsFrames(frame(10, rateIndex = 3, channels = 2).inputStream()).use { frames ->
			frames.next()
			assertEquals(48_000, frames.sampleRate)
			assertEquals(2, frames.channelCount)
			assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), frames.decoderConfig)
		}
	}

	@Test
	fun nothing_is_read_from_an_empty_or_a_foreign_file() {
		assertEquals(emptyList<Int>(), sizesIn(ByteArray(0)))
		assertEquals(emptyList<Int>(), sizesIn("#!AMR\n<abcdefgh".toByteArray()))
	}
}
