package io.github.fanfeast.anonpdf.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.icu.text.Transliterator
import io.github.fanfeast.anonpdf.pdf.PdfRasterizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bytedeco.leptonica.global.leptonica.pixDestroy
import org.bytedeco.leptonica.global.leptonica.pixRead
import org.bytedeco.tesseract.TessBaseAPI
import org.bytedeco.tesseract.global.tesseract.PSM_SPARSE_TEXT
import org.bytedeco.tesseract.global.tesseract.RIL_TEXTLINE
import java.io.File

enum class Direction(val label: String, val assets: String, val ocr: String) {
    CHINESE_ENGLISH("Chinese → English", "translate", "chi_tra"),
    ENGLISH_TAMIL("English → Tamil", "tamil", "eng"),
    HINDI_TAMIL("Hindi → Tamil", "hindi", "hin+eng"),
}

/** Reads a page with OCR and paints the translation over it. The PDF is never changed. */
class PageTranslator(private val context: Context, private val direction: Direction) : AutoCloseable {
    private val modelDir = File(context.filesDir, direction.assets)
    private val tessDir = File(context.filesDir, "tessdata")
    private val lock = Mutex()
    private var model: Translator? = null
    private var closed = false

    /** Copies the models and language packs out of the APK, the first time only. */
    private fun unpack() {
        val models = if (direction == Direction.HINDI_TAMIL) listOf(direction.assets, "tamil") else listOf(direction.assets)
        val files = models.flatMap { folder ->
            context.assets.list(folder).orEmpty().map { "$folder/$it" }
        } + direction.ocr.split('+').map { "tessdata/$it.traineddata" }
        for (asset in files) {
            val target = File(context.filesDir, asset)
            if (target.length() > 0) continue
            target.parentFile?.mkdirs()
            val part = File(target.path + ".part")
            context.assets.open(asset).use { input -> part.outputStream().use { input.copyTo(it) } }
            check(part.renameTo(target)) { "Could not unpack ${target.name}" }
        }
    }

    suspend fun translatePage(rasterizer: PdfRasterizer, index: Int, width: Int): Bitmap =
        withContext(Dispatchers.Default) {
            lock.withLock {
                check(!closed)
                unpack()
                val page = rasterizer.renderByWidth(index, OCR_WIDTH).copy(Bitmap.Config.ARGB_8888, true)
                val lines = read(page)
                val translator = model ?: when (direction) {
                    Direction.CHINESE_ENGLISH -> Marian(modelDir)
                    Direction.ENGLISH_TAMIL -> IndicTrans(modelDir, "eng_Latn", "tam_Taml")
                    Direction.HINDI_TAMIL -> Chain(
                        IndicTrans(modelDir, "hin_Deva", "eng_Latn"),
                        IndicTrans(File(context.filesDir, "tamil"), "eng_Latn", "tam_Taml"),
                    )
                }.also { model = it }
                val simplify = Transliterator.getInstance("Traditional-Simplified")
                val canvas = Canvas(page)
                for ((text, box) in lines) {
                    ensureActive()
                    val result = when (direction) {
                        Direction.CHINESE_ENGLISH -> {
                            val joined = text.replace(Regex("(?<=\\p{IsHan})\\s+(?=\\p{IsHan})"), "").trim()
                            if (!joined.contains(Regex("\\p{IsHan}"))) continue
                            GLOSSARY[joined] ?: translator.translate(simplify.transliterate(joined))
                        }
                        Direction.ENGLISH_TAMIL -> {
                            val line = text.trim()
                            // Leave numbers, and codes such as PAN or reference numbers, as they are.
                            val code = !line.contains(' ') && line.any(Char::isDigit)
                            if (code || !line.contains(Regex("[A-Za-z]{3}"))) continue
                            translator.translate(line)
                        }
                        Direction.HINDI_TAMIL -> {
                            val line = text.trim()
                            // Only lines with Hindi letters; numbers and English stay.
                            if (!line.contains(Regex("[\\u0904-\\u0939]"))) continue
                            translator.translate(line)
                        }
                    }
                    paint(canvas, page, box, result)
                }
                Bitmap.createScaledBitmap(page, width, page.height * width / page.width, true)
            }
        }

    private fun read(page: Bitmap): List<Pair<String, Rect>> {
        val picture = File.createTempFile("translate", ".png", context.cacheDir)
        val api = TessBaseAPI()
        try {
            picture.outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }
            check(api.Init(tessDir.absolutePath, direction.ocr) == 0) { "OCR could not start" }
            api.SetPageSegMode(PSM_SPARSE_TEXT)
            val pix = pixRead(picture.absolutePath) ?: error("Could not read the page")
            try {
                api.SetImage(pix)
                check(api.Recognize(null) == 0) { "OCR failed" }
                val lines = mutableListOf<Pair<String, Rect>>()
                val iterator = api.GetIterator() ?: return lines
                do {
                    val pointer = iterator.GetUTF8Text(RIL_TEXTLINE) ?: continue
                    val text = pointer.getString("UTF-8")
                    pointer.deallocate()
                    val l = IntArray(1)
                    val t = IntArray(1)
                    val r = IntArray(1)
                    val b = IntArray(1)
                    if (iterator.BoundingBox(RIL_TEXTLINE, l, t, r, b)) lines += text to Rect(l[0], t[0], r[0], b[0])
                } while (iterator.Next(RIL_TEXTLINE))
                return lines
            } finally {
                pixDestroy(pix)
            }
        } finally {
            api.End()
            api.close()
            picture.delete()
        }
    }

    private fun paint(canvas: Canvas, page: Bitmap, box: Rect, english: String) {
        box.inset(-3, -3)
        val background = page.getPixel(box.left.coerceIn(0, page.width - 1), box.top.coerceIn(0, page.height - 1))
        val fill = Paint().apply { color = background }
        canvas.drawRect(box, fill)
        val light = Color.luminance(background) > 0.4f
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (light) Color.BLACK else Color.WHITE
            textSize = box.height() * 0.75f
        }
        val wide = ink.measureText(english)
        if (wide > box.width()) ink.textSize *= box.width() / wide
        canvas.drawText(english, box.left.toFloat(), box.centerY() - (ink.ascent() + ink.descent()) / 2, ink)
    }

    override fun close() {
        // If a page is mid-translation, leave the model to the garbage collector.
        if (lock.tryLock()) {
            closed = true
            model?.close()
            model = null
            lock.unlock()
        }
    }

    private companion object {
        const val OCR_WIDTH = 2480

        /** Billing terms the model tends to get wrong. Add your own here. */
        val GLOSSARY = mapOf(
            "代行費" to "Management fee",
            "清掃費" to "Cleaning fee",
            "稅拔" to "Excl. tax",
            "稅込" to "Incl. tax",
            "消費稅" to "Consumption tax",
            "代繳服務費用" to "Bill payment fee",
            "基礎費用" to "Basic fee",
            "維護費用" to "Maintenance",
        )
    }
}
