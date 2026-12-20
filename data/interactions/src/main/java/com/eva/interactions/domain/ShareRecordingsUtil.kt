package com.eva.interactions.domain

import com.eva.bookmarks.domain.AudioBookmarkModel
import com.eva.recordings.domain.models.AudioFileModel
import com.eva.recordings.domain.models.RecordedVoiceModel
import com.eva.utils.Resource

interface ShareRecordingsUtil {

	fun shareAudioFiles(collection: List<RecordedVoiceModel>): Resource<Unit, Exception>

	fun shareAudioFile(audioFileModel: AudioFileModel): Resource<Unit, Exception>

	/**
	 * Copies a recording into a document the user picked through the system file picker,
	 * a folder of their own, a file manager or a cloud drive.
	 *
	 * @param sourceUri the recording's content uri
	 * @param destinationUri the document uri the picker returned
	 */
	suspend fun exportAudioFile(sourceUri: String, destinationUri: String): Resource<Unit, Exception>

	suspend fun shareBookmarksCsv(bookmarks: Collection<AudioBookmarkModel>): Resource<Unit, Exception>
}