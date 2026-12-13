package app.jukebox.server

import java.io.InputStream

/** Origen de los estáticos de la web: assets del APK en Android, carpeta `web/dist` en el dev-server. */
fun interface AssetSource {
    /** Ruta relativa sin barra inicial (p. ej. `assets/app.js`). null si no existe. */
    fun open(path: String): InputStream?
}
