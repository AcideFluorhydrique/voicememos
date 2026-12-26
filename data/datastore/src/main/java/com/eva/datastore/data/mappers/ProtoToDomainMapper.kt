package com.eva.datastore.data.mappers

import com.eva.datastore.domain.enums.AudioFileNamingFormat
import com.eva.datastore.domain.enums.MicrophoneInput
import com.eva.datastore.domain.enums.RecordQuality
import com.eva.datastore.domain.enums.RecordingEncoders
import com.eva.datastore.domain.enums.RecordingsFolder
import com.eva.datastore.domain.models.RecorderAudioSettings
import com.eva.datastore.domain.models.RecorderFileSettings
import com.eva.datastore.proto.FileSettingsProto
import com.eva.datastore.proto.MicrophoneInputProto
import com.eva.datastore.proto.NamingFormatProto
import com.eva.datastore.proto.RecorderEncodingFormatsProto
import com.eva.datastore.proto.RecorderQualityProto
import com.eva.datastore.proto.RecorderSettingsProto
import com.eva.datastore.proto.RecordingsFolderProto

internal fun RecorderSettingsProto.toDomain(): RecorderAudioSettings = RecorderAudioSettings(
	encoders = encoder.toDomain,
	quality = quality.toDomain,
	pauseRecordingOnCall = pauseDuringCalls,
	enableStereo = isStereoMode,
	skipSilences = skipSilences,
	microphone = microphoneInput,
	addLocationInfoInRecording = allowLocationInfoIfAvailable,
)

/**The microphone chosen, or what the bluetooth switch of older versions was left at*/
private val RecorderSettingsProto.microphoneInput: MicrophoneInput
	get() = when (microphone) {
		MicrophoneInputProto.MICROPHONE_AUTOMATIC -> MicrophoneInput.AUTOMATIC
		MicrophoneInputProto.MICROPHONE_PHONE -> MicrophoneInput.PHONE
		MicrophoneInputProto.MICROPHONE_HEADSET -> MicrophoneInput.HEADSET
		MicrophoneInputProto.MICROPHONE_BLUETOOTH -> MicrophoneInput.BLUETOOTH
		else -> if (useBluetoothMic) MicrophoneInput.BLUETOOTH else MicrophoneInput.AUTOMATIC
	}

internal fun FileSettingsProto.toDomain(): RecorderFileSettings = RecorderFileSettings(
	name = prefix,
	format = format.toDomain,
	allowExternalRead = allowExternalRead,
	exportItemPrefix = exportedItemPrefix,
	folder = folder.toDomain,
	stampFirst = stampFirst,
)

internal val RecordingsFolderProto.toDomain: RecordingsFolder
	get() = when (this) {
		RecordingsFolderProto.FOLDER_PODCASTS -> RecordingsFolder.PODCASTS
		RecordingsFolderProto.FOLDER_MUSIC, RecordingsFolderProto.UNRECOGNIZED -> RecordingsFolder.MUSIC
	}

internal val RecorderQualityProto.toDomain: RecordQuality
	get() = when (this) {
		RecorderQualityProto.QUALITY_NORMAL -> RecordQuality.NORMAL
		RecorderQualityProto.QUALITY_HIGH -> RecordQuality.HIGH
		RecorderQualityProto.QUALITY_LOW -> RecordQuality.LOW
		RecorderQualityProto.UNRECOGNIZED -> RecordQuality.NORMAL
	}

internal val NamingFormatProto.toDomain: AudioFileNamingFormat
	get() = when (this) {
		NamingFormatProto.FORMAT_VIA_DATE -> AudioFileNamingFormat.DATE_TIME
		NamingFormatProto.FORMAT_VIA_ISO_DATE -> AudioFileNamingFormat.ISO_DATE
		NamingFormatProto.FORMAT_VIA_COMPACT_DATE -> AudioFileNamingFormat.COMPACT_DATE
		NamingFormatProto.FORMAT_VIA_COUNT -> AudioFileNamingFormat.COUNT
		NamingFormatProto.UNRECOGNIZED -> AudioFileNamingFormat.DATE_TIME
	}

internal val RecorderEncodingFormatsProto.toDomain: RecordingEncoders
	get() = when (this) {
		RecorderEncodingFormatsProto.ENCODER_AMR_NB -> RecordingEncoders.AMR_NB
		RecorderEncodingFormatsProto.ENCODER_AMR_WB -> RecordingEncoders.AMR_WB
		RecorderEncodingFormatsProto.ENCODER_ACC -> RecordingEncoders.ACC
		RecorderEncodingFormatsProto.ENCODER_OPTUS -> RecordingEncoders.OPTUS
		RecorderEncodingFormatsProto.UNRECOGNIZED -> RecordingEncoders.ACC
	}