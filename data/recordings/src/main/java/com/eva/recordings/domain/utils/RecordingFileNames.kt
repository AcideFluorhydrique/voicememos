package com.eva.recordings.domain.utils

import com.eva.datastore.domain.enums.AudioFileNamingFormat
import com.eva.utils.LocalTimeFormats
import kotlinx.datetime.format
import kotlinx.datetime.toKotlinLocalDateTime
import java.time.LocalDateTime

/**
 * Builds the names new recordings get, without their extension
 */
object RecordingFileNames {

	/**
	 * @param existingNames display names in the folder the recording goes to, only read by the
	 * formats with a number
	 */
	suspend fun next(
		name: String,
		format: AudioFileNamingFormat,
		stampFirst: Boolean,
		recordedAt: LocalDateTime,
		existingNames: suspend () -> List<String>,
	): String {
		val number = if (format == AudioFileNamingFormat.DATE_TIME) 1
		else nextNumber(existingNames(), name, numberPrefix(format, recordedAt))

		val stamp = stamp(format, recordedAt, number)
		return if (stampFirst) "$stamp-$name" else "$name-$stamp"
	}

	/**The part of the name that tells recordings apart*/
	fun stamp(format: AudioFileNamingFormat, recordedAt: LocalDateTime, number: Int = 1): String =
		when (format) {
			AudioFileNamingFormat.DATE_TIME -> recordedAt.toKotlinLocalDateTime()
				.format(LocalTimeFormats.RECORDING_RECORD_TIME_FORMAT)
				.trim()

			AudioFileNamingFormat.ISO_DATE, AudioFileNamingFormat.COMPACT_DATE ->
				numberPrefix(format, recordedAt) + number.toString().padStart(2, '0')

			AudioFileNamingFormat.COUNT -> number.toString().padStart(3, '0')
		}

	/**What comes before the number, a new day has a new one and so starts over*/
	private fun numberPrefix(format: AudioFileNamingFormat, recordedAt: LocalDateTime): String {
		val separator = when (format) {
			AudioFileNamingFormat.ISO_DATE -> "-"
			AudioFileNamingFormat.COMPACT_DATE -> ""
			AudioFileNamingFormat.DATE_TIME, AudioFileNamingFormat.COUNT -> return ""
		}
		// not a formatter, one could write the digits of the device's language
		val year = recordedAt.year.toString().padStart(4, '0')
		val month = recordedAt.monthValue.toString().padStart(2, '0')
		val day = recordedAt.dayOfMonth.toString().padStart(2, '0')
		return listOf(year, month, day).joinToString(separator) + "_"
	}

	/**
	 * The number after the highest one in [existingNames], 1 when there is none. A gap left by
	 * a deleted recording is not filled again. The name may be on either side, the numbers go
	 * on when that setting is changed.
	 */
	private fun nextNumber(existingNames: List<String>, name: String, prefix: String): Int {
		val stamp = Regex.escape(prefix) + "(\\d+)"
		val escapedName = Regex.escape(name)
		val pattern = Regex("^(?:$escapedName-$stamp|$stamp-$escapedName)\\.[^.]+$")
		val highest = existingNames
			.mapNotNull { existing -> pattern.matchEntire(existing) }
			.mapNotNull { match -> match.groupValues.drop(1).firstNotNullOfOrNull(String::toIntOrNull) }
			.maxOrNull() ?: 0
		return highest + 1
	}
}
