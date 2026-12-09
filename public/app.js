const el = id => document.getElementById(id);
const video = el('video');
const fileInput = el('file');
const timeline = el('timeline');
const lane = el('lane');
const modal = el('export-dialog');
const colors = ['#2dd4bf', '#a78bfa', '#fb7185', '#60a5fa', '#a3e635', '#f8ae6d'];
const maximumSegments = 48;
let source = null;
let segments = [];
let activeId = null;
let serial = 0;
let position = 0;
let pendingSeek = 0;
let previewStop = null;
let localUrl;
let uploading = false;
let previewLoading = false;
let usingProxy = false;
let pointer = null;
let exportAbort = null;

const selected = () => segments.find(segment => segment.id === activeId);
const duration = () => source?.durationMs ?? 0;
const clamp = (number, low, high) => Math.min(high, Math.max(low, number));
const color = segment => colors[(segment.id - 1) % colors.length];
const sum = ranges => ranges.reduce((total, { start, end }) => total + end - start, 0);
const route = (action = '') => `/api/sources/${source.id}${action}`;

function timecode(ms) {
  const part = (number, digits = 2) => String(number).padStart(digits, '0');
  return `${part(Math.floor(ms / 3600000))}:${part(Math.floor(ms / 60000) % 60)}:${part(Math.floor(ms / 1000) % 60)}.${part(ms % 1000, 3)}`;
}

function parseTime(value) {
  const match = /^(\d+):([0-5]\d):([0-5]\d)[.,](\d{3})$/.exec(value.trim());
  if (!match) return null;
  const [, hours, minutes, seconds, milliseconds] = match;
  const result = Number(hours) * 3600000 + Number(minutes) * 60000 + Number(seconds) * 1000 + Number(milliseconds);
  return Number.isSafeInteger(result) ? result : null;
}

function status(message, error = false) {
  el('status').textContent = message;
  el('status').toggleAttribute('data-error', error);
}

function button(label, accessibleName, onClick) {
  const control = document.createElement('button');
  control.type = 'button';
  control.className = 'button';
  control.textContent = label;
  control.setAttribute('aria-label', accessibleName);
  control.title = accessibleName;
  control.addEventListener('click', onClick);
  return control;
}

function percent(ms) {
  return `${duration() ? 100 * ms / duration() : 0}%`;
}

function paintPosition() {
  const formatted = timecode(position);
  el('play-position').value = formatted;
  el('seek').value = position;
  el('seek').setAttribute('aria-valuetext', formatted);
  el('playhead').style.left = percent(position);
  el('playhead').hidden = !source;
}

function seek(ms) {
  position = clamp(Math.round(ms), 0, duration());
  pendingSeek = position;
  if (video.readyState >= HTMLMediaElement.HAVE_METADATA) {
    // At EOF the last decoded frame is still the preview for this boundary.
    const maxTime = Math.max(0, video.duration - 0.0001);
    video.currentTime = Math.min(position / 1000, maxTime);
  }
  paintPosition();
}

function pause() {
  previewStop = null;
  video.pause();
}

function select(id, show = true) {
  activeId = id;
  pause();
  const segment = selected();
  if (segment && show) seek(segment.start);
  renderSegments();
}

function playSelection() {
  const segment = selected();
  if (!segment || video.readyState < HTMLMediaElement.HAVE_METADATA) return;
  previewStop = segment.end;
  seek(segment.start);
  video.play().catch(error => {
    if (error.name !== 'AbortError') status(error.message, true);
  });
}

function updatePosition() {
  if (video.seeking) return;
  if (previewStop !== null && video.currentTime * 1000 >= previewStop) {
    const end = previewStop;
    pause();
    seek(end);
    return;
  }
  position = clamp(Math.round(video.currentTime * 1000), 0, duration());
  paintPosition();
}

let playbackFrame;
function duringPlayback() {
  updatePosition();
  if (!video.paused) playbackFrame = requestAnimationFrame(duringPlayback);
}
function getTitle(index) { return `Segment ${index + 1}`; }

function shiftSegment(id, amount) {
  const index = segments.findIndex(item => item.id === id);
  const target = index + amount;
  if (target < 0 || target >= segments.length) return;
  [segments[index], segments[target]] = [segments[target], segments[index]];
  renderSegments();
  el('segments').children[target].querySelector('.segment-select').focus();
}

function removeSegment(id) {
  const index = segments.findIndex(item => item.id === id);
  segments.splice(index, 1);
  if (activeId === id) select(segments[Math.min(index, segments.length - 1)]?.id ?? null);
  else renderSegments();
  (el('segments').children[Math.min(index, segments.length - 1)]?.querySelector('.segment-select') ?? el('add')).focus();
}

