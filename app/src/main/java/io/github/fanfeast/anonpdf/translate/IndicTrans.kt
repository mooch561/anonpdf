package io.github.fanfeast.anonpdf.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer

/** AI4Bharat IndicTrans2, run on the device. [from] and [to] are its language tags. */
class IndicTrans(dir: File, private val from: String, private val to: String) : Translator {
    private val env = OrtEnvironment.getEnvironment()
    private val encoder = env.createSession(File(dir, "encoder_model.onnx").path, OrtSession.SessionOptions())
    private val decoder = env.createSession(File(dir, "decoder_model.onnx").path, OrtSession.SessionOptions())
    private val scores = readPieces(File(dir, "model.SRC").readBytes())
    private val source = readDictionary(File(dir, "dict.SRC.json"))
    private val target = readDictionary(File(dir, "dict.TGT.json")).entries.associate { it.value to it.key }

    override fun translate(text: String): String {
        val words = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .replace(Regex("([,;:!?()\\[\\]\"]|।|\\.$)"), " $1 ").trim().split(Regex("\\s+"))
        val pieces = listOf(from, to) + words.flatMap { bpe("▁$it") }.take(200)
        val input = pieces.map { (source[it] ?: UNKNOWN).toLong() } + END.toLong()
        OnnxTensor.createTensor(env, arrayOf(input.toLongArray())).use { ids ->
            OnnxTensor.createTensor(env, arrayOf(LongArray(input.size) { 1L })).use { mask ->
                encoder.run(mapOf("input_ids" to ids, "attention_mask" to mask)).use { encoded ->
                    return decode(encoded.get("last_hidden_state").get() as OnnxTensor, mask)
                }
            }
        }
    }

    private fun decode(hidden: OnnxTensor, mask: OnnxTensor): String {
        val out = mutableListOf(END.toLong()) // IndicTrans2 starts decoding with </s>.
        while (out.size < 160) {
            val next = OnnxTensor.createTensor(env, arrayOf(out.toLongArray())).use { soFar ->
                val feed = mapOf("input_ids" to soFar, "encoder_hidden_states" to hidden, "encoder_attention_mask" to mask)
                decoder.run(feed, setOf("logits")).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val logits = (result.get(0).value as Array<Array<FloatArray>>)[0].last()
                    logits.indices.maxBy { logits[it] }
                }
            }
            if (next == END) break
            out += next.toLong()
        }
        val raw = out.drop(1).filter { it > UNKNOWN }
            .joinToString("") { target[it.toInt()].orEmpty() }.replace('▁', ' ').trim()
        return (if (to == "tam_Taml") toTamil(raw) else raw).replace(Regex(" +([,.;:!?)\\]])"), "$1").replace(Regex("([(\\[]) +"), "$1")
    }

    /** The model writes Tamil in Devanagari; the two Unicode blocks line up. */
    private fun toTamil(text: String) = buildString {
        for (c in text) {
            when (c.code) {
                0x093C -> Unit
                0x0964, 0x0965 -> append('.')
                in 0x0900..0x097F -> append((c.code + 0x280).toChar())
                else -> append(c)
            }
        }
    }

    /** SentencePiece BPE: keep merging the best ranked adjacent pair. */
    private fun bpe(word: String): List<String> {
        val parts = word.map { it.toString() }.toMutableList()
        while (parts.size > 1) {
            var best = -1
            var score = Float.NEGATIVE_INFINITY
            for (i in 0 until parts.size - 1) {
                val s = scores[parts[i] + parts[i + 1]] ?: continue
                if (s > score) {
                    score = s
                    best = i
                }
            }
            if (best < 0) break
            parts[best] = parts[best] + parts.removeAt(best + 1)
        }
        return parts
    }

    private fun readDictionary(file: File): Map<String, Int> = JSONObject(file.readText()).let { json ->
        json.keys().asSequence().associateWith(json::getInt)
    }

    override fun close() {
        encoder.close()
        decoder.close()
    }

    private companion object {
        const val END = 2
        const val UNKNOWN = 3
    }
}

/** Reads pieces and scores from a SentencePiece model, which is a protobuf. */
internal fun readPieces(bytes: ByteArray): Map<String, Float> {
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

/** Translates with [first], then translates that result with [second]. */
class Chain(private val first: Translator, private val second: Translator) : Translator {
    override fun translate(text: String): String = second.translate(first.translate(text))

    override fun close() {
        first.close()
        second.close()
    }
}
