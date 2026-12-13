package app.jukebox

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch

/** Pantalla del anfitrión: direcciones de acceso, código QR a la web pública, código de alta del administrador y restablecimiento. */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var info: TextView
    private lateinit var qr: ImageView
    private var qrContent: String? = null
    private var lastUrls: List<String>? = null

    private val refresh = object : Runnable {
        override fun run() {
            val urls = JukeboxRuntime.urls.value
            if (urls.isNotEmpty()) lastUrls = urls
            val code = JukeboxRuntime.jukebox?.adminAuth?.setupCode?.value
            val shown = urls.ifEmpty { lastUrls.orEmpty() }
            val text = buildString {
                append("Jukebox activo\n\n")
                if (shown.isEmpty()) {
                    val suffix = if (JukeboxRuntime.port == 80) "" else ":${JukeboxRuntime.port}"
                    append("Sin Wi-Fi/hotspot: solo accesible desde este teléfono\n")
                    append(PATHS.joinToString("\n") { "http://127.0.0.1$suffix$it" })
                } else {
                    // Cada dirección con sus tres páginas: pública, administración y pantalla del local.
                    append(shown.joinToString("\n\n") { base -> PATHS.joinToString("\n") { base + it } })
                    if (urls.isEmpty()) append("\n(sin Wi-Fi en este momento: reconectando…)")
                }
                append("\n\n")
                append(if (code != null) "Código de alta: $code" else "Contraseña de administrador ya configurada")
            }
            // Solo si cambia: reasignar cada segundo cancelaría un toque en curso sobre un enlace.
            if (info.text.toString() != text) info.text = text
            val qrTarget = shown.firstOrNull()
            if (qrTarget != qrContent) {
                qrContent = qrTarget
                if (qrTarget == null) {
                    qr.visibility = View.GONE
                } else {
                    qr.setImageBitmap(qrBitmap(qrTarget))
                    qr.visibility = View.VISIBLE
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        startForegroundService(Intent(this, JukeboxService::class.java))

        // autoLink convierte cada URL en enlace; al tocarla se abre en el navegador (ACTION_VIEW).
        info = TextView(this).apply {
            textSize = 20f
            autoLinkMask = Linkify.WEB_URLS
            movementMethod = LinkMovementMethod.getInstance()
        }
        val title = TextView(this).apply {
            text = "Jukebox"
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        qr = ImageView(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            setPadding(24, 24, 24, 24)
            adjustViewBounds = true
        }
        val reset = Button(this).apply {
            text = "Restablecer contraseña de administrador"
            setOnClickListener { JukeboxRuntime.jukebox?.adminAuth?.startPasswordReset() }
        }
        val pick = Button(this).apply {
            text = "Elegir carpeta de música"
            setOnClickListener {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                    ),
                    REQ_TREE,
                )
            }
        }
        val battery = Button(this).apply {
            text = "Excluir de ahorro de batería"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }
        val stop = Button(this).apply {
            text = "Detener Jukebox y salir"
            setOnClickListener {
                stopService(Intent(this@MainActivity, JukeboxService::class.java))
                finishAndRemoveTask()
            }
        }
        fun playback(label: String, action: suspend (app.jukebox.playback.PlaybackController) -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { JukeboxRuntime.jukebox?.let { j -> j.scope.launch { action(j.playback) } } }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            // Android 15+ fuerza edge-to-edge y el contenido queda bajo la barra de estado: reservar ese hueco.
            setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                val top = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.systemBars()).top else insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val bottom = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom else insets.systemWindowInsetBottom
                v.setPadding(48, top + 32, 48, bottom + 48)
                insets
            }
            addView(title)
            addView(info)
            addView(playback("Pausar") { it.pause() })
            addView(playback("Reanudar") { it.resume() })
            addView(pick)
            addView(battery)
            addView(reset)
            addView(stop)
            addView(qr, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = 48
            })
        })
        // Fondo oscuro: con edge-to-edge (Android 15+) los iconos de las barras del sistema siguen la apariencia del tema. Se quita la apariencia clara para que salgan blancos y se vean.
        // Va después de setContentView: antes la ventana aún no tiene su DecorView y el controlador es null.
        if (Build.VERSION.SDK_INT >= 30) {
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(0, light)
            window.statusBarColor = Color.BLACK
            window.navigationBarColor = Color.BLACK
        }
    }

    /** QR en blanco y negro con la URL pública, para que los clientes conecten sin teclear. */
    private fun qrBitmap(content: String, size: Int = 720): Bitmap {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }

    @Deprecated("API simple suficiente para la pantalla del anfitrión")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val tree: Uri = data?.data?.takeIf { requestCode == REQ_TREE && resultCode == RESULT_OK } ?: return
        contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        LibraryPrefs.save(this, tree)
        JukeboxRuntime.jukebox?.librarySource = LibraryPrefs.source(this)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private companion object {
        const val REQ_TREE = 1
        val PATHS = listOf("/", "/admin/", "/proximas")
    }
}
