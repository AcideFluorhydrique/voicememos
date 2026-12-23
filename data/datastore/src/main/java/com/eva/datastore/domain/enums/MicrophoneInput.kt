package com.eva.datastore.domain.enums

/**
 * The microphone to record with. A kind of microphone and not one device, android gives a
 * device a new id each time it is plugged in. When none of the kind is connected android
 * picks the microphone, as it does for [AUTOMATIC].
 */
enum class MicrophoneInput {
	AUTOMATIC,
	PHONE,
	HEADSET,
	BLUETOOTH,
}
