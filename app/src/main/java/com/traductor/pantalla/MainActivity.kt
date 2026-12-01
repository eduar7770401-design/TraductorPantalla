package com.traductor.pantalla

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private lateinit var estado: TextView
    private var yaPidioNotificaciones = false

    private val pedirCaptura =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, TranslatorService::class.java)
                    .putExtra(TranslatorService.EXTRA_CODE, res.resultCode)
                    .putExtra(TranslatorService.EXTRA_DATA, data)
                ContextCompat.startForegroundService(this, intent)
                Toast.makeText(this, "Burbuja activada. Toca la burbuja para traducir.", Toast.LENGTH_LONG).show()
                moveTaskToBack(true)
            } else {
                actualizarEstado("No se dio permiso para capturar la pantalla.")
            }
        }

    private val pedirNotificaciones =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { iniciar() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }
        col.addView(TextView(this).apply {
            text = "Traductor de Pantalla"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#1A73E8"))
        })
        col.addView(TextView(this).apply {
            text = "Inglés → Español"
            textSize = 16f
            setPadding(0, 0, 0, dp(20))
        })
        col.addView(TextView(this).apply {
            textSize = 15f
            setLineSpacing(0f, 1.25f)
            text = """
                Cómo se usa:
                1. Pulsa «Activar burbuja» y acepta los permisos.
                2. Abre cualquier app con texto en inglés.
                3. Toca la burbuja azul: la traducción aparece encima del texto.
                4. Toca la pantalla para cerrar la traducción.

                • Arrastra la burbuja para moverla.
                • Mantén presionada la burbuja para apagarla.
                • La primera vez descarga el traductor (~30 MB). Después funciona sin internet.
            """.trimIndent()
        })

        val activar = Button(this).apply {
            text = "Activar burbuja"
            setOnClickListener { iniciar() }
        }
        val detener = Button(this).apply {
            text = "Apagar burbuja"
            setOnClickListener {
                stopService(Intent(this@MainActivity, TranslatorService::class.java))
                actualizarEstado("Burbuja apagada.")
            }
        }
        col.addView(activar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })
        col.addView(detener, LinearLayout.LayoutParams(-1, -2))

        estado = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        col.addView(estado)

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        actualizarEstado(if (TranslatorService.running) "La burbuja está activa." else "")
    }

    private fun iniciar() {
        if (TranslatorService.running) {
            actualizarEstado("La burbuja ya está activa.")
            return
        }
        // 1) Notificaciones (Android 13+): necesarias para el aviso del servicio
        if (Build.VERSION.SDK_INT >= 33 && !yaPidioNotificaciones &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            yaPidioNotificaciones = true
            pedirNotificaciones.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        // 2) Permiso para mostrarse sobre otras apps
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Activa «Mostrar sobre otras apps» y vuelve a pulsar «Activar burbuja».",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        // 3) Permiso para leer la pantalla
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        pedirCaptura.launch(intent)
    }

    private fun actualizarEstado(t: String) {
        estado.text = t
    }
}