function addSegment(start, end) {
  if (!source || segments.length >= maximumSegments) return;
  const segment = { id: ++serial, start, end };
  segments.push(segment);
  select(segment.id);
}

function addAtCursor() {
  const start = position < duration() ? position : Math.max(0, duration() - 5000);
  addSegment(start, Math.min(start + 5000, duration()));
}

function setBound(bound, value, keepField = null) {
  const segment = selected();
  if (!segment) return;
  const limit = bound === 'start' ? clamp(value, 0, segment.end - 1) : clamp(value, segment.start + 1, duration());
  segment[bound] = limit;
  pause();
  seek(limit);
  renderSegments(keepField);
}

function renderInspector(keepField) {
  const segment = selected();
  const inspector = el('inspector');
  inspector.hidden = !segment;
  if (!segment) return;
  el('inspector-title').textContent = getTitle(segments.indexOf(segment));
  inspector.style.setProperty('--segment-color', color(segment));
  for (const [field, value] of [['start', segment.start], ['end', segment.end], ['clip-duration', segment.end - segment.start]]) {
    if (field !== keepField) {
      el(field).value = timecode(value);
      el(field).removeAttribute('aria-invalid');
    }
  }
  el('play-clip').disabled = video.readyState < HTMLMediaElement.HAVE_METADATA;
  for (const control of document.querySelectorAll('[data-bound]')) {
    if (control.dataset.bound === 'start') {
      control.disabled = control.dataset.step === '-1' ? segment.start === 0 : segment.start === segment.end - 1;
    } else {
      control.disabled = control.dataset.step === '-1' ? segment.end === segment.start + 1 : segment.end === duration();
    }
  }
}

function renderList() {
  const list = el('segments');
  list.replaceChildren();
  el('empty-segments').hidden = segments.length > 0;
  el('count').textContent = segments.length;
  for (const [index, segment] of segments.entries()) {
    const row = document.createElement('li');
    row.className = 'segment-row';
    row.style.setProperty('--segment-color', color(segment));
    row.toggleAttribute('data-active', segment.id === activeId);
    const choose = button('', getTitle(index), () => {
      select(segment.id);
      list.children[index].querySelector('.segment-select').focus();
    });
    choose.className = 'segment-select';
    choose.setAttribute('aria-pressed', String(segment.id === activeId));
    const dot = document.createElement('span');
    dot.className = 'segment-dot';
    const title = document.createElement('span');
    title.className = 'segment-title';
    title.textContent = getTitle(index);
    const length = document.createElement('time');
    length.className = 'mono';
    length.textContent = timecode(segment.end - segment.start);
    title.append(length);
    const bounds = document.createElement('span');
    bounds.className = 'segment-times mono';
    bounds.textContent = `${timecode(segment.start)} → ${timecode(segment.end)}`;
    choose.append(dot, title, bounds);

    const actions = document.createElement('div');
    actions.className = 'row-actions';
    const up = button('↑', `Monter le segment ${index + 1}`, () => shiftSegment(segment.id, -1));
    up.disabled = index === 0;
    const down = button('↓', `Descendre le segment ${index + 1}`, () => shiftSegment(segment.id, 1));
    down.disabled = index + 1 === segments.length;
    const remove = button('×', `Supprimer le segment ${index + 1}`, () => removeSegment(segment.id));
    actions.append(up, down, remove);
    row.append(choose, actions);
    list.append(row);
  }
}

function renderTimeline() {
  const track = el('clips');
  track.replaceChildren();
  const levels = [];
  const chronological = [...segments].sort((a, b) => a.start - b.start);
  for (const segment of chronological) {
    let level = levels.findIndex(end => end <= segment.start);
    if (level < 0) level = levels.length;
    levels[level] = segment.end;
    const index = segments.indexOf(segment);
    const clip = document.createElement('div');
    clip.className = 'timeline-clip';
    clip.dataset.segment = segment.id;
    clip.style.setProperty('--segment-color', color(segment));
    clip.style.setProperty('--clip-top', `${10 + level * 40}px`);
    clip.style.left = percent(segment.start);
    clip.style.width = percent(segment.end - segment.start);
    const choose = button(String(index + 1), `Sélectionner le segment ${index + 1} sur la timeline`, () => {
      select(segment.id);
      track.querySelector(`[data-segment="${segment.id}"] .pick-clip`).focus();
    });
    choose.className = 'pick-clip';
    choose.setAttribute('aria-pressed', String(segment.id === activeId));
    clip.append(choose);
    if (segment.id === activeId) {
      clip.classList.add('active');
      for (const boundary of ['start', 'end']) {
        const handle = button('', boundary === 'start' ? 'Régler le début du segment' : 'Régler la fin du segment',
          () => el(boundary).focus());
        handle.className = 'handle';
        handle.dataset.handle = boundary;
        if (boundary === 'start') clip.prepend(handle);
        else clip.append(handle);
      }
    }
    track.append(clip);
  }
  lane.style.setProperty('--lane-height', `${Math.max(64, 20 + levels.length * 40)}px`);
}

