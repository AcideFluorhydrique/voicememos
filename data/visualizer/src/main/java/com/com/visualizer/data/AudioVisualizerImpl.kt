package com.com.visualizer.data

import android.content.Context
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

private const val TAG = "PLAIN_VISUALIZER"

@OptIn(UnstableApi::class)
internal class AudioVisualizerImpl(
	private val extractor: ExtractorsFactory,
	private val dataSource: DataSource.Factory,
	private val threadHandler: ThreadController
) : AudioVisualizer {

	constructor(context: Context, threadHandler: ThreadController) : this(
		extractor = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true),
		dataSource = DefaultDataSource.Factory(context),
		threadHandler = threadHandler
	)

	private var _decoder: MediaCodecPCMDataDecoder? = null
	private val _lock = Mutex()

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

		val handler = threadHandler.bindToLifecycle(lifecycleOwner)

		return try {
			val decoder = MediaCodecPCMDataDecoder(
				handler = handler,
				seekDurationMillis = timePerPointInMs,
			).also { _decoder = it }

			Log.i(TAG, "MEDIA CODEC DECODER CREATED")

			decoder.setOnBufferDecode { points -> updateVisuals(points, decoder.expectedPoints) }
			decoder.setOnComplete {
				Log.d(TAG, "DECODER JOB IS DONE RELEASING THE HANDLER")
				// the duration is only close to what was decoded, no gap is left at the end
				_visualization.update { decoded -> DecodedPoints(decoded.points) }
				releaseDecoder()
				if (handler != null) threadHandler.stopThread(handler)
			}
			decoder.setOnFailure { error ->
				Log.e(TAG, "DECODER FAILED", error)
				releaseDecoder()
				if (handler != null) threadHandler.stopThread(handler)
			}
			val result = decoder.initiateExtraction(extractor, dataSource, fileUri.toUri())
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