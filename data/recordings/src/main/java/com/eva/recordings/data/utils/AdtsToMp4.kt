package com.eva.recordings.data.utils

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import com.eva.location.domain.BaseLocationModel
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer

// the length android reads back is rounded, the edges of the audio may be trimmed as well
private const val DURATION_TOLERANCE_MILLIS = 1_000L

/**
 * Puts the frames of an ADTS recording into an MP4 file, the audio itself is not encoded again.
 */
internal object AdtsToMp4 {

	/**
	 * @param output a descriptor open for reading and writing
	 * @throws IOException if [source] holds no audio or [output] did not get all of it
	 */
	fun convert(source: File, output: FileDescriptor, location: BaseLocationModel? = null) {
		val durationMillis = AdtsFrames.of(source).use { frames -> write(frames, output, location) }
		// the muxer does not report every failed write, on a full disk for one, and the source
		// is deleted after this
		val written = durationOf(output)
		if (written < durationMillis - DURATION_TOLERANCE_MILLIS)
			throw IOException("Only $written of $durationMillis ms were written")
	}

	private fun write(
		frames: AdtsFrames,
		output: FileDescriptor,
		location: BaseLocationModel?,
	): Long {
		val buffer = ByteBuffer.allocateDirect(1 shl 13)
		val info = MediaCodec.BufferInfo()
		val fillBuffer = { bytes: ByteArray, offset: Int, size: Int ->
			buffer.clear()
			buffer.put(bytes, offset, size).flip()
			info.size = size
		}
		if (!frames.next(fillBuffer)) throw IOException("No audio in the recording")

		val muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
		var count = 0L
		try {
			val format = MediaFormat.createAudioFormat(
				MediaFormat.MIMETYPE_AUDIO_AAC, frames.sampleRate, frames.channelCount
			)
			format.setByteBuffer("csd-0", ByteBuffer.wrap(frames.decoderConfig))
			val track = muxer.addTrack(format)
			if (location != null)
				muxer.setLocation(location.latitude.toFloat(), location.longitude.toFloat())
			muxer.start()
			do {
				info.presentationTimeUs = timeOf(count++, frames.sampleRate)
				info.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
				muxer.writeSampleData(track, buffer, info)
			} while (frames.next(fillBuffer))
			muxer.stop()
		} finally {
			muxer.release()
		}
		return timeOf(count, frames.sampleRate) / 1_000
	}

	private fun timeOf(frame: Long, sampleRate: Int) =
		frame * AdtsFrames.SAMPLES_PER_FRAME * 1_000_000L / sampleRate

	private fun durationOf(output: FileDescriptor): Long = try {
		MediaMetadataRetriever().use { retriever ->
			retriever.setDataSource(output)
			retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
		} ?: 0L
	} catch (e: RuntimeException) {
		throw IOException("The converted recording cannot be read", e)
	}
}