function renderSegments(keepField = null) {
  renderList();
  renderInspector(keepField);
  renderTimeline();
  const canAdd = Boolean(source && segments.length < maximumSegments);
  el('add').disabled = !canAdd;
  el('add-timeline').disabled = !canAdd;
  el('export').disabled = !source || !segments.length || uploading || previewLoading;
  el('total').value = timecode(sum(segments));
}

function renderTicks() {
  const ticks = el('ticks');
  ticks.replaceChildren();
  for (let index = 0; index <= 6; index++) {
    const tick = document.createElement('span');
    tick.className = 'tick';
    tick.style.left = `${index * 100 / 6}%`;
    const time = timecode(Math.round(duration() * index / 6));
    tick.textContent = duration() ? time.slice(duration() >= 3600000 ? 0 : 3, 8) : '—';
    if (duration() && duration() < 6000) tick.textContent = time.slice(3);
    ticks.append(tick);
  }
}

function renderSource() {
  const ready = Boolean(source && video.readyState >= HTMLMediaElement.HAVE_METADATA);
  for (const key of ['seek', 'play', 'back', 'forward', 'mute']) el(key).disabled = !ready;
  el('source-duration').textContent = timecode(duration());
  el('filename').textContent = source?.name ?? '';
  el('filename').title = source?.name ?? '';
  el('source-meta').textContent = source ? `${source.width} × ${source.height} · ${source.videoCodec.toUpperCase()} · ${source.extension}` : '';
  el('seek').max = duration();
  el('open').disabled = uploading || previewLoading;
  el('open-empty').disabled = uploading || previewLoading;
  el('mode').disabled = !source;
  el('mode').querySelector('[value="exact"]').disabled = !source?.exact;
  renderTicks();
  paintPosition();
  renderSegments();
  describeMode();
}

async function request(url, options = {}) {
  const response = await fetch(url, options);
  const result = await response.json();
  if (!response.ok) throw new Error(result.error ?? 'Le traitement a échoué.');
  return result;
}

function upload(file) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/sources');
    xhr.responseType = 'json';
    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
    xhr.upload.onprogress = event => {
      if (event.lengthComputable) status(`Ouverture de la vidéo · ${Math.round(event.loaded * 100 / event.total)} %`);
    };
    xhr.onload = () => xhr.status === 201 ? resolve(xhr.response) : reject(new Error(xhr.response?.error ?? 'Impossible d’ouvrir cette vidéo.'));
    xhr.onerror = () => reject(new Error('Le service local ne répond plus.'));
    xhr.send(file);
  });
}

async function openFile(file) {
  if (!file || uploading || previewLoading || modal.open) return;
  uploading = true;
  renderSource();
  status('Ouverture de la vidéo…');
  try {
    const replacement = await upload(file);
    if (source) fetch(route(), { method: 'DELETE' }).catch(() => {});
    pause();
    if (localUrl) URL.revokeObjectURL(localUrl);
    localUrl = URL.createObjectURL(file);
    source = replacement;
    position = pendingSeek = 0;
    segments = [];
    activeId = null;
    serial = 0;
    usingProxy = false;
    el('mode').value = 'copy';
    video.src = localUrl;
    video.hidden = false;
    el('empty-source').hidden = true;
    status('');
  } catch (error) {
    status(error.message, true);
  } finally {
    uploading = false;
    fileInput.value = '';
    renderSource();
  }
}

async function useProxy() {
  if (!source || previewLoading) return;
  if (usingProxy) {
    status('Le lecteur ne peut pas afficher l’aperçu. Les bornes restent modifiables sur la timeline.', true);
    return;
  }
  previewLoading = true;
  usingProxy = true;
  renderSource();
  status('Préparation d’un aperçu compatible avec ce navigateur…');
  try {
    const { url } = await request(route('/preview'), { method: 'POST' });
    video.src = url;
    status('Aperçu compatible prêt. L’export utilise la vidéo source.');
  } catch (error) {
    status(`Aperçu indisponible. ${error.message}`, true);
  } finally {
    previewLoading = false;
    renderSource();
  }
}

