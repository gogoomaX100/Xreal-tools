package com.raphael.handmouse.replay

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.raphael.handmouse.capture.HevcNal
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * 실시간 디코딩/트래킹 없이 카메라 원본 패킷(HEVC 또는 MJPEG)을 RAM에 최근 3분치만 유지하다가,
 * 저장 요청 시 표준 MP4 파일로 덤프하는 초경량 링 버퍼.
 */
class H265CircularBuffer(
    private val maxDurationUs: Long = 180_000_000L, // 180초 (3분)
    private val maxBufferBytes: Long = 260L * 1024 * 1024 // RAM 보호 상한 (260MB)
) {
    private enum class StreamMode { NONE, HEVC, MJPEG }

    private data class BufferedFrame(
        val data: ByteArray,
        val ptsUs: Long,
        val isKeyFrame: Boolean
    )

    private val frames = ArrayDeque<BufferedFrame>()
    private val lock = Any()

    private var mode = StreamMode.NONE
    private var totalBytes = 0L
    private var hevcCsd0: ByteArray? = null
    private var lastMjpegAcceptedUs = 0L

    fun clear() {
        synchronized(lock) {
            frames.clear()
            totalBytes = 0L
            hevcCsd0 = null
            mode = StreamMode.NONE
            lastMjpegAcceptedUs = 0L
        }
    }

    fun getBufferedSeconds(): Int {
        synchronized(lock) {
            if (frames.size < 2) return 0
            val diffUs = frames.last().ptsUs - frames.first().ptsUs
            return (diffUs / 1_000_000L).toInt().coerceAtLeast(0)
        }
    }

    /**
     * HEVC(0x10) 원본 Access Unit을 디코딩 없이 그대로 링 버퍼에 적재.
     */
    fun pushHevcAccessUnit(data: ByteArray, hevcNal: HevcNal, ptsUs: Long) {
        val slices = hevcNal.processAccessUnit(data)
        val csd0 = hevcNal.currentCsd0()
        if (slices.isEmpty()) return

        var isKey = false
        val merged: ByteArray = if (slices.size == 1) {
            isKey = isIdrSlice(slices[0])
            slices[0]
        } else {
            val out = ByteArrayOutputStream(data.size)
            for (nal in slices) {
                if (isIdrSlice(nal)) isKey = true
                out.write(nal)
            }
            out.toByteArray()
        }

        synchronized(lock) {
            if (mode != StreamMode.HEVC) {
                frames.clear()
                totalBytes = 0L
                mode = StreamMode.HEVC
            }
            if (csd0 != null) {
                hevcCsd0 = csd0
            }
            addFrameLocked(BufferedFrame(merged, ptsUs, isKey), trimToKeyFrame = true)
        }
    }

    /**
     * MJPEG(0x06) 모드일 경우 원본 JPEG 프레임을 디코딩 없이 링 버퍼에 적재 (최대 24fps 제한).
     */
    fun pushMjpegFrame(jpegData: ByteArray, ptsUs: Long) {
        if (jpegData.isEmpty()) return
        synchronized(lock) {
            if (mode != StreamMode.MJPEG) {
                frames.clear()
                totalBytes = 0L
                mode = StreamMode.MJPEG
            }
            if (lastMjpegAcceptedUs > 0L && (ptsUs - lastMjpegAcceptedUs) < 41_000L) {
                return
            }
            lastMjpegAcceptedUs = ptsUs
            addFrameLocked(BufferedFrame(jpegData.copyOf(), ptsUs, true), trimToKeyFrame = false)
        }
    }

    private fun addFrameLocked(frame: BufferedFrame, trimToKeyFrame: Boolean) {
        frames.addLast(frame)
        totalBytes += frame.data.size

        val cutoffUs = frame.ptsUs - maxDurationUs
        while (frames.size > 1 && (frames.first().ptsUs < cutoffUs || totalBytes > maxBufferBytes)) {
            val removed = frames.removeFirst()
            totalBytes -= removed.data.size
        }
        if (trimToKeyFrame) {
            while (frames.size > 1 && !frames.first().isKeyFrame) {
                val removed = frames.removeFirst()
                totalBytes -= removed.data.size
            }
        }
    }

    /**
     * 현재 버퍼에 담긴 최근 최대 3분 영상을 MP4 파일로 저장. (백그라운드 스레드 전용)
     */
    fun dumpToMp4(outputFile: File): Boolean {
        val currentMode: StreamMode
        val snapshot: List<BufferedFrame>
        val csd0Copy: ByteArray?

        synchronized(lock) {
            currentMode = mode
            if (frames.isEmpty()) return false
            snapshot = frames.toList()
            csd0Copy = hevcCsd0?.copyOf()
        }

        return when (currentMode) {
            StreamMode.HEVC -> dumpHevcToMp4(outputFile, snapshot, csd0Copy)
            StreamMode.MJPEG -> dumpMjpegToMp4(outputFile, snapshot)
            StreamMode.NONE -> false
        }
    }

    private fun dumpHevcToMp4(
        outputFile: File,
        snapshot: List<BufferedFrame>,
        csd0: ByteArray?
    ): Boolean {
        if (csd0 == null) return false
        val firstKeyIdx = snapshot.indexOfFirst { it.isKeyFrame }
        if (firstKeyIdx < 0) return false

        var muxer: MediaMuxer? = null
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 2048, 1512)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))

            val mp4Muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mp4Muxer
            val trackIdx = mp4Muxer.addTrack(format)
            mp4Muxer.start()

            val basePts = snapshot[firstKeyIdx].ptsUs
            val info = MediaCodec.BufferInfo()

            for (i in firstKeyIdx until snapshot.size) {
                val frame = snapshot[i]
                val buf = ByteBuffer.wrap(frame.data)
                info.offset = 0
                info.size = frame.data.size
                info.presentationTimeUs = (frame.ptsUs - basePts).coerceAtLeast(0L)
                info.flags = if (frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                mp4Muxer.writeSampleData(trackIdx, buf, info)
            }
            mp4Muxer.stop()
            true
        } catch (e: Exception) {
            Log.e(TAG, "HEVC MP4 덤프 실패: ${e.message}", e)
            outputFile.delete()
            false
        } finally {
            runCatching { muxer?.release() }
        }
    }

    private fun dumpMjpegToMp4(outputFile: File, snapshot: List<BufferedFrame>): Boolean {
        val firstBmp = BitmapFactory.decodeByteArray(snapshot[0].data, 0, snapshot[0].data.size)
            ?: return false
        val width = (firstBmp.width and -16).coerceAtLeast(320)
        val height = (firstBmp.height and -16).coerceAtLeast(240)
        firstBmp.recycle()

        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 24)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = codec
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = codec.createInputSurface()
            codec.start()

            val mp4Muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mp4Muxer
            var trackIdx = -1
            var muxerStarted = false
            val bufferInfo = MediaCodec.BufferInfo()
            val dstRect = Rect(0, 0, width, height)

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    codec.signalEndOfInputStream()
                }
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            trackIdx = mp4Muxer.addTrack(codec.outputFormat)
                            mp4Muxer.start()
                            muxerStarted = true
                        }
                    } else if (outIdx >= 0) {
                        val encodedData = codec.getOutputBuffer(outIdx)
                        if (encodedData != null && bufferInfo.size > 0 && muxerStarted &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            mp4Muxer.writeSampleData(trackIdx, encodedData, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            for (frame in snapshot) {
                val bmp = BitmapFactory.decodeByteArray(frame.data, 0, frame.data.size) ?: continue
                val canvas = inputSurface.lockCanvas(null)
                canvas.drawBitmap(bmp, null, dstRect, null)
                inputSurface.unlockCanvasAndPost(canvas)
                bmp.recycle()
                drainEncoder(false)
            }
            drainEncoder(true)
            if (muxerStarted) mp4Muxer.stop()
            muxerStarted
        } catch (e: Exception) {
            Log.e(TAG, "MJPEG MP4 변환 실패: ${e.message}", e)
            outputFile.delete()
            false
        } finally {
            runCatching { encoder?.stop(); encoder?.release() }
            runCatching { muxer?.release() }
        }
    }

    private fun isIdrSlice(nal: ByteArray): Boolean {
        if (nal.size < 5) return false
        val typeIdx = if (nal[2] == 1.toByte()) 3 else 4
        if (typeIdx >= nal.size) return false
        val type = HevcNal.nalType(nal[typeIdx])
        return type == HevcNal.TYPE_IDR_W_RADL || type == HevcNal.TYPE_IDR_N_LP || type == 21
    }

    companion object {
        private const val TAG = "H265CircularBuffer"
    }
}
