package com.eva.feature_ios.settings

import android.Manifest
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eva.cupertino.components.CupertinoActionSheet
import com.eva.cupertino.components.CupertinoAlert
import com.eva.cupertino.components.CupertinoDialogAction
import com.eva.cupertino.components.CupertinoNavBar
import com.eva.cupertino.components.CupertinoRow
import com.eva.cupertino.components.CupertinoSection
import com.eva.cupertino.components.CupertinoSegmentedControl
import com.eva.cupertino.components.CupertinoSeparator
import com.eva.cupertino.components.CupertinoSwitch
import com.eva.cupertino.components.CupertinoTextButton
import com.eva.cupertino.theme.CupertinoTheme
import com.eva.datastore.domain.enums.AppThemeMode
import com.eva.datastore.domain.enums.AudioFileNamingFormat
import com.eva.datastore.domain.enums.MicrophoneInput
import com.eva.datastore.domain.enums.RecordQuality
import com.eva.datastore.domain.enums.RecordingEncoders
import com.eva.datastore.domain.enums.RecordingsFolder
import com.eva.datastore.domain.models.RecorderAudioSettings
import com.eva.datastore.domain.models.RecorderFileSettings
import com.eva.feature_ios.R
import com.eva.feature_ios.home.composables.RenameMemoDialog
import com.eva.feature_ios.permission.openAppSettings
import com.eva.feature_ios.permission.rememberPermissionState
import com.eva.recordings.domain.utils.RecordingFileNames
import java.time.LocalDateTime

