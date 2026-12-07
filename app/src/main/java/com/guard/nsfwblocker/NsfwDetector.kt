package com.guard.nsfwblocker

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class NsfwDetector(context: Context) {

    data class Result(
        val isNsfw: Boolean,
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
        private const val INV_255 = 1.0f / 255.0f
    }

    private val interpreter: Interpreter
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(1 * INPUT_SIZE * INPUT_SIZE * 3 * 4)
            .order(ByteOrder.nativeOrder())
    private val inputFloatBuffer = inputBuffer.asFloatBuffer()
    private val floatArray = FloatArray(INPUT_SIZE * INPUT_SIZE * 3)
    private val pixelBuffer = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val outputBuffer = Array(1) { FloatArray(5) }

    init {
        val modelBuffer = loadModelFile(context)
        interpreter = try {
            val options = Interpreter.Options().apply {
                setNumThreads(4)
                setUseXNNPACK(true)
            }
            Interpreter(modelBuffer, options)
        } catch (_: Throwable) {
            modelBuffer.rewind()
            val fallback = Interpreter.Options().apply {
                setNumThreads(4)
            }
            Interpreter(modelBuffer, fallback)
        }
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
    fun classifyCrop224(bitmap224: Bitmap, strictMode: Boolean): Result {
        bitmap224.getPixels(pixelBuffer, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

        var fIdx = 0
        for (i in pixelBuffer.indices) {
            val p = pixelBuffer[i]
            floatArray[fIdx++] = ((p shr 16) and 0xFF) * INV_255
            floatArray[fIdx++] = ((p shr 8) and 0xFF) * INV_255
            floatArray[fIdx++] = (p and 0xFF) * INV_255
        }

        inputFloatBuffer.rewind()
        inputFloatBuffer.put(floatArray)
        inputBuffer.rewind()

        outputBuffer[0].fill(0f)
        interpreter.run(inputBuffer, outputBuffer)

        val scores = outputBuffer[0]
        val hentai = scores[IDX_HENTAI]
        val porn = scores[IDX_PORN]
        val sexy = scores[IDX_SEXY]
        val safe = maxOf(scores[IDX_NEUTRAL], scores[IDX_DRAWINGS])

        val detected = when {
            porn >= 0.50f -> true
            hentai >= 0.55f -> true
            (porn + sexy >= 0.72f && porn >= 0.30f) -> true
            strictMode && sexy >= 0.74f && sexy > safe -> true
            else -> false
        }

        return Result(
            isNsfw = detected,
            pornScore = porn,
            hentaiScore = hentai,
            sexyScore = sexy
        )
    }

    fun close() {
        interpreter.close()
    }
}
