package com.eva.recordings.data.provider

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.os.bundleOf
import com.eva.database.dao.RecordingsMetadataDao
import com.eva.database.entity.RecordingsMetaDataEntity
import com.eva.datastore.domain.enums.AudioFileNamingFormat
import com.eva.datastore.domain.repository.RecorderFileSettingsRepo
import com.eva.recordings.data.utils.RecordingFileType
import com.eva.recordings.data.wrapper.RecordingsConstants
import com.eva.recordings.domain.exceptions.MediastoreOperationException
import com.eva.recordings.domain.provider.RecorderFileProvider
import com.eva.utils.LocalTimeFormats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.format
import kotlinx.datetime.toKotlinLocalDateTime
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

private const val LOGGER_TAG = "RECORDER_FILE_PROVIDE"

internal class RecorderFileProviderImpl(
	private val context: Context,
	private val recordingDao: RecordingsMetadataDao,
	private val settings: RecorderFileSettingsRepo,
) : RecorderFileProvider {

	// not the cache, android empties that when space runs low, and not the plain files folder,
	// it would go to the cloud backup
	private val _tempRecordingDir by lazy {
		File(context.noBackupFilesDir, "temp_recordings")
			.apply(File::mkdirs)
	}

	// where recordings were written up to 1.0.4, what was left there is still picked up
	private val _oldTempRecordingDir by lazy { File(context.cacheDir, "temp_recordings") }

	// the files being recorded or saved right now, any other temp file is a leftover
	private val _filesInUse = mutableSetOf<File>()
	private val _filesLock = Mutex()

	override suspend fun createFileForRecording(extension: String?): File {
		return withContext(Dispatchers.IO) {
			val ext = extension.takeIf { it?.startsWith(".") ?: false } ?: ".tmp"
			val file = _filesLock.withLock {
				File.createTempFile("some_recordings", ext, _tempRecordingDir)
					.also(_filesInUse::add)
			}
			Log.d(LOGGER_TAG, "FILE CREATED FOR RECORDING NAME: ${file.name}")
			file
		}
	}

	override suspend fun transferFileDataToStorage(file: File, mimeType: String): Result<Long> =
		transferFileDataToStorage(file, mimeType, LocalDateTime.now())

	private suspend fun transferFileDataToStorage(
		file: File,
		mimeType: String,
		recordedAt: LocalDateTime,
	): Result<Long> {
		return withContext(Dispatchers.IO) {
			try {
				// file don't exist
				if (!file.exists()) {
					Log.d(LOGGER_TAG, "FILE DON'T EXISTS")
					return@withContext Result.failure(Exception("File missing exception"))
				}
				// content uri cannot be created
				val contentUri = createContentUriAndCopy(file, mimeType, recordedAt)
					?: return@withContext Result.failure(MediastoreOperationException())

				val uriId = ContentUris.parseId(contentUri)
				// launching a supervisor scope to ensure one error doesn't effect the other
				supervisorScope {
					val delTempFile = async { deleteCreatedFile(file) }
					// save the secondary metadata
					val otherMetadataDataUpdate = async {
						val entity = RecordingsMetaDataEntity(recordingId = uriId)
						recordingDao.updateOrInsertRecordingMetadata(entity)
					}
					awaitAll(otherMetadataDataUpdate, delTempFile)
				}
				return@withContext Result.success(uriId)
			} catch (e: CancellationException) {
				throw e
			} catch (e: IOException) {
				e.printStackTrace()
				Result.failure(e)
			}
		}
	}

	override suspend fun deleteCreatedFile(file: File): Boolean {
		return withContext(Dispatchers.IO) {
			try {
				// ensure the file exits  and starts with the tempPrefix
				if (!file.exists()) return@withContext false
				if (file.parentFile != _tempRecordingDir && file.parentFile != _oldTempRecordingDir)
					return@withContext false
				val result = file.delete()
				Log.d(LOGGER_TAG, "TEMP FILE DELETED : $result")
				result
			} catch (_: SecurityException) {
				false
			}
		}
	}

	override suspend fun recoverInterruptedRecordings(): Int = withContext(Dispatchers.IO) {
		val leftovers = _filesLock.withLock {
			listOf(_tempRecordingDir, _oldTempRecordingDir)
				.flatMap { dir -> dir.listFiles()?.toList().orEmpty() }
				.filter { file -> file.isFile && file !in _filesInUse }
		}
		leftovers.sortedBy(File::lastModified).count { file ->
			val lastWritten = file.lastModified()
			val mimeType = RecordingFileType.mimeTypeOf(file)
			if (mimeType != null && isPlayable(file)) {
				val recordedAt = LocalDateTime
					.ofInstant(Instant.ofEpochMilli(lastWritten), ZoneId.systemDefault())
				val result = transferFileDataToStorage(file, mimeType, recordedAt)
				Log.i(LOGGER_TAG, "RECOVERED ${file.name} :${result.isSuccess}")
				return@count result.isSuccess
			}
			// kept for some days, what cannot be read now may be once the media server is
			// done with it, an empty one never will
			val isExpired = System.currentTimeMillis() - lastWritten > UNREADABLE_KEPT_FOR_MILLIS
			Log.w(LOGGER_TAG, "CANNOT READ ${file.name} SIZE:${file.length()} EXPIRED:$isExpired")
			if (file.length() == 0L || isExpired) file.delete()
			false
		}
	}

	private fun isPlayable(file: File): Boolean = try {
		MediaMetadataRetriever().use { retriever ->
			file.inputStream().use { stream -> retriever.setDataSource(stream.fd) }
			val duration = retriever
				.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
				?.toLongOrNull() ?: 0L
			duration > 0L
		}
	} catch (e: Exception) {
		Log.w(LOGGER_TAG, "NO READABLE AUDIO IN ${file.name}", e)
		false
	}

	private suspend fun createContentUriAndCopy(
		file: File,
		mimeType: String,
		recordedAt: LocalDateTime,
	): Uri? {
		return withContext(Dispatchers.IO) {
			val contentUri = createUriForRecording(mimeType, recordedAt) ?: return@withContext null
			Log.d(LOGGER_TAG, "CONTENT URI CREATED")
			try {
				// without a stream nothing is copied, the temp file must not be deleted then
				val stream = context.contentResolver.openOutputStream(contentUri, "w")
					?: throw IOException("Cannot write to $contentUri")
				stream.use { outStream ->
					file.inputStream().use { inStream -> inStream.copyTo(outStream) }
				}
				Log.d(LOGGER_TAG, "CONTENT COPIED")
				val newMetaData = ContentValues().apply {
					put(MediaStore.Audio.AudioColumns.IS_PENDING, 0)
				}
				val result = context.contentResolver.update(contentUri, newMetaData, null, null)
				Log.d(LOGGER_TAG, "UPDATED URI AFTER COPY :${result == 1}")
				contentUri
			} catch (_: Exception) {
				withContext(NonCancellable) {
					if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
						context.contentResolver.delete(contentUri, null)
					else context.contentResolver.delete(contentUri, null, null)
					Log.d(LOGGER_TAG, "CONTENT URI DELETED")
				}
				null
			}
		}
	}

	private suspend fun createUriForRecording(mimeType: String, recordedAt: LocalDateTime): Uri? {
		val fileSettings = settings.fileSettings()

		val namingStrategy = when (fileSettings.format) {
			AudioFileNamingFormat.DATE_TIME -> {
				recordedAt.toKotlinLocalDateTime()
					.format(LocalTimeFormats.RECORDING_RECORD_TIME_FORMAT)
					.trim()
			}

			AudioFileNamingFormat.COUNT -> {
				val relativePath = RecordingsConstants.recordingsPath(fileSettings.folder)
				val next = nextCounterValue(existingNames(relativePath), fileSettings.name)
				next.toString().padStart(3, '0')
			}
		}

		// file name
		val fileName = buildString {
			append(fileSettings.name)
			append("-")
			append(namingStrategy)
		}
		// metadata
		val metaData = ContentValues().apply {
			put(
				MediaStore.Audio.AudioColumns.RELATIVE_PATH,
				RecordingsConstants.recordingsPath(fileSettings.folder)
			)
			put(MediaStore.Audio.AudioColumns.DISPLAY_NAME, fileName)
			put(MediaStore.Audio.AudioColumns.MIME_TYPE, mimeType)
			put(MediaStore.Audio.AudioColumns.IS_PENDING, 1)
		}

		// insert the metadata on IO thread
		return withContext(Dispatchers.IO) {
			Log.d(LOGGER_TAG, "CREATING FILE WITH METADATA :$metaData")
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
				context.contentResolver.insert(RecordingsConstants.AUDIO_VOLUME_URI, metaData, null)
			} else {
				context.contentResolver.insert(RecordingsConstants.AUDIO_VOLUME_URI, metaData)
			}
		}
	}


	/**
	 * Display names of the recordings already saved in [relativePath], the folder
	 * the next one goes to.
	 */
	private suspend fun existingNames(relativePath: String): List<String> {
		val projection = arrayOf(MediaStore.Audio.AudioColumns.DISPLAY_NAME)
		// the media store keeps the path with a trailing slash. The owner is left out on
		// purpose, it is forgotten after a reinstall, the folder only holds this app's files
		val selection = "${MediaStore.Audio.AudioColumns.RELATIVE_PATH} LIKE ?"
		val selectionArgs = arrayOf("${relativePath.trimEnd('/')}/%")

		val bundle = bundleOf(
			ContentResolver.QUERY_ARG_SQL_SELECTION to selection,
			ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS to selectionArgs
		)

		return withContext(Dispatchers.IO) {
			context.contentResolver.query(
				RecordingsConstants.AUDIO_VOLUME_URI,
				projection,
				bundle,
				null
			)?.use { cursor ->
				val column = cursor.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.DISPLAY_NAME)
				buildList {
					while (cursor.moveToNext()) cursor.getString(column)?.let(::add)
				}
			} ?: emptyList()
		}
	}

	internal companion object {
		private const val UNREADABLE_KEPT_FOR_MILLIS = 7 * 24 * 60 * 60 * 1000L

		/**
		 * The number after the highest "name-NNN" in [existingNames], 1 when there is none.
		 * A gap left by a deleted recording is not filled again.
		 */
		fun nextCounterValue(existingNames: List<String>, name: String): Int {
			val pattern = Regex("^${Regex.escape(name)}-(\\d+)\\.[^.]+$")
			val highest = existingNames
				.mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
				.maxOrNull() ?: 0
			return highest + 1
		}
	}
}
