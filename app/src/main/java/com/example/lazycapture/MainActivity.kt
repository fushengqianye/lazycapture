package com.example.lazycapture

import android.Manifest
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
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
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
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusView: TextView
    private lateinit var btnShot: Button
    private lateinit var btnAuto: Button
    private lateinit var btnShare: Button
    private lateinit var btnClear: Button
    private lateinit var btnPdf: Button
    private lateinit var versionView: TextView

    private var updateUrl: String? = null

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
        checkUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        // 从分享目标 App 回来时，自动清理刚发出去的这批图
        if (pendingAutoClear) {
            pendingAutoClear = false
            startAutoClearCountdown()
        }
    }

    /** 去 GitHub 查最新 Release；tag 形如 v1.2，与本机 versionName 比较。 */
    private fun checkUpdate(manual: Boolean) {
        Thread {
            val latest = runCatching { fetchLatestRelease() }.getOrNull()
            runOnUiThread {
                val current = BuildConfig.VERSION_NAME
                if (latest == null) {
                    versionView.text = "v$current · 检查失败，点此重试"
                    if (manual) updateStatus("检查更新失败（网络或上游无 Release）")
                    return@runOnUiThread
                }
                if (isNewer(latest.first, current)) {
                    updateUrl = latest.second
                    versionView.text = "↑ 发现新版本 v${latest.first}，点此下载"
                    updateStatus("有新版本可用")
                } else {
                    updateUrl = null
                    versionView.text = "v$current · 已是最新"
                    if (manual) updateStatus("已是最新版本")
                }
            }
        }.start()
    }

    private fun fetchLatestRelease(): Pair<String, String> {
        val conn = URL("https://api.github.com/repos/fushengqianye/lazycapture/releases/latest")
            .openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "lazycapture")
        try {
            if (conn.responseCode != 200) error("HTTP ${conn.responseCode}")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = JSONObject(body)
            val tag = obj.getString("tag_name").removePrefix("v").trim()
            if (tag.isEmpty()) error("empty tag")
            return tag to obj.optString("html_url")
        } finally {
            conn.disconnect()
        }
    }

    /** 逐段比较 1.2.3 这样的版本号，a 比 b 新则返回 true。 */
    private fun isNewer(a: String, b: String): Boolean {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun openUpdatePage(url: String) {
        if (url.isBlank()) {
            updateStatus("下载地址为空")
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure { updateStatus("打不开下载页：${it.message}") }
    }

    private fun buildUi(): ViewGroup {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        previewView = PreviewView(this)
        root.addView(
            previewView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        statusView = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(16, 8, 16, 8)
        }
        root.addView(statusView)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        btnShot = Button(this).apply {
            text = "拍一张"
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
        listOf(btnShot, btnAuto).forEach {
            row.addView(
                it,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        listOf(btnShare, btnPdf, btnClear).forEach {
            row2.addView(
                it,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        root.addView(row)
        root.addView(row2)

        versionView = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(8, 6, 8, 6)
            setTextColor(Color.GRAY)
            text = "v${BuildConfig.VERSION_NAME} · 点此检查更新"
            setOnClickListener {
                val url = updateUrl
                if (url != null) {
                    openUpdatePage(url)
                } else {
                    updateStatus("正在检查更新…")
                    checkUpdate(manual = true)
                }
            }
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
            putExtra(
                Intent.EXTRA_TEXT,
                "请帮我整理这些数学/物理题：按题号整理，给出解题思路和答案。"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        startActivity(Intent.createChooser(intent, "发送给AI整理"))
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
        updateStatus("正在生成 PDF…")
        Thread {
            val result = runCatching { buildPdf(files) }
            runOnUiThread {
                result.onSuccess { (file, pages) ->
                    updateStatus("已导出 PDF（${pages} 页）")
                    sharePdf(file)
                }.onFailure {
                    updateStatus("导出失败：${it.message}")
                }
            }
        }.start()
    }

    private fun buildPdf(files: List<File>): Pair<File, Int> {
        val pageW = 595
        val pageH = 842
        val margin = 18f
        val doc = PdfDocument()
        var pages = 0
        try {
            files.forEach { f ->
                val bmp = decodeForPdf(f) ?: return@forEach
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
            val out = File(dir, "lazycapture_$stamp.pdf")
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