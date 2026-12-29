// Calls to Gemini with the user's key. A busy or withdrawn model is replaced by the next one.
let models = ['gemini-3.5-flash-lite', 'gemini-3.1-flash-lite', 'gemini-3.8-flash', 'gemini-3.6-flash'];

export function wait(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal.aborted) return reject(signal.reason);
    const timer = setTimeout(resolve, ms);
    signal.addEventListener('abort', () => { clearTimeout(timer); reject(signal.reason); }, { once: true });
  });
}

async function post(key, model, body, signal) {
  try {
    const response = await fetch(
      `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`,
      {
        method: 'POST',
        headers: { 'x-goog-api-key': key, 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
        signal: AbortSignal.any([signal, AbortSignal.timeout(150000)]),
      });
    return { code: response.status, data: await response.json().catch(() => ({})) };
  } catch (error) {
    if (signal.aborted) throw signal.reason;
    const message = error.name === 'TimeoutError' ? 'pas de réponse à temps' : 'pas de connexion Internet';
    return { code: 0, data: { error: { message } } };
  }
}

export async function ask(key, prompt, images, signal, onWait = () => {}) {
  const parts = [{ text: prompt }, ...images.map(data => ({ inlineData: { mimeType: 'image/jpeg', data } }))];
  const plain = { contents: [{ parts }] };
  const quick = { ...plain, generationConfig: { thinkingConfig: { thinkingLevel: 'low' } } };
  let reason = '';
  for (let round = 0; round < 3; round++) {
    for (const model of models) {
      let { code, data } = await post(key, model, quick, signal);
      if (code === 400) ({ code, data } = await post(key, model, plain, signal));
      if (code === 200) {
        models = [model, ...models.filter(other => other !== model)];
        const candidate = data.candidates?.[0];
        const text = (candidate?.content?.parts ?? []).filter(p => !p.thought).map(p => p.text ?? '').join('').trim();
        return { text, complete: candidate?.finishReason === 'STOP' };
      }
      const message = data.error?.message ?? '';
      reason = `${code || ''} ${message.slice(0, 140)}`.trim();
      if (code === 401 || code === 403 || /api key/i.test(message)) {
        throw new Error('Google refuse la clé. Vérifiez-la ou créez-en une autre.');
      }
    }
    if (round < 2) {
      onWait();
      await wait(round === 0 ? 20000 : 65000, signal);
    }
  }
  throw new Error(reason);
}
