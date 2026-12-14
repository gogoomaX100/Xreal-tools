package com.raphael.handmouse.replay

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * 디코딩 없이 H.265 원본 패킷을 RAM에 최근 3분치만 유지하다가,
 * 요청 시 키프레임(IDR)부터 순서대로 MP4 파일로 덤프하는 링 버퍼.
 */
class H265CircularBuffer(
    private val maxDurationUs: Long = 180_000_000L // 기본 180초 (3분)
) {
    data class EncodedFrame(
        val data: ByteArray,
        val presentationTimeUs: Long,
        val flags: Int
    ) {
        val isKeyFrame: Boolean
            get() = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
    }

    private val frames = ArrayDeque<EncodedFrame>()
    private val lock = Any()
    private var videoFormat: MediaFormat? = null

    fun setVideoFormat(format: MediaFormat) {
        synchronized(lock) {
            videoFormat = format
        }
    }

    fun pushFrame(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return

        val copy = ByteArray(info.size)
        val dup = buffer.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        dup.get(copy)

        synchronized(lock) {
            frames.addLast(EncodedFrame(copy, info.presentationTimeUs, info.flags))
            trimOldFrames(info.presentationTimeUs)
        }
    }

    private fun trimOldFrames(latestPtsUs: Long) {
        val cutoff = latestPtsUs - maxDurationUs
        while (frames.size > 1 && frames.first().presentationTimeUs < cutoff) {
            frames.removeFirst()
        }
        while (frames.isNotEmpty() && !frames.first().isKeyFrame) {
            frames.removeFirst()
        }
    }

    /**
     * 현재 버퍼에 쌓인 영상을 MP4로 저장.
     * 반드시 백그라운드 스레드에서 호출할 것.
     */
    fun dumpToMp4(outputFile: File): Boolean {
        val snapshot: List<EncodedFrame>
        val format: MediaFormat

        synchronized(lock) {
            format = videoFormat ?: return false
            if (frames.isEmpty()) return false
            snapshot = frames.toList()
        }

        val firstKeyIndex = snapshot.indexOfFirst { it.isKeyFrame }
        if (firstKeyIndex < 0) return false

        var muxer: MediaMuxer? = null
        return try {
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackIndex = muxer.addTrack(format)
            muxer.start()

            val basePts = snapshot[firstKeyIndex].presentationTimeUs
            val info = MediaCodec.BufferInfo()

            for (i in firstKeyIndex until snapshot.size) {
                val frame = snapshot[i]
                val byteBuf = ByteBuffer.wrap(frame.data)
                info.offset = 0
                info.size = frame.data.size
                info.presentationTimeUs = (frame.presentationTimeUs - basePts).coerceAtLeast(0L)
                info.flags = frame.flags
                muxer.writeSampleData(trackIndex, byteBuf, info)
            }
            muxer.stop()
            true
        } catch (e: Exception) {
            outputFile.delete()
            false
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
        }
    }
}
