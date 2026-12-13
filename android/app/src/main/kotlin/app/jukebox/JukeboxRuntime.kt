package app.jukebox

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import app.jukebox.library.LibrarySource
import app.jukebox.server.Ipv4
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.flow.MutableStateFlow

/** Estado compartido entre el servicio y la actividad (mismo proceso). */
object JukeboxRuntime {
    @Volatile var jukebox: app.jukebox.Jukebox? = null

    /** URLs en las que escucha el servidor ahora mismo (vacío si no hay Wi-Fi/hotspot). */
    val urls = MutableStateFlow<List<String>>(emptyList())

    /** Puerto en el que ha conseguido enlazar el servidor (el primero de JukeboxService.PORTS que funcione). */
    @Volatile var port: Int = JukeboxService.PORTS.last()
}

/**
 * Direcciones IPv4 privadas de la red Wi-Fi o del hotspot. Nunca la de datos móviles:
 * el servidor no debe quedar expuesto fuera de la red local (docs/security.md §1).
 *
 * Fuente principal: [ConnectivityManager] con TRANSPORT_WIFI (no depende del nombre de la
 * interfaz, que varía por fabricante). Complemento: interfaces con nombre de hotspot/Wi-Fi
 * directo (el hotspot del propio teléfono no aparece como red Wi-Fi en ConnectivityManager).
 */
object LocalNetwork {
    private val hotspotInterface = Regex("^(ap|swlan|softap|wigig|wlan)\\d*$")

    fun ipv4(context: Context): Set<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifi = cm.allNetworks
            .filter { net -> cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            .flatMap { net -> cm.getLinkProperties(net)?.linkAddresses.orEmpty() }
            .mapNotNull { it.address as? Inet4Address }
        val fromInterfaces = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && hotspotInterface.matches(it.name) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
        return (wifi + fromInterfaces)
            .mapNotNull { it.hostAddress }
            .filter(Ipv4::isAllowed)
            .toSet()
    }
}

/** Carpeta de música elegida por el anfitrión (URI SAF persistido en preferencias). */
object LibraryPrefs {
    private const val FILE = "library"
    private const val KEY = "tree"

    fun save(context: Context, tree: Uri) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, tree.toString()).apply()
    }

    fun source(context: Context): LibrarySource? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
            ?.let { SafLibrarySource(context.applicationContext, Uri.parse(it)) }
}
