package com.eva.recordings.data.wrapper

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.eva.datastore.domain.enums.RecordingsFolder
import java.io.File

internal object RecordingsConstants {

	// same value as Environment.DIRECTORY_RECORDINGS, which is API 31 only
	private const val DIRECTORY_RECORDINGS = "Recordings"

	private const val APP_FOLDER = "RecorderApp"

	val AUDIO_VOLUME_URI: Uri
		get() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)

	/**
	 * Every folder this app has ever recorded into, as LIKE patterns over the relative path.
	 * Media store forgets who made a file once that install is removed, the folder is the
	 * only thing left that says a recording is ours.
	 *
	 * The recordings folder is spelled out, [Environment.DIRECTORY_RECORDINGS] only exists from
	 * android 12 and is not a compile time constant, reading it on android 10 or 11 throws
	 * NoSuchFieldError.
	 */
	val RECORDINGS_FOLDER_PATTERNS: List<String>
		get() = listOf(DIRECTORY_RECORDINGS, Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_PODCASTS)
			.map { directory -> directory + File.separator + APP_FOLDER + File.separator + "%" }

	// DON'T CHANGE
	val RECORDINGS_MUSIC_PATH: String
		get() {
			// keep the recordings in recordings directory on API 31
			// otherwise music directory
			val directory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
				Environment.DIRECTORY_RECORDINGS
			else Environment.DIRECTORY_MUSIC

			return directory + File.separator + APP_FOLDER
		}

	/**
	 * Where a new recording goes. From android 12 that is always the recordings folder, before
	 * it the folder chosen in the settings, music unless podcasts was picked.
	 */
	fun recordingsPath(folder: RecordingsFolder): String {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return RECORDINGS_MUSIC_PATH
		val directory = when (folder) {
			RecordingsFolder.MUSIC -> Environment.DIRECTORY_MUSIC
			RecordingsFolder.PODCASTS -> Environment.DIRECTORY_PODCASTS
		}
		return directory + File.separator + APP_FOLDER
	}
}