package io.github.fanfeast.anonpdf.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/** One translation model. */
interface Translator : AutoCloseable {
    fun translate(text: String): String
}

/** OPUS-MT Chinese to English, run on the device with ONNX Runtime. */
class Marian(dir: File) : Translator {
    private val env = OrtEnvironment.getEnvironment()
    private val encoder = env.createSession(File(dir, ENCODER).path, OrtSession.SessionOptions())
    private val decoder = env.createSession(File(dir, DECODER).path, OrtSession.SessionOptions())
    private val scores = readPieces(File(dir, SPM).readBytes())
    private val ids: Map<String, Int> = JSONObject(File(dir, VOCAB).readText()).let { json ->
        json.keys().asSequence().associateWith(json::getInt)
    }
    private val words = ids.entries.associate { it.value to it.key }
    private val end = ids.getValue("</s>")
    private val pad = ids.getValue("<pad>")
    private val unknown = ids.getValue("<unk>")

    override fun translate(text: String): String {
        val input = tokenize(text).take(200).map { (ids[it] ?: unknown).toLong() } + end.toLong()
        val mask = arrayOf(LongArray(input.size) { 1L })
        OnnxTensor.createTensor(env, arrayOf(input.toLongArray())).use { inputIds ->
            OnnxTensor.createTensor(env, mask).use { attention ->
                encoder.run(mapOf("input_ids" to inputIds, "attention_mask" to attention)).use { encoded ->
                    val hidden = encoded.get(0) as OnnxTensor
                    val out = mutableListOf(pad.toLong())
                    // Greedy decoding without a cache: fine for the short lines on a page.
                    while (out.size < 120) {
                        val next = OnnxTensor.createTensor(env, arrayOf(out.toLongArray())).use { soFar ->
                            decoder.run(
                                mapOf(
                                    "input_ids" to soFar,
                                    "encoder_hidden_states" to hidden,
                                    "encoder_attention_mask" to attention,
                                ),
                            ).use { result ->
                                @Suppress("UNCHECKED_CAST")
                                val logits = (result.get(0).value as Array<Array<FloatArray>>)[0].last()
                                logits.indices.filter { it != pad }.maxBy { logits[it] }
                            }
                        }
                        if (next == end) break
                        out += next.toLong()
                    }
                    return out.drop(1).joinToString("") { words[it.toInt()].orEmpty() }
                        .replace('▁', ' ').trim()
                }
            }
        }
    }

    /** SentencePiece unigram segmentation: the highest scoring split. */
    private fun tokenize(text: String): List<String> {
        val s = "▁" + Normalizer.normalize(text, Normalizer.Form.NFKC).trim().replace(Regex("\\s+"), "▁")
        val best = FloatArray(s.length + 1) { Float.NEGATIVE_INFINITY }.also { it[0] = 0f }
        val from = IntArray(s.length + 1)
        for (stop in 1..s.length) {
            for (start in maxOf(0, stop - 32) until stop) {
                val score = scores[s.substring(start, stop)]
                    ?: if (stop - start == 1) -20f else continue
                if (best[start] + score > best[stop]) {
                    best[stop] = best[start] + score
                    from[stop] = start
                }
            }
        }
        val pieces = ArrayDeque<String>()
        var stop = s.length
        while (stop > 0) {
            pieces.addFirst(s.substring(from[stop], stop))
            stop = from[stop]
        }
        return pieces
    }

    override fun close() {
        encoder.close()
        decoder.close()
    }

    companion object {
        const val ENCODER = "encoder_model_quantized.onnx"
        const val DECODER = "decoder_model_quantized.onnx"
        const val SPM = "source.spm"
        const val VOCAB = "vocab.json"
    }
}
