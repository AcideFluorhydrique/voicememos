package com.eva.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.eva.recordings.domain.provider.RecorderFileProvider
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.time.Duration

/**
 * Saves what was recorded before the app was killed in the middle of a recording
 */
@HiltWorker
class RecoverRecordingsWorker @AssistedInject constructor(
	@Assisted context: Context,
	@Assisted params: WorkerParameters,
	private val fileProvider: RecorderFileProvider,
) : CoroutineWorker(context, params) {

	override suspend fun doWork(): Result {
		fileProvider.recoverInterruptedRecordings()
		return Result.success()
	}

	companion object {

		private const val UNIQUE_NAME = "RECOVER_RECORDINGS_WORKER"

		// the media server may still be closing the file of an app that just died
		private val workRequest = OneTimeWorkRequestBuilder<RecoverRecordingsWorker>()
			.setInitialDelay(Duration.ofSeconds(2))
			.build()

		fun startWorker(context: Context) {
			WorkManager.getInstance(context)
				.enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, workRequest)
		}
	}
}
