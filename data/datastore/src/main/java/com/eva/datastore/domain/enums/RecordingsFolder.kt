package com.eva.datastore.domain.enums

/**
 * Where new recordings go on android 10 and 11. Media store only takes audio in a few top
 * folders there, the recordings folder comes with android 12, and of the others only these
 * two are not sounds for the system. A recording in podcasts is no music to media store,
 * so music players leave it out. From android 12 every recording goes to recordings.
 */
enum class RecordingsFolder {
	MUSIC,
	PODCASTS,
}
