// Calls to Gemini with the user's key. The best translator is asked first; a busy model rests a while.
let models = ['gemini-3.8-flash', 'gemini-3.6-flash', 'gemini-3.5-flash-lite', 'gemini-3.1-flash-lite'];
const resting = new Map();

export function wait(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal.aborted) return reject(signal.reason);
    const timer = setTimeout(resolve, ms);
    signal.addEventListener('abort', () => { clearTimeout(timer); reject(signal.reason); }, { once: true });
  });
}

async function post(key, model, body, signal, time) {
  try {
    const response = await fetch(
      `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`,
      {
        method: 'POST',
        headers: { 'x-goog-api-key': key, 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
        signal: AbortSignal.any([signal, AbortSignal.timeout(time)]),
      });
    return { code: response.status, data: await response.json().catch(() => ({})) };
  } catch (error) {
    if (signal.aborted) throw signal.reason;
    const message = error.name === 'TimeoutError' ? 'pas de réponse à temps' : 'pas de connexion Internet';
    return { code: 0, data: { error: { message } } };
  }
}

/** [images] are JPEG pictures; [video] is a part that points to a video. */
export async function ask(key, prompt, images, signal, onWait = () => {}, skip = 0, video = null) {
  const parts = [{ text: prompt }, ...images.map(data => ({ inlineData: { mimeType: 'image/jpeg', data } }))];
  if (video) parts.unshift(video);
  // A video is read at low resolution: three times fewer tokens of the free quota
  const config = video ? { mediaResolution: 'MEDIA_RESOLUTION_LOW' } : {};
  const plain = { contents: [{ parts }], generationConfig: config };
  const quick = { ...plain, generationConfig: { ...config, thinkingConfig: { thinkingLevel: 'low' } } };
  const time = video ? 600000 : 150000;
  let reason = '';
  for (let round = 0; round < 4; round++) {
    const awake = models.filter(model => (resting.get(model) ?? 0) < Date.now());
    const usable = awake.length ? awake : models;
    // A second try on a page starts with another model
    const first = skip % usable.length;
    for (const model of [...usable.slice(first), ...usable.slice(0, first)]) {
      let { code, data } = await post(key, model, quick, signal, time);
      if (code === 400) ({ code, data } = await post(key, model, plain, signal, time));
      if (code === 200) {
        const candidate = data.candidates?.[0];
        const text = (candidate?.content?.parts ?? []).filter(p => !p.thought).map(p => p.text ?? '').join('').trim();
        return { text, complete: candidate?.finishReason === 'STOP' };
      }
      const message = data.error?.message ?? '';
      reason = `${code || ''} ${message.slice(0, 140)}`.trim();
      if (video && (code === 400 || code === 403) && !/api key/i.test(message)) {
        throw new Error('Google ne peut pas lire cette vidéo (privée, non répertoriée ou trop longue).');
      }
      if (code === 401 || code === 403 || /api key/i.test(message)) {
        throw new Error('Google refuse la clé. Vérifiez-la ou créez-en une autre.');
      }
      if (code === 404 && models.length > 1) models = models.filter(other => other !== model);
      else resting.set(model, Date.now() + 60000);
    }
    if (round < 3) {
      onWait();
      await wait(round === 0 ? 20000 : 65000, signal);
    }
  }
  if (/quota|429|exhausted/i.test(reason)) {
    throw new Error('Le quota gratuit de Google est épuisé pour le moment. Relancez plus tard ou demain.');
  }
  throw new Error(reason);
}
