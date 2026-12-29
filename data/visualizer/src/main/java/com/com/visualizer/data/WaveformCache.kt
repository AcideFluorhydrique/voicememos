package com.com.visualizer.data

import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

private const val TAG = "WAVEFORM_CACHE"

/**
 * Keeps the decoded points of a recording, a long one takes seconds to decode. They live in
 * the cache of the app, whatever android clears there is decoded again.
 */
internal class WaveformCache(
	private val directory: File,
	private val maxFiles: Int = 300,
) {

	fun contains(key: String): Boolean = File(directory, key).isFile

	fun read(key: String): FloatArray? {
		val file = File(directory, key)
		if (!file.isFile) return null
		return try {
			val points = DataInputStream(file.inputStream().buffered()).use { input ->
				FloatArray((file.length() / Float.SIZE_BYTES).toInt()) { input.readFloat() }
			}
			// the ones opened last are the ones to keep
			file.setLastModified(System.currentTimeMillis())
			points.takeIf { it.isNotEmpty() }
		} catch (e: IOException) {
			Log.w(TAG, "CANNOT READ A SAVED WAVEFORM", e)
			null
		}
	}

	@Synchronized
	fun write(key: String, points: FloatArray) {
		if (points.isEmpty()) return
		val partial = File(directory, "$key.part")
		try {
			directory.mkdirs()
			DataOutputStream(partial.outputStream().buffered()).use { output ->
				points.forEach(output::writeFloat)
			}
			// never leaves half a waveform behind under the real name
			if (!partial.renameTo(File(directory, key))) partial.delete()
			removeOldest()
		} catch (e: IOException) {
			Log.w(TAG, "CANNOT SAVE A WAVEFORM", e)
			partial.delete()
		}
	}

	private fun removeOldest() {
		val files = directory.listFiles().orEmpty()
		if (files.size <= maxFiles) return
		files.sortedBy(File::lastModified)
			.take(files.size - maxFiles)
			.forEach(File::delete)
	}
}
