import { spawn } from 'node:child_process';
import { readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

export const containers = {
  '.mp4': 'mp4', '.m4v': 'mp4', '.mov': 'mov',
  '.mkv': 'matroska', '.webm': 'webm',
};

const videoEncoders = {
  h264: ['libx264', '-qp', '0', '-preset', 'fast'],
  hevc: ['libx265', '-x265-params', 'lossless=1:pools=2:frame-threads=2', '-preset', 'fast'],
  vp9: ['libvpx-vp9', '-lossless', '1', '-deadline', 'good', '-cpu-used', '3'],
  ffv1: ['ffv1', '-level', '3'],
};
const audioEncoders = {
  aac: ['aac', '-q:a', '2'],
  opus: ['libopus', '-b:a', '192k'],
  vorbis: ['libvorbis', '-q:a', '6'],
  mp3: ['libmp3lame', '-q:a', '2'],
  flac: ['flac'],
  alac: ['alac'],
  pcm_s16le: ['pcm_s16le'],
  pcm_s24le: ['pcm_s24le'],
  pcm_s32le: ['pcm_s32le'],
  pcm_f32le: ['pcm_f32le'],
  pcm_s16be: ['pcm_s16be'],
  pcm_s24be: ['pcm_s24be'],
};
const inputOptions = ['-protocol_whitelist', 'file', '-format_whitelist', 'mov,matroska,webm'];
const ffmpegOptions = ['-hide_banner', '-nostdin', '-loglevel', 'error', '-xerror'];
const maxSegments = 48;

export class MediaError extends Error {}

function run(command, args, signal) {
  return new Promise((resolve, reject) => {
    signal?.throwIfAborted();
    const child = spawn(command, args, { stdio: ['ignore', 'pipe', 'pipe'], signal, killSignal: 'SIGKILL', windowsHide: true });
    const chunks = [];
    let stderr = '';
    let launchError;
    child.stdout.on('data', chunk => chunks.push(chunk));
    child.stderr.on('data', chunk => { stderr = (stderr + chunk).slice(-6000); });
    child.on('error', error => { launchError = error; });
    child.on('close', code => {
      if (signal?.aborted) return reject(signal.reason);
      if (launchError?.code === 'ENOENT') return reject(new MediaError(`${command} doit être installé et accessible dans le PATH.`));
      if (launchError) return reject(launchError);
      if (code !== 0) return reject(new MediaError(stderr.trim() || `${command} a interrompu le traitement.`));
      resolve(Buffer.concat(chunks).toString('utf8'));
    });
  });
}

export function readProbe(source, signal) {
  return run('ffprobe', ['-v', 'error', ...inputOptions, '-show_format', '-show_streams', '-of', 'json', source], signal).then(JSON.parse);
}

export async function inspect(source, signal) {
  const { streams, format } = await readProbe(source, signal);
  const pictures = streams.filter(stream => stream.codec_type === 'video' && !stream.disposition?.attached_pic);
  if (pictures.length !== 1) throw new MediaError('Le fichier doit contenir une seule piste vidéo principale.');
  const video = pictures[0];
  const audio = streams.filter(stream => stream.codec_type === 'audio');
  const durationMs = Math.round(Number(format.duration) * 1000);
  if (!Number.isSafeInteger(durationMs) || durationMs <= 0) {
    throw new MediaError('FFprobe ne trouve pas la durée de cette vidéo.');
  }
  const exact = Boolean(videoEncoders[video.codec_name] && audio.every(stream => audioEncoders[stream.codec_name]));
  return { video, audio, durationMs, startTime: Number(format.start_time) || 0, exact };
}

const seconds = ms => (ms / 1000).toFixed(6);
const micros = time => time.toFixed(6);

export function validateRanges(ranges, durationMs) {
  if (!Array.isArray(ranges) || ranges.length < 1 || ranges.length > maxSegments) {
    throw new MediaError(`Sélectionnez entre 1 et ${maxSegments} segments.`);
  }
  return ranges.map(range => {
    const { start, end } = range ?? {};
    if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start < 0 || end <= start || end > durationMs) {
      throw new MediaError('Une borne de segment est hors de la vidéo ou la durée est nulle.');
    }
    return { start, end };
  });
}

