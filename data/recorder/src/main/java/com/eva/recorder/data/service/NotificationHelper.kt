package com.eva.recorder.data.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import com.eva.recorder.R
import com.eva.recorder.domain.models.RecorderAction
import com.eva.utils.IntentConstants
import com.eva.utils.IntentRequestCodes
import com.eva.utils.NavDeepLinks
import com.eva.utils.NotificationConstants
import kotlinx.datetime.LocalTime
import kotlin.math.abs

internal class NotificationHelper(private val context: Context) {

	private val _notificationManager by lazy { context.getSystemService<NotificationManager>() }

	private val recorderServiceIntent: Intent
		get() = Intent(context, VoiceRecorderService::class.java)

	private val recorderScreenIntent: Intent
		get() = Intent().apply {
			setClassName(context.applicationContext, IntentConstants.MAIN_ACTIVITY)
			data = NavDeepLinks.RECORDER_DESTINATION_PATTERN.toUri()
			action = Intent.ACTION_VIEW
		}

	private val recordingsScreenIntent: Intent
		get() = Intent().apply {
			setClassName(context.applicationContext, IntentConstants.MAIN_ACTIVITY)
			data = NavDeepLinks.RECORDING_DESTINATION_PATTERN.toUri()
			action = Intent.ACTION_VIEW
		}

	private fun buildServicePendingIntent(
		context: Context,
		requestCodes: IntentRequestCodes,
		intent: Intent,
		flags: Int = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
	) = PendingIntent.getService(context, requestCodes.code, intent, flags)

	private fun buildActivityPendingIntent(
		context: Context,
		requestCodes: IntentRequestCodes,
		intent: Intent,
		flags: Int = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
	) = PendingIntent.getActivity(context, requestCodes.code, intent, flags)


	private val recorderScreenPendingIntent: PendingIntent
		get() = buildActivityPendingIntent(
			context = context,
			requestCodes = IntentRequestCodes.ACTIVITY_INTENT_RECORDER,
			intent = recorderScreenIntent,
		)

	private val recordingsScreenPendingIntent: PendingIntent
		get() = buildActivityPendingIntent(
			context,
			IntentRequestCodes.ACTIVITY_INTENT_RECORDINGS,
			intent = recordingsScreenIntent,
		)

	// made once, making one again cancels the button of the notification that is showing
	private val stopRecorderPendingIntent: PendingIntent by lazy {
		buildServicePendingIntent(
			context = context,
			requestCodes = IntentRequestCodes.STOP_VOICE_RECORDER,
			intent = recorderServiceIntent.apply {
				action = RecorderAction.StopRecorderAction.action
			},
		)
	}

	private val cancelRecorderPendingIntent: PendingIntent by lazy {
		buildServicePendingIntent(
			context = context,
			requestCodes = IntentRequestCodes.CANCEL_VOICE_RECORDER,
			intent = recorderServiceIntent.apply {
				action = RecorderAction.CancelRecorderAction.action
			},
		)
	}

	private val pauseRecorderPendingIntent: PendingIntent by lazy {
		buildServicePendingIntent(
			context = context,
			requestCodes = IntentRequestCodes.PAUSE_VOICE_RECORDER,
			intent = recorderServiceIntent.apply {
				action = RecorderAction.PauseRecorderAction.action
			},
		)
	}

	private val resumeRecorderPendingIntent: PendingIntent by lazy {
		buildServicePendingIntent(
			context = context,
			requestCodes = IntentRequestCodes.RESUME_VOICE_RECORDER,
			intent = recorderServiceIntent.apply {
				action = RecorderAction.ResumeRecorderAction.action
			},
		)
	}

	private fun buildPendingIntentToPlayer(recordingId: Long): PendingIntent {
		val intent = Intent().apply {
			setClassName(context.applicationContext, IntentConstants.MAIN_ACTIVITY)
			data = NavDeepLinks.audioPlayerDestinationUri(recordingId).toUri()
			action = Intent.ACTION_VIEW
		}

		return buildActivityPendingIntent(
			context,
			IntentRequestCodes.PLAYER_NOTIFICATION_INTENT,
			intent
		)
	}

	// when the running recording would have started had it never been paused, on the clock of
	// SystemClock.elapsedRealtime. Null while nothing runs
	private var _runningSince: Long? = null
	private var _stoppedAt = LocalTime(0, 0)
	private var _isPaused = false

