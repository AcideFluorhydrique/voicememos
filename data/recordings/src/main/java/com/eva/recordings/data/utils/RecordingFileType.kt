package com.eva.recordings.data.utils

import java.io.File

/**
 * Tells the format of a recording by its first bytes. The extension of a temp file comes from
 * the device's own mime type table, it is not the same on every android version.
 */
internal object RecordingFileType {

	private const val HEADER_SIZE = 12

	fun mimeTypeOf(file: File): String? {
		val header = ByteArray(HEADER_SIZE)
		val read = file.inputStream().use { stream -> stream.read(header) }
		return if (read <= 0) null else mimeTypeOf(header.copyOf(read))
	}

	fun isAdts(file: File): Boolean {
		val header = ByteArray(HEADER_SIZE)
		val read = file.inputStream().use { stream -> stream.read(header) }
		return read > 0 && AdtsFrames.isHeader(header.copyOf(read))
	}

	// the same types RecordFormats gives a recording that is saved normally
	fun mimeTypeOf(header: ByteArray): String? {
		val text = header.toString(Charsets.ISO_8859_1)
		return when {
			text.startsWith("ftyp", startIndex = 4) -> "audio/mp4"
			text.startsWith("#!AMR-WB\n") -> "audio/amr-wb"
			text.startsWith("#!AMR\n") -> "audio/amr"
			text.startsWith("OggS") -> "audio/ogg"
			// saved as an mp4, see AdtsToMp4
			AdtsFrames.isHeader(header) -> "audio/mp4"
			else -> null
		}
	}
}
