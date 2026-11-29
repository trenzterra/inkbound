package com.onyxnotes.transcriber

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer

/** The two speaker models, run with ONNX Runtime on the CPU. */
class OnnxSpeakerModels(segmentationFile: File, embeddingFile: File, threads: Int) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private fun options(threads: Int) = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val seg = env.createSession(segmentationFile.path, options(threads))
    private val emb = env.createSession(embeddingFile.path, options(threads))
    private val segInput = seg.inputNames.first()
    private val embInput = emb.inputNames.first()

    val segmentation = SegmentationModel { window ->
        OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, 1, window.size.toLong())).use { x ->
            seg.run(mapOf(segInput to x)).use { r ->
                @Suppress("UNCHECKED_CAST")
                (r[0].value as Array<Array<FloatArray>>)[0]
            }
        }
    }

    val embedding = EmbeddingModel { feats ->
        val t = feats.size
        val flat = FloatArray(t * Fbank.BANDS)
        for (i in 0 until t) System.arraycopy(feats[i], 0, flat, i * Fbank.BANDS, Fbank.BANDS)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(1, t.toLong(), Fbank.BANDS.toLong())).use { x ->
            emb.run(mapOf(embInput to x)).use { r ->
                @Suppress("UNCHECKED_CAST")
                (r[0].value as Array<FloatArray>)[0]
            }
        }
    }

    override fun close() { seg.close(); emb.close() }
}