@Composable
internal fun MemoSettingsScreen(
	audioSettings: RecorderAudioSettings,
	fileSettings: RecorderFileSettings,
	themeMode: AppThemeMode,
	versionName: String,
	onEvent: (MemoSettingsEvent) -> Unit,
	onNavigateBack: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = CupertinoTheme.colors

	var showEncoderSheet by rememberSaveable { mutableStateOf(false) }
	var showMicrophoneSheet by rememberSaveable { mutableStateOf(false) }
	// the switch used to be on without the permission, no recording ever got a location then
	val context = LocalContext.current
	var showLocationAlert by rememberSaveable { mutableStateOf(false) }
	val locationPermission = rememberPermissionState(
		permission = Manifest.permission.ACCESS_COARSE_LOCATION,
		onBlocked = { showLocationAlert = true },
		onGranted = { onEvent(MemoSettingsEvent.OnAddLocationChange(true)) },
	)
	var showPrefixDialog by rememberSaveable { mutableStateOf(false) }
	var showNamingFormatSheet by rememberSaveable { mutableStateOf(false) }
	var showFolderSheet by rememberSaveable { mutableStateOf(false) }

	Column(
		modifier = modifier
			.fillMaxSize()
			.background(colors.groupedBackground)
	) {
		CupertinoNavBar(
			title = stringResource(R.string.settings_title),
			isCollapsed = true,
			showBackgroundWhenExpanded = true,
			leading = {
				CupertinoTextButton(
					text = stringResource(R.string.action_back),
					onClick = onNavigateBack,
				)
			},
		)
		LazyColumn(
			modifier = Modifier
				.fillMaxWidth()
				.weight(1f)
				.navigationBarsPadding(),
			contentPadding = PaddingValues(vertical = 16.dp),
			verticalArrangement = Arrangement.spacedBy(24.dp),
		) {
			item(key = "appearance") {
				CupertinoSection(header = stringResource(R.string.settings_section_appearance)) {
					Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
						CupertinoSegmentedControl(
							options = AppThemeMode.entries,
							selected = themeMode,
							onSelect = { mode -> onEvent(MemoSettingsEvent.OnThemeModeChange(mode)) },
							label = { mode -> themeModeLabel(mode) },
						)
					}
				}
			}
			item(key = "audio") {
				CupertinoSection(
					header = stringResource(R.string.settings_section_audio),
					footer = stringResource(R.string.settings_audio_footer),
				) {
					Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
						CupertinoSegmentedControl(
							options = listOf(
								RecordQuality.LOW,
								RecordQuality.NORMAL,
								RecordQuality.HIGH,
							),
							selected = audioSettings.quality,
							onSelect = { quality ->
								onEvent(MemoSettingsEvent.OnQualityChange(quality))
							},
							label = { quality -> qualityLabel(quality) },
						)
					}
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_encoder),
						detail = audioSettings.encoders.recordedAs.label,
						showChevron = true,
						onClick = { showEncoderSheet = true },
					)
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_microphone),
						detail = microphoneLabel(audioSettings.microphone),
						showChevron = true,
						onClick = { showMicrophoneSheet = true },
					)
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_stereo),
						trailing = {
							CupertinoSwitch(
								checked = audioSettings.enableStereo,
								onCheckedChange = { enabled ->
									onEvent(MemoSettingsEvent.OnStereoChange(enabled))
								},
								modifier = Modifier.testTag("switch_stereo"),
							)
						},
					)
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_skip_silence),
						trailing = {
							CupertinoSwitch(
								checked = audioSettings.skipSilences,
								onCheckedChange = { enabled ->
									onEvent(MemoSettingsEvent.OnSkipSilenceChange(enabled))
								},
								modifier = Modifier.testTag("switch_skip_silence"),
							)
						},
					)
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_pause_on_call),
						trailing = {
							CupertinoSwitch(
								checked = audioSettings.pauseRecordingOnCall,
								onCheckedChange = { enabled ->
									onEvent(MemoSettingsEvent.OnPauseOnCallChange(enabled))
								},
								modifier = Modifier.testTag("switch_pause_on_call"),
							)
						},
					)
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_add_location),
						trailing = {
							CupertinoSwitch(
								checked = audioSettings.addLocationInfoInRecording &&
										locationPermission.isGranted,
								onCheckedChange = { enabled ->
									if (enabled && !locationPermission.isGranted)
										locationPermission.onRequest()
									else onEvent(MemoSettingsEvent.OnAddLocationChange(enabled))
								},
								modifier = Modifier.testTag("switch_add_location"),
							)
						},
					)
				}
			}
			item(key = "recordings") {
				CupertinoSection(
					header = stringResource(R.string.settings_section_recordings),
					footer = if (canChooseFolder) stringResource(R.string.settings_folder_footer)
					else null,
				) {
					CupertinoRow(
						title = stringResource(R.string.settings_file_prefix),
						detail = fileSettings.name,
						showChevron = true,
						onClick = { showPrefixDialog = true },
					)
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_name_format),
						detail = namingFormatExample(fileSettings.format),
						showChevron = true,
						onClick = { showNamingFormatSheet = true },
					)
					CupertinoSeparator()
					CupertinoRow(
						title = stringResource(R.string.settings_stamp_first),
						trailing = {
							CupertinoSwitch(
								checked = fileSettings.stampFirst,
								onCheckedChange = { enabled ->
									onEvent(MemoSettingsEvent.OnStampFirstChange(enabled))
								},
								modifier = Modifier.testTag("switch_stamp_first"),
							)
						},
					)
					if (canChooseFolder) {
						CupertinoSeparator()
						CupertinoRow(
							title = stringResource(R.string.settings_folder),
							detail = folderLabel(fileSettings.folder),
							showChevron = true,
							onClick = { showFolderSheet = true },
						)
					}
				}
			}
			item(key = "about") {
				CupertinoSection(header = stringResource(R.string.settings_section_about)) {
					CupertinoRow(
						title = stringResource(R.string.settings_version),
						detail = versionName,
					)
				}
			}
		}
	}

	if (showEncoderSheet) {
		CupertinoActionSheet(
			title = stringResource(R.string.settings_encoder),
			onDismissRequest = { showEncoderSheet = false },
			cancelText = stringResource(R.string.action_cancel),
			actions = RecordingEncoders.entries.filter { it.isAvailable }.map { encoder ->
				CupertinoDialogAction(
					text = encoder.label,
					isPreferred = encoder == audioSettings.encoders.recordedAs,
					onClick = { onEvent(MemoSettingsEvent.OnEncoderChange(encoder)) },
				)
			},
		)
	}

	if (showMicrophoneSheet) {
		CupertinoActionSheet(
			title = stringResource(R.string.settings_microphone),
			onDismissRequest = { showMicrophoneSheet = false },
			cancelText = stringResource(R.string.action_cancel),
			actions = MicrophoneInput.entries.map { microphone ->
				CupertinoDialogAction(
					text = microphoneLabel(microphone),
					isPreferred = microphone == audioSettings.microphone,
					onClick = { onEvent(MemoSettingsEvent.OnMicrophoneChange(microphone)) },
				)
			},
		)
	}

	if (showNamingFormatSheet) {
		CupertinoActionSheet(
			title = stringResource(R.string.settings_name_format),
			onDismissRequest = { showNamingFormatSheet = false },
			cancelText = stringResource(R.string.action_cancel),
			actions = AudioFileNamingFormat.entries.map { format ->
				CupertinoDialogAction(
					text = namingFormatExample(format),
					isPreferred = format == fileSettings.format,
					onClick = { onEvent(MemoSettingsEvent.OnNamingFormatChange(format)) },
				)
			},
		)
	}

	if (showFolderSheet) {
		CupertinoActionSheet(
			title = stringResource(R.string.settings_folder),
			onDismissRequest = { showFolderSheet = false },
			cancelText = stringResource(R.string.action_cancel),
			actions = RecordingsFolder.entries.map { folder ->
				CupertinoDialogAction(
					text = folderLabel(folder),
					isPreferred = folder == fileSettings.folder,
					onClick = { onEvent(MemoSettingsEvent.OnFolderChange(folder)) },
				)
			},
		)
	}

	if (showLocationAlert) {
		CupertinoAlert(
			title = stringResource(R.string.permission_location_title),
			message = stringResource(R.string.permission_location_blocked_message),
			onDismissRequest = { showLocationAlert = false },
			actions = listOf(
				CupertinoDialogAction(text = stringResource(R.string.action_cancel), onClick = {}),
				CupertinoDialogAction(
					text = stringResource(R.string.action_open_settings),
					onClick = context::openAppSettings,
				),
			),
		)
	}

	if (showPrefixDialog) {
		RenameMemoDialog(
			initialName = fileSettings.name,
			onDismissRequest = { showPrefixDialog = false },
			onConfirm = { prefix -> onEvent(MemoSettingsEvent.OnFilePrefixChange(prefix)) },
		)
	}
}

