package com.eva.recordings.data.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordingFileTypeTest {

	private fun typeOf(header: String) =
		RecordingFileType.mimeTypeOf(header.toByteArray(Charsets.ISO_8859_1))

	@Test
	fun every_recording_format_is_told_by_its_header() {
		assertEquals("audio/mp4", typeOf("\u0000\u0000\u0000\u0018ftypmp42"))
		assertEquals("audio/mp4", typeOf("\u00FF\u00F1\u0050\u0080"))
		assertEquals("audio/amr", typeOf("#!AMR\n<abcde"))
		assertEquals("audio/amr-wb", typeOf("#!AMR-WB\nabc"))
		assertEquals("audio/ogg", typeOf("OggS\u0000\u0002\u0000\u0000"))
	}

	@Test
	fun anything_else_is_no_recording() {
		assertNull(typeOf(""))
		assertNull(typeOf("ftyp"))
		assertNull(typeOf("\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000"))
	}
}
