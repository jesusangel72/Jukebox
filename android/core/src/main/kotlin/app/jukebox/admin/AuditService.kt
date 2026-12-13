package app.jukebox.admin

import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.AuditEntry
import app.jukebox.time.Clock

/** Registro de operaciones administrativas. Llamar dentro de `DomainWriter.write` para que sea atómico con el cambio. */
class AuditService(private val db: AppDatabase, private val clock: Clock) {
    suspend fun record(actor: String, action: String, target: String? = null, details: String? = null) {
        db.audit().insert(AuditEntry(at = clock.nowMs(), actor = actor, action = action, target = target, details = details))
    }

    suspend fun page(page: Int, pageSize: Int): Pair<List<AuditEntry>, Int> =
        db.audit().page(pageSize, page * pageSize) to db.audit().count()
}
