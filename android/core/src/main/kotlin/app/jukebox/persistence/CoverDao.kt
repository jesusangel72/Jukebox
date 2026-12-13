package app.jukebox.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Cobertura sin los bytes: para decidir qué álbumes faltan sin cargar las imágenes. */
data class CoverMeta(val albumKey: String, val source: String, val updatedAt: Long)

/** Un álbum tal como aparece en las pistas (o una pista sin álbum, agrupada por su título), con una pista cualquiera: su título sirve para buscar la portada por canción y su id para leer la incrustada. */
data class AlbumRef(val artist: String, val album: String, val title: String, val trackId: Long)

@Dao
interface CoverDao {
    @Query("SELECT * FROM album_cover WHERE albumKey = :key")
    suspend fun get(key: String): AlbumCover?

    @Query("SELECT albumKey, source, updatedAt FROM album_cover")
    suspend fun meta(): List<CoverMeta>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(cover: AlbumCover)

    @Query("DELETE FROM album_cover WHERE albumKey = :key")
    suspend fun delete(key: String)

    /** Álbumes de las pistas disponibles; cada pista sin álbum cuenta aparte (su portada es suya). */
    @Query("SELECT artist, album, title, MIN(id) AS trackId FROM track WHERE available = 1 GROUP BY artist, album, CASE WHEN album = '' THEN title ELSE '' END")
    suspend fun albums(): List<AlbumRef>
}
