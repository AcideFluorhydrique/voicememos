package com.com.visualizer.domain

import androidx.lifecycle.LifecycleOwner
import com.eva.recordings.domain.models.AudioFileModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface AudioVisualizer {

	val visualizerState: StateFlow<VisualizerState>

	val normalizedVisualization: Flow<FloatArray>

	suspend fun prepareVisualization(
		model: AudioFileModel,
		lifecycleOwner: LifecycleOwner,
		timePerPointInMs: Int = 10
	): Result<Unit>

	suspend fun prepareVisualization(
		fileUri: String,
		lifecycleOwner: LifecycleOwner,
		timePerPointInMs: Int
	): Result<Unit>

	/**
	 * Decodes the recordings nobody opened yet one after the other and keeps their waveforms,
	 * opening one draws it at once then. Cancel it when something else needs the processor.
	 */
	suspend fun prepareAhead(fileUris: List<String>, timePerPointInMs: Int)

	fun cleanUp()
}