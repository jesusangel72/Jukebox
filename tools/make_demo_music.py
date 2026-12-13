"""Genera una biblioteca de demostración: MP3 de silencio con etiquetas ID3v2.3 reales (título, artista, álbum, año, género).

Uso: python tools/make_demo_music.py [carpeta]      (por defecto ./demo-music)

Los archivos son tramas MPEG-1 Layer III válidas (128 kbps, 44,1 kHz) sin sonido: sirven para probar el escaneo,
la lectura de etiquetas y las pantallas, no para escuchar. Cada pista tiene un nº de tramas distinto, así que su
huella (tamaño + contenido central) es única.
"""
import struct
import sys
from pathlib import Path

SONGS = [  # artista, título, álbum, año, género
    ("Queen", "Bohemian Rhapsody", "A Night at the Opera", 1975, "Rock"),
    ("Queen", "Don't Stop Me Now", "Jazz", 1978, "Rock"),
    ("ABBA", "Dancing Queen", "Arrival", 1976, "Pop"),
    ("ABBA", "Mamma Mia", "ABBA", 1975, "Pop"),
    ("Bee Gees", "Stayin' Alive", "Saturday Night Fever", 1977, "Disco"),
    ("Donna Summer", "I Feel Love", "I Remember Yesterday", 1977, "Disco"),
    ("Michael Jackson", "Billie Jean", "Thriller", 1982, "Pop"),
    ("Michael Jackson", "Thriller", "Thriller", 1982, "Pop"),
    ("Madonna", "Like a Prayer", "Like a Prayer", 1989, "Pop"),
    ("Madonna", "La Isla Bonita", "True Blue", 1986, "Pop"),
    ("Prince", "Purple Rain", "Purple Rain", 1984, "Rock"),
    ("Europe", "The Final Countdown", "The Final Countdown", 1986, "Rock"),
    ("Mecano", "Hijo de la Luna", "Descanso Dominical", 1986, "Pop"),
    ("Mecano", "Me Colgué de Ti", "Entre el Cielo y el Suelo", 1992, "Pop"),
    ("Los Secretos", "Sobre un Vidrio Mojado", "Los Secretos", 1987, "Pop Rock"),
    ("Héroes del Silencio", "Entre Dos Tierras", "El Espíritu del Vino", 1990, "Rock"),
    ("Soda Stereo", "De Música Ligera", "Canción Animal", 1990, "Rock"),
    ("Los Lobos", "La Bamba", "La Bamba", 1987, "Rock"),
    ("Nirvana", "Smells Like Teen Spirit", "Nevermind", 1991, "Grunge"),
    ("Oasis", "Wonderwall", "(What's the Story) Morning Glory?", 1995, "Britpop"),
    ("Blur", "Song 2", "Blur", 1997, "Britpop"),
    ("Spice Girls", "Wannabe", "Spice", 1996, "Pop"),
    ("Backstreet Boys", "I Want It That Way", "Millennium", 1999, "Pop"),
    ("Ricky Martin", "Livin' la Vida Loca", "Ricky Martin", 1999, "Latino"),
    ("Chayanne", "Torero", "Atado a Tu Amor", 1998, "Latino"),
    ("Celia Cruz", "La Vida Es un Carnaval", "Mi Vida Es Cantar", 1998, "Salsa"),
    ("Gloria Estefan", "Conga", "Primitive Love", 1985, "Latino"),
    ("Shakira", "Hips Don't Lie", "Oral Fixation Vol. 2", 2006, "Latino"),
    ("Daddy Yankee", "Gasolina", "Barrio Fino", 2004, "Reggaeton"),
    ("Don Omar", "Danza Kuduro", "Meet the Orphans", 2010, "Reggaeton"),
    ("Coldplay", "Yellow", "Parachutes", 2000, "Indie"),
    ("The Strokes", "Last Nite", "Is This It", 2001, "Indie"),
    ("Arctic Monkeys", "Do I Wanna Know?", "AM", 2013, "Indie"),
    ("Amy Winehouse", "Rehab", "Back to Black", 2006, "Soul"),
    ("Rihanna", "Umbrella", "Good Girl Gone Bad", 2007, "Pop"),
    ("Lady Gaga", "Bad Romance", "The Fame Monster", 2009, "Pop"),
    ("Pharrell Williams", "Happy", "G I R L", 2013, "Pop"),
    ("Daft Punk", "Get Lucky", "Random Access Memories", 2013, "Electrónica"),
    ("Dua Lipa", "Don't Start Now", "Future Nostalgia", 2020, "Pop"),
    ("Rosalía", "Malamente", "El Mal Querer", 2018, "Flamenco Pop"),
    ("Bad Bunny", "Tití Me Preguntó", "Un Verano Sin Ti", 2022, "Reggaeton"),
    ("Led Zeppelin", "Stairway to Heaven", "Led Zeppelin IV", 1971, "Rock"),
    ("Pink Floyd", "Wish You Were Here", "Wish You Were Here", 1975, "Rock"),
    ("The Beatles", "Hey Jude", "Hey Jude", 1968, "Rock"),
    ("Elvis Presley", "Jailhouse Rock", "Jailhouse Rock", 1957, "Rock and Roll"),
    ("Frank Sinatra", "Fly Me to the Moon", "It Might as Well Be Swing", 1964, "Jazz"),
    ("Adele", "Someone Like You", "21", 2011, "Balada"),
    ("Whitney Houston", "I Will Always Love You", "The Bodyguard", 1992, "Balada"),
    ("Luis Fonsi", "Despacito", "Vida", 2017, "Reggaeton"),
]


def synchsafe(n: int) -> bytes:
    return bytes([(n >> 21) & 0x7F, (n >> 14) & 0x7F, (n >> 7) & 0x7F, n & 0x7F])


def text_frame(frame_id: str, text: str) -> bytes:
    body = b"\x01" + text.encode("utf-16")  # 0x01 = UTF-16 con BOM
    return frame_id.encode() + struct.pack(">I", len(body)) + b"\x00\x00" + body


def id3(artist, title, album, year, genre, track) -> bytes:
    frames = b"".join([
        text_frame("TIT2", title), text_frame("TPE1", artist), text_frame("TALB", album),
        text_frame("TYER", str(year)), text_frame("TCON", genre), text_frame("TRCK", str(track)),
    ])
    return b"ID3\x03\x00\x00" + synchsafe(len(frames)) + frames


FRAME = bytes([0xFF, 0xFB, 0x90, 0x04]) + bytes(413)  # MPEG-1 L3, 128 kbps, 44,1 kHz, sin relleno: 417 bytes


def main():
    out = Path(sys.argv[1] if len(sys.argv) > 1 else "demo-music")
    for i, (artist, title, album, year, genre) in enumerate(SONGS):
        folder = out / artist.replace("/", "-")
        folder.mkdir(parents=True, exist_ok=True)
        name = f"{title}.mp3".replace("?", "").replace("/", "-").replace(":", "")
        (folder / name).write_bytes(id3(artist, title, album, year, genre, i % 12 + 1) + FRAME * (115 + i))
    print(f"{len(SONGS)} pistas en {out.resolve()}")


if __name__ == "__main__":
    main()
