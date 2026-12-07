package com.guard.nsfwblocker

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs

class NsfwDetector(context: Context) {

    data class Result(
        val wasSkipped: Boolean,
        val isNsfw: Boolean,
        val isHighConfidence: Boolean,
        val pornScore: Float,
        val hentaiScore: Float,
        val sexyScore: Float
    )

    companion object {
        const val INPUT_SIZE = 224
        private const val MODEL_FILE = "nsfw_model.tflite"
        private const val IDX_DRAWINGS = 0
        private const val IDX_HENTAI = 1
        private const val IDX_NEUTRAL = 2
        private const val IDX_PORN = 3
        private const val IDX_SEXY = 4
        private const val SAMPLE_COUNT = 64
    }

    private val interpreter: Interpreter
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(1 * INPUT_SIZE * INPUT_SIZE * 3 * 4)
            .order(ByteOrder.nativeOrder())
    private val pixelBuffer = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val outputBuffer = Array(1) { FloatArray(5) }

    private val lastSamples = IntArray(SAMPLE_COUNT)
    private val currentSamples = IntArray(SAMPLE_COUNT)
    private var hasLastFrame = false

    init {
        val options = Interpreter.Options().apply {
            setNumThreads(2)
            setUseXNNPACK(true)
        }
        interpreter = Interpreter(loadModelFile(context), options)
    }

    private fun loadModelFile(context: Context): MappedByteBuffer {
        context.assets.openFd(MODEL_FILE).use { afd ->
            FileInputStream(afd.fileDescriptor).use { fis ->
                return fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    afd.startOffset,
                    afd.declaredLength
                )
            }
        }
    }

    @Synchronized
    fun resetFrameCache() {
        hasLastFrame = false
    }

    private fun isFrameUnchanged(bitmap224: Bitmap): Boolean {
        var idx = 0
        for (row in 0 until 8) {
            val y = 14 + row * 28
            for (col in 0 until 8) {
                val x = 14 + col * 28
                currentSamples[idx++] = bitmap224.getPixel(x, y)
            }
        }

        if (!hasLastFrame) return false

        var diffPoints = 0
        for (i in 0 until SAMPLE_COUNT) {
            val p1 = lastSamples[i]
            val p2 = currentSamples[i]
            val dr = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
            val dg = abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
            val db = abs((p1 and 0xFF) - (p2 and 0xFF))
            if (dr + dg + db > 22) {
                diffPoints++
                if (diffPoints > 3) return false
            }
        }
        return true
    }

    @Synchronized
    fun classify(bitmap224: Bitmap, strictMode: Boolean, forceInfer: Boolean): Result {
        if (!forceInfer && isFrameUnchanged(bitmap224)) {
            return Result(
                wasSkipped = true,
                isNsfw = false,
                isHighConfidence = false,
                pornScore = 0f,
                hentaiScore = 0f,
                sexyScore = 0f
            )
        }

        System.arraycopy(currentSamples, 0, lastSamples, 0, SAMPLE_COUNT)
        hasLastFrame = true

        bitmap224.getPixels(pixelBuffer, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        inputBuffer.rewind()

        for (pixel in pixelBuffer) {
            val r = ((pixel shr 16) and 0xFF) / 255.0f
            val g = ((pixel shr 8) and 0xFF) / 255.0f
            val b = (pixel and 0xFF) / 255.0f
            inputBuffer.putFloat(r)
            inputBuffer.putFloat(g)
            inputBuffer.putFloat(b)
        }

        outputBuffer[0].fill(0f)
        interpreter.run(inputBuffer, outputBuffer)

        val scores = outputBuffer[0]
        val hentai = scores[IDX_HENTAI]
        val porn = scores[IDX_PORN]
        val sexy = scores[IDX_SEXY]
        val safe = maxOf(scores[IDX_NEUTRAL], scores[IDX_DRAWINGS])

        val highConfidence = porn >= 0.82f || hentai >= 0.85f
        val detected = when {
            highConfidence -> true
            porn >= 0.58f -> true
            hentai >= 0.62f -> true
            strictMode && sexy >= 0.78f && sexy > safe -> true
            else -> false
        }

        return Result(
            wasSkipped = false,
            isNsfw = detected,
            isHighConfidence = highConfidence,
            pornScore = porn,
            hentaiScore = hentai,
            sexyScore = sexy
        )
    }

    fun close() {
        interpreter.close()
    }
}
