package com.eva.recorder.data

import android.media.MediaRecorder
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.media3.common.MimeTypes
import com.eva.datastore.domain.enums.RecordingEncoders

private val mimeTypesMap = MimeTypeMap.getSingleton()

enum class RecordFormats(val encoder: Int, val outputFormat: Int, val mimeType: String) {

	THREE_GPP(
		encoder = MediaRecorder.AudioEncoder.AMR_NB,
		outputFormat = MediaRecorder.OutputFormat.AMR_NB,
		mimeType = MimeTypes.AUDIO_AMR,
	),

	AMR_WB(
		encoder = MediaRecorder.AudioEncoder.AMR_WB,
		outputFormat = MediaRecorder.OutputFormat.AMR_WB,
		mimeType = MimeTypes.AUDIO_AMR_WB,
	),

	// an MP4 gets the index it is read by only when the recorder stops, with the phone going off
	// before that all of it was lost (issue #30). ADTS can be read however it ends, the file
	// provider turns it into the MP4 once the recording is over
	M4A(
		encoder = MediaRecorder.AudioEncoder.AAC,
		outputFormat = MediaRecorder.OutputFormat.AAC_ADTS,
		mimeType = MimeTypes.AUDIO_MP4,
	),

	OGG(
		encoder = MediaRecorder.AudioEncoder.OPUS,
		outputFormat = MediaRecorder.OutputFormat.OGG,
		mimeType = MimeTypes.AUDIO_OGG,
	);

	internal val fileExtension: String?
		get() = mimeTypesMap.getExtensionFromMimeType(mimeType)
			?.let { ext -> ".$ext" }

	companion object {
		fun fromEncoder(encoder: RecordingEncoders): RecordFormats {
			return when (encoder) {
				RecordingEncoders.AMR_NB -> THREE_GPP
				RecordingEncoders.AMR_WB -> AMR_WB
				RecordingEncoders.ACC -> M4A
				// android 10 lists no media recorder encoder for Opus, the recording would
				// never start, a setting carried over from a newer device records AAC there
				RecordingEncoders.OPTUS ->
					if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) OGG else M4A
			}
		}
	}
}


