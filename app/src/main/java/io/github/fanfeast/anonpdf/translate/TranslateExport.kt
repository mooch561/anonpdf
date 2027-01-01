package io.github.fanfeast.anonpdf.translate

import android.content.Context
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.fanfeast.anonpdf.pdf.PdfRasterizer
import io.github.fanfeast.anonpdf.ui.editor.LocalTranslator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Gives the editor its Translate button: convert every page, then "Save as". */
@Composable
fun TranslateExport(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<String?>(null) }
    var ready by rememberSaveable { mutableStateOf<String?>(null) }
    var asking by remember { mutableStateOf<Pair<File, String>?>(null) }
    val save = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf"),
    ) { uri ->
        val source = ready?.let(::File)
        ready = null
        if (uri != null && source != null) {
            scope.launch {
                val saved = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                            source.inputStream().use { it.copyTo(out) }
                        }
                        source.delete()
                    }
                }.isSuccess
                val message = if (saved) "Translated PDF saved" else "Could not save the PDF"
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun start(input: File, name: String, direction: Direction, from: Int, to: Int) {
            if (progress == null) {
                progress = "Starting…"
                scope.launch {
                    try {
                        val suffix = if (direction == Direction.CHINESE_ENGLISH) "english" else "tamil"
                        val output = File(context.cacheDir, "$name-$suffix.pdf")
                        writeTranslation(context, input, output, direction, from, to) { progress = it }
                        ready = output.absolutePath
                        save.launch(output.name)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Toast.makeText(context, "Translation failed: ${t.message}", Toast.LENGTH_LONG).show()
                    } finally {
                        progress = null
                    }
                }
            }
    }

    CompositionLocalProvider(
        LocalTranslator provides { input: File, name: String -> asking = input to name },
        content = content,
    )

    asking?.let { (input, name) ->
        var from by remember { mutableStateOf("") }
        var to by remember { mutableStateOf("") }
        val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
        AlertDialog(
            onDismissRequest = { asking = null },
            confirmButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } },
            title = { Text("Translate") },
            text = {
                Column {
                    OutlinedTextField(from, { from = it }, label = { Text("From page (blank: first)") }, keyboardOptions = numbers)
                    OutlinedTextField(to, { to = it }, label = { Text("To page (blank: last)") }, keyboardOptions = numbers)
                    for (direction in Direction.entries) {
                        TextButton(onClick = {
                            asking = null
                            start(input, name, direction, from.toIntOrNull() ?: 1, to.toIntOrNull() ?: Int.MAX_VALUE)
                        }) { Text(direction.label) }
                    }
                }
            },
        )
    }

    progress?.let {
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text("Translating") },
            text = { Text(it) },
        )
    }
}

private suspend fun writeTranslation(
    context: Context,
    input: File,
    output: File,
    direction: Direction,
    from: Int,
    to: Int,
    report: (String) -> Unit,
) {
    PdfRasterizer.open(input).use { rasterizer ->
        PageTranslator(context.applicationContext, direction).use { translator ->
            val document = PdfDocument()
            try {
                val pages = (from.coerceAtLeast(1) - 1) until to.coerceAtMost(rasterizer.pageCount)
                require(!pages.isEmpty()) { "No pages in that range" }
                for (index in pages) {
                    report("Page ${index + 1} (up to ${pages.last + 1})")
                    val size = rasterizer.pageSize(index)
                    val picture = translator.translatePage(rasterizer, index, 1654)
                    val width = size.width.toInt()
                    val height = size.height.toInt()
                    val page = document.startPage(PdfDocument.PageInfo.Builder(width, height, index - pages.first + 1).create())
                    val area = RectF(0f, 0f, size.width, size.height)
                    page.canvas.drawBitmap(picture, null, area, Paint(Paint.FILTER_BITMAP_FLAG))
                    document.finishPage(page)
                }
                withContext(Dispatchers.IO) { output.outputStream().use(document::writeTo) }
            } finally {
                document.close()
            }
        }
    }
}
