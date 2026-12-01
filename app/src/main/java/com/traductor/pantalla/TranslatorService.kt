package com.traductor.pantalla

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
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Servicio en primer plano que:
 *  - muestra una burbuja flotante,
 *  - al tocarla captura la pantalla (MediaProjection),
 *  - reconoce el texto (ML Kit OCR, en el teléfono),
 *  - lo traduce de inglés a español (ML Kit Translate, en el teléfono),
 *  - y dibuja cada traducción encima de su texto original.
 */
class TranslatorService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.traductor.pantalla.STOP"
        private const val CANAL = "traductor"
        private const val NOTIF_ID = 1

        @Volatile
        var running = false
            private set
    }

    private data class Bloque(val rect: Rect, val lineas: Int, val original: String, val traduccion: String)

    private lateinit var wm: WindowManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Captura de pantalla
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var ultimaImagen: Image? = null
    private val candado = Any()
    private val hiloCaptura = HandlerThread("captura").apply { start() }
    private val handlerCaptura = Handler(hiloCaptura.looper)
    private var anchoPantalla = 0
    private var altoPantalla = 0

    // OCR y traducción
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val traductor = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.SPANISH)
            .build()
    )
    @Volatile private var modeloListo = false
    private var descargando = false
    private var ocupado = false

    // Vistas flotantes
    private var burbuja: ImageView? = null
    private lateinit var paramsBurbuja: WindowManager.LayoutParams
    private var panel: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Debe ir ANTES de getMediaProjection (obligatorio desde Android 10/14)
        iniciarPrimerPlano()

        if (projection != null) return START_NOT_STICKY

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
        val p = mpm.getMediaProjection(code, data)
        if (p == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        projection = p
        // Android 14 exige registrar el callback antes de crear la pantalla virtual
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        iniciarCaptura()
        mostrarBurbuja()
        descargarModelo()
        running = true
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- Notificación

    private fun iniciarPrimerPlano() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CANAL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CANAL, "Traductor activo", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pararIntent = PendingIntent.getService(
            this, 0,
            Intent(this, TranslatorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val abrirIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_translate)
            .setContentTitle("Traductor de pantalla activo")
            .setContentText("Toca la burbuja para traducir")
            .setContentIntent(abrirIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_translate), "Apagar", pararIntent
                ).build()
            )
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    // ---------------------------------------------------------------- Modelo de traducción

    private fun descargarModelo() {
        if (modeloListo || descargando) return
        descargando = true
        aviso("Preparando el traductor… (la primera vez necesita internet)")
        traductor.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                modeloListo = true
                descargando = false
                aviso("Traductor listo ✔")
            }
            .addOnFailureListener {
                descargando = false
                aviso("No se pudo descargar el traductor. Revisa tu internet y toca la burbuja otra vez.")
            }
    }

    // ---------------------------------------------------------------- Captura de pantalla

    private fun medirPantalla(): Triple<Int, Int, Int> {
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Triple(b.width(), b.height(), dpi)
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            Triple(m.widthPixels, m.heightPixels, dpi)
        }
    }

    private fun nuevoLector(ancho: Int, alto: Int): ImageReader {
        val lector = ImageReader.newInstance(ancho, alto, PixelFormat.RGBA_8888, 3)
        lector.setOnImageAvailableListener({ r ->
            val img = try {
                r.acquireLatestImage()
            } catch (e: IllegalStateException) {
                null
            } ?: return@setOnImageAvailableListener
            synchronized(candado) {
                ultimaImagen?.close()
                ultimaImagen = img
            }
        }, handlerCaptura)
        return lector
    }

    private fun iniciarCaptura() {
        val (w, h, dpi) = medirPantalla()
        anchoPantalla = w
        altoPantalla = h
        val lector = nuevoLector(w, h)
        imageReader = lector
        // Una sola pantalla virtual para toda la sesión (Android 14 no permite crear otra)
        virtualDisplay = projection?.createVirtualDisplay(
            "traductor", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            lector.surface, null, null
        )
    }

    /** Si el teléfono gira, ajustamos el tamaño de la captura. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val vd = virtualDisplay ?: return
        val (w, h, dpi) = medirPantalla()
        if (w == anchoPantalla && h == altoPantalla) return
        anchoPantalla = w
        altoPantalla = h
        val viejo = imageReader
        val nuevo = nuevoLector(w, h)
        imageReader = nuevo
        vd.resize(w, h, dpi)
        vd.surface = nuevo.surface
        synchronized(candado) {
            ultimaImagen?.close()
            ultimaImagen = null
        }
        viejo?.close()
        cerrarPanel()
    }

    private fun tomarCaptura(): Bitmap? {
        synchronized(candado) {
            val img = ultimaImagen ?: return null
            val plano = img.planes[0]
            val pixelStride = plano.pixelStride
            val rowStride = plano.rowStride
            val relleno = rowStride - pixelStride * img.width
            val buffer = plano.buffer.apply { rewind() }
            val completo = Bitmap.createBitmap(
                img.width + relleno / pixelStride, img.height, Bitmap.Config.ARGB_8888
            )
            completo.copyPixelsFromBuffer(buffer)
            return if (relleno == 0) completo
            else Bitmap.createBitmap(completo, 0, 0, img.width, img.height)
        }
    }

    // ---------------------------------------------------------------- Burbuja

    private fun tipoOverlay() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun mostrarBurbuja() {
        val tam = dp(56)
        val vista = ImageView(this).apply {
            setImageResource(R.drawable.ic_translate)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E61A73E8"))
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(6).toFloat()
        }
        paramsBurbuja = WindowManager.LayoutParams(
            tam, tam, tipoOverlay(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(220)
        }

        val umbral = ViewConfiguration.get(this).scaledTouchSlop
        var inicioX = 0
        var inicioY = 0
        var tocX = 0f
        var tocY = 0f
        var tiempo = 0L
        var movido = false

        vista.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    inicioX = paramsBurbuja.x
                    inicioY = paramsBurbuja.y
                    tocX = e.rawX
                    tocY = e.rawY
                    tiempo = SystemClock.uptimeMillis()
                    movido = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tocX).toInt()
                    val dy = (e.rawY - tocY).toInt()
                    if (!movido && (abs(dx) > umbral || abs(dy) > umbral)) movido = true
                    if (movido) {
                        paramsBurbuja.x = inicioX + dx
                        paramsBurbuja.y = inicioY + dy
                        wm.updateViewLayout(v, paramsBurbuja)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!movido) {
                        if (SystemClock.uptimeMillis() - tiempo > 700) {
                            aviso("Traductor apagado")
                            stopSelf()
                        } else {
                            alTocarBurbuja()
                        }
                    }
                    true
                }
                else -> false
            }
        }
        wm.addView(vista, paramsBurbuja)
        burbuja = vista
    }

    // ---------------------------------------------------------------- Traducir

    private fun alTocarBurbuja() {
        if (panel != null) {
            cerrarPanel()
            return
        }
        if (ocupado) return
        if (!modeloListo) {
            aviso("El traductor aún se está preparando, espera un momento…")
            descargarModelo()
            return
        }
        ocupado = true
        burbuja?.visibility = View.INVISIBLE

        scope.launch {
            try {
                // Esperamos a que la burbuja desaparezca de la captura
                delay(300)
                val bmp = withContext(Dispatchers.Default) { tomarCaptura() }
                burbuja?.visibility = View.VISIBLE
                if (bmp == null) {
                    aviso("No se pudo capturar la pantalla, intenta otra vez.")
                    return@launch
                }

                val resultado = ocr.process(InputImage.fromBitmap(bmp, 0)).await()
                val bloques = resultado.textBlocks.filter { it.boundingBox != null && it.text.isNotBlank() }
                if (bloques.isEmpty()) {
                    aviso("No encontré texto en la pantalla.")
                    return@launch
                }

                val traducciones = bloques.map { b ->
                    val texto = b.lines.joinToString(" ") { it.text }
                    async { traductor.translate(texto).await() }
                }.awaitAll()

                val lista = bloques.mapIndexed { i, b ->
                    Bloque(b.boundingBox!!, b.lines.size, b.text, traducciones[i])
                }
                mostrarPanel(lista)
            } catch (e: Exception) {
                aviso("Error: ${e.message ?: "desconocido"}")
            } finally {
                burbuja?.visibility = View.VISIBLE
                ocupado = false
            }
        }
    }

    private fun mostrarPanel(bloques: List<Bloque>) {
        cerrarPanel()
        val contenedor = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#55000000"))
            setOnClickListener { cerrarPanel() }
        }

        val cajas = mutableListOf<View>()
        val minTxt = dp(11).toFloat()
        val maxTxt = dp(26).toFloat()
        for (b in bloques) {
            val altoLinea = b.rect.height().toFloat() / b.lineas.coerceAtLeast(1)
            val caja = TextView(this).apply {
                text = b.traduccion
                setTextColor(Color.parseColor("#202124"))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, (altoLinea * 0.68f).coerceIn(minTxt, maxTxt))
                setPadding(dp(3), dp(1), dp(3), dp(1))
                background = GradientDrawable().apply {
                    cornerRadius = dp(4).toFloat()
                    setColor(Color.parseColor("#F5FFFDE7"))
                    setStroke(1, Color.parseColor("#FFB0A060"))
                }
                // Tocar una caja muestra el texto original un momento
                setOnClickListener { aviso(b.original) }
            }
            val lp = FrameLayout.LayoutParams(
                b.rect.width().coerceAtLeast(dp(60)),
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = b.rect.left
                topMargin = b.rect.top
            }
            contenedor.addView(caja, lp)
            cajas.add(caja)
        }

        // Botones inferiores
        val barra = TextView(this).apply {
            text = "📋 Copiar todo     ✕ Cerrar"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#E6202124"))
            }
            setOnClickListener {
                val todo = bloques.joinToString("\n\n") { it.traduccion }
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Traducción", todo))
                aviso("Traducción copiada")
                cerrarPanel()
            }
        }
        contenedor.addView(
            barra,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(64) }
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            tipoOverlay(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(contenedor, params)
        panel = contenedor

        // Corrige el desfase si la ventana no empieza exactamente en (0,0) de la pantalla
        contenedor.post {
            val pos = IntArray(2)
            contenedor.getLocationOnScreen(pos)
            for (c in cajas) {
                c.translationX = -pos[0].toFloat()
                c.translationY = -pos[1].toFloat()
            }
        }
        // La burbuja queda por encima para poder cerrar con ella también
        burbuja?.let {
            wm.removeView(it)
            wm.addView(it, paramsBurbuja)
        }
    }

    private fun cerrarPanel() {
        panel?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        panel = null
    }

    private fun aviso(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- Limpieza

    override fun onDestroy() {
        running = false
        cerrarPanel()
        burbuja?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        burbuja = null
        scope.cancel()
        virtualDisplay?.release()
        virtualDisplay = null
        synchronized(candado) {
            ultimaImagen?.close()
            ultimaImagen = null
        }
        imageReader?.close()
        imageReader = null
        val p = projection
        projection = null
        try {
            p?.stop()
        } catch (_: Exception) {
        }
        ocr.close()
        traductor.close()
        hiloCaptura.quitSafely()
        super.onDestroy()
    }
}
