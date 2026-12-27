package com.eva.recordings.data.utils

import java.io.Closeable
import java.io.File
import java.io.InputStream

private const val HEADER_SIZE = 7

// the size field of a frame has 13 bits
private const val MAX_FRAME_SIZE = 8191

private val SAMPLE_RATES = intArrayOf(
	96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350
)

/**
 * Reads the AAC frames of an ADTS stream one after the other. Every frame carries its own
 * header, so a file whose recording was cut off anywhere is good up to its last whole frame.
 */
internal class AdtsFrames(private val input: InputStream) : Closeable by input {

	private val _bytes = ByteArray(MAX_FRAME_SIZE)

	private var _offset = 0

	/** The number of samples a second, known once a frame was read */
	var sampleRate = 0
		private set

	var channelCount = 0
		private set

	/** The two bytes that describe the stream to a decoder, the AudioSpecificConfig */
	var decoderConfig = ByteArray(0)
		private set

	/**
	 * Reads the next frame, [onFrame] gets the array it is in, where it starts and its size
	 * @return false at the end of the stream, or where it goes on with something else. A phone
	 * that went off can leave zeros at the end of a file
	 */
	fun next(onFrame: (bytes: ByteArray, offset: Int, size: Int) -> Unit = { _, _, _ -> }): Boolean {
		if (!readFully(0, HEADER_SIZE) || !isHeader(_bytes)) return false
		val frameSize = (at(3) and 0x03 shl 11) or (at(4) shl 3) or (at(5) shr 5)
		// the checksum follows the header, when there is one
		_offset = if (at(1) and 0x01 == 1) HEADER_SIZE else HEADER_SIZE + 2
		if (frameSize <= _offset || !readFully(HEADER_SIZE, frameSize - HEADER_SIZE)) return false

		if (sampleRate == 0) {
			val objectType = (at(2) shr 6) + 1
			val rateIndex = at(2) shr 2 and 0x0F
			val channels = (at(2) and 0x01 shl 2) or (at(3) shr 6)
			sampleRate = SAMPLE_RATES[rateIndex]
			channelCount = channels
			decoderConfig = byteArrayOf(
				(objectType shl 3 or (rateIndex shr 1)).toByte(),
				(rateIndex and 0x01 shl 7 or (channels shl 3)).toByte(),
			)
		}
		onFrame(_bytes, _offset, frameSize - _offset)
		return true
	}

	private fun at(index: Int) = _bytes[index].toInt() and 0xFF

	private fun readFully(offset: Int, size: Int): Boolean {
		var done = 0
		while (done < size) {
			val read = input.read(_bytes, offset + done, size - done)
			if (read < 0) return false
			done += read
		}
		return true
	}

	companion object {

		/** The samples of one channel in a frame */
		const val SAMPLES_PER_FRAME = 1024

		fun of(file: File) = AdtsFrames(file.inputStream().buffered(1 shl 16))

		fun isHeader(bytes: ByteArray): Boolean {
			if (bytes.size < 4) return false
			val isSync = bytes[0].toInt() and 0xFF == 0xFF && bytes[1].toInt() and 0xF6 == 0xF0
			val rateIndex = bytes[2].toInt() shr 2 and 0x0F
			val channels = (bytes[2].toInt() and 0x01 shl 2) or (bytes[3].toInt() and 0xFF shr 6)
			return isSync && rateIndex < SAMPLE_RATES.size && channels in 1..2
		}
	}
}
