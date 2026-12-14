package com.gavinsilas.messagehub.agent

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.*

val ImagePart.uri: Uri get() = "content://mms/part/$id".toUri()
fun Context.reportPreview(sample: Sample) = Diagnostics.get(this).thumbnail(sample)
    ?: sample.parts.firstNotNullOfOrNull { preview(it.uri) }

@OptIn(ExperimentalCoroutinesApi::class)
private val decoding = Dispatchers.IO.limitedParallelism(2)

@Composable
fun SampleImage(sample: Sample, part: ImagePart? = null) {
    val context = LocalContext.current
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, sample, part) {
        value = null
        value = withContext(decoding) {
            val data = if (part == null) Diagnostics.get(context).thumbnail(sample) else context.preview(part.uri)
            data?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
        }
    }
    bitmap?.let { Image(it, "预览", Modifier.fillMaxWidth().heightIn(max = 220.dp)) }
    if (part != null) FileTools(part.uri, part.mime, "部件 ${part.id} · ${part.mime} · 顺序 ${part.order}")
}

private data class Proof(val bytes: FileProof, val format: String) {
    override fun toString() = "$format · ${bytes.size} B\nSHA-256 ${bytes.sha256}"
}

private fun Context.inspect(source: Uri, destination: Uri? = null): Proof {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    contentResolver.openInputStream(source)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    val bytes = contentResolver.openInputStream(source)!!.use { input ->
        if (destination == null) copyAndHash(input)
        else contentResolver.openOutputStream(destination, "wt")!!.use { copyAndHash(input, it) }
    }
    return Proof(bytes, if (bounds.outWidth > 0) "${bounds.outMimeType} · ${bounds.outWidth} × ${bounds.outHeight}"
        else "尺寸未知")
}

@Composable
fun ManualFile() {
    var source by remember { mutableStateOf<Uri?>(null) }
    val choose = rememberLauncherForActivityResult(OpenDocument()) { source = it }
    TextButton(onClick = { choose.launch(arrayOf("image/*")) }) { Text("选取已另存的测试附件并校验") }
    source?.let { FileTools(it, "image/*", "手动选择 · 未关联消息") }
}

@Composable
private fun FileTools(uri: Uri, mime: String, label: String) = key(uri) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var receiver by remember { mutableStateOf<Proof?>(null) }
    var sender by remember { mutableStateOf<Proof?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    fun check(source: Uri, destination: Uri? = null, original: Boolean = false) {
        busy = true
        if (original) sender = null else receiver = null
        status = "正在校验…"
        scope.launch {
            try {
                val proof = withContext(Dispatchers.IO) { context.inspect(source, destination) }
                if (original) sender = proof else receiver = proof
                status = if (destination != null) "已按接收字节导出" else ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = "文件不可读或导出失败，请在原应用下载后重试"
            } finally {
                busy = false
            }
        }
    }
    val export = rememberLauncherForActivityResult(CreateDocument(mime)) { if (it != null) check(uri, it) }
    val compare = rememberLauncherForActivityResult(OpenDocument()) { if (it != null) check(it, original = true) }
    Text(label, style = MaterialTheme.typography.bodySmall)
    Row {
        TextButton(enabled = !busy, onClick = { check(uri) }) { Text("校验 B") }
        TextButton(enabled = !busy, onClick = { export.launch("received-${System.currentTimeMillis()}") }) { Text("导出 B") }
        TextButton(enabled = !busy, onClick = { compare.launch(arrayOf("image/*")) }) { Text("选源文件 A") }
    }
    if (status.isNotBlank()) Text(status)
    SelectionContainer {
        Column {
            receiver?.let { Text("B 接收文件 · $it") }
            sender?.let { Text("A 发送源文件 · $it") }
            receiver?.let { b -> Text(when (sender?.bytes) {
                null -> "源文件未核对"
                b.bytes -> "A = B · 字节一致"
                else -> "A 与 B 不同"
            }) }
        }
    }
}
