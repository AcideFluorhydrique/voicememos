package com.com.visualizer.data

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.inspector.MediaExtractorCompat
import com.com.visualizer.domain.exception.InvalidMimeTypeException
import com.com.visualizer.domain.exception.MediaExtractorException
import com.com.visualizer.utils.isThreadAlive
import com.com.visualizer.utils.safePOST
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

private const val CODEC_TAG = "CODEC_CALLBACK"
private const val PROCESSING_TAG = "CODEC_PROCESSING"
private const val EXTRACTOR_TAG = "MEDIA_EXTRACTOR"

@UnstableApi
@OptIn(ExperimentalAtomicApi::class)
internal class MediaCodecPCMDataDecoder(
	private val seekDurationMillis: Int,
	private val handler: Handler? = null,
) : MediaCodec.Callback() {

	val ioDispatcher = Dispatchers.IO.limitedParallelism(1)

	@Volatile
	private var _mediaCodec: MediaCodec? = null

	@Volatile
	private var _extractor: MediaExtractorCompat? = null

	@Volatile
	private var _codecState = MediaCodecState.RELEASED

	private val _codecList by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS) }

	private var _onBufferDecoded: ((FloatArray) -> Unit)? = null
	private var _onDecodeComplete: (() -> Unit)? = null
	private var _onDecodeFailure: ((Throwable) -> Unit)? = null

	// Points buffered before a batch is emitted. Sized from the length of the track.
	private var _batchSize = 1
	private var _batch = FloatArray(1)
	private var _batchedPoints = 0
	private var _lastSampleSignature: Long? = null

	private val _accumulator = PcmWindowAccumulator(seekDurationMillis, ::emitWindowPoint)

	private val _totalTimeInMs = AtomicLong(0L)
	private val _isCleaningUp = AtomicBoolean(false)

	/**How many points the whole track gives, going by its duration*/
	val expectedPoints: Int
		get() = (_totalTimeInMs.load() / seekDurationMillis).toInt()

	private val _failureReported = AtomicBoolean(false)

	override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
		if (_isCleaningUp.load()) {
			Log.i(CODEC_TAG, "IGNORING READING INPUT CALLBACK ")
			return
		}
		if (_codecState != MediaCodecState.EXEC) {
			reportFailure(IllegalStateException("Codec is not executing"))
			return
		}

		try {
			if (index < 0) return
			val inputBuffer = codec.getInputBuffer(index)
				?: throw IllegalStateException("Codec input buffer is unavailable")
			val extractor = _extractor
				?: throw IllegalStateException("Audio extractor is unavailable")

			// Feed every sample. MP3 and AAC frames borrow bytes from earlier
			// frames, so skipping input frames breaks the decode. Windows are
			// cut from the decoded PCM instead.
			val sampleTimeUs = extractor.sampleTime
			if (sampleTimeUs < 0) {
				codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
				Log.i(PROCESSING_TAG, "INPUT BUFFER :END OF INPUT STREAM")
				return
			}

			val sampleSize = extractor.readSampleData(inputBuffer, 0)
			if (sampleSize <= 0) {
				codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
				Log.i(PROCESSING_TAG, "INPUT BUFFER :END OF INPUT STREAM")
				return
			}

			val sampleSignature = sampleSignature(inputBuffer, sampleSize, sampleTimeUs)
			if (_lastSampleSignature == sampleSignature) {
				codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
				Log.w(
					PROCESSING_TAG,
					"EXTRACTOR DID NOT ADVANCE; ending input after repeated sample " +
							"sampleTimeUs=$sampleTimeUs size=$sampleSize",
				)
				return
			}

			_lastSampleSignature = sampleSignature
			codec.queueInputBuffer(index, 0, sampleSize, sampleTimeUs, 0)

			// Advance only after the sample is queued. Some extractors report
			// that they advanced while still exposing the same sample; the
			// signature above turns that into end of stream.
			extractor.advance()
		} catch (e: MediaCodec.CodecException) {
			Log.e(PROCESSING_TAG, "MEDIA CODEC EXCEPTION ${e.diagnosticInfo} ${e.errorCode} ", e)
			reportFailure(e)
		} catch (e: IllegalStateException) {
			Log.e(PROCESSING_TAG, "MEDIA CODEC IS NOT IN EXECUTION STATE", e)
			reportFailure(e)
		} catch (e: Exception) {
			Log.e(PROCESSING_TAG, "UNABLE TO READ AUDIO INPUT", e)
			reportFailure(e)
		}
	}

	override fun onOutputBufferAvailable(
		codec: MediaCodec,
		index: Int,
		info: MediaCodec.BufferInfo
	) {
		var released = false
		fun releaseOnce() {
			if (released) return
			released = true
			releaseOutputBuffer(codec, index)
		}

		if (_isCleaningUp.load()) {
			Log.i(CODEC_TAG, "IGNORING PROCESSING OUTPUT CALLBACK")
			releaseOnce()
			return
		}
		if (_codecState != MediaCodecState.EXEC) {
			releaseOnce()
			reportFailure(IllegalStateException("Codec output arrived while not executing"))
			return
		}
		try {
			val outputBuffer = if (info.size > 0) codec.getOutputBuffer(index) else null
			val format = if (info.size > 0) codec.outputFormat else null
			_accumulator.consumeCodecOutput(outputBuffer, info, format)
			releaseOnce()
			if (info.isEndOfStream) {
				_isCleaningUp.store(true)
				handleEndOfStream()
			}
		} catch (e: Exception) {
			Log.e(PROCESSING_TAG, "UNABLE TO HANDLE THE OUTPUT BUFFER", e)
			releaseOnce()
			reportFailure(e)
		}
	}

	override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
		if (_isCleaningUp.load()) return
		Log.e(CODEC_TAG, "ERROR HAPPENED", e)
		reportFailure(e)
	}

	override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
		if (format.keys.contains(MediaFormat.KEY_DURATION)) {
			_totalTimeInMs.store(format.duration?.inWholeMilliseconds ?: 0L)
		}
		Log.d(CODEC_TAG, "MEDIA FORMAT CHANGED: KEYS:${format.keys}")
	}

	private fun emitWindowPoint(value: Float) {
		_batch[_batchedPoints++] = value
		if (_batchedPoints == _batchSize) flushBatch()
	}

	private fun flushBatch() {
		if (_batchedPoints == 0) return
		_onBufferDecoded?.invoke(_batch.copyOf(_batchedPoints))
		_batchedPoints = 0
	}

	private fun sampleSignature(buffer: ByteBuffer, size: Int, sampleTimeUs: Long): Long {
		var signature = sampleTimeUs xor size.toLong()
		val prefixSize = minOf(size, 32)
		for (index in 0 until prefixSize) {
			signature = (signature * 31) xor (buffer.get(index).toLong() and 0xff)
		}
		return signature
	}

	private fun handleEndOfStream() {
		Log.d(PROCESSING_TAG, "END OF BUFFER REACHED, FLUSHING LEFT OUT POINTS")
		flushBatch()
		_onDecodeComplete?.invoke()
	}

	fun setOnBufferDecode(listener: (FloatArray) -> Unit) {
		_onBufferDecoded = listener
	}

	fun setOnComplete(listener: () -> Unit) {
		_onDecodeComplete = listener
	}

	fun setOnFailure(listener: (Throwable) -> Unit) {
		_onDecodeFailure = listener
	}

	suspend fun initiateExtraction(
		extractor: ExtractorsFactory,
		dataSource: DataSource.Factory,
		fileURI: Uri
	): Result<Unit> = withContext(ioDispatcher) {
		_extractor?.release()
		_extractor = MediaExtractorCompat(extractor, dataSource).apply {
			setDataSource(fileURI, 0)
		}
		if (_extractor?.trackCount == 0)
			return@withContext Result.failure(MediaExtractorException("No track found"))

		val format = _extractor!!.getTrackFormat(0)
		val mimeType = format.mimeType

		if (!format.keys.contains(MediaFormat.KEY_DURATION))
			return@withContext Result.failure(MediaExtractorException("Cannot determine track duration"))

		if (mimeType == null || !mimeType.startsWith("audio"))
			return@withContext Result.failure(InvalidMimeTypeException())

		_totalTimeInMs.store(format.duration?.inWholeMilliseconds ?: 0L)

		Log.i(EXTRACTOR_TAG, "EXTRACTOR PREPARED")
		_extractor?.selectTrack(0)
		try {
			initiateCodec(format)
			Result.success(Unit)
		} catch (e: Exception) {
			Log.e(CODEC_TAG, "UNABLE TO START THE DECODER", e)
			Result.failure(e)
		}
	}

	private fun initiateCodec(format: MediaFormat) {
		_isCleaningUp.store(false)
		_failureReported.store(false)

		val batchMs = if (_totalTimeInMs.load() > longRecordingDuration.inWholeMilliseconds)
			longBatchDuration.inWholeMilliseconds
		else normalBatchDuration.inWholeMilliseconds

		_batchSize = (batchMs / seekDurationMillis).toInt().coerceAtLeast(1)
		if (_batch.size < _batchSize) _batch = FloatArray(_batchSize)
		_batchedPoints = 0
		_lastSampleSignature = null
		Log.i(PROCESSING_TAG, "EMITTING $_batchSize POINTS PER BATCH COVERING ${batchMs / 1000}S OF AUDIO")

		if (_codecState == MediaCodecState.RELEASED)
			Log.d(CODEC_TAG, "FRESH INSTANCE FOUND")

		_mediaCodec?.reset()
		_codecState = MediaCodecState.STOPPED

		val callbackHandler = handler
		val isAlive = callbackHandler.isThreadAlive()
		Log.i(CODEC_TAG, "HANDLER THREAD ALIVE :$isAlive")
		if (!isAlive || callbackHandler == null) {
			throw IllegalStateException("Codec handler thread is not alive")
		}

		val decoderName = _codecList.findDecoderForFormat(format)
		Log.i(CODEC_TAG, "DECODER LOOKUP mime=${format.mimeType} result=$decoderName")
		_mediaCodec = decoderName?.let { codecName ->
			Log.i(CODEC_TAG, "CONFIGURING CODEC BY NAME :$codecName")
			MediaCodec.createByCodecName(codecName)
		} ?: run {
			val mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
			Log.i(CODEC_TAG, "CONFIGURING CODEC BY DECODER TYPE :$mime")
			MediaCodec.createDecoderByType(mime)
		}

		_mediaCodec?.setCallback(this@MediaCodecPCMDataDecoder, callbackHandler)
		_mediaCodec?.configure(format, null, null, 0)

		Log.i(CODEC_TAG, "MEDIA CODEC CONFIGURED THREAD:${callbackHandler.looper.thread}")
		Log.d(CODEC_TAG, "MEDIA CODEC NAME :${_mediaCodec?.name} inputFormat=$format")

		val caller = Runnable {
			try {
				_mediaCodec?.start()
				_codecState = MediaCodecState.EXEC
				Log.i(CODEC_TAG, "MEDIA CODEC STARTED ON :${Thread.currentThread()}")
			} catch (e: Exception) {
				reportFailure(e)
			}
		}
		if (callbackHandler.looper == Looper.getMainLooper()) caller.run()
		else if (!callbackHandler.post(caller)) caller.run()
	}

	@Synchronized
	fun cleanUp() {
		val caller = Runnable { codecClean() }

		if (handler == null || handler.looper == Looper.getMainLooper()) {
			caller.run()
		} else {
			val isPosted = handler.safePOST(caller)
			if (!isPosted) caller.run()
		}
	}

	private fun codecClean() {
		try {
			Log.i(CODEC_TAG, "CLEANING UP IN :${Thread.currentThread()}")
			_isCleaningUp.store(true)
			if (_codecState == MediaCodecState.EXEC) {
				try {
					_mediaCodec?.flush()
				} catch (e: Exception) {
					Log.w(CODEC_TAG, "UNABLE TO FLUSH CODEC", e)
				}
				try {
					_mediaCodec?.stop()
				} catch (e: Exception) {
					Log.w(CODEC_TAG, "UNABLE TO STOP CODEC", e)
				} finally {
					_codecState = MediaCodecState.STOPPED
				}
			}
		} catch (e: Exception) {
			Log.e(CODEC_TAG, "UNABLE TO STOP CODEC", e)
		}

		try {
			if (_codecState == MediaCodecState.STOPPED) {
				val clearDuration = measureTime { _mediaCodec?.setCallback(null) }
				Log.d(CODEC_TAG, "CALLBACK CLEAR POSTED TO HANDLER $clearDuration")
			}
		} catch (e: Exception) {
			Log.e(CODEC_TAG, "FAILED TO CLEAR CALLBACK", e)
		}

		try {
			_mediaCodec?.release()
			Log.i(CODEC_TAG, "MEDIA CODEC RELEASED")
		} catch (e: Exception) {
			Log.e(CODEC_TAG, "FAILED TO RELEASE CODEC", e)
		} finally {
			_codecState = MediaCodecState.RELEASED
			_mediaCodec = null
		}

		try {
			_extractor?.release()
			Log.d(EXTRACTOR_TAG, "EXTRACTOR RELEASED")
		} catch (e: Exception) {
			Log.e(EXTRACTOR_TAG, "FAILED TO RELEASE EXTRACTOR", e)
		} finally {
			_extractor = null
		}
	}

	private fun reportFailure(failure: Throwable) {
		if (!_failureReported.compareAndSet(expectedValue = false, newValue = true)) return
		_isCleaningUp.store(true)
		_onDecodeFailure?.invoke(failure)
	}

	private fun releaseOutputBuffer(codec: MediaCodec, index: Int) {
		try {
			codec.releaseOutputBuffer(index, false)
		} catch (e: Exception) {
			Log.w(PROCESSING_TAG, "UNABLE TO RELEASE THE OUTPUT BUFFER", e)
		}
	}

	companion object {
		private val normalBatchDuration = 10.seconds
		private val longBatchDuration = 20.seconds
		private val longRecordingDuration = 10.minutes
	}
}

internal fun PcmWindowAccumulator.consumeCodecOutput(
	buffer: ByteBuffer?,
	info: MediaCodec.BufferInfo,
	format: MediaFormat?,
) {
	if (info.size > 0) {
		val output = buffer ?: throw IllegalStateException("Codec output buffer is unavailable")
		val pcmFormat = format ?: throw IllegalStateException("Codec output format is unavailable")
		append(
			buffer = output,
			offset = info.offset,
			size = info.size,
			presentationTimeUs = info.presentationTimeUs,
			sampleRate = pcmFormat.sampleRate,
			channelCount = pcmFormat.channels,
			encoding = pcmFormat.pcmSampleEncoding,
		)
	}
	if (info.isEndOfStream) finish(info.presentationTimeUs)
}