function describeMode() {
  const exact = el('mode').value === 'exact';
  el('mode-help').textContent = exact
    ? `Précis à l’image · vidéo réencodée sans perte de pixels, mêmes codecs et extension.${source?.audioReencoded ? ' Les pistes audio compressées sont réencodées.' : ''}`
    : `Sans réencodage · pistes audio et vidéo copiées, bornes alignées sur les images clés.${source && !source.exact ? ' Le mode précis est indisponible pour ces codecs.' : ''}`;
}

function positionAt(event) {
  const bounds = timeline.getBoundingClientRect();
  return Math.round(clamp((event.clientX - bounds.left) / bounds.width, 0, 1) * duration());
}
timeline.addEventListener('pointerdown', event => {
  if (!source || event.button !== 0 || !event.isPrimary) return;
  const handle = event.target.closest('[data-handle]');
  if (!handle && event.target.closest('.timeline-clip')) return;
  const initial = positionAt(event);
  pointer = {
    id: event.pointerId, x: event.clientX, start: initial, handle: handle?.dataset.handle,
    create: !handle && Boolean(event.target.closest('#lane')) && segments.length < maximumSegments,
    dragging: false,
  };
  if (handle) {
    event.preventDefault();
  } else {
    pause();
    seek(initial);
  }
  timeline.setPointerCapture(event.pointerId);
});

timeline.addEventListener('pointermove', event => {
  if (pointer?.id !== event.pointerId) return;
  const now = positionAt(event);
  if (pointer.handle) {
    if (Math.abs(event.clientX - pointer.x) >= 1) pointer.dragging = true;
    if (pointer.dragging) setBound(pointer.handle, now);
  } else if (pointer.create && (pointer.dragging || Math.abs(event.clientX - pointer.x) > 4)) {
    pointer.dragging = true;
    el('draft').hidden = false;
    el('draft').style.left = percent(Math.min(now, pointer.start));
    el('draft').style.width = percent(Math.abs(now - pointer.start));
    seek(now);
  } else {
    seek(now);
  }
});

timeline.addEventListener('pointerup', event => {
  if (pointer?.id !== event.pointerId) return;
  const { start, handle, create, dragging } = pointer;
  const end = positionAt(event);
  pointer = null;
  el('draft').hidden = true;
  if (handle && !dragging) el(handle).focus();
  if (create && dragging && end !== start) addSegment(Math.min(start, end), Math.max(start, end));
});
timeline.addEventListener('lostpointercapture', () => {
  pointer = null;
  el('draft').hidden = true;
});

function updateField(field, commit) {
  const input = el(field);
  const segment = selected();
  if (!segment) return;
  const value = parseTime(input.value);
  const bound = field === 'clip-duration' ? 'end' : field;
  const target = value === null ? null : field === 'clip-duration' ? segment.start + value : value;
  const valid = target !== null && (bound === 'start' ? target < segment.end : target > segment.start && target <= duration());
  if (valid) setBound(bound, target, commit ? null : field);
  input.toggleAttribute('aria-invalid', !valid);
}

function showPlan(requested, actual) {
  const table = document.createElement('table');
  const header = table.createTHead().insertRow();
  for (const title of ['Segment', 'Sélection', 'Copie']) {
    const cell = document.createElement('th');
    cell.scope = 'col';
    cell.textContent = title;
    header.append(cell);
  }
  const formatRange = ({ start, end }) => `${timecode(start)} → ${timecode(end)}`;
  const rows = table.createTBody();
  for (const [index, range] of actual.entries()) {
    const row = rows.insertRow();
    for (const text of [String(index + 1), formatRange(requested[index]), formatRange(range)]) {
      row.insertCell().textContent = text;
    }
  }
  el('export-plan').replaceChildren(table);
  el('export-plan').hidden = false;
}

function exportPending(message) {
  el('export-message').textContent = message;
  el('progress').hidden = false;
  el('confirm-export').hidden = true;
  el('download').hidden = true;
  el('close-export').textContent = 'Annuler';
}

async function doExport(selection) {
  const controller = new AbortController();
  exportAbort = controller;
  exportPending('Assemblage des segments en cours…');
  try {
    const result = await request(route('/export'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(selection), signal: controller.signal,
    });
    el('export-message').textContent = `${result.name}\nDurée du fichier exporté · ${timecode(result.durationMs)}`;
    el('download').href = result.url;
    el('download').download = result.name;
    el('download').hidden = false;
    el('download').focus();
    status('Export terminé. Le fichier est prêt à télécharger.');
  } catch (error) {
    if (!controller.signal.aborted) el('export-message').textContent = error.message;
  } finally {
    if (exportAbort === controller) exportAbort = null;
    if (!controller.signal.aborted) {
      el('progress').hidden = true;
      el('close-export').textContent = 'Fermer';
    }
  }
}

