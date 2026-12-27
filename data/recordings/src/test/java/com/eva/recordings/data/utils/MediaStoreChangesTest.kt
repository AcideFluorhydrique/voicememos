package com.eva.recordings.data.utils

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaStoreChangesTest {

	@Test
	fun the_last_result_is_the_newest_when_the_first_read_is_slow() = runBlocking {
		var stored = 0
		var reads = 0
		val changes = flow {
			repeat(5) {
				stored++
				emit(Unit)
				delay(20)
			}
		}

		val results = changes.readLatest {
			val seen = stored
			delay(if (reads++ == 0) 300 else 1)
			seen
		}.toList()

		assertEquals(listOf(1, 5), results)
	}
}
