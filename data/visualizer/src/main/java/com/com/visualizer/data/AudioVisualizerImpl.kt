package com.com.visualizer.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import com.com.visualizer.domain.AudioVisualizer
import com.com.visualizer.domain.ThreadController
import com.com.visualizer.domain.VisualizerState
import com.com.visualizer.domain.exception.DecoderExistsException
import com.eva.recordings.domain.models.AudioFileModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "PLAIN_VISUALIZER"

@OptIn(UnstableApi::class)
internal class AudioVisualizerImpl(
	private val extractor: ExtractorsFactory,
	private val dataSource: DataSource.Factory,
	private val threadHandler: ThreadController,
	private val cache: WaveformCache,
	private val cacheKey: (uri: Uri, timePerPointInMs: Int) -> String?,
) : AudioVisualizer {

	constructor(context: Context, threadHandler: ThreadController) : this(
		extractor = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true),
		dataSource = DefaultDataSource.Factory(context),
		threadHandler = threadHandler,
		cache = WaveformCache(File(context.cacheDir, "waveforms")),
		cacheKey = context::waveformKey,
	)

	private var _decoder: MediaCodecPCMDataDecoder? = null
	private val _lock = Mutex()

	// not tried again on every change of the list
	private val _undecodable = mutableSetOf<String>()

	private val _isReady = MutableStateFlow(VisualizerState.NOT_STARTED)
	private val _visualization = MutableStateFlow(DecodedPoints())

	/**
	 * @param expected how many points the whole recording gives, 0 once all are decoded
	 */
	private class DecodedPoints(val points: FloatArray = floatArrayOf(), val expected: Int = 0)

	override val visualizerState: StateFlow<VisualizerState>
		get() = _isReady

	override val normalizedVisualization: Flow<FloatArray>
		// a waveform is drawn over the full width, whatever its number of points. The part not
		// decoded yet is kept empty, every new batch squeezed what was drawn already otherwise
		get() = _visualization
			.map { decoded ->
				decoded.points.normalize().smoothen(.4f).padEnd(decoded.expected)
			}
			.flowOn(Dispatchers.Default)
			.catch { err -> Log.d(TAG, "SOME ERROR", err) }


	override suspend fun prepareVisualization(
		model: AudioFileModel,
		lifecycleOwner: LifecycleOwner,
		timePerPointInMs: Int
	): Result<Unit> = prepareVisualization(
		fileUri = model.fileUri,
		lifecycleOwner = lifecycleOwner,
		timePerPointInMs
	)

	override suspend fun prepareVisualization(
		fileUri: String,
		lifecycleOwner: LifecycleOwner,
		timePerPointInMs: Int
	): Result<Unit> = _lock.withLock {
		if (_decoder != null) {
			Log.d(TAG, "CLEAN DECODER TO PREPARE IT AGAIN")
			return Result.failure(DecoderExistsException())
		}

		val uri = fileUri.toUri()
		val (key, saved) = withContext(Dispatchers.IO) {
			val key = cacheKey(uri, timePerPointInMs)
			key to key?.let(cache::read)
		}
		if (saved != null) {
			Log.d(TAG, "WAVEFORM WAS DECODED BEFORE")
			_visualization.update { DecodedPoints(saved) }
			_isReady.update { VisualizerState.FINISHED }
			return Result.success(Unit)
		}

		val handler = threadHandler.bindToLifecycle(lifecycleOwner)

		return try {
			val decoder = MediaCodecPCMDataDecoder(
				handler = handler,
				seekDurationMillis = timePerPointInMs,
			).also { _decoder = it }

			Log.i(TAG, "MEDIA CODEC DECODER CREATED")

			// apart from what is shown, that one is emptied when another recording is opened
			var decodedPoints = floatArrayOf()
			decoder.setOnBufferDecode { points ->
				decodedPoints += points
				updateVisuals(points, decoder.expectedPoints)
			}
			decoder.setOnComplete {
				Log.d(TAG, "DECODER JOB IS DONE RELEASING THE HANDLER")
				// the duration is only close to what was decoded, no gap is left at the end
				_visualization.update { decoded -> DecodedPoints(decoded.points) }
				if (key != null) cache.write(key, decodedPoints)
				releaseDecoder()
				if (handler != null) threadHandler.stopThread(handler)
			}
			decoder.setOnFailure { error ->
				Log.e(TAG, "DECODER FAILED", error)
				releaseDecoder()
				if (handler != null) threadHandler.stopThread(handler)
			}
			val result = decoder.initiateExtraction(extractor, dataSource, uri)
			if (result.isFailure) {
				releaseDecoder()
				if (handler != null) threadHandler.stopThread(handler)
			}
			result
		} catch (e: Exception) {
			Log.e(TAG, "CANNOT DECODE THIS URI", e)
			releaseDecoder()
			if (handler != null) threadHandler.stopThread(handler)
			Result.failure(e)
		}
	}

	override suspend fun prepareAhead(fileUris: List<String>, timePerPointInMs: Int) =
		withContext(Dispatchers.IO) {
			for (fileUri in fileUris) {
				val uri = fileUri.toUri()
				val key = cacheKey(uri, timePerPointInMs) ?: continue
				if (key in _undecodable || cache.contains(key)) continue
				val points = decodeInBackground(uri, timePerPointInMs)
				if (points == null) _undecodable += key
				else cache.write(key, points)
				Log.d(TAG, "WAVEFORM PREPARED AHEAD, POINTS:${points?.size}")
			}
		}

	private suspend fun decodeInBackground(uri: Uri, timePerPointInMs: Int): FloatArray? {
		// a thread of its own, the shared one is stopped whenever a recording was decoded
		val thread = HandlerThread("WaveformAhead", Process.THREAD_PRIORITY_BACKGROUND)
			.apply { start() }
		val decoder = MediaCodecPCMDataDecoder(
			handler = Handler(thread.looper),
			seekDurationMillis = timePerPointInMs,
		)
		return try {
			val decoded = CompletableDeferred<FloatArray?>()
			var points = floatArrayOf()
			decoder.setOnBufferDecode { batch -> points += batch }
			decoder.setOnComplete { decoded.complete(points.takeIf { it.isNotEmpty() }) }
			decoder.setOnFailure { error ->
				Log.w(TAG, "CANNOT PREPARE A WAVEFORM AHEAD", error)
				decoded.complete(null)
			}
			val started = decoder.initiateExtraction(extractor, dataSource, uri)
			if (started.isSuccess) decoded.await() else null
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			Log.w(TAG, "CANNOT PREPARE A WAVEFORM AHEAD", e)
			null
		} finally {
			// the clean-up is posted to the thread, it still runs before the thread ends
			decoder.cleanUp()
			thread.quitSafely()
		}
	}

	private fun updateVisuals(array: FloatArray, expected: Int) {
		_isReady.update { VisualizerState.RUNNING }
		_visualization.update { decoded -> DecodedPoints(decoded.points + array, expected) }
	}

	private fun releaseDecoder() {
		try {
			_decoder?.cleanUp()
		} finally {
			Log.d(TAG, "DECODER CLEANED!")
			_decoder = null
			_isReady.update { VisualizerState.FINISHED }
		}
	}

	override fun cleanUp() {
		Log.d(TAG, "CLEARING UP THE VISUALIZER")
		// release the objects
		releaseDecoder()
		// reset values
		_visualization.update { DecodedPoints() }
	}

}

/**
 * Names the waveform of a recording, null when it is not one of media store. A rename keeps
 * the name, other audio under the same id does not.
 */
private fun Context.waveformKey(uri: Uri, timePerPointInMs: Int): String? = try {
	val columns = arrayOf(MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_ADDED)
	contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
		if (!cursor.moveToFirst()) return@use null
		val size = cursor.getLong(0)
		if (size <= 0) null
		else "${ContentUris.parseId(uri)}-$size-${cursor.getLong(1)}-$timePerPointInMs"
	}
} catch (e: Exception) {
	Log.w(TAG, "NO KEY FOR THIS URI", e)
	null
}