async function prepareExport() {
  pause();
  const selection = { mode: el('mode').value, ranges: segments.map(({ start, end }) => ({ start, end })) };
  el('export-plan').hidden = true;
  el('confirm-export').onclick = () => doExport(selection);
  modal.showModal();
  const controller = new AbortController();
  exportAbort = controller;
  exportPending('Analyse des bornes…');
  try {
    const { ranges } = await request(route('/plan'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(selection), signal: controller.signal,
    });
    if (selection.mode === 'copy') {
      const changed = ranges.some((range, index) => range.start !== selection.ranges[index].start || range.end !== selection.ranges[index].end);
      el('export-message').textContent = `${changed ? 'Certaines bornes ont été élargies jusqu’aux images clés pour garder la qualité d’origine.' : 'Les bornes sélectionnées correspondent aux images clés.'}\nDurée prévue · ${timecode(sum(ranges))}`;
      showPlan(selection.ranges, ranges);
    } else {
      const audio = source.audioReencoded ? ' Les pistes audio compressées sont réencodées dans leur codec d’origine.' : '';
      el('export-message').textContent = `Coupes à l’image près. La vidéo sera réencodée sans perte de pixels.${audio}\nDurée prévue · ${timecode(sum(ranges))}`;
    }
    el('confirm-export').hidden = false;
    el('confirm-export').focus();
  } catch (error) {
    if (!controller.signal.aborted) el('export-message').textContent = error.message;
  } finally {
    if (exportAbort === controller) exportAbort = null;
    if (!controller.signal.aborted) {
      el('close-export').textContent = 'Fermer';
      el('progress').hidden = true;
    }
  }
}

for (const id of ['open', 'open-empty']) el(id).onclick = () => fileInput.click();
fileInput.addEventListener('change', () => openFile(fileInput.files[0]));
el('monitor').addEventListener('dragover', event => {
  if (!event.dataTransfer.types.includes('Files')) return;
  event.preventDefault();
  el('monitor').classList.add('dragover');
});
el('monitor').addEventListener('dragleave', () => el('monitor').classList.remove('dragover'));
el('monitor').addEventListener('drop', event => {
  event.preventDefault();
  el('monitor').classList.remove('dragover');
  openFile(event.dataTransfer.files[0]);
});

for (const id of ['add', 'add-timeline']) el(id).onclick = addAtCursor;
for (const id of ['start', 'end', 'clip-duration']) {
  el(id).addEventListener('input', () => updateField(id, false));
  el(id).addEventListener('change', () => updateField(id, true));
  el(id).addEventListener('keydown', event => {
    if (event.key === 'Enter') el(id).blur();
    if (event.key === 'Escape') {
      renderInspector();
      el(id).blur();
    }
  });
}
for (const step of document.querySelectorAll('[data-bound]')) {
  const { bound, step: amount } = step.dataset;
  step.onclick = () => setBound(bound, selected()[bound] + Number(amount));
}
for (const use of document.querySelectorAll('[data-use]')) use.onclick = () => setBound(use.dataset.use, position);
el('seek').oninput = () => { pause(); seek(Number(el('seek').value)); };
el('back').onclick = () => { pause(); seek(position - 1000); };
el('forward').onclick = () => { pause(); seek(position + 1000); };
el('play').onclick = () => {
  if (!video.paused) return pause();
  video.play().catch(error => { if (error.name !== 'AbortError') status(error.message, true); });
};
el('mute').onclick = () => {
  video.muted = !video.muted;
  el('mute').setAttribute('aria-pressed', String(video.muted));
  el('mute').textContent = video.muted ? 'Muet' : 'Son';
};
el('play-clip').onclick = playSelection;
video.addEventListener('loadedmetadata', () => { seek(pendingSeek); renderSource(); });
video.addEventListener('error', useProxy);
video.addEventListener('play', () => {
  el('play').textContent = 'Ⅱ';
  el('play').setAttribute('aria-label', 'Mettre en pause');
  cancelAnimationFrame(playbackFrame);
  duringPlayback();
});
video.addEventListener('pause', () => {
  el('play').textContent = '▶';
  el('play').setAttribute('aria-label', 'Lire la vidéo');
  cancelAnimationFrame(playbackFrame);
});
video.addEventListener('timeupdate', updatePosition);
el('mode').addEventListener('change', describeMode);
el('export').onclick = prepareExport;
el('close-export').onclick = () => modal.close();
modal.addEventListener('close', () => { exportAbort?.abort(); exportAbort = null; });
renderSource();
