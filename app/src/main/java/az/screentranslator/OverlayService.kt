package az.screentranslator

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlin.math.abs

/**
 * Плавающая кнопка «译» поверх всех приложений.
 * Нажатие -> снимок экрана -> OCR (ML Kit) -> перевод zh->ru -> панель с переводом.
 */
class OverlayService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "az.screentranslator.STOP"
        private const val CHANNEL_ID = "translator"
        private const val NOTIF_ID = 1

        // Поменяй здесь, если нужен другой язык (например, TranslateLanguage.ENGLISH)
        private const val SOURCE_LANG = TranslateLanguage.CHINESE
        private const val TARGET_LANG = TranslateLanguage.RUSSIAN
        private const val MAX_BLOCKS = 80
    }

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var bubble: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: View? = null

    @Volatile private var captureRequested = false
    private var busy = false

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private val translator by lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(SOURCE_LANG)
                .setTargetLanguage(TARGET_LANG)
                .build()
        )
    }

    private val dp get() = resources.displayMetrics.density

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 10+: сначала startForeground с типом mediaProjection, потом getMediaProjection
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        if (projection == null) {
            val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_DATA)
            }
            if (data == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            val mpm = getSystemService(MediaProjectionManager::class.java)
            projection = mpm.getMediaProjection(code, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, handler)

            setupCapture()
            addBubble()
            prepareTranslator()
        }
        return START_NOT_STICKY
    }

    // ---------- Захват экрана ----------

    private fun setupCapture() {
        val (width, height) = screenSize()
        val dpi = resources.displayMetrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (captureRequested) {
                captureRequested = false
                val bmp = image.toBitmap()
                image.close()
                onScreenshot(bmp)
            } else {
                image.close() // держим очередь пустой, чтобы всегда брать свежий кадр
            }
        }, handler)
        imageReader = reader

        // На Android 14+ VirtualDisplay можно создать только один раз на MediaProjection,
        // поэтому держим его живым всё время работы сервиса.
        virtualDisplay = projection?.createVirtualDisplay(
            "screen-translator",
            width, height, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = resources.displayMetrics
            m.widthPixels to m.heightPixels
        }
    }

    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * width
        val padded = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer)
        return if (rowPadding == 0) padded else Bitmap.createBitmap(padded, 0, 0, width, height)
    }

    // ---------- Плавающая кнопка ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val size = (56 * dp).toInt()
        val view = TextView(this).apply {
            text = "译"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E02E24")) // красный, как у Pinduoduo
            }
            elevation = 8 * dp
        }

        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenSize().first - size - 12 * dp).toInt()
            y = (screenSize().second / 3)
        }

        // Перетаскивание + клик
        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f
        var moved = false
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = e.rawX; touchY = e.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - touchX
                    val dy = e.rawY - touchY
                    if (abs(dx) > 10 * dp || abs(dy) > 10 * dp) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        wm.updateViewLayout(view, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onBubbleClick()
                    true
                }
                else -> false
            }
        }

        wm.addView(view, params)
        bubble = view
        bubbleParams = params
    }

    private fun onBubbleClick() {
        if (busy) return
        busy = true
        removePanel()
        // Прячем кнопку, чтобы она не попала в снимок; её исчезновение само даст новый кадр
        bubble?.visibility = View.INVISIBLE
        handler.postDelayed({ captureRequested = true }, 250)
        // Страховка, если кадр так и не пришёл
        handler.postDelayed({
            if (captureRequested) {
                captureRequested = false
                finishBusy()
                toast("Не удалось снять экран, попробуй ещё раз")
            }
        }, 2500)
    }

    private fun finishBusy() {
        busy = false
        bubble?.visibility = View.VISIBLE
        bubble?.text = "译"
    }

    // ---------- OCR + перевод ----------

    private fun prepareTranslator() {
        translator.downloadModelIfNeeded()
            .addOnSuccessListener { /* модель готова */ }
            .addOnFailureListener {
                toast("Модель перевода не скачалась. Нужен интернет при первом запуске.")
            }
    }

    private fun onScreenshot(bmp: Bitmap) {
        bubble?.visibility = View.VISIBLE
        bubble?.text = "…"

        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { result ->
                val blocks = result.textBlocks
                    .map { it.text.replace("\n", " ").trim() }
                    .filter { it.isNotEmpty() && it.hasHan() }
                    .take(MAX_BLOCKS)

                if (blocks.isEmpty()) {
                    showPanel(emptyList(), "Китайский текст на экране не найден")
                    finishBusy()
                    return@addOnSuccessListener
                }
                translateBlocks(blocks)
            }
            .addOnFailureListener {
                toast("Ошибка распознавания: ${it.message}")
                finishBusy()
            }
    }

    private fun translateBlocks(blocks: List<String>) {
        translator.downloadModelIfNeeded()
            .onSuccessTask {
                Tasks.whenAllSuccess<String>(blocks.map { translator.translate(it) })
            }
            .addOnSuccessListener { translations ->
                showPanel(blocks.zip(translations), null)
                finishBusy()
            }
            .addOnFailureListener {
                toast("Ошибка перевода: ${it.message}")
                finishBusy()
            }
    }

    private fun String.hasHan(): Boolean = any {
        Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN
    }

    // ---------- Панель с переводом ----------

    private fun showPanel(items: List<Pair<String, String>>, message: String?) {
        removePanel()
        val pad = (16 * dp).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(20 * dp, 20 * dp, 20 * dp, 20 * dp, 0f, 0f, 0f, 0f)
                setColor(Color.parseColor("#F2202124"))
            }
            setPadding(pad, pad / 2, pad, pad)
        }

        // Шапка
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Перевод  ·  нажми строку, чтобы скопировать"
            setTextColor(Color.LTGRAY)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 22f
            setPadding(pad, pad / 2, 0, pad / 2)
            setOnClickListener { removePanel() }
        })
        container.addView(header)

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        if (message != null) {
            list.addView(TextView(this).apply {
                text = message
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(0, pad, 0, pad)
            })
        }

        for ((original, translated) in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, pad / 2, 0, pad / 2)
                setOnClickListener { copy(translated) }
            }
            row.addView(TextView(this).apply {
                text = translated
                setTextColor(Color.WHITE)
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
            })
            row.addView(TextView(this).apply {
                text = original
                setTextColor(Color.GRAY)
                textSize = 12f
            })
            list.addView(row)
        }

        val scroll = ScrollView(this).apply { addView(list) }
        container.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (screenSize().second * 0.55).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM }

        wm.addView(container, params)
        panel = container

        // Кнопку держим поверх панели
        bubble?.let { b ->
            bubbleParams?.let { p ->
                wm.removeView(b)
                wm.addView(b, p)
            }
        }
    }

    private fun removePanel() {
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null
    }

    private fun copy(text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("translation", text))
        toast("Скопировано")
    }

    // ---------- Уведомление ----------

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Переводчик экрана", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Переводчик экрана работает")
            .setContentText("Нажми на кнопку 译, чтобы перевести экран")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .addAction(Notification.Action.Builder(null, "Остановить", stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun toast(msg: String) {
        handler.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        removePanel()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        projection = null
        runCatching { recognizer.close() }
        runCatching { translator.close() }
        super.onDestroy()
    }
}