export async function readTimeline(source, info, signal) {
  const data = await run('ffprobe', [
    '-v', 'error', ...inputOptions, '-select_streams', String(info.video.index),
    '-show_packets', '-show_entries', 'packet=pts_time,flags',
    '-of', 'compact=p=0:nk=1', source,
  ], signal);
  const marks = new Map();
  const frameTimes = [];
  for (const row of data.split('\n')) {
    const [pts, flags] = row.split('|');
    const time = Number(pts) - info.startTime;
    const ms = Math.round(time * 1000);
    if (!Number.isFinite(time)) continue;
    frameTimes.push(Math.round(time * 1000000));
    if (flags?.includes('K') && ms >= 0 && ms < info.durationMs) marks.set(ms, Math.max(time, 0));
  }
  if (marks.size) marks.set(info.durationMs, null);
  const boundaries = [...marks].sort(([a], [b]) => a - b).map(([ms, time]) => ({ ms, time }));
  return { marks: boundaries, frameTimes };
}

export function validateFrameRanges(ranges, frameTimes) {
  if (!frameTimes.length) throw new MediaError('Les images de cette vidéo ne sont pas horodatées.');
  for (const [index, { start, end }] of ranges.entries()) {
    if (!frameTimes.some(pts => pts >= start * 1000 && pts < end * 1000)) {
      throw new MediaError(`Le segment ${index + 1} ne contient aucune image horodatée dans cet intervalle. Élargissez sa sélection.`);
    }
  }
}

export function alignRanges(ranges, marks) {
  if (!marks.length) throw new MediaError('Aucune image clé exploitable. Essayez le mode précis.');
  return ranges.map(({ start, end }) => {
    const first = marks.findIndex(mark => mark.ms >= start);
    const startMark = marks[first]?.ms === start ? marks[first] : marks[Math.max(0, first - 1)];
    const endMark = marks.find(mark => mark.ms >= end);
    if (!startMark || !endMark || startMark.ms >= endMark.ms) {
      throw new MediaError('Ce segment ne contient aucune image clé exploitable. Essayez le mode précis.');
    }
    return { start: startMark.ms, end: endMark.ms };
  });
}

function trackMaps(info) {
  return [info.video, ...info.audio].flatMap(stream => ['-map', `0:${stream.index}`]);
}

function audioSettings(info) {
  return info.audio.flatMap((stream, index) => {
    const [encoder, ...options] = audioEncoders[stream.codec_name];
    const settings = options.flatMap((option, position) => position % 2 ? [option] : [`${option}:${index}`]);
    return [`-c:a:${index}`, encoder, ...settings];
  });
}

export async function copyExport({ source, info, ranges, marks, output, folder, extension, signal }) {
  const boundaries = [...new Set(ranges.flatMap(({ start, end }) => [start, end]))]
    .filter(ms => ms > marks[0].ms && ms < info.durationMs).sort((a, b) => a - b);
  const selectedStarts = [marks[0].ms, ...boundaries];
  const partName = index => `part-${index}${extension}`;
  if (!boundaries.length && ranges.length === 1 && ranges[0].start === 0) {
    return run('ffmpeg', [...ffmpegOptions, ...inputOptions, '-i', source, ...trackMaps(info),
      '-map_chapters', '-1', '-c', 'copy', '-f', containers[extension], output], signal);
  }
  if (boundaries.length) {
    // The segment muxer takes times relative to the first video packet, even when audio starts earlier.
    const splitTimes = boundaries.map(ms => micros(marks.find(mark => mark.ms === ms).time - marks[0].time));
    await run('ffmpeg', [
      ...ffmpegOptions, ...inputOptions, '-i', source, ...trackMaps(info), '-map_chapters', '-1',
      '-c', 'copy', '-f', 'segment', '-segment_format', containers[extension], '-segment_times', splitTimes.join(','),
      '-segment_time_delta', '0.000002', '-reset_timestamps', '1', '-segment_list', join(folder, 'parts.csv'),
      join(folder, partName('%d')),
    ], signal);
    const parts = (await readFile(join(folder, 'parts.csv'), 'utf8')).trim().split('\n');
    if (parts.length !== selectedStarts.length) {
      throw new MediaError('Les images clés de ce fichier ne permettent pas cette copie. Essayez le mode précis.');
    }
  } else {
    await run('ffmpeg', [...ffmpegOptions, ...inputOptions, '-i', source, ...trackMaps(info),
      '-map_chapters', '-1', '-c', 'copy', '-f', containers[extension], join(folder, partName(0))], signal);
  }

  const lines = ['ffconcat version 1.0'];
  for (const { start, end } of ranges) {
    const first = selectedStarts.indexOf(start);
    for (let index = first; index < selectedStarts.length && selectedStarts[index] < end; index++) {
      const stop = selectedStarts[index + 1] ?? info.durationMs;
      lines.push(`file '${partName(index)}'`, `duration ${seconds(stop - selectedStarts[index])}`);
    }
  }
  const list = join(folder, 'selection.ffconcat');
  await writeFile(list, lines.join('\n') + '\n');
  await run('ffmpeg', [...ffmpegOptions, '-f', 'concat', '-safe', '1', '-protocol_whitelist', 'file',
    '-i', list, '-map', '0', '-c', 'copy', '-f', containers[extension], output], signal);
}

