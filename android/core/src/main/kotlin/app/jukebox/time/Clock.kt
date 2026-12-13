package app.jukebox.time

/** Fuente de tiempo inyectable: el dominio nunca llama a System.currentTimeMillis(). */
fun interface Clock {
    fun nowMs(): Long

    companion object {
        val System = Clock { java.lang.System.currentTimeMillis() }
    }
}
