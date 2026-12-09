import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { promisify } from 'node:util';
import { alignRanges, copyExport, readTimeline, inspect, validateRanges } from '../media.mjs';

const exec = promisify(execFile);
const temp = await mkdtemp(join(tmpdir(), 'coupe-video-test-'));
const input = join(temp, 'source.mp4');
let server;
let base;
let source;

before(async () => {
  await exec('ffmpeg', ['-v', 'error',
    '-f', 'lavfi', '-i', 'testsrc2=s=160x96:r=25:d=6',
    '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000:duration=6',
    '-f', 'lavfi', '-i', 'sine=frequency=640:sample_rate=48000:duration=6',
    '-map', '0:v', '-map', '1:a', '-map', '2:a', '-c:v', 'libx264', '-g', '25',
    '-keyint_min', '25', '-sc_threshold', '0', '-c:a', 'aac', input]);
  server = spawn(process.execPath, ['server.mjs'], { env: { ...process.env, PORT: '0' } });
  const [line] = await once(server.stdout, 'data');
  base = line.toString().match(/http:\/\/[^\s]+/)[0];
  const response = await fetch(base + '/api/sources', {
    method: 'POST', headers: { 'X-File-Name': encodeURIComponent('sélection.MP4') }, body: await readFile(input),
  });
  source = await response.json();
  assert.equal(response.status, 201, JSON.stringify(source));
});

after(async () => {
  if (server) {
    server.kill('SIGTERM');
    await once(server, 'exit');
  }
  await rm(temp, { recursive: true, force: true });
});

const path = action => `/api/sources/${source.id}/${action}`;
async function post(action, value) {
  const response = await fetch(base + path(action), {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(value),
  });
  return { status: response.status, data: await response.json() };
}

async function hashes(file) {
  const { stdout } = await exec('ffmpeg', ['-v', 'error', '-i', file, '-map', '0:v:0', '-f', 'framemd5', '-']);
  return stdout.split('\n').filter(row => row.startsWith('0,')).map(row => row.split(',').at(-1).trim());
}
async function download(selection, filename) {
  const { status, data } = await post('export', selection);
  assert.equal(status, 201, JSON.stringify(data));
  assert.equal(data.name, 'sélection-montage.MP4');
  const response = await fetch(base + data.url);
  assert.equal(response.status, 200);
  assert.match(response.headers.get('content-disposition'), /s%C3%A9lection-montage\.MP4/);
  const output = join(temp, filename);
  await writeFile(output, Buffer.from(await response.arrayBuffer()));
  return { output, durationMs: data.durationMs };
}

test('la copie assemble les GOP demandés dans l’ordre choisi et garde les codecs', async () => {
  const selection = { mode: 'copy', ranges: [{ start: 4100, end: 4850 }, { start: 1050, end: 1920 }] };
  const expected = [{ start: 4000, end: 5000 }, { start: 1000, end: 2000 }];
  const { marks } = await readTimeline(input, await inspect(input));
  assert.deepEqual(alignRanges(selection.ranges, marks), expected);
  assert.deepEqual((await post('plan', selection)).data.ranges, expected);
  const { output, durationMs } = await download(selection, 'copie.mp4');
  assert.ok(Math.abs(durationMs - 2000) <= 100, durationMs);
  const frames = await hashes(input);
  assert.deepEqual(await hashes(output), [...frames.slice(100, 125), ...frames.slice(25, 50)]);
  const info = await inspect(output);
  assert.equal(info.video.codec_name, 'h264');
  assert.deepEqual(info.audio.map(track => track.codec_name), ['aac', 'aac']);
});

test('la coupe précise conserve les pixels entre images clés et les deux pistes audio', async () => {
  const selection = { mode: 'exact', ranges: [{ start: 4119, end: 4879 }, { start: 251, end: 719 }] };
  const { output, durationMs } = await download(selection, 'precis.mp4');
  const frames = await hashes(input);
  assert.deepEqual(await hashes(output), [...frames.slice(103, 122), ...frames.slice(7, 18)]);
  assert.ok(Math.abs(durationMs - 1228) <= 80, durationMs);
  const info = await inspect(output);
  assert.equal(info.video.codec_name, 'h264');
  assert.deepEqual(info.audio.map(track => track.codec_name), ['aac', 'aac']);
});

test('les intervalles invalides et les appels intersites sont rejetés', async () => {
  assert.throws(() => validateRanges([{ start: 1, end: 1 }], 1000));
  const result = await post('plan', { mode: 'copy', ranges: [{ start: 20, end: 6001 }] });
  assert.equal(result.status, 422);
  const shorterThanOneFrame = await post('plan', { mode: 'exact', ranges: [{ start: 5, end: 15 }] });
  assert.equal(shorterThanOneFrame.status, 422);
  assert.match(shorterThanOneFrame.data.error, /segment 1 ne contient aucune image/);
  const response = await fetch(base + path('plan'), {
    method: 'POST', headers: { Origin: 'https://exemple.fr' }, body: '{}',
  });
  assert.equal(response.status, 403);
});


test('la copie WebM/Opus coupe sur les bons paquets malgré le décalage initial de l’audio', async () => {
  const folder = join(temp, 'webm');
  await mkdir(folder);
  const source = join(folder, 'source.webm');
  const output = join(folder, 'montage.webm');
  await exec('ffmpeg', ['-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=s=160x96:r=25:d=4',
    '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000:duration=4',
    '-c:v', 'libvpx-vp9', '-g', '25', '-threads', '2', '-c:a', 'libopus', source]);
  const info = await inspect(source);
  const { marks } = await readTimeline(source, info);
  const ranges = alignRanges([{ start: 1900, end: 2850 }, { start: 170, end: 730 }], marks);
  await copyExport({ source, info, folder, extension: '.webm', output, marks, ranges });
  const frames = await hashes(source);
  assert.deepEqual(await hashes(output), [...frames.slice(25, 75), ...frames.slice(0, 25)]);
  const result = await inspect(output);
  assert.equal(result.video.codec_name, 'vp9');
  assert.equal(result.audio[0].codec_name, 'opus');
});
