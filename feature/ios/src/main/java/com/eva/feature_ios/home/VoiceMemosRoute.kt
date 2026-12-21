package com.eva.feature_ios.home

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.os.Build
import androidx.activity.result.IntentSenderRequest
import androidx.compose.ui.platform.LocalContext
import com.eva.feature_ios.permission.rememberMediaConsentLauncher
import com.eva.recordings.data.wrapper.RecordingsMediaRequester
import com.eva.recordings.domain.models.RecordedVoiceModel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.navDeepLink
import androidx.navigation.toRoute
import com.eva.feature_ios.navigation.IosRoutes
import com.eva.feature_ios.home.state.MemoScreenEvent
import com.eva.feature_ios.recorder.MemoRecorderViewModel
import com.eva.ui.navigation.animatedComposable
import com.eva.ui.utils.UiEventsHandler
import com.eva.utils.NavDeepLinks
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.flow.merge

fun NavGraphBuilder.voiceMemosRoute(controller: NavHostController) =
	animatedComposable<IosRoutes.VoiceMemos>(
		deepLinks = listOf(
			navDeepLink {
				uriPattern = NavDeepLinks.RECORDER_DESTINATION_PATTERN
				action = Intent.ACTION_VIEW
			},
			navDeepLink {
				uriPattern = NavDeepLinks.RECORDING_DESTINATION_PATTERN
				action = Intent.ACTION_VIEW
			},
			navDeepLink {
				uriPattern = NavDeepLinks.PLAYER_DESTINATION_PATTERN
				action = Intent.ACTION_VIEW
			},
		),
	) { backStackEntry ->

		val route = backStackEntry.toRoute<IosRoutes.VoiceMemos>()

		val memosViewModel = hiltViewModel<VoiceMemosViewModel>()
		val recorderViewModel = hiltViewModel<MemoRecorderViewModel>()

		val isLoaded by memosViewModel.isLoaded.collectAsStateWithLifecycle()
		val memos by memosViewModel.memos.collectAsStateWithLifecycle()
		val searchQuery by memosViewModel.searchQuery.collectAsStateWithLifecycle()
		val selectedMemoId by memosViewModel.selectedMemoId.collectAsStateWithLifecycle()
		val playbackState by memosViewModel.playbackState.collectAsStateWithLifecycle()
		val waveform by memosViewModel.waveform.collectAsStateWithLifecycle()
		val markers by memosViewModel.markers.collectAsStateWithLifecycle()

		val recorderState by recorderViewModel.recorderState.collectAsStateWithLifecycle()
		val elapsed by recorderViewModel.elapsedTime.collectAsStateWithLifecycle()
		val recorderAmplitudes by recorderViewModel.amplitudes.collectAsStateWithLifecycle()
		val recorderMarkerCount by recorderViewModel.markerCount.collectAsStateWithLifecycle()
		val isRecorderReady by recorderViewModel.isRecorderReady.collectAsStateWithLifecycle()

		val currentRecorderViewModel by rememberUpdatedState(recorderViewModel)

		// the service is bound while the screen is on top and released when it leaves,
		// the key is named because a NavBackStackEntry is itself a LifecycleOwner and
		// would otherwise pick the keyless overload
		LifecycleStartEffect(key1 = Unit) {
			currentRecorderViewModel.bindService()
			onStopOrDispose { currentRecorderViewModel.unBindService() }
		}

		// a deep link can point at a single recording, open it straight away
		LaunchedEffect(route.audioId) {
			if (route.audioId != IosRoutes.NO_AUDIO_ID) {
				memosViewModel.onEvent(MemoScreenEvent.OnMemoSelected(route.audioId))
			}
		}

		UiEventsHandler(
			eventsFlow = { merge(memosViewModel.uiEvent, recorderViewModel.uiEvent) },
		)

		val context = LocalContext.current

		// the recording waiting for the user to pick where its copy goes
		var memoToExport by remember { mutableStateOf<RecordedVoiceModel?>(null) }
		val saveToFiles = rememberLauncherForActivityResult(CreateAudioDocument()) { destination ->
			val memo = memoToExport
			memoToExport = null
			if (memo != null && destination != null) {
				memosViewModel.onEvent(MemoScreenEvent.OnExport(memo, destination.toString()))
			}
		}

		val requestConsent = rememberMediaConsentLauncher<MemoConsent> { consent ->
			when (consent) {
				is MemoConsent.Trash ->
					memosViewModel.onEvent(MemoScreenEvent.OnTrashedBySystem(consent.memo))

				// write access is granted now, the rename goes through like any other
				is MemoConsent.Rename ->
					memosViewModel.onEvent(MemoScreenEvent.OnRename(consent.memo, consent.newName))

				// android 10, the recording may be changed now, do what was asked
				is MemoConsent.Retry -> memosViewModel.onEvent(consent.event)
			}
		}

		VoiceMemosScreen(
			isLoaded = isLoaded,
			memos = memos,
			searchQuery = searchQuery,
			selectedMemoId = selectedMemoId,
			playbackState = playbackState,
			waveform = { waveform },
			markers = markers,
			recorderState = recorderState,
			recorderElapsed = elapsed,
			recorderAmplitudes = { recorderAmplitudes },
			recorderMarkerCount = recorderMarkerCount,
			isRecorderReady = isRecorderReady,
			onEvent = { event ->
				// a recording left behind by an earlier install has no owner, android 11
				// and up want the user to approve before this install changes it
				val isScoped = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

				val consent: Pair<MemoConsent, IntentSenderRequest>? = when {
					// android 10 approves a change to one recording through the dialog its
					// security exception carries, the change itself is then done as usual
					!isScoped -> {
						val memo = when (event) {
							is MemoScreenEvent.OnDelete -> event.memo
							is MemoScreenEvent.OnRename -> event.memo.takeIf {
								event.newName.isNotBlank() && event.newName != it.title
							}

							else -> null
						}
						memo?.takeIf { it.owner != context.packageName }
							?.let { RecordingsMediaRequester.createLegacyWriteRequest(context, it) }
							?.let { request -> MemoConsent.Retry(event) to request }
					}

					event is MemoScreenEvent.OnDelete && event.memo.owner != context.packageName ->
						RecordingsMediaRequester.createTrashRequest(context, listOf(event.memo))
							?.let { request -> MemoConsent.Trash(event.memo) to request }

					event is MemoScreenEvent.OnRename &&
							event.memo.owner != context.packageName &&
							event.newName.isNotBlank() && event.newName != event.memo.title ->
						MemoConsent.Rename(event.memo, event.newName) to
								RecordingsMediaRequester.createWriteRequest(context, event.memo)

					else -> null
				}

				if (consent != null) requestConsent(consent.first, consent.second)
				else memosViewModel.onEvent(event)
			},
			onRecorderAction = { action ->
				// the microphone cannot be shared with the player
				memosViewModel.pausePlayback()
				recorderViewModel.onAction(action)
			},
			onSaveToFiles = { memo ->
				memoToExport = memo
				try {
					saveToFiles.launch(memo.displayName to memo.mimeType)
				} catch (e: ActivityNotFoundException) {
					// a device without the system file picker, nothing to offer
					memoToExport = null
					e.printStackTrace()
				}
			},
			onNavigateToTrim = { audioId ->
				controller.navigate(IosRoutes.TrimEditor(audioId))
			},
			onNavigateToDeleted = dropUnlessResumed {
				controller.navigate(IosRoutes.RecentlyDeleted)
			},
			onNavigateToSettings = dropUnlessResumed {
				controller.navigate(IosRoutes.MemoSettings)
			},
		)
	}

/**A change to a recording this install does not own, waiting for the user's approval*/
private sealed interface MemoConsent {
	data class Trash(val memo: RecordedVoiceModel) : MemoConsent
	data class Rename(val memo: RecordedVoiceModel, val newName: String) : MemoConsent
	data class Retry(val event: MemoScreenEvent) : MemoConsent
}

/**
 * The system file picker in save mode, suggesting the recording's own file name. The
 * stock CreateDocument contract fixes the type when it is built, a recording can be of
 * any of the formats the recorder writes, so the name and the type come with each launch.
 */
private class CreateAudioDocument : ActivityResultContract<Pair<String, String>, Uri?>() {

	override fun createIntent(context: Context, input: Pair<String, String>): Intent =
		Intent(Intent.ACTION_CREATE_DOCUMENT)
			.addCategory(Intent.CATEGORY_OPENABLE)
			.setType(input.second.ifBlank { "audio/*" })
			.putExtra(Intent.EXTRA_TITLE, input.first)

	override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
		intent?.data?.takeIf { resultCode == Activity.RESULT_OK }
}
