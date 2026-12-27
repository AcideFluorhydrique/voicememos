package com.eva.recorder.data.reader

import android.media.MediaRecorder
import android.util.Log
import com.eva.recorder.domain.models.RecordedPoint
import com.eva.recorder.domain.models.RecorderState
import com.eva.recorder.domain.stopwatch.RecorderStopWatch
import com.eva.utils.RecorderConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

private const val TAG = "AmplitudeVisualizer"

/**
 * Reads the waveform from the [MediaRecorder] that writes the file. It used to open a second
 * microphone stream of its own with an AudioRecord, some phones cannot capture twice: the
 * moto g52 on CalyxOS gave the recorder's stream a capture path that never delivered a frame,
 * the waveform moved and the recording was lost on stop (issue #21). One stream for both now.
 */
@OptIn(
	ExperimentalAtomicApi::class,
	ExperimentalCoroutinesApi::class
)
class MediaRecorderAmplitudeReader(
	private val stopWatch: RecorderStopWatch,
	private val delayRate: Duration = RecorderConstants.AMPS_READ_DELAY_RATE,
	private val bufferSize: Int = RecorderConstants.RECORDER_AMPLITUDES_BUFFER_SIZE,
	private val recorder: () -> MediaRecorder?,
) {

	private val _buffer = ConcurrentLinkedQueue<RecordedPoint>()

	private val _lock = Any()
	private val _mutex = Mutex()

	private val _rangeMin = AtomicInt(0)
	private val _rangeMax = AtomicInt(100)

	/**
	 * Forgets the waveform of the recording that is over
	 */
	fun clear() = clearBuffer()

	fun readAmplitudeBuffered(recorderState: RecorderState): Flow<List<RecordedPoint>> {
		return readRecorderAmplitudes(recorderState)
			.flatMapLatest(::toFixedSizeCollection)
			.mapLatest { points ->
				// what runs for every point uses the inlined operators of Iterable, those of
				// Sequence take a lambda object. In a release build R8 moves its code into one
				// large method shared with unrelated lambdas, called this often android 10
				// compiled that method to code that crashed
				points.smoothen(factor = .3f)
					.normalize(max = _rangeMax.load(), min = _rangeMin.load())
					.asSequence()
					.padListWithExtra(bufferSize * 2)
					.toProperSequence(bufferSize)
					.asIterable()
					.distinctBy { it.timeInMillis }
			}.flowOn(Dispatchers.Default)
	}

	private fun readRecorderAmplitudes(state: RecorderState): Flow<Float> = flow {
		try {
			if (!state.canReadAmplitudes) {
				clearBuffer()
				emit(0f)
				return@flow
			}
			// the first call only starts the measure, it gives 0
			recorder()?.maxAmplitude
			while (state == RecorderState.RECORDING && currentCoroutineContext().isActive) {
				delay(delayRate)
				// the loudest sample since the call before, a recorder stopped or reset
				// meanwhile throws, the recording is over then
				val amplitude = recorder()?.maxAmplitude ?: break
				if (currentCoroutineContext().isActive) emit(amplitude.toFloat())
			}
		} catch (e: CancellationException) {
			// a cancellation is an IllegalStateException too, it is no recorder error
			throw e
		} catch (e: IllegalStateException) {
			Log.d(TAG, "RECORDER NOT RECORDING ANYMORE", e)
		} catch (e: Exception) {
			e.printStackTrace()
		}
	}.flowOn(Dispatchers.IO)

	/**
	 * Clears the buffer if it contains any value and emit an end zero
	 */
	private fun clearBuffer() {
		if (_buffer.isEmpty()) return
		Log.d(TAG, "CLEARING VALUES")
		_buffer.clear()
		_rangeMin.store(0)
		_rangeMax.store(100)
	}


	private fun toFixedSizeCollection(newValue: Float): Flow<List<RecordedPoint>> {
		return flow {
			try {
				updateItemsInList(newValue)
				val max = _rangeMax.load()
				val min = _rangeMin.load()
				// change the max value
				if (newValue > max) {
					Log.d(TAG, "NEW MAX VALUE SET $newValue")
					_rangeMax.store(newValue.toInt())
				}
				// change the min value
				if (newValue < min) {
					Log.d(TAG, "NEW MIN VALUE SET $newValue")
					_rangeMin.store(newValue.toInt())
				}
				val distinctBuffer = _buffer.distinctBy { it.timeInMillis }
				emit(distinctBuffer)
			} catch (e: Exception) {
				if (e is CancellationException) Log.d(TAG, "UPDATE BUFFER CANCELLED")
				e.printStackTrace()
			}
		}.flowOn(Dispatchers.Default)
	}

	private suspend fun updateItemsInList(newValue: Float) {
		_mutex.withLock(_lock) {
			try {
				val stopWatchTime = stopWatch.elapsedTime.value.toMillisecondOfDay().toLong()
				val entry = (stopWatchTime / bufferSize) * bufferSize
				val point = RecordedPoint(entry, newValue)
				// adds the element to the end of queue
				_buffer.offer(point)
				if (_buffer.size >= bufferSize * 3) {
					// remove the first pair
					Log.d(TAG, "REMOVING SOME ITEMS FROM FRONT")
					// removes the elements via polling them out
					repeat(bufferSize) {
						// if polling failed return from the block
						_buffer.poll() ?: return@repeat
					}
					// items removed
					Log.d(TAG, "ITEMS REMOVED")
				}
			} catch (e: Exception) {
				e.printStackTrace()
			}
		}
	}
}
