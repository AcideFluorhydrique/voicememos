package com.eva.recorder.data.service

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.eva.bookmarks.domain.provider.RecordingBookmarksProvider
import com.eva.recorder.R
import com.eva.recorder.domain.RecorderWidgetInteractor
import com.eva.recorder.domain.VoiceRecorder
import com.eva.recorder.domain.models.RecordedPoint
import com.eva.recorder.domain.models.RecorderAction
import com.eva.recorder.domain.models.RecorderState
import com.eva.use_case.usecases.BluetoothScoUseCase
import com.eva.use_case.usecases.PhoneStateObserverUseCase
import com.eva.utils.NotificationConstants
import com.eva.utils.OwnersHoldLockException
import com.eva.utils.Resource
import com.eva.utils.roundToClosestSeconds
import com.eva.utils.toDuration
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalTime
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.collectLatest

private const val LOGGER_TAG = "VOICE_RECORDER_SERVICE"

@AndroidEntryPoint
internal class VoiceRecorderService : LifecycleService() {

	@Inject
	lateinit var voiceRecorder: VoiceRecorder

	@Inject
	lateinit var bluetoothScoUseCase: BluetoothScoUseCase

	@Inject
	lateinit var phoneStateObserverUseCase: PhoneStateObserverUseCase

	@Inject
	lateinit var bookmarksProvider: RecordingBookmarksProvider

	@Inject
	lateinit var widgetFacade: RecorderWidgetInteractor

	@Inject
	lateinit var notificationHelper: NotificationHelper

	private val binder = LocalBinder()

	private val _bookMarks = MutableStateFlow(emptySet<LocalTime>())

	@OptIn(ExperimentalCoroutinesApi::class)
	val bookMarks = _bookMarks.mapLatest { bookMarks ->
		// convert it to set such that common items are subtracted
		bookMarks.map(LocalTime::roundToClosestSeconds)
			.map(LocalTime::toDuration)
			.toSet()
	}

	val amplitudes: Flow<List<RecordedPoint>>
		get() = voiceRecorder.dataPoints

	val recorderState: StateFlow<RecorderState>
		get() = voiceRecorder.recorderState

	@OptIn(FlowPreview::class)
	private val notificationTimer: Flow<LocalTime>
		get() = voiceRecorder.recorderTimer
			.distinctUntilChanged { old, new -> old.second == new.second }

	@OptIn(FlowPreview::class)
	val recorderTime: Flow<LocalTime>
		get() = voiceRecorder.recorderTimer.sample(100.milliseconds)

	/**
	 * Recorder timer sampled per 1 seconds
	 */
	@OptIn(FlowPreview::class)
	private val widgetTimer: Flow<LocalTime>
		get() = voiceRecorder.recorderTimer.sample(1.seconds)

	inner class LocalBinder : Binder() {

		fun getService(): VoiceRecorderService = this@VoiceRecorderService
	}

	override fun onBind(intent: Intent): IBinder {
		super.onBind(intent)
		Log.d(LOGGER_TAG, "SERVICE BOUNDED")
		return binder
	}

	override fun onCreate() {
		super.onCreate()
		try {
			// check use case
			lifecycleScope.launch {
				bluetoothScoUseCase.startConnectionIfAllowed()
			}
			// read phone states
			observeChangingPhoneState()
			// inform bt connect
			showBluetoothConnectedToast()
			// update the notification
			readTimerAndUpdateNotification()
			// update widget state
			updateRecorderWidgetState()
			// give up a recording the recorder failed on
			observeRecorderErrors()
			Log.i(LOGGER_TAG, "SERVICE CREATED WITH OBSERVERS")
		} catch (e: Exception) {
			e.printStackTrace()
		}
	}

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		when (intent?.action) {
			RecorderAction.StartRecorderAction.action -> onStartRecording()
			RecorderAction.ResumeRecorderAction.action -> onResumeRecording()
			RecorderAction.PauseRecorderAction.action -> onPauseRecording()
			RecorderAction.StopRecorderAction.action -> onStopRecording()
			RecorderAction.CancelRecorderAction.action -> onCancelRecording()
			RecorderAction.AddBookMarkAction.action -> addBookMark()
		}
		return super.onStartCommand(intent, flags, startId)
	}


	private fun showBluetoothConnectedToast() = lifecycleScope.launch {
		bluetoothScoUseCase.observeConnectedState(onStateConnected = ::showScoConnectToast)
	}

	private fun observeChangingPhoneState() {
		// the check below never returns, it watches the phone for as long as it runs. With
		// onEach the first state, idle, was the only one ever seen and a ringing phone never
		// paused a recording. collectLatest starts it over with every new recorder state.
		lifecycleScope.launch {
			recorderState.collectLatest { state ->
				phoneStateObserverUseCase.checkIfAllowedAndRinging(
					isRecording = state == RecorderState.RECORDING,
					onPhoneRinging = {
						phoneRingingToast()
						onPauseRecording()
					},
				)
			}
		}
	}


	private fun readTimerAndUpdateNotification() {
		combine(notificationTimer, recorderState) { time, state ->
			when (state) {
				RecorderState.RECORDING -> notificationHelper.showNotificationDuringRecording(time)
				RecorderState.COMPLETED -> notificationHelper.showRecordingDoneNotification()
				else -> {}
			}
		}.launchIn(lifecycleScope)
	}

	private fun observeRecorderErrors() {
		voiceRecorder.recorderErrors.onEach { what ->
			val state = recorderState.value
			if (state != RecorderState.RECORDING && state != RecorderState.PAUSED) return@onEach
			Log.e(LOGGER_TAG, "RECORDER FAILED WHILE RECORDING :$what")
			showSaveRecordingErrorMessage(getString(R.string.recorder_failed_while_recording))
			// what was recorded until then is saved if the recorder can still close the file
			onStopRecording()
		}.launchIn(lifecycleScope)
	}

	private var widgetUpdates: Job? = null

	private fun updateRecorderWidgetState() {
		widgetUpdates = combine(widgetTimer, recorderState) { time, state ->
			// update the widget
			widgetFacade.updateWidget(state, time)
		}.launchIn(lifecycleScope)
	}

	/**
	 * Puts the widget back to zero once a recording is over. The time and state updates stop
	 * first, one still on its way, a pause with the last time, would otherwise land after
	 * the reset and leave the widget on a recording that is gone.
	 */
	private suspend fun resetWidget() {
		widgetUpdates?.cancel()
		widgetUpdates = null
		widgetFacade.resetWidget()
	}

	private fun onStartRecording() {
		// go foreground before touching the microphone. Started from the home screen widget
		// the app has no window, android only lets a background app record once its
		// microphone service is in the foreground, and a service started as a foreground
		// one has a few seconds to say so, less than preparing the recorder can take
		startVoiceRecorderService(
			NotificationConstants.RECORDER_NOTIFICATION_ID,
			notificationHelper.timerNotification
		)
		// a service the app's screen kept bound outlives the recording before, whose end
		// stopped the widget updates
		if (widgetUpdates == null) updateRecorderWidgetState()
		//start the recorder
		lifecycleScope.launch {
			voiceRecorder.startRecording().onFailure { error ->
				// a second start while the first is still busy, that one carries on
				if (error is OwnersHoldLockException) return@onFailure
				Log.e(LOGGER_TAG, "RECORDING DID NOT START", error)
				showSaveRecordingErrorMessage(getString(R.string.recorder_start_failed))
				resetWidget()
				stopForeground(STOP_FOREGROUND_REMOVE)
				stopSelf()
			}
		}
	}

	override fun onUnbind(intent: Intent?): Boolean {
		// just a log.
		Log.d(LOGGER_TAG, "SERVICE UN_BOUNDED")
		return super.onUnbind(intent)
	}

	private fun onResumeRecording() {
		//update the notification
		notificationHelper.setOnResumeNotification()
		//resume recording
		lifecycleScope.launch {
			voiceRecorder.resumeRecording()
		}
	}

	private fun onPauseRecording() {
		//update the notification
		notificationHelper.setOnPauseNotification()
		//pause recording
		lifecycleScope.launch {
			voiceRecorder.pauseRecording()
		}
	}

	private fun onCancelRecording() {
		lifecycleScope.launch {
			// cancel recording
			voiceRecorder.cancelRecording()
			//clear bookmarks
			clearBookMarks()
			//update widget
			resetWidget()
		}.invokeOnCompletion {
			// stop the foreground
			stopForeground(STOP_FOREGROUND_REMOVE)
			// stop the service
			stopSelf()
		}
	}

	private fun onStopRecording() {
		// stop the recording
		lifecycleScope.launch {
			val timeBeforeSave = voiceRecorder.recorderTimer.value
			voiceRecorder.stopRecording().fold(
				onSuccess = { recordingId ->
					clearAndSaveBookMarks(recordingId, timeBeforeSave)
					// again show the notification
					notificationHelper.showCompletedNotificationWithIntent(recordingId)
				},
				onFailure = { error ->
					val message = error.message ?: ""
					showSaveRecordingErrorMessage(message)
				},
			)
			//update widget
			resetWidget()
		}.invokeOnCompletion {
			//clear and save bookmarks
			// stop the foreground
			stopForeground(STOP_FOREGROUND_REMOVE)
			// stop the service
			stopSelf()
		}
	}

	private fun addBookMark() {
		val timeWhenClicked = voiceRecorder.recorderTimer.value
		//should be a multiple of 100
		// rounded down to the whole second, like the player does, so a tap at 5.6 s is on 5 s
		// and never after the moment it marks
		val wholeSecond = LocalTime(
			hour = timeWhenClicked.hour,
			minute = timeWhenClicked.minute,
			second = timeWhenClicked.second,
		)
		Log.d(LOGGER_TAG, "BOOKMARKS ADDED :$wholeSecond")
		_bookMarks.update { it + wholeSecond }
	}

	private suspend fun clearAndSaveBookMarks(
		recordingId: Long,
		lastRecordedTime: LocalTime,
	) {
		// no need to perform any actions if bookmarks is empty
		if (_bookMarks.value.isEmpty()) return
		// add the coroutines on a different coroutine
		val job = lifecycleScope.launch {
			// filter the bookmarks
			val bookmarks = _bookMarks.value
				.filter { it <= lastRecordedTime }
				.map { it.roundToClosestSeconds() }
				.toSet()

			Log.d(LOGGER_TAG, "SAVING ${bookmarks.size} BOOKMARKS ")

			val result = bookmarksProvider.createBookMarks(
				recordingId = recordingId,
				points = bookmarks
			)
			when (result) {
				is Resource.Error -> {
					val message = result.message ?: result.error.message ?: "ERROR"
					Log.wtf(LOGGER_TAG, message)
				}

				is Resource.Success -> showBookmarksSavedMessage()
				else -> {}
			}
		}
		Log.d(LOGGER_TAG, "BOOKMARKS SAVED")
		// add logic to save bookmarks
		Log.d(LOGGER_TAG, "BOOKMARKS CLEARED")
		_bookMarks.update { emptySet() }
		// waits for the job completion
		job.join()
	}

	private fun clearBookMarks() {
		Log.d(LOGGER_TAG, "BOOKMARKS CLEARED")
		_bookMarks.update { emptySet() }
	}

	override fun onDestroy() {
		// close sco connection
		bluetoothScoUseCase.closeConnectionIfPresent()
		// resources are cleared
		voiceRecorder.releaseResources()
		Log.i(LOGGER_TAG, "RECORDER SERVICE DESTROYED")
		super.onDestroy()
	}
}