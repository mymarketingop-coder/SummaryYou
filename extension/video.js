// Videos: a YouTube link is read by Google itself; any other video is sent to Google's file store first.
const FILES = 'https://generativelanguage.googleapis.com';

export function youtubeAddress(text) {
  const id = text.match(/(?:youtube\.com\/(?:watch\?(?:[^ ]*&)?v=|shorts\/|live\/|embed\/)|youtu\.be\/)([\w-]{11})/)?.[1];
  return id ? `https://www.youtube.com/watch?v=${id}` : null;
}

/** The video behind a link: the file itself, or the one a web page announces. */
export async function download(address, signal) {
  let next = address;
  for (let step = 0; step < 2; step++) {
    const response = await fetch(next, { signal }).catch(() => null);
    if (!response?.ok) break;
    const type = response.headers.get('content-type') ?? '';
    if (/^(video|audio)\//.test(type)) return response.blob();
    if (!type.includes('html')) break;
    const page = new DOMParser().parseFromString(await response.text(), 'text/html');
    const found = page.querySelector('meta[property="og:video:secure_url"], meta[property="og:video:url"], meta[property="og:video"]')
      ?.content ?? page.querySelector('video source[src], video[src]')?.getAttribute('src');
    if (!found) break;
    next = new URL(found, next).href;
  }
  throw new Error('Ce site ne laisse pas lire sa vidéo. Téléchargez-la, puis choisissez le fichier.');
}

const TYPES = { mp4: 'video/mp4', m4v: 'video/mp4', mov: 'video/mov', webm: 'video/webm', avi: 'video/avi',
  mpg: 'video/mpeg', mpeg: 'video/mpeg', wmv: 'video/wmv', flv: 'video/x-flv', '3gp': 'video/3gpp',
  mkv: 'video/x-matroska', mp3: 'audio/mp3', m4a: 'audio/mp4', wav: 'audio/wav', ogg: 'audio/ogg', aac: 'audio/aac' };

/** Sends a video to Google and waits until it can be read. */
export async function upload(key, blob, signal, pause) {
  if (blob.size > 2e9) throw new Error('La vidéo dépasse 2 Go.');
  const type = blob.type || TYPES[blob.name?.split('.').pop().toLowerCase()] || 'video/mp4';
  const refused = 'Google n\'a pas accepté la vidéo. Vérifiez la clé et le format (MP4 de préférence).';
  const start = await fetch(`${FILES}/upload/v1beta/files`, {
    method: 'POST',
    signal,
    headers: {
      'x-goog-api-key': key,
      'X-Goog-Upload-Protocol': 'resumable',
      'X-Goog-Upload-Command': 'start',
      'X-Goog-Upload-Header-Content-Length': String(blob.size),
      'X-Goog-Upload-Header-Content-Type': type,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({ file: { display_name: 'video' } }),
  });
  const address = start.headers.get('x-goog-upload-url');
  if (!start.ok || !address) throw new Error(refused);
  const sent = await fetch(address, {
    method: 'POST',
    signal,
    headers: { 'X-Goog-Upload-Offset': '0', 'X-Goog-Upload-Command': 'upload, finalize' },
    body: blob,
  });
  let file = (await sent.json().catch(() => ({}))).file;
  while (file?.state === 'PROCESSING') {
    await pause(5000, signal);
    file = await (await fetch(`${FILES}/v1beta/${file.name}`, { headers: { 'x-goog-api-key': key }, signal })).json();
  }
  if (file?.state !== 'ACTIVE') throw new Error(refused);
  return file;
}

/** Google would delete it after two days; it is not left there that long. */
export const forget = (key, file) =>
  fetch(`${FILES}/v1beta/${file.name}`, { method: 'DELETE', headers: { 'x-goog-api-key': key } }).catch(() => {});
