#!/usr/bin/env node
/**
 * AuraWave High-Quality Personal Music Server v2.0 (Zero npm dependencies)
 * - Streams your personal library with HTTP Range (206) seeking
 * - Supports downloading in high-quality formats (Original/FLAC, M4A AAC 256k, MP3 320k via ffmpeg if installed)
 * - Web upload dashboard for adding audio from any PC or phone
 */
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const url = require('node:url');
const { spawn, spawnSync } = require('node:child_process');

const PORT = parseInt(process.env.PORT || '8090', 10);
const DEFAULT_LIB = path.join(__dirname, 'library');
const MUSIC_DIR = process.env.MUSIC_DIR || DEFAULT_LIB;
const AUDIO_EXTS = new Set(['.mp3', '.m4a', '.aac', '.flac', '.ogg', '.opus', '.wav']);
const HAS_FFMPEG = spawnSync('ffmpeg', ['-version'], { stdio: 'ignore' }).status === 0;

fs.mkdirSync(MUSIC_DIR, { recursive: true });

const MIME_MAP = {
  '.mp3': 'audio/mpeg',
  '.m4a': 'audio/mp4',
  '.aac': 'audio/aac',
  '.flac': 'audio/flac',
  '.ogg': 'audio/ogg',
  '.opus': 'audio/opus',
  '.wav': 'audio/wav'
};

function scanLibrary() {
  const tracks = [];
  function walk(dir) {
    let entries;
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const ent of entries) {
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) {
        walk(full);
      } else if (ent.isFile()) {
        const ext = path.extname(ent.name).toLowerCase();
        if (!AUDIO_EXTS.has(ext)) continue;
        try {
          const stat = fs.statSync(full);
          const rel = path.relative(MUSIC_DIR, full);
          const id = crypto.createHash('sha1').update(rel).digest('hex').slice(0, 14);
          const baseName = path.basename(ent.name, ext);
          let artist = 'Biblioteca Personal';
          let title = baseName;
          if (baseName.includes(' - ')) {
            const parts = baseName.split(' - ');
            artist = parts[0].trim() || artist;
            title = parts.slice(1).join(' - ').trim() || baseName;
          }
          const quality = ext === '.flac' || ext === '.wav' ? 'HI-RES' : ext === '.m4a' ? 'AAC HQ' : '320K HQ';
          tracks.push({
            id,
            title,
            artist,
            fileName: ent.name,
            baseName,
            relPath: rel,
            fullPath: full,
            ext,
            quality,
            size: stat.size
          });
        } catch {
          // skip
        }
      }
    }
  }
  walk(MUSIC_DIR);
  tracks.sort((a, b) => a.title.localeCompare(b.title));
  return tracks;
}

function setCors(res) {
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Range, X-Filename');
}

function sendJson(res, code, obj) {
  setCors(res);
  res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(obj));
}

function serveAudio(req, res, track, asDownload, format) {
  setCors(res);

  // Optional high-quality transcoding if ffmpeg is installed & requested (mp3_320 or m4a_256)
  if (asDownload && HAS_FFMPEG && (format === 'mp3_320' || format === 'm4a_256')) {
    const isMp3 = format === 'mp3_320';
    const outExt = isMp3 ? '.mp3' : '.m4a';
    const outMime = isMp3 ? 'audio/mpeg' : 'audio/mp4';
    const outName = track.baseName + outExt;
    const args = isMp3
      ? ['-i', track.fullPath, '-map', '0:a', '-c:a', 'libmp3lame', '-b:a', '320k', '-f', 'mp3', 'pipe:1']
      : ['-i', track.fullPath, '-map', '0:a', '-c:a', 'aac', '-b:a', '256k', '-movflags', 'frag_keyframe+empty_moov', '-f', 'ipod', 'pipe:1'];

    res.writeHead(200, {
      'Content-Type': outMime,
      'Content-Disposition': `attachment; filename*=UTF-8''${encodeURIComponent(outName)}`
    });
    const ff = spawn('ffmpeg', ['-v', 'error', ...args]);
    ff.stdout.pipe(res);
    req.on('close', () => ff.kill('SIGKILL'));
    return;
  }

  const stat = fs.statSync(track.fullPath);
  const total = stat.size;
  const mime = MIME_MAP[track.ext] || 'application/octet-stream';

  if (asDownload) {
    res.writeHead(200, {
      'Content-Type': mime,
      'Content-Length': total,
      'Content-Disposition': `attachment; filename*=UTF-8''${encodeURIComponent(track.fileName)}`
    });
    fs.createReadStream(track.fullPath).pipe(res);
    return;
  }

  const range = req.headers.range;
  if (range) {
    const match = /bytes=(\d*)-(\d*)/.exec(range);
    const start = match && match[1] ? parseInt(match[1], 10) : 0;
    const end = match && match[2] ? Math.min(parseInt(match[2], 10), total - 1) : total - 1;
    if (start >= total || end >= total || start > end) {
      res.writeHead(416, { 'Content-Range': `bytes */${total}` });
      res.end();
      return;
    }
    res.writeHead(206, {
      'Content-Range': `bytes ${start}-${end}/${total}`,
      'Accept-Ranges': 'bytes',
      'Content-Length': end - start + 1,
      'Content-Type': mime
    });
    fs.createReadStream(track.fullPath, { start, end }).pipe(res);
  } else {
    res.writeHead(200, {
      'Content-Length': total,
      'Accept-Ranges': 'bytes',
      'Content-Type': mime
    });
    fs.createReadStream(track.fullPath).pipe(res);
  }
}

