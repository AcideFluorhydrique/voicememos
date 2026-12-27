package com.eva.recordings.data.utils

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**Reads once at the start and again after everything that changes under [uri]*/
internal fun <T> ContentResolver.readOnChange(uri: Uri, read: suspend () -> T): Flow<T> =
	callbackFlow {
		val observer = object : ContentObserver(null) {
			override fun onChange(selfChange: Boolean) {
				trySend(Unit)
			}
		}
		registerContentObserver(uri, true, observer)
		trySend(Unit)
		awaitClose { unregisterContentObserver(observer) }
	}.readLatest(read = read).flowOn(Dispatchers.IO)

/**
 * One read at a time, saving a recording signals several changes at once and with a read
 * running for each an older result could come in last and stay. Signals that arrive during a
 * read lead to a single one after it.
 *
 * Android at times signals a change before a query gives it, so once it has been quiet for
 * [settleTime] there is one more read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> Flow<Unit>.readLatest(
	settleTime: Duration = 1.seconds,
	read: suspend () -> T,
): Flow<T> = transformLatest {
	emit(Unit)
	delay(settleTime)
	emit(Unit)
}
	.conflate()
	.map { read() }
	.distinctUntilChanged()
