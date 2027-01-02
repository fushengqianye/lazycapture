package com.example.lazycapture

import android.Manifest
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.graphics.Typeface
import android.text.InputType
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    companion object {
        /** 默认 PDF 名字，导出时会自动接上时间戳：形如 "#D6ECF0 214, 236, 240-20270101-101530.pdf" */
        private const val DEFAULT_PDF_NAME = "#D6ECF0 214, 236, 240"
    }

    private lateinit var previewView: PreviewView
    private lateinit var statusView: TextView
    private lateinit var btnShot: Button
    private lateinit var btnAuto: Button
    private lateinit var btnShare: Button
    private lateinit var btnClear: Button
    private lateinit var btnPdf: Button
    private lateinit var versionView: TextView

    private var pendingAutoClear = false
    private var clearTick: Runnable? = null

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var auto = false
    private var busy = false
    private var lastSaved: File? = null

    private val batchDir: File by lazy {
        File(filesDir, "batch").apply { mkdirs() }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera() else statusView.text = "没有相机权限"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
        updateStatus("准备中")
    }

    override fun onResume() {
        super.onResume()
        // 从分享目标 App 回来时，自动清理刚发出去的这批图
        if (pendingAutoClear) {
            pendingAutoClear = false
            startAutoClearCountdown()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): ViewGroup {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 取景框留一圈边：不贴着屏幕边，画面也用「完整显示」而不是裁剪填满
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        root.addView(
            previewView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { setMargins(dp(12), dp(12), dp(12), dp(6)) }
        )

        statusView = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(16, 8, 16, 8)
        }
        root.addView(statusView)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        btnShot = Button(this).apply {
            text = "拍一张"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setOnClickListener { takeShot() }
        }
        btnAuto = Button(this).apply {
            text = "连续抓取"
            setOnClickListener { if (auto) stopAuto() else startAuto() }
        }
        btnShare = Button(this).apply {
            text = "一键发送"
            setOnClickListener { shareBatch() }
        }
        btnClear = Button(this).apply {
            text = "清空"
            setOnClickListener { clearBatch() }
        }

        btnPdf = Button(this).apply {
            text = "导出PDF"
            setOnClickListener { exportPdf() }
        }

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val shotLp = LinearLayout.LayoutParams(0, dp(96), 1.35f).apply {
            setMargins(dp(6), dp(6), dp(4), dp(2))
        }
        row.addView(btnShot, shotLp)
        row.addView(
            btnAuto,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), dp(6), dp(6), dp(2))
            }
        )
        listOf(btnShare, btnPdf, btnClear).forEach {
            row2.addView(
                it,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), dp(2), dp(4), dp(6))
                }
            )
        }
        root.addView(row)
        root.addView(row2)

        versionView = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(8, 6, 8, 6)
            setTextColor(Color.GRAY)
            text = "v${BuildConfig.VERSION_NAME}"
        }
        root.addView(versionView)
        return root
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()

            val selector = CameraSelector.Builder().addCameraFilter { infos ->
                val ext = infos.filter {
                    it.lensFacing == CameraSelector.LENS_FACING_EXTERNAL
                }
                if (ext.isNotEmpty()) ext else infos.toMutableList()
            }.build()

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this,
                    selector,
                    preview,
                    imageCapture
                )
                updateStatus("摄像头已连接")
            } catch (e: Exception) {
                updateStatus("绑定失败：${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takeShot() {
        if (clearTick != null) cancelAutoClear(quiet = true)
        val cap = imageCapture
        if (cap == null) {
            updateStatus("摄像头还没准备好")
            return
        }
        if (busy) return
        busy = true

        val file = File(batchDir, "page_${System.currentTimeMillis()}.jpg")
        val opts = ImageCapture.OutputFileOptions.Builder(file).build()

        cap.takePicture(opts, executor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                val duplicate = lastSaved?.let { isSimilar(file, it) } ?: false
                if (duplicate) {
                    file.delete()
                    runOnUiThread {
                        busy = false
                        updateStatus("画面未变化，已跳过")
                    }
                } else {
                    lastSaved = file
                    runOnUiThread {
                        busy = false
                        updateStatus("已抓取")
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread {
                    busy = false
                    updateStatus("拍照失败：${exception.message}")
                }
            }
        })
    }

    private fun startAuto() {
        auto = true
        btnAuto.text = "停止连续"
        autoLoop()
    }

    private fun stopAuto() {
        auto = false
        btnAuto.text = "连续抓取"
        handler.removeCallbacksAndMessages(null)
        updateStatus("已停止")
    }

    private fun autoLoop() {
        if (!auto) return
        takeShot()
        handler.postDelayed({ autoLoop() }, 2500)
    }

    private fun shareBatch() {
        val files = batchDir.listFiles()
            ?.filter { it.extension.equals("jpg", true) }
            ?.sortedBy { it.name }
            ?: emptyList()

        if (files.isEmpty()) {
            updateStatus("还没有图片")
            return
        }

        val uris = ArrayList<Uri>()
        files.forEach {
            uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", it))
        }

        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/jpeg"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            // 不带任何附带文字，文案由用户在目标 App 里自己写
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        startActivity(Intent.createChooser(intent, "发送图片"))
        // 分享出去后，等用户回到本 App 时自动清理这批图片（临期可撤销）
        pendingAutoClear = true
    }

    /** 把整批图片按顺序排成 A4 多页 PDF，存一份到「下载」，并直接弹出分享。 */
    private fun exportPdf() {
        val files = batchDir.listFiles()
            ?.filter { it.extension.equals("jpg", true) }
            ?.sortedBy { it.name }
            ?: emptyList()
        if (files.isEmpty()) {
            updateStatus("还没有图片")
            return
        }
        askPdfName(files)
    }

    /** 导出前先问名字：可以直接输入，也可以点「使用默认名字」跳过。 */
    private fun askPdfName(files: List<File>) {
        val input = EditText(this).apply {
            hint = "例如：物理作业1"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(48, 32, 48, 32)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("给 PDF 起个名字")
            .setMessage("后面会自动加上时间，例如「物理作业1-20270101-101530.pdf」")
            .setView(input)
            .setPositiveButton("提交", null)
            .setNegativeButton("取消", null)
            .setNeutralButton("使用默认名字", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val typed = input.text.toString().trim()
                dlg.dismiss()
                startExport(files, if (typed.isEmpty()) DEFAULT_PDF_NAME else safeFileName(typed))
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dlg.dismiss()
                startExport(files, DEFAULT_PDF_NAME)
            }
        }
        dlg.show()
    }

    /** 用户输入的名字里可能有 / \ : * ? " < > | 这些文件名不允许的字符，统一换成 -。 */
    private fun safeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "-").trim().trim('-')
        return cleaned.ifEmpty { DEFAULT_PDF_NAME }.take(60)
    }

    private fun startExport(files: List<File>, namePrefix: String) {
        updateStatus("正在生成黑白文档 PDF…")
        Thread {
            val result = runCatching { buildPdf(files, namePrefix) }
            runOnUiThread {
                result.onSuccess { (file, pages) ->
                    updateStatus("已导出黑白文档 PDF（${pages} 页）")
                    sharePdf(file)
                }.onFailure {
                    updateStatus("导出失败：${it.message}")
                }
            }
        }.start()
    }

    private fun buildPdf(files: List<File>, namePrefix: String): Pair<File, Int> {
        val pageW = 595
        val pageH = 842
        val margin = 18f
        val doc = PdfDocument()
        var pages = 0
        try {
            files.forEach { f ->
                val raw = decodeForPdf(f) ?: return@forEach
                val bmp = toDocumentBitmap(raw)
                if (bmp !== raw) raw.recycle()
                val page = doc.startPage(
                    PdfDocument.PageInfo.Builder(pageW, pageH, pages + 1).create()
                )
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                val maxW = pageW - margin * 2
                val maxH = pageH - margin * 2
                val scale = min(maxW / bmp.width.toFloat(), maxH / bmp.height.toFloat())
                val w = bmp.width * scale
                val h = bmp.height * scale
                val left = (pageW - w) / 2f
                val top = (pageH - h) / 2f
                canvas.drawBitmap(bmp, null, RectF(left, top, left + w, top + h), null)
                bmp.recycle()
                doc.finishPage(page)
                pages++
            }
            if (pages == 0) error("图片解码失败")

            val dir = File(filesDir, "exports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val out = File(dir, "${namePrefix.trim()}-$stamp.pdf")
            FileOutputStream(out).use { doc.writeTo(it) }

            // 顺手存一份到公共「下载」目录，方便在文件管理里找到
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, out.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                        put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/lazycapture"
                        )
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    uri?.let { u ->
                        contentResolver.openOutputStream(u)?.use { os ->
                            out.inputStream().use { is_ -> is_.copyTo(os) }
                        }
                    }
                }
            }
            return out to pages
        } finally {
            doc.close()
        }
    }

    /** PDF 用图：长边压到 2000px 左右，A4 打印够清晰又不占内存。 */
    private fun decodeForPdf(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 2000 || bounds.outHeight / (sample * 2) >= 2000) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    /**
     * 把照片处理成「扫描文档」样式：纸变纯白、字变纯黑，阴影和光照不均被抹平。
     * 做法：先灰度化；再把图切成约 1/24 边长的小方块，算出每块"本来是白的"亮度；
     * 每像素亮度除以它自己的背景亮度（阴影就被除掉）；最后跟本块平均亮度×0.8 比，
     * 压成纯黑白。太暗的块（明显不是纸）直接留白，避免把噪点放大成黑斑。
     */
    private fun toDocumentBitmap(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val n = w * h
        val gray = IntArray(n)
        src.getPixels(gray, 0, w, 0, 0, w, h)
        for (i in 0 until n) {
            val c = gray[i]
            gray[i] = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        }
        val bs = max(8, min(w, h) / 24)
        val gw = (w + bs - 1) / bs
        val gh = (h + bs - 1) / bs
        val bgGrid = blockMean(gray, w, h, bs, gw, gh)
        val norm = IntArray(n)
        val bright = BooleanArray(n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val bg = sampleGrid(bgGrid, gw, gh, bs, x, y)
                bright[i] = bg >= 45f
                norm[i] = (gray[i] * 255f / max(bg, 1f) + 0.5f).toInt().coerceIn(0, 255)
            }
        }
        val meanGrid = blockMean(norm, w, h, bs, gw, gh)
        // 结果直接写回 gray（此时灰度图已用完），省一块内存
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val thr = (sampleGrid(meanGrid, gw, gh, bs, x, y) * 0.80f).coerceIn(110f, 205f)
                gray[i] = if (bright[i] && norm[i] < thr) Color.BLACK else Color.WHITE
            }
        }
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        dst.setPixels(gray, 0, w, 0, 0, w, h)
        return dst
    }

    private fun blockMean(v: IntArray, w: Int, h: Int, bs: Int, gw: Int, gh: Int): FloatArray {
        val sum = LongArray(gw * gh)
        val cnt = IntArray(gw * gh)
        for (y in 0 until h) {
            val base = (y / bs) * gw
            for (x in 0 until w) {
                val k = base + x / bs
                sum[k] = sum[k] + v[y * w + x].toLong()
                cnt[k]++
            }
        }
        val g = FloatArray(gw * gh)
        for (k in g.indices) g[k] = if (cnt[k] == 0) 0f else sum[k].toFloat() / cnt[k]
        return g
    }

    /** 在粗网格上做双线性插值取值，避免小块之间出现明显的方块接缝。 */
    private fun sampleGrid(grid: FloatArray, gw: Int, gh: Int, bs: Int, x: Int, y: Int): Float {
        val fx = ((x + 0.5f) / bs - 0.5f).coerceIn(0f, gw - 1f)
        val fy = ((y + 0.5f) / bs - 0.5f).coerceIn(0f, gh - 1f)
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = min(x0 + 1, gw - 1)
        val y1 = min(y0 + 1, gh - 1)
        val tx = fx - x0
        val ty = fy - y0
        val a = grid[y0 * gw + x0] * (1 - tx) + grid[y0 * gw + x1] * tx
        val b = grid[y1 * gw + x0] * (1 - tx) + grid[y1 * gw + x1] * tx
        return a * (1 - ty) + b * ty
    }

    private fun sharePdf(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "导出 PDF"))
        }.onFailure { updateStatus("分享 PDF 失败：${it.message}") }
    }

    private fun clearBatch() {
        cancelAutoClear()
        stopAuto()
        batchDir.listFiles()?.forEach { it.delete() }
        lastSaved = null
        updateStatus("已清空")
    }

    /** 分享完成后回到界面：倒计时 5 秒自动清理，期间点状态栏可撤销。 */
    private fun startAutoClearCountdown() {
        if (countFiles() == 0) {
            updateStatus("已发送")
            return
        }
        var left = 5
        val tick = object : Runnable {
            override fun run() {
                if (left > 0) {
                    statusView.text = "已发送，$left 秒后自动清理（点这里保留）"
                    left--
                    handler.postDelayed(this, 1000)
                } else {
                    clearTick = null
                    clearBatchSilently()
                    updateStatus("已发送，图片已自动清理")
                }
            }
        }
        clearTick = tick
        statusView.setOnClickListener { cancelAutoClear() }
        handler.post(tick)
    }

    private fun cancelAutoClear(quiet: Boolean = false) {
        clearTick?.let { handler.removeCallbacks(it) }
        clearTick = null
        statusView.setOnClickListener(null)
        if (!quiet && countFiles() > 0) updateStatus("已保留图片，用完点「清空」")
    }

    private fun clearBatchSilently() {
        stopAuto()
        batchDir.listFiles()?.forEach { it.delete() }
        lastSaved = null
        clearTick = null
        statusView.setOnClickListener(null)
    }

    private fun countFiles(): Int =
        batchDir.listFiles()?.count { it.extension.equals("jpg", true) } ?: 0

    private fun updateStatus(msg: String) {
        statusView.text = "$msg（共 ${countFiles()} 张）"
    }

    private fun isSimilar(a: File, b: File): Boolean {
        val ba = decodeSampled(a) ?: return false
        val bb = decodeSampled(b) ?: return false

        val size = 16
        val xa = Bitmap.createScaledBitmap(ba, size, size, true)
        val xb = Bitmap.createScaledBitmap(bb, size, size, true)

        var sum = 0.0
        for (y in 0 until size) {
            for (x in 0 until size) {
                val pa = xa.getPixel(x, y)
                val pb = xb.getPixel(x, y)
                val ga = (Color.red(pa) + Color.green(pa) + Color.blue(pa)) / 3
                val gb = (Color.red(pb) + Color.green(pb) + Color.blue(pb)) / 3
                sum += abs(ga - gb)
            }
        }

        ba.recycle()
        bb.recycle()
        xa.recycle()
        xb.recycle()

        return sum / (size * size) < 6.0
    }

    /** 先按 1/8 采样解码再缩放，避免整张照片解码成 Bitmap 造成 OOM。 */
    private fun decodeSampled(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 64 && bounds.outHeight / (sample * 2) >= 64) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }
}