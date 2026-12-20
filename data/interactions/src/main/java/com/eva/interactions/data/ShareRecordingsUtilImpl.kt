package com.eva.interactions.data

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import com.eva.bookmarks.domain.AudioBookmarkModel
import com.eva.bookmarks.domain.exceptions.ExportBookMarksFailedException
import com.eva.bookmarks.domain.provider.BookMarksExportRepository
import com.eva.interactions.R
import com.eva.interactions.domain.ShareRecordingsUtil
import com.eva.recordings.domain.models.AudioFileModel
import com.eva.recordings.domain.models.RecordedVoiceModel
import com.eva.utils.Resource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

internal class ShareRecordingsUtilImpl(
	private val context: Context,
	private val bookMarksExportRepository: BookMarksExportRepository,
) : ShareRecordingsUtil {

	override fun shareAudioFiles(collection: List<RecordedVoiceModel>): Resource<Unit, Exception> {
		if (collection.isEmpty()) return Resource.Success(Unit)

		val uris = collection.map { item -> item.fileUri.toUri() }

		// one recording goes out as a single file. Several share targets, the save as of
		// file managers among them, only take ACTION_SEND and were left out of the chooser
		// when even one recording was sent as a list
		val intent = if (uris.size == 1) {
			Intent(Intent.ACTION_SEND).apply {
				type = collection.first().mimeType.ifBlank { "audio/*" }
				putExtra(Intent.EXTRA_STREAM, uris.first())
			}
		} else {
			Intent(Intent.ACTION_SEND_MULTIPLE).apply {
				type = collection.map { it.mimeType }.distinct().singleOrNull()
					?.ifBlank { null } ?: "audio/*"
				putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
			}
		}.apply {
			putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.share_audio_extra_subject))
			grantReadAccess(uris)
		}

		val intentChooser = Intent
			.createChooser(intent, context.getString(R.string.share_intent_choose_title))
			// added, not assigned, so the read grant copied over from the shared intent stays
			.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

		return try {
			context.startActivity(intentChooser)
			Resource.Success(Unit)
		} catch (e: ActivityNotFoundException) {
			Resource.Error(e, "No Activity found to share content to")
		} catch (e: Exception) {
			e.printStackTrace()
			Resource.Error(e)
		}
	}

	override fun shareAudioFile(audioFileModel: AudioFileModel): Resource<Unit, Exception> {
		val uri = audioFileModel.fileUri.toUri()

		val intent = Intent(Intent.ACTION_SEND).apply {
			type = audioFileModel.mimeType.ifBlank { "audio/*" }
			putExtra(Intent.EXTRA_STREAM, uri)
			putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.share_audio_extra_subject))
			grantReadAccess(listOf(uri))
		}

		val intentChooser = Intent
			.createChooser(intent, context.getString(R.string.share_intent_choose_title))
			// added, not assigned, so the read grant copied over from the shared intent stays
			.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

		return try {
			context.startActivity(intentChooser)
			Resource.Success(Unit)
		} catch (e: ActivityNotFoundException) {
			Resource.Error(e, "No Activity found to share content to")
		} catch (e: Exception) {
			e.printStackTrace()
			Resource.Error(e)
		}
	}

	override suspend fun shareBookmarksCsv(bookmarks: Collection<AudioBookmarkModel>): Resource<Unit, Exception> {

		val uri = bookMarksExportRepository.invoke(bookmarks.toList())?.toUri()
			?: return Resource.Error(ExportBookMarksFailedException())

		val intent = Intent(Intent.ACTION_SEND).apply {
			setDataAndType(uri, "text/csv")
			putExtra(Intent.EXTRA_STREAM, uri)
			addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		}

		val picker = Intent.createChooser(intent, context.getString(R.string.sharing_bookmarks))
			.apply {
				addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
			}

		return try {
			context.startActivity(picker)
			Resource.Success(Unit)
		} catch (e: ActivityNotFoundException) {
			Resource.Error(e, "No Activity found to share content to")
		} catch (e: Exception) {
			e.printStackTrace()
			Resource.Error(e)
		}
	}

	override suspend fun exportAudioFile(sourceUri: String, destinationUri: String)
			: Resource<Unit, Exception> = withContext(Dispatchers.IO) {
		val resolver = context.contentResolver
		try {
			val input = resolver.openInputStream(sourceUri.toUri())
				?: throw IOException("Cannot read the recording")
			input.use { source ->
				val output = resolver.openOutputStream(destinationUri.toUri(), "w")
					?: throw IOException("Cannot write the chosen file")
				output.use { target -> source.copyTo(target) }
			}
			Resource.Success(Unit, context.getString(R.string.export_recording_success))
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			e.printStackTrace()
			Resource.Error(e, context.getString(R.string.export_recording_failed))
		}
	}

	/**
	 * Hands the uris to the receiving app through clip data with a read grant, the receiver
	 * cannot open a media store uri of another app on its own
	 */
	private fun Intent.grantReadAccess(uris: List<Uri>) {
		val clip = ClipData.newRawUri(null, uris.first())
		uris.drop(1).forEach { uri -> clip.addItem(ClipData.Item(uri)) }
		clipData = clip
		addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
	}
}