export async function exactExport({ source, info, ranges, output, extension, signal }) {
  if (!info.exact) throw new MediaError('Il manque un encodeur équivalent pour ce codec. Le mode sans réencodage reste disponible.');
  const inputs = [];
  const filters = [];
  const concatInputs = [];
  for (const [index, { start, end }] of ranges.entries()) {
    const length = seconds(end - start);
    inputs.push(...inputOptions, '-threads', '1', '-ss', seconds(start), '-t', length, '-i', source);
    filters.push(`[${index}:${info.video.index}]trim=end=${length},setpts=PTS-STARTPTS[v${index}]`);
    concatInputs.push(`[v${index}]`);
    for (const [track, stream] of info.audio.entries()) {
      filters.push(`[${index}:${stream.index}]aresample=async=1:first_pts=0,apad,atrim=duration=${length},asetpts=PTS-STARTPTS[a${index}_${track}]`);
      concatInputs.push(`[a${index}_${track}]`);
    }
  }

  const audioLabels = info.audio.map((_, index) => `[audio${index}]`);
  filters.push(`${concatInputs.join('')}concat=n=${ranges.length}:v=1:a=${audioLabels.length}[video]${audioLabels.join('')}`);
  const maps = ['[video]', ...audioLabels].flatMap(label => ['-map', label]);
  const audioMetadata = info.audio.flatMap((stream, index) => {
    const disposition = Object.entries(stream.disposition ?? {}).filter(([, enabled]) => enabled).map(([name]) => name);
    return [
      `-disposition:a:${index}`, disposition.join('+') || '0',
      ...['language', 'title'].filter(key => stream.tags?.[key]).flatMap(key => [`-metadata:s:a:${index}`, `${key}=${stream.tags[key]}`]),
    ];
  });
  const [encoder, ...options] = videoEncoders[info.video.codec_name];
  await run('ffmpeg', [
    ...ffmpegOptions, '-filter_complex_threads', '2', ...inputs, '-filter_complex', filters.join(';'), ...maps,
    '-map_chapters', '-1', '-c:v', encoder, ...options, '-threads:v', '4',
    '-fps_mode', 'passthrough', '-enc_time_base:v', '1:1000000', '-pix_fmt', `+${info.video.pix_fmt}`,
    ...audioSettings(info), ...audioMetadata, '-f', containers[extension], output,
  ], signal);
}

export function browserPreview(source, output, signal) {
  return run('ffmpeg', [
    ...ffmpegOptions, ...inputOptions, '-i', source, '-map', '0:V:0', '-map', '0:a:0?',
    '-vf', "scale=w='min(iw,1280)':h=-2:force_divisible_by=2", '-pix_fmt', 'yuv420p',
    '-c:v', 'libx264', '-crf', '23', '-preset', 'veryfast', '-threads:v', '4',
    '-c:a', 'aac', '-b:a', '128k', '-movflags', '+faststart', output,
  ], signal);
}