@Composable
private fun themeModeLabel(mode: AppThemeMode): String = stringResource(
	when (mode) {
		AppThemeMode.SYSTEM -> R.string.settings_theme_system
		AppThemeMode.LIGHT -> R.string.settings_theme_light
		AppThemeMode.DARK -> R.string.settings_theme_dark
	}
)

@Composable
private fun microphoneLabel(microphone: MicrophoneInput): String = stringResource(
	when (microphone) {
		MicrophoneInput.AUTOMATIC -> R.string.settings_microphone_automatic
		MicrophoneInput.PHONE -> R.string.settings_microphone_phone
		MicrophoneInput.HEADSET -> R.string.settings_microphone_headset
		MicrophoneInput.BLUETOOTH -> R.string.settings_microphone_bluetooth
	}
)

/**A format is shown as what it makes of today, that needs no translation*/
private fun namingFormatExample(format: AudioFileNamingFormat): String =
	RecordingFileNames.stamp(format, LocalDateTime.now())

/**The folder's own name, the one a file manager shows, it is not translated*/
private fun folderLabel(folder: RecordingsFolder): String = when (folder) {
	RecordingsFolder.MUSIC -> "Music"
	RecordingsFolder.PODCASTS -> "Podcasts"
}

/**
 * From android 12 recordings always go to the recordings folder. Before it media store keeps
 * audio to a few folders, music or podcasts are the ones left to choose from.
 */
private val canChooseFolder: Boolean
	get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S

@Composable
private fun qualityLabel(quality: RecordQuality): String = stringResource(
	when (quality) {
		RecordQuality.LOW -> R.string.settings_quality_low
		RecordQuality.NORMAL -> R.string.settings_quality_normal
		RecordQuality.HIGH -> R.string.settings_quality_high
	}
)

/**
 * Android 10 lists no Opus encoder for media recorder, a recording in it never starts, so
 * the format is only offered from android 11
 */
private val RecordingEncoders.isAvailable: Boolean
	get() = this != RecordingEncoders.OPTUS || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

/**What the recorder really uses, an Opus setting carried over to android 10 records AAC*/
private val RecordingEncoders.recordedAs: RecordingEncoders
	get() = if (isAvailable) this else RecordingEncoders.ACC

/**Codec names are shown the way a listener would recognise them*/
internal val RecordingEncoders.label: String
	get() = when (this) {
		RecordingEncoders.ACC -> "AAC"
		RecordingEncoders.OPTUS -> "Opus"
		RecordingEncoders.AMR_NB -> "AMR narrow band"
		RecordingEncoders.AMR_WB -> "AMR wide band"
	}
