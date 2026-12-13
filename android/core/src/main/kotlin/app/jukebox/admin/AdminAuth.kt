package app.jukebox.admin

import app.jukebox.errors.ApiError
import app.jukebox.persistence.AdminCredential
import app.jukebox.persistence.AdminSession
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.time.Clock
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Autenticación del administrador (docs/security.md §2).
 *
 * - Alta: código de 8 dígitos de un solo uso que solo ve quien tiene el teléfono anfitrión ([setupCode]).
 * - Contraseña: PBKDF2-HMAC-SHA256 con sal propia. Sesiones: token aleatorio de 256 bits, solo su SHA-256 en BD.
 * - Los intentos fallidos (login y alta) pasan por [AttemptThrottle].
 */
class AdminAuth(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
    private val clock: Clock,
    private val throttle: AttemptThrottle = AttemptThrottle(clock),
    private val iterations: Int = DEFAULT_ITERATIONS,
    private val random: SecureRandom = SecureRandom(),
) {
    class Login(val token: String, val expiresAt: Long)

    private val _setupCode = MutableStateFlow<String?>(null)

    /** Código vigente para fijar la contraseña; null si ya hay contraseña y no se ha pedido un restablecimiento. */
    val setupCode: StateFlow<String?> = _setupCode

    /** Al arrancar: si aún no hay contraseña, genera el código de alta ([fixedCode] solo para entornos de desarrollo/E2E). */
    suspend fun init(fixedCode: String? = null) {
        if (db.adminAuth().credential() == null) _setupCode.value = fixedCode ?: newCode()
    }

    /** Solo invocable desde el anfitrión (UI del teléfono / consola del dev-server), nunca por HTTP. */
    fun startPasswordReset() {
        _setupCode.value = newCode()
    }

    suspend fun setup(ip: String, code: String, password: String) {
        checkThrottle(ip)
        val expected = _setupCode.value
        if (expected == null || !constantTimeEquals(expected, code)) {
            throttle.failure(ip)
            writer.write { audit.record("ip:$ip", "ADMIN_SETUP_FAILED") }
            throw ApiError("INVALID_CREDENTIALS", 401, "Código de alta incorrecto")
        }
        if (password.length < MIN_PASSWORD) {
            throw ApiError.validation("La contraseña debe tener al menos $MIN_PASSWORD caracteres")
        }
        val salt = ByteArray(16).also(random::nextBytes)
        val hash = pbkdf2(password, salt, iterations)
        writer.write {
            db.adminAuth().putCredential(AdminCredential(passwordHash = b64(hash), salt = b64(salt), iterations = iterations))
            db.adminAuth().deleteAllSessions() // un restablecimiento revoca todas las sesiones previas
            audit.record("ip:$ip", "ADMIN_PASSWORD_SET")
        }
        throttle.success(ip)
        _setupCode.value = null
    }

    suspend fun login(ip: String, password: String): Login {
        checkThrottle(ip)
        val cred = db.adminAuth().credential()
        // Con o sin credencial se calcula un PBKDF2, para no revelar por tiempo si el alta está hecha.
        val salt = cred?.let { Base64.getDecoder().decode(it.salt) } ?: ByteArray(16)
        val hash = pbkdf2(password, salt, cred?.iterations ?: iterations)
        if (cred == null || !MessageDigest.isEqual(hash, Base64.getDecoder().decode(cred.passwordHash))) {
            throttle.failure(ip)
            writer.write { audit.record("ip:$ip", "ADMIN_LOGIN_FAILED") }
            throw ApiError("INVALID_CREDENTIALS", 401, "Contraseña incorrecta")
        }
        throttle.success(ip)
        val token = b64url(ByteArray(32).also(random::nextBytes))
        val now = clock.nowMs()
        val expiresAt = now + ABSOLUTE_TTL_MS
        writer.write {
            db.adminAuth().deleteExpired(now)
            db.adminAuth().insertSession(AdminSession(sha256Hex(token), now, expiresAt, now))
            audit.record("admin", "ADMIN_LOGIN", details = "ip:$ip")
        }
        return Login(token, expiresAt)
    }

    /** Cambia la contraseña con la sesión abierta: exige la actual y revoca el resto de sesiones (la de [keepToken] sigue). */
    suspend fun changePassword(ip: String, keepToken: String, current: String, password: String) {
        checkThrottle(ip)
        val cred = db.adminAuth().credential()
        val hash = pbkdf2(current, cred?.let { Base64.getDecoder().decode(it.salt) } ?: ByteArray(16), cred?.iterations ?: iterations)
        if (cred == null || !MessageDigest.isEqual(hash, Base64.getDecoder().decode(cred.passwordHash))) {
            throttle.failure(ip)
            writer.write { audit.record("ip:$ip", "ADMIN_PASSWORD_CHANGE_FAILED") }
            // 403 y no 401: un 401 en /admin devuelve la interfaz al inicio de sesión, y aquí la sesión es válida.
            throw ApiError("WRONG_PASSWORD", 403, "La contraseña actual es incorrecta")
        }
        if (password.length < MIN_PASSWORD) throw ApiError.validation("La contraseña debe tener al menos $MIN_PASSWORD caracteres")
        val salt = ByteArray(16).also(random::nextBytes)
        val newHash = pbkdf2(password, salt, iterations)
        val keep = sha256Hex(keepToken)
        writer.write {
            db.adminAuth().putCredential(AdminCredential(passwordHash = b64(newHash), salt = b64(salt), iterations = iterations))
            db.adminAuth().deleteSessionsExcept(keep)
            audit.record("admin", "ADMIN_PASSWORD_CHANGED", details = "ip:$ip")
        }
        throttle.success(ip)
    }

    /** ¿El token corresponde a una sesión vigente? Expira por antigüedad absoluta (12 h) o inactividad (2 h). */
    suspend fun validate(token: String): Boolean {
        val hash = sha256Hex(token)
        val s = db.adminAuth().session(hash) ?: return false
        val now = clock.nowMs()
        if (now >= s.expiresAt || now - s.lastUsedAt > IDLE_TTL_MS) {
            writer.write { db.adminAuth().deleteSession(hash) }
            return false
        }
        if (now - s.lastUsedAt > TOUCH_EVERY_MS) writer.write { db.adminAuth().touchSession(hash, now) }
        return true
    }

    suspend fun expiresAt(token: String): Long? = db.adminAuth().session(sha256Hex(token))?.expiresAt

    suspend fun logout(token: String) {
        writer.write {
            db.adminAuth().deleteSession(sha256Hex(token))
            audit.record("admin", "ADMIN_LOGOUT")
        }
    }

    private fun checkThrottle(ip: String) {
        val wait = throttle.blockedForMs(ip)
        if (wait > 0) throw ApiError.rateLimited(wait)
    }

    private fun newCode(): String = (random.nextInt(100_000_000)).toString().padStart(8, '0')

    private suspend fun pbkdf2(password: String, salt: ByteArray, iterations: Int): ByteArray =
        withContext(Dispatchers.Default) {
            val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
            try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }

    private fun constantTimeEquals(a: String, b: String) =
        MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun b64url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun sha256Hex(s: String) =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        const val DEFAULT_ITERATIONS = 210_000
        const val MIN_PASSWORD = 10
        const val ABSOLUTE_TTL_MS = 12 * 3_600_000L
        const val IDLE_TTL_MS = 2 * 3_600_000L
        private const val TOUCH_EVERY_MS = 60_000L
    }
}
