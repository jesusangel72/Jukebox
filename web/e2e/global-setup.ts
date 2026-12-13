import fs from "node:fs";
import path from "node:path";

export const SONGS = [
  "Queen - Bohemian Rhapsody (1975)",
  "ABBA - Dancing Queen (1976)",
  "Mecano - Hijo de la Luna (1986)",
  "Los Lobos - La Bamba (1987)",
  "Soda Stereo - De Música Ligera (1990)",
  "Nirvana - Smells Like Teen Spirit (1991)",
  "Diva - Éxito (1999)",
  "Shakira - Hips Don't Lie (2006)",
];

/** WAV mono de 8 bits y 1 s con un tono distinto por canción: archivos reales, reproducibles y con huella distinta. */
function wav(freq: number) {
  const rate = 8000;
  const samples = Buffer.alloc(rate);
  for (let i = 0; i < rate; i++) samples[i] = 128 + Math.round(60 * Math.sin((2 * Math.PI * freq * i) / rate));
  const h = Buffer.alloc(44);
  h.write("RIFF", 0); h.writeUInt32LE(36 + samples.length, 4); h.write("WAVEfmt ", 8);
  h.writeUInt32LE(16, 16); h.writeUInt16LE(1, 20); h.writeUInt16LE(1, 22); h.writeUInt32LE(rate, 24);
  h.writeUInt32LE(rate, 28); h.writeUInt16LE(1, 32); h.writeUInt16LE(8, 34); h.write("data", 36); h.writeUInt32LE(samples.length, 40);
  // Chunk "id3 " con una etiqueta ID3v2.3 de álbum (TALB): así las pruebas pueden asignar portadas por álbum.
  const text = Buffer.concat([Buffer.from([0]), Buffer.from("Greatest Hits", "latin1")]);
  const frame = Buffer.alloc(10 + text.length);
  frame.write("TALB", 0); frame.writeUInt32BE(text.length, 4); text.copy(frame, 10);
  const n = frame.length;
  const id3 = Buffer.concat([Buffer.from([0x49, 0x44, 0x33, 3, 0, 0, (n >> 21) & 0x7f, (n >> 14) & 0x7f, (n >> 7) & 0x7f, n & 0x7f]), frame]);
  const chunk = Buffer.alloc(8 + id3.length + (id3.length % 2));
  chunk.write("id3 ", 0); chunk.writeUInt32LE(id3.length, 4); id3.copy(chunk, 8);
  const out = Buffer.concat([h, samples, chunk]);
  out.writeUInt32LE(out.length - 8, 4);
  return out;
}

export default function globalSetup() {
  const dir = path.resolve("e2e/.music");
  fs.mkdirSync(dir, { recursive: true });
  SONGS.forEach((name, i) => fs.writeFileSync(path.join(dir, `${name}.wav`), wav(220 + i * 40)));
}
