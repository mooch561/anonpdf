package io.github.fanfeast.anonpdf.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer

/** OPUS-MT Chinese to English, run on the device with ONNX Runtime. */
class Marian(dir: File) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val encoder = env.createSession(File(dir, ENCODER).path, OrtSession.SessionOptions())
    private val decoder = env.createSession(File(dir, DECODER).path, OrtSession.SessionOptions())
    private val scores = readSentencePiece(File(dir, SPM).readBytes())
    private val ids: Map<String, Int> = JSONObject(File(dir, VOCAB).readText()).let { json ->
        json.keys().asSequence().associateWith(json::getInt)
    }
    private val words = ids.entries.associate { it.value to it.key }
    private val end = ids.getValue("</s>")
    private val pad = ids.getValue("<pad>")
    private val unknown = ids.getValue("<unk>")

    fun translate(text: String): String {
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

    /** Reads pieces and scores from a .spm file, which is a protobuf. */
    private fun readSentencePiece(bytes: ByteArray): Map<String, Float> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun varint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                val b = buffer.get().toInt()
                value = value or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return value
                shift += 7
            }
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> buffer.position(buffer.position() + 8)
                2 -> varint().toInt().let { buffer.position(buffer.position() + it) }
                5 -> buffer.position(buffer.position() + 4)
                else -> error("Bad tokenizer file")
            }
        }
        val pieces = HashMap<String, Float>()
        while (buffer.hasRemaining()) {
            val tag = varint().toInt()
            if (tag != 0x0A) {
                skip(tag and 7)
                continue
            }
            val stop = varint().toInt() + buffer.position()
            var piece = ""
            var score = 0f
            while (buffer.position() < stop) {
                when (val inner = varint().toInt()) {
                    0x0A -> piece = ByteArray(varint().toInt()).also { buffer.get(it) }.decodeToString()
                    0x15 -> score = buffer.float
                    else -> skip(inner and 7)
                }
            }
            pieces[piece] = score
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
        val FILES = listOf(ENCODER, DECODER, SPM, VOCAB)
    }
}
