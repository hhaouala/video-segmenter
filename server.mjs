import { createServer } from 'node:http';
import { createReadStream, createWriteStream } from 'node:fs';
import { mkdtemp, mkdir, rm, stat } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { extname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { pipeline } from 'node:stream/promises';
import { randomUUID } from 'node:crypto';
import { MediaError, alignRanges, browserPreview, containers, copyExport, exactExport, inspect, readProbe, readTimeline, validateFrameRanges, validateRanges } from './media.mjs';

const host = '127.0.0.1';
const port = Number(process.env.PORT ?? 5178);
const root = await mkdtemp(join(tmpdir(), 'coupe-video-'));
const publicDir = fileURLToPath(new URL('./public/', import.meta.url));
const sources = new Map();
const shutdown = new AbortController();
const staticFiles = new Map([
  ['/', ['index.html', 'text/html; charset=utf-8']],
  ['/style.css', ['style.css', 'text/css; charset=utf-8']],
  ['/app.js', ['app.js', 'text/javascript; charset=utf-8']],
]);

function json(res, status, value) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(value));
}

async function body(req) {
  let total = 0;
  const chunks = [];
  for await (const chunk of req) {
    total += chunk.length;
    if (total > 16384) throw new MediaError('La sélection est trop volumineuse.');
    chunks.push(chunk);
  }
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    throw new MediaError('La sélection envoyée est invalide.');
  }
}

