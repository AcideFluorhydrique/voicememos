package com.eva.datastore.domain.enums

/**
 * What a recording is called besides the name chosen in the settings
 */
enum class AudioFileNamingFormat {
	/**26 Dec 14:30*/
	DATE_TIME,

	/**2026-12-26_01, the number starts over every day*/
	ISO_DATE,

	/**20261226_01, the number starts over every day*/
	COMPACT_DATE,

	/**001*/
	COUNT,
}