	/**
	 * The time counts on its own in the view, the notification is only posted again when the
	 * recording is paused or resumed. Posting it every second grew it with the length of the
	 * recording, and a tap on a button that met an update was lost or opened the app.
	 */
	private fun recorderView(): RemoteViews =
		RemoteViews(context.packageName, R.layout.recorder_remote_view_layout).apply {
			setOnClickPendingIntent(R.id.stop_button, stopRecorderPendingIntent)
			setOnClickPendingIntent(R.id.cancel_button, cancelRecorderPendingIntent)
			setOnClickPendingIntent(R.id.resume_button, resumeRecorderPendingIntent)
			setOnClickPendingIntent(R.id.pause_button, pauseRecorderPendingIntent)

			val text = if (_isPaused) R.string.recorder_notification_text_paused
			else R.string.recorder_notification_text_running
			setTextViewText(R.id.notification_text, context.getString(text))
			setViewVisibility(R.id.pause_button, if (_isPaused) View.GONE else View.VISIBLE)
			setViewVisibility(R.id.resume_button, if (_isPaused) View.VISIBLE else View.GONE)

			val since = _runningSince
			setChronometer(
				R.id.notification_title,
				since ?: SystemClock.elapsedRealtime(),
				null,
				since != null
			)
			if (since == null) {
				val seconds = _stoppedAt.toSecondOfDay().toLong()
				setTextViewText(R.id.notification_title, DateUtils.formatElapsedTime(seconds))
			}
		}

	private val _recorderNotification =
		NotificationCompat.Builder(context, NotificationConstants.RECORDER_CHANNEL_ID)
			.setSmallIcon(R.drawable.ic_microphone)
			.setStyle(NotificationCompat.DecoratedCustomViewStyle())
			.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
			.setPriority(NotificationCompat.PRIORITY_MAX)
			.setCategory(NotificationCompat.CATEGORY_PROGRESS)
			.setShowWhen(false)
			.setOnlyAlertOnce(true)
			.setOngoing(true)
			.setContentIntent(recorderScreenPendingIntent)

	private val _recordingCompleteNotification =
		NotificationCompat.Builder(context, NotificationConstants.RECORDING_CHANNEL_ID)
			.setSmallIcon(R.drawable.ic_outlined_recording)
			.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
			.setPriority(NotificationCompat.PRIORITY_DEFAULT)
			.setContentTitle(context.getString(R.string.recorder_recording_completed))
			.setContentText(context.getString(R.string.recorder_recording_completed_text))
			.setAutoCancel(true)
			.setContentIntent(recordingsScreenPendingIntent)


	val timerNotification: Notification
		get() {
			_isPaused = false
			_runningSince = null
			_stoppedAt = LocalTime(0, 0)
			return buildRecorderNotification()
		}

	/**Called for as long as it records, posts only if the time shown is not right anymore*/
	fun showRecording(time: LocalTime) {
		val since = SystemClock.elapsedRealtime() - time.toMillisecondOfDay()
		val shown = _runningSince
		if (shown != null && abs(since - shown) < 1_000) return

		_isPaused = false
		_runningSince = since
		updateRecorderNotification()
	}

	fun showPaused(time: LocalTime) {
		if (_isPaused && time.toSecondOfDay() == _stoppedAt.toSecondOfDay()) return

		_isPaused = true
		_runningSince = null
		_stoppedAt = time
		updateRecorderNotification()
	}

	private fun buildRecorderNotification(): Notification =
		_recorderNotification.setCustomContentView(recorderView()).build()

	private fun updateRecorderNotification() {
		_notificationManager?.notify(
			NotificationConstants.RECORDER_NOTIFICATION_ID,
			buildRecorderNotification()
		)
	}

	fun showRecordingDoneNotification() {
		_notificationManager?.notify(
			NotificationConstants.RECORDER_NOTIFICATION_SECONDARY_ID,
			_recordingCompleteNotification.build()
		)
	}

	fun showCompletedNotificationWithIntent(recordingId: Long) {
		_notificationManager?.notify(
			NotificationConstants.RECORDER_NOTIFICATION_SECONDARY_ID,
			_recordingCompleteNotification
				.setContentText(context.getString(R.string.recorder_recording_completed_text_2))
				.setContentIntent(buildPendingIntentToPlayer(recordingId))
				.build()
		)
	}
}