async function sendFile(req, res, path, type, filename) {
  const size = (await stat(path)).size;
  const headers = { 'Content-Type': type, 'Accept-Ranges': 'bytes' };
  if (filename) headers['Content-Disposition'] = "attachment; filename*=UTF-8''" + encodeURIComponent(filename).replace(/['()*]/g, c => '%' + c.charCodeAt(0).toString(16));
  let start = 0;
  let end = size - 1;
  if (req.headers.range) {
    const range = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range);
    if (range?.[1]) {
      start = Number(range[1]);
      if (range[2]) end = Math.min(end, Number(range[2]));
    } else if (range?.[2]) {
      start = Math.max(0, size - Number(range[2]));
    }
    if (!range || !(range[1] || range[2]) || start > end) {
      res.writeHead(416, { 'Content-Range': `bytes */${size}` }).end();
      return;
    }
    headers['Content-Range'] = `bytes ${start}-${end}/${size}`;
  }
  headers['Content-Length'] = end - start + 1;
  res.writeHead(req.headers.range ? 206 : 200, headers);
  if (req.method === 'HEAD') res.end();
  else await pipeline(createReadStream(path, { start, end }), res);
}

async function saveSource(req, res, signal) {
  let name;
  try {
    name = decodeURIComponent(req.headers['x-file-name'] ?? '').split(/[/\\]/).pop();
  } catch {
    throw new MediaError('Le nom du fichier est invalide.');
  }
  const originalExtension = extname(name);
  const extension = originalExtension.toLowerCase();
  if (!Object.hasOwn(containers, extension)) {
    req.resume();
    throw new MediaError('Choisissez une vidéo MP4, M4V, MOV, MKV ou WebM.');
  }
  const id = randomUUID();
  const folder = join(root, id);
  const source = join(folder, 'source' + extension);
  await mkdir(folder);
  try {
    await pipeline(req, createWriteStream(source, { flags: 'wx' }), { signal });
    const info = await inspect(source, signal);
    const entry = { id, folder, source, info, extension, originalExtension, name, exports: new Map(), busy: false };
    sources.set(id, entry);
    const { video, audio, exact, durationMs } = info;
    json(res, 201, {
      id, name, durationMs, exact, videoCodec: video.codec_name, audioCodecs: audio.map(track => track.codec_name),
      audioReencoded: audio.some(track => ['aac', 'opus', 'vorbis', 'mp3'].includes(track.codec_name)),
      width: video.width, height: video.height, extension: originalExtension, fps: video.avg_frame_rate,
    });
  } catch (error) {
    await rm(folder, { recursive: true, force: true });
    throw error;
  }
}

async function locked(entry, res, fn) {
  if (entry.busy) return json(res, 409, { error: 'Un traitement est déjà en cours pour cette vidéo.' });
  entry.busy = true;
  try {
    await fn();
  } finally {
    entry.busy = false;
  }
}

async function prepare(entry, selection, signal) {
  const { mode, ranges } = selection ?? {};
  const requested = validateRanges(ranges, entry.info.durationMs);
  if (mode !== 'copy' && !(mode === 'exact' && entry.info.exact)) {
    throw new MediaError('Ce mode d’export n’est pas disponible pour les pistes de ce fichier.');
  }
  entry.timeline ??= await readTimeline(entry.source, entry.info, signal);
  if (mode === 'copy') return alignRanges(requested, entry.timeline.marks);
  validateFrameRanges(requested, entry.timeline.frameTimes);
  return requested;
}

async function exportSelection(entry, selection, signal) {
  const ranges = await prepare(entry, selection, signal);
  const id = randomUUID();
  const folder = join(entry.folder, id);
  await mkdir(folder);
  const output = join(folder, 'montage' + entry.extension);
  try {
    const options = { ...entry, marks: entry.timeline.marks, ranges, output, folder, signal };
    if (selection.mode === 'copy') await copyExport(options);
    else await exactExport(options);
    const result = await readProbe(output, signal);
    const video = result.streams.filter(track => track.codec_type === 'video' && !track.disposition?.attached_pic);
    const audio = result.streams.filter(track => track.codec_type === 'audio');
    if (video.length !== 1 || video[0].codec_name !== entry.info.video.codec_name ||
        audio.length !== entry.info.audio.length ||
        audio.some((track, index) => track.codec_name !== entry.info.audio[index].codec_name)) {
      throw new MediaError('L’export ne conserve pas tous les codecs de la source.');
    }
    const durationMs = Math.round(Number(result.format.duration) * 1000);
    if (!Number.isFinite(durationMs) || durationMs <= 0) throw new MediaError('La sélection ne produit aucune vidéo lisible.');
    const name = entry.name.slice(0, -entry.originalExtension.length) + '-montage' + entry.originalExtension;
    entry.exports.set(id, { output, name });
    return { url: `/api/sources/${entry.id}/downloads/${id}`, name, durationMs };
  } catch (error) {
    await rm(folder, { recursive: true, force: true });
    throw error;
  }
}

const server = createServer({ requestTimeout: 0 }, async (req, res) => {
  const validHosts = [`${host}:${server.address().port}`, `localhost:${server.address().port}`];
  if (!validHosts.includes(req.headers.host) || (req.headers.origin && req.headers.origin !== `http://${req.headers.host}`) ||
      ['cross-site', 'same-site'].includes(req.headers['sec-fetch-site'])) {
    return json(res, 403, { error: 'Ce service est réservé à cet éditeur local.' });
  }
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Content-Security-Policy', "default-src 'self'; style-src 'self' 'unsafe-inline'; media-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'");
  const { pathname } = new URL(req.url, `http://${host}:${port}`);
  const abort = new AbortController();
  const signal = AbortSignal.any([abort.signal, shutdown.signal]);
  res.on('close', () => {
    if (!res.writableFinished) abort.abort();
  });
  const reading = req.method === 'GET' || req.method === 'HEAD';

  try {
    const file = staticFiles.get(pathname);
    if (file && reading) return await sendFile(req, res, join(publicDir, file[0]), file[1]);
    if (req.method === 'POST' && pathname === '/api/sources') return await saveSource(req, res, signal);
    const route = /^\/api\/sources\/([0-9a-f-]+)(?:\/(plan|preview|export|downloads)(?:\/([0-9a-f-]+))?)?$/.exec(pathname);
    const entry = route && sources.get(route[1]);
    if (!entry) return json(res, 404, { error: 'Vidéo ou action introuvable.' });
    const action = route[2];

    if (!action && req.method === 'DELETE') {
      return await locked(entry, res, async () => {
        await rm(entry.folder, { recursive: true, force: true });
        sources.delete(entry.id);
        res.writeHead(204).end();
      });
    }
    if (action === 'preview') {
      const preview = join(entry.folder, 'apercu.mp4');
      if (req.method === 'POST') {
        return await locked(entry, res, async () => {
          if (!entry.preview) {
            try {
              await browserPreview(entry.source, preview, signal);
              entry.preview = true;
            } catch (error) {
              await rm(preview, { force: true });
              throw error;
            }
          }
          json(res, 200, { url: pathname });
        });
      }
      if (reading && entry.preview) return await sendFile(req, res, preview, 'video/mp4');
    }
    if (action === 'plan' && req.method === 'POST') {
      return await locked(entry, res, async () => json(res, 200, { ranges: await prepare(entry, await body(req), signal) }));
    }
    if (action === 'export' && req.method === 'POST') {
      return await locked(entry, res, async () => json(res, 201, await exportSelection(entry, await body(req), signal)));
    }
    const download = action === 'downloads' && entry.exports.get(route[3]);
    if (reading && download) return await sendFile(req, res, download.output, 'application/octet-stream', download.name);
    json(res, 404, { error: 'Action introuvable.' });
  } catch (error) {
    if (res.destroyed || signal.aborted) return;
    if (res.headersSent) return res.destroy();
    if (error instanceof MediaError) return json(res, 422, { error: error.message.replaceAll(root, '[fichier temporaire]') });
    console.error(error);
    json(res, 500, { error: 'Le traitement local a échoué. Vérifiez le stockage disponible et le journal du terminal.' });
  }
});

server.on('error', async error => {
  await rm(root, { recursive: true, force: true });
  console.error(error.message);
  process.exitCode = 1;
});
server.listen(port, host, () => console.log(`Coupe Vidéo — http://${host}:${server.address().port}`));

for (const name of ['SIGINT', 'SIGTERM']) {
  process.once(name, () => {
    shutdown.abort();
    server.close(async () => { await rm(root, { recursive: true, force: true }); });
  });
}
