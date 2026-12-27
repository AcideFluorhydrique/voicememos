package com.eva.recordings.domain.provider

import com.eva.location.domain.BaseLocationModel
import java.io.File

interface RecorderFileProvider {

	/**
	 * Creates a temp file for recording
	 * @param extension The file extension for the temp file to be created
	 * @return [java.io.File] the newly created file for recording.
	 */
	suspend fun createFileForRecording(extension: String? = null): File

	/**
	 * Reads the file data and transfer the metadata to the database and returns file id from the
	 * database if entry successfully entered. AAC recorded as ADTS is saved as an MP4
	 * @param file The File whose data to be copied or metadata need to be evaluated
	 * @param mimeType MimeType of the file to be submitted
	 * @param location Where it was recorded, only an ADTS file still needs it here
	 * @return The result with recording id if it's a success
	 */
	suspend fun transferFileDataToStorage(
		file: File,
		mimeType: String,
		location: BaseLocationModel? = null,
	): Result<Long>


	/**
	 * Deletes the temporary recording file in-case the recording is cancelled
	 */
	suspend fun deleteCreatedFile(file: File): Boolean

	/**
	 * Saves the recordings an earlier run of the app left behind, killed while recording or
	 * unable to save. Files this run of the app created are never touched, one of them may
	 * be recording right now.
	 * @return how many recordings were saved
	 */
	suspend fun recoverInterruptedRecordings(): Int

}