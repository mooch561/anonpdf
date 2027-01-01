package io.github.fanfeast.anonpdf.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.icu.text.Transliterator
import android.net.Uri
import android.provider.OpenableColumns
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

/** Reads a page's Chinese with OCR and paints English over it. The PDF is never changed. */
class PageTranslator(private val context: Context) : AutoCloseable {
    private val modelDir = File(context.filesDir, "translate").apply { mkdirs() }
    private val tessDir = File(context.filesDir, "tessdata")
    private val lock = Mutex()
    private var model: Marian? = null
    private var closed = false

    /** What still has to be added before translation can work, or null. */
    fun missing(): String? {
        val files = Marian.FILES.filterNot { File(modelDir, it).length() > 0 }
        return when {
            files.isNotEmpty() -> "Pick these model files: ${files.joinToString()}"
            language() == null -> "Add the chi_tra (or chi_sim) language pack in the OCR tool"
            else -> null
        }
    }

    private fun language() = listOf("chi_tra", "chi_sim").filter { File(tessDir, "$it.traineddata").isFile }
        .takeIf { it.isNotEmpty() }?.joinToString("+")

    suspend fun importModel(uris: List<Uri>) = withContext(Dispatchers.IO) {
        for (uri in uris) {
            val name = context.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
            if (name !in Marian.FILES) continue
            val part = File(modelDir, "$name.part")
            context.contentResolver.openInputStream(uri)?.use { input ->
                part.outputStream().use { input.copyTo(it) }
                part.renameTo(File(modelDir, name!!))
            }
        }
    }

    suspend fun translatePage(rasterizer: PdfRasterizer, index: Int, width: Int): Bitmap =
        withContext(Dispatchers.Default) {
            lock.withLock {
                check(!closed)
                val page = rasterizer.renderByWidth(index, OCR_WIDTH).copy(Bitmap.Config.ARGB_8888, true)
                val lines = read(page)
                val marian = model ?: Marian(modelDir).also { model = it }
                val simplify = Transliterator.getInstance("Traditional-Simplified")
                val canvas = Canvas(page)
                for ((text, box) in lines) {
                    ensureActive()
                    val joined = text.replace(Regex("(?<=\\p{IsHan})\\s+(?=\\p{IsHan})"), "").trim()
                    if (!joined.contains(Regex("\\p{IsHan}"))) continue
                    paint(canvas, page, box, GLOSSARY[joined] ?: marian.translate(simplify.transliterate(joined)))
                }
                Bitmap.createScaledBitmap(page, width, page.height * width / page.width, true)
            }
        }

    private fun read(page: Bitmap): List<Pair<String, Rect>> {
        val picture = File.createTempFile("translate", ".png", context.cacheDir)
        val api = TessBaseAPI()
        try {
            picture.outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }
            check(api.Init(tessDir.absolutePath, language()) == 0) { "OCR could not start" }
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