const DASHBOARD_HTML = `<!DOCTYPE html>
<html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>AuraWave — Servidor Alta Calidad</title>
<style>
  body{margin:0;font-family:system-ui,sans-serif;background:#08080a;color:#f4f4f6;padding:20px;max-width:740px;margin:auto}
  h1{color:#1db954;margin-bottom:4px} p{color:#a1a1aa}
  .card{background:#141418;border:1px solid rgba(255,255,255,.08);border-radius:16px;padding:16px;margin:14px 0}
  input,button{padding:10px 14px;border-radius:999px;border:1px solid rgba(255,255,255,.14);background:#1f1f26;color:#fff;font-weight:700}
  button{background:#1db954;color:#050507;border:none;cursor:pointer}
  .row{display:flex;justify-content:space-between;align-items:center;padding:10px 0;border-bottom:1px solid rgba(255,255,255,.07);gap:10px}
</style></head><body>
<h1>AuraWave — Servidor Personal Hi-Fi</h1>
<p>Sube tu música (FLAC, MP3 320k, M4A AAC, WAV) para escucharla en streaming y bajarla a Música/AuraWave en tu Samsung.</p>
<div class="card">
  <input id="file" type="file" accept="audio/*" multiple />
  <button id="uploadBtn">Subir canciones</button>
  <div id="status" style="margin-top:8px;font-size:.85rem;color:#1db954"></div>
</div>
<div class="card"><h3>Catálogo (<span id="count">0</span>)</h3><div id="list"></div></div>
<script>
async function load(){
  const res = await fetch('/api/tracks'); const data = await res.json();
  document.getElementById('count').textContent = data.tracks.length;
  document.getElementById('list').innerHTML = data.tracks.map(t =>
    '<div class="row"><div><b>'+t.title+'</b><br><small style="color:#a1a1aa">'+t.artist+' · '+t.quality+' · '+(t.size/1048576).toFixed(1)+' MB</small></div>' +
    '<a href="/api/download/'+t.id+'" style="color:#1db954;text-decoration:none;font-weight:700">Descargar</a></div>'
  ).join('') || '<p>Carpeta vacía todavía.</p>';
}
document.getElementById('uploadBtn').onclick = async () => {
  const files = document.getElementById('file').files;
  const st = document.getElementById('status');
  for (const f of files) {
    st.textContent = 'Subiendo ' + f.name + '...';
    await fetch('/api/upload', { method:'POST', headers:{'X-Filename': encodeURIComponent(f.name)}, body: f });
  }
  st.textContent = files.length ? '¡Listo!' : 'Selecciona audios primero.';
  load();
};
load();
</script></body></html>`;

const server = http.createServer((req, res) => {
  if (req.method === 'OPTIONS') {
    setCors(res);
    res.writeHead(204);
    res.end();
    return;
  }

  const parsed = url.parse(req.url || '/', true);
  const pathname = parsed.pathname || '/';

  if (req.method === 'GET' && pathname === '/') {
    setCors(res);
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(DASHBOARD_HTML);
    return;
  }

  if (req.method === 'GET' && pathname === '/api/health') {
    sendJson(res, 200, { ok: true, name: 'AuraWave Hi-Fi Server', ffmpeg: HAS_FFMPEG, musicDir: MUSIC_DIR });
    return;
  }

  if (req.method === 'GET' && pathname === '/api/tracks') {
    const q = String(parsed.query.q || '').trim().toLowerCase();
    let tracks = scanLibrary();
    if (q) {
      tracks = tracks.filter(
        (t) => t.title.toLowerCase().includes(q) || t.artist.toLowerCase().includes(q) || t.fileName.toLowerCase().includes(q)
      );
    }
    sendJson(res, 200, {
      ok: true,
      ffmpeg: HAS_FFMPEG,
      total: tracks.length,
      tracks: tracks.map(({ fullPath, ...pub }) => pub)
    });
    return;
  }

  if (req.method === 'GET' && (pathname.startsWith('/api/stream/') || pathname.startsWith('/api/download/'))) {
    const asDownload = pathname.startsWith('/api/download/');
    const id = pathname.split('/').pop();
    const format = String(parsed.query.format || 'original');
    const track = scanLibrary().find((t) => t.id === id);
    if (!track) {
      sendJson(res, 404, { ok: false, error: 'Pista no encontrada' });
      return;
    }
    serveAudio(req, res, track, asDownload, format);
    return;
  }

  if (req.method === 'POST' && pathname === '/api/upload') {
    const rawName = decodeURIComponent(String(req.headers['x-filename'] || 'audio.m4a'));
    const safeName = path.basename(rawName).replace(/[^a-zA-Z0-9._\-\s()áéíóúÁÉÍÓÚñÑ]/g, '_');
    const ext = path.extname(safeName).toLowerCase();
    if (!AUDIO_EXTS.has(ext)) {
      sendJson(res, 400, { ok: false, error: 'Formato no permitido.' });
      return;
    }
    const dest = path.join(MUSIC_DIR, safeName);
    const out = fs.createWriteStream(dest);
    req.pipe(out);
    out.on('finish', () => sendJson(res, 200, { ok: true, fileName: safeName }));
    out.on('error', () => sendJson(res, 500, { ok: false, error: 'Error guardando archivo' }));
    return;
  }

  sendJson(res, 404, { ok: false, error: 'Ruta no encontrada' });
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`AuraWave Hi-Fi Server activo en http://0.0.0.0:${PORT} | ffmpeg=${HAS_FFMPEG} | Carpeta: ${MUSIC_DIR}`);
});
