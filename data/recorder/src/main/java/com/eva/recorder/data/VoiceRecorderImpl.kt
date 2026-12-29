package com.eva.recorder.data

import android.Manifest
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.PermissionChecker
import androidx.core.content.getSystemService
import com.eva.datastore.domain.enums.MicrophoneInput
import com.eva.datastore.domain.repository.RecorderAudioSettingsRepo
import com.eva.location.domain.BaseLocationModel
import com.eva.location.domain.repository.LocationProvider
import com.eva.recorder.data.reader.MediaRecorderAmplitudeReader
import com.eva.recorder.domain.VoiceRecorder
import com.eva.recorder.domain.exceptions.RecorderNotConfiguredException
import com.eva.recorder.domain.models.RecordedPoint
import com.eva.recorder.domain.models.RecorderState
import com.eva.recorder.domain.stopwatch.RecorderStopWatch
import com.eva.recordings.domain.provider.RecorderFileProvider
import com.eva.utils.RecorderConstants
import com.eva.utils.tryWithLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalTime
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

private const val TAG = "VOICE_RECORDER"

// the rate opus encodes at internally, the one every android version accepts
private const val OPUS_SAMPLE_RATE = 48_000

private const val LOCATION_GRACE_MILLIS = 2_000L

@OptIn(ExperimentalCoroutinesApi::class)
internal class VoiceRecorderImpl(
	private val context: Context,
	private val fileProvider: RecorderFileProvider,
	private val settings: RecorderAudioSettingsRepo,
	private val locationProvider: LocationProvider,
) : VoiceRecorder {

	private val sampleTime = RecorderConstants.AMPS_READ_DELAY_RATE

	private val _stopWatch = RecorderStopWatch(delayTime = sampleTime)

	@Volatile
	private var _recorder: MediaRecorder? = null

	// the waveform comes from the recorder itself, a second microphone stream lost the
	// recording on phones that cannot capture twice (issue #21)
	private val _amplitudeReader by lazy {
		MediaRecorderAmplitudeReader(
			stopWatch = _stopWatch,
			delayRate = sampleTime,
			recorder = { _recorder },
		)
	}

	@Volatile
	private var _recordingFile: File? = null

	// goes into the file when it is saved, an ADTS file has no place for it
	@Volatile
	private var _recordingLocation: BaseLocationModel? = null

	private val _locationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
	private var _locationJob: Job? = null

	// locks ensures an operation complete before another operation can start
	private val _lock = Mutex(false)

	private val _hasRecordPermission: Boolean
		get() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
				PermissionChecker.PERMISSION_GRANTED

	override val recorderState: StateFlow<RecorderState>
		get() = _stopWatch.recorderState

	override val recorderTimer: StateFlow<LocalTime>
		get() = _stopWatch.elapsedTime

	override val dataPoints: Flow<List<RecordedPoint>>
		get() = _stopWatch.recorderState
			.flatMapLatest(_amplitudeReader::readAmplitudeBuffered)

	private val _recorderErrors = MutableSharedFlow<Int>(extraBufferCapacity = 1)
	override val recorderErrors: Flow<Int>
		get() = _recorderErrors.asSharedFlow()

	private val errorListener = MediaRecorder.OnErrorListener { _, what, extra ->
		if (what == MediaRecorder.MEDIA_ERROR_SERVER_DIED) releaseResources()
		Log.w(TAG, "SOME ERROR OCCURRED :$what CODE: $extra")
		// the encoder gave up, android 10 does it at times right after a resume, the
		// timer used to run on over nothing until stop found no audio
		_recorderErrors.tryEmit(what)
	}

	@Suppress("DEPRECATION")
	private fun createRecorder(): Boolean {
		// no perms granted
		if (!_hasRecordPermission) {
			Log.i(TAG, "NO RECORD PERMISSION FOUND")
			return false
		}
		// recorder already set
		if (_recorder != null) {
			Log.i(TAG, "RECORDER ALREADY INITIATED")
			return false
		}
		// set recorder
		_recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
			MediaRecorder(context)
		else MediaRecorder()

		_recorder?.setOnErrorListener(errorListener)
		Log.d(TAG, "CREATED RECORDER AND AMPLITUDE SUCCESSFULLY")
		return true
	}

	/**
	 * Creates the file uri in which the audio to be recorded and initiate
	 * the recorder parameters
	 */
	private suspend fun initiateRecorderParams() {

		if (_recorder == null) {
			val isSuccess = createRecorder()
			if (!isSuccess) return
		}

		val audioSettings = settings.audioSettings()
		val format = RecordFormats.fromEncoder(audioSettings.encoders)
		val quality = audioSettings.quality
		val channelCount = if (audioSettings.enableStereo) 2 else 1

		// recorder should be ready by now
		val recorder = _recorder ?: return
		_recordingFile = fileProvider.createFileForRecording(format.fileExtension)

		// recording does not wait for the location, it only goes into the saved file. The other
		// formats have no place for it
		if (audioSettings.addLocationInfoInRecording && format == RecordFormats.M4A) findLocation()

		recorder.apply {
			setOutputFile(_recordingFile)
			setAudioSource(MediaRecorder.AudioSource.MIC)
			selectMicrophone(audioSettings.microphone)
			// recorder format
			setOutputFormat(format.outputFormat)
			// formater channel and sampling
			setAudioEncoder(format.encoder)
			setAudioChannels(channelCount)
			// recording quality
			// opus takes 8, 12, 16, 24 or 48 kHz only, android 10 fails to create the encoder at
			// the 44.1 kHz of the normal and low qualities, later versions resample on their own
			setAudioSamplingRate(
				if (format == RecordFormats.OGG) OPUS_SAMPLE_RATE else quality.sampleRate
			)
			setAudioEncodingBitRate(quality.bitRate)
		}
		recorder.logMetrics()
	}

	private fun findLocation() {
		_locationJob?.cancel()
		_recordingLocation = null
		_locationJob = _locationScope.launch {
			locationProvider.invoke()
				.onSuccess { location ->
					_recordingLocation = location
					Log.d(TAG, "LOCATION FOUND")
				}
				.onFailure { error -> Log.w(TAG, "LOCATION CANNOT BE FETCHED", error) }
		}
	}

	private fun forgetLocation() {
		_locationJob?.cancel()
		_locationJob = null
		_recordingLocation = null
	}

	/**
	 * Only a preference, android falls back to its own choice when the device is unplugged.
	 * Bluetooth is not chosen here, its microphone comes with the SCO connection the service
	 * opens.
	 */
	private fun MediaRecorder.selectMicrophone(microphone: MicrophoneInput) {
		val types = when (microphone) {
			MicrophoneInput.AUTOMATIC, MicrophoneInput.BLUETOOTH -> return
			MicrophoneInput.PHONE -> listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC)
			MicrophoneInput.HEADSET -> listOf(
				AudioDeviceInfo.TYPE_USB_HEADSET,
				AudioDeviceInfo.TYPE_USB_DEVICE,
				AudioDeviceInfo.TYPE_WIRED_HEADSET,
			)
		}
		val inputs = context.getSystemService<AudioManager>()
			?.getDevices(AudioManager.GET_DEVICES_INPUTS)
			.orEmpty()
		val device = types.firstNotNullOfOrNull { type -> inputs.find { it.type == type } }
		if (device == null) {
			Log.w(TAG, "NO $microphone MICROPHONE CONNECTED, ANDROID PICKS ONE")
			return
		}
		val isSet = setPreferredDevice(device)
		Log.i(TAG, "MICROPHONE $microphone PREFERRED, TYPE:${device.type} ACCEPTED:$isSet")
	}

	/**
	 * Method to be called when recording has been finished, and you update the file
	 * metadata
	 */
	private suspend fun updateRecordingToExternalStorage(recordingFile: File): Result<Long> {
		// update the file
		try {
			val audioSettings = settings.audioSettings()
			val format = RecordFormats.fromEncoder(audioSettings.encoders)

			// a recording of a few seconds can be over before the location is there
			withTimeoutOrNull(LOCATION_GRACE_MILLIS) { _locationJob?.join() }

			Log.d(TAG, "RECORDER FILE UPDATED")
			return fileProvider.transferFileDataToStorage(
				file = recordingFile,
				mimeType = format.mimeType,
				location = _recordingLocation,
			)
		} finally {
			// set recording uri to null and close the socket
			_recordingFile = null
			forgetLocation()
			// resets the recorder for  next recording
			Log.d(TAG, "RESTING THE RECORDER")
			_recorder?.reset()
			_amplitudeReader.clear()
		}
	}

	private suspend fun stopAndDeleteFileMetaData() {
		// update the file
		try {
			val file = _recordingFile ?: return
			// non-cancellable as file should be deleted
			withContext(NonCancellable) {
				fileProvider.deleteCreatedFile(file)
				Log.d(TAG, "RECORDER FILE DELETED")
			}
		} finally {
			// set recording uri to null and close the socket
			_recordingFile = null
			forgetLocation()
			// resets the recorder for  next recording
			Log.d(TAG, "RESTING THE RECORDER")
			_recorder?.reset()
			_amplitudeReader.clear()
		}
	}

	// opening the microphone blocks for a good part of a second on some phones, on the main
	// thread the recorder froze while it opened
	override suspend fun startRecording(): Result<Unit> = withContext(Dispatchers.IO) {
		_lock.tryWithLock(this@VoiceRecorderImpl) {
			// current uri is already set cannot set it again
			if (_recordingFile != null) {
				Log.d(TAG, "CURRENT URI IS ALREADY SET")
				return@tryWithLock
			}
			_stopWatch.prepare()
			Log.i(TAG, "PREPARING FILE FOR RECORDING")
			initiateRecorderParams()
			try {
				// prepare the recorder
				_recorder?.prepare()
				Log.d(TAG, "RECORDER PREPARED")
				//start the recorder
				_recorder?.start()
				_stopWatch.startOrResume()
				Log.d(TAG, "RECORDER STARTED")
			} catch (e: Exception) {
				// a format without an encoder on this device, opus on android 10, fails here,
				// the timer ran on and stopping later found no audio, everything is undone now
				Log.e(TAG, "RECORDER FAILED TO START", e)
				_stopWatch.cancel()
				stopAndDeleteFileMetaData()
				throw e
			}
		}
	}

	override suspend fun stopRecording(): Result<Long> {
		// staring an operation lock it
		return _lock.withLock(this) {
			val file = _recordingFile ?: return Result.failure(RecorderNotConfiguredException())
			// reset the timer
			Log.d(TAG, "STOPWATCH STOPPED")
			_stopWatch.stop()
			//stop the ongoing recording
			try {
				_recorder?.stop()
			} catch (e: RuntimeException) {
				// media recorder throws on purpose when not a single frame reached it, a codec
				// that never produced anything or a stop right after the start, there is no file
				// worth keeping and the recorder has to be reset before the next recording
				Log.e(TAG, "RECORDER STOPPED WITHOUT ANY AUDIO", e)
				stopAndDeleteFileMetaData()
				return Result.failure(e)
			}
			Log.d(TAG, "RECORDER STOPPED")
			// update the file
			updateRecordingToExternalStorage(file)
		}
	}

	override suspend fun pauseRecording() {
		_lock.tryWithLock(this) {
			try {
				//pause recorder
				Log.d(TAG, "STOPWATCH PAUSED")
				_stopWatch.pause()
				//pause recorder
				_recorder?.pause()
				Log.d(TAG, "RECORDER PAUSED")
			} catch (e: IOException) {
				e.printStackTrace()
			}
		}
	}

	override suspend fun resumeRecording() {
		_lock.tryWithLock(this) {
			try {
				//resume stopwatch
				Log.d(TAG, "STOPWATCH RESUMED")
				_stopWatch.startOrResume()
				//resume recorder
				_recorder?.resume()
				Log.d(TAG, "RECORDER RESUMED")
			} catch (e: IOException) {
				e.printStackTrace()
			}
		}
	}

	override suspend fun cancelRecording() {
		// if it's holding the lock don't do anything
		_lock.tryWithLock(this) {
			try {
				// cancel the timer watch
				Log.d(TAG, "STOPWATCH STOPPED")
				_stopWatch.cancel()
				//stop the ongoing recording, a recorder that already failed throws here
				try {
					_recorder?.stop()
				} catch (e: RuntimeException) {
					Log.w(TAG, "RECORDER COULD NOT STOP, DISCARDING ANYWAY", e)
				}
				// delete the current recording and reset the recorder in any case
				stopAndDeleteFileMetaData()
				Log.d(TAG, "RECORDER STOPPED")
			} catch (e: Exception) {
				e.printStackTrace()
			}
		}
	}

	override fun releaseResources() {
		// nobody asked to discard this recording, the service is going away under it. It is
		// closed properly if the recorder still can, and its file stays, the next start of
		// the app saves it
		try {
			if (_recordingFile == null) return
			Log.w(TAG, "RELEASED WHILE RECORDING, THE FILE IS LEFT TO BE RECOVERED")
			_recorder?.stop()
		} catch (e: RuntimeException) {
			Log.w(TAG, "RECORDER COULD NOT STOP ON RELEASE", e)
		} finally {
			//set recording file to null
			_recordingFile = null
			forgetLocation()
			// forget the waveform
			_amplitudeReader.clear()
			// clear the recorder resources
			Log.d(TAG, "RELEASE RECORDER")
			_recorder?.release()
			_recorder = null
			// resetting the stopwatch
			Log.d(TAG, "RESETTING STOPWATCH")
			_stopWatch.reset()
		}
	}
}

private fun MediaRecorder.logMetrics() {
	val currentMetrics = metrics ?: return
	val bitrate = currentMetrics.getInt(MediaRecorder.MetricsConstants.AUDIO_BITRATE)
	val sampleRte = currentMetrics.getInt(MediaRecorder.MetricsConstants.AUDIO_SAMPLERATE)
	val channel = currentMetrics.getInt(MediaRecorder.MetricsConstants.AUDIO_CHANNELS)
	Log.i(TAG, "RECORDER METRICS AFTER CONFIGURATION")
	Log.i(TAG, "SAMPLING RATE : $sampleRte")
	Log.i(TAG, "ENCODING BIT RATE : $bitrate")
	Log.i(TAG, "CHANNEL COUNT :$channel")

}