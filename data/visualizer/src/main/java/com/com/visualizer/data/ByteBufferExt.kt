package com.com.visualizer.data

import java.nio.ByteBuffer

internal fun ByteBuffer.readMonoFrame(encoding: PcmSampleEncoding, channelCount: Int): Double {
	var mono = 0.0
	repeat(channelCount) {
		val sample = when (encoding) {
			PcmSampleEncoding.UNSIGNED_8 -> ((get().toInt() and 0xff) - 128) / 128.0
			PcmSampleEncoding.SIGNED_16 -> short / 32_768.0
			PcmSampleEncoding.SIGNED_24 -> {
				val value = (get().toInt() and 0xff) or
						((get().toInt() and 0xff) shl 8) or
						((get().toInt() and 0xff) shl 16)
				((value shl 8) shr 8) / 8_388_608.0
			}

			PcmSampleEncoding.SIGNED_32 -> int / 2_147_483_648.0
			PcmSampleEncoding.FLOAT_32 -> float.toDouble().let {
				if (it.isFinite()) it.coerceIn(-1.0, 1.0) else 0.0
			}
		}
		mono += sample
	}
	return mono / channelCount
}
