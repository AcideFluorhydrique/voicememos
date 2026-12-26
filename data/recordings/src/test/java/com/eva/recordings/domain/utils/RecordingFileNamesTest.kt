package com.eva.recordings.domain.utils

import com.eva.datastore.domain.enums.AudioFileNamingFormat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class RecordingFileNamesTest {

	private val recordedAt = LocalDateTime.of(2026, 1, 5, 9, 7)

	private fun next(
		format: AudioFileNamingFormat,
		vararg existing: String,
		name: String = "Voice",
		stampFirst: Boolean = false,
	) = runBlocking {
		RecordingFileNames.next(name, format, stampFirst, recordedAt) { existing.toList() }
	}

	@Test
	fun the_default_name_is_the_one_it_always_was() {
		assertEquals("Voice-05 Jan 9:07", next(AudioFileNamingFormat.DATE_TIME))
	}

	@Test
	fun dates_are_padded_and_numbered() {
		assertEquals("Voice-2026-01-05_01", next(AudioFileNamingFormat.ISO_DATE))
		assertEquals("Voice-20260105_01", next(AudioFileNamingFormat.COMPACT_DATE))
	}

	@Test
	fun the_number_goes_on_within_a_day_and_starts_over_the_next() {
		assertEquals(
			"Voice-2026-01-05_04",
			next(
				AudioFileNamingFormat.ISO_DATE,
				"Voice-2026-01-05_01.m4a", "Voice-2026-01-05_03.ogg", "Voice-2026-01-04_09.m4a",
			)
		)
		assertEquals(
			"Voice-20260105_100",
			next(AudioFileNamingFormat.COMPACT_DATE, "Voice-20260105_99.m4a")
		)
	}

	@Test
	fun the_stamp_can_go_first_and_the_number_goes_on() {
		assertEquals(
			"2026-01-05_03-Voice",
			next(
				AudioFileNamingFormat.ISO_DATE,
				"Voice-2026-01-05_01.m4a", "2026-01-05_02-Voice.m4a",
				stampFirst = true,
			)
		)
		assertEquals("05 Jan 9:07-Voice", next(AudioFileNamingFormat.DATE_TIME, stampFirst = true))
	}

	@Test
	fun count_only_follows_its_own_names() {
		assertEquals("Voice-001", next(AudioFileNamingFormat.COUNT))
		assertEquals(
			"Voice-004",
			next(
				AudioFileNamingFormat.COUNT,
				"Voice-001.m4a", "Voice-003.m4a", "Other-009.m4a",
				"Voice-20260105_07.m4a", "Voice-2026-01-05_08.m4a", "Voice-05 Jan 9_07.m4a",
			)
		)
	}

	@Test
	fun a_name_is_no_pattern() {
		assertEquals("a.b (1)-001", next(AudioFileNamingFormat.COUNT, "aXb (1)-005.m4a", name = "a.b (1)"))
	}
}
