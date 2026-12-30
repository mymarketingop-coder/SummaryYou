import * as pdfjs from './lib/pdf.min.mjs';
import { ask, wait } from './gemini.js';
import { download, forget, upload, youtubeAddress } from './video.js';
import { BAD, FLAWED, GOOD, element, numbered, quality, readPage, splitPages, withoutStrays } from './pages.js';
import { cut, measure } from './layout.js';

pdfjs.GlobalWorkerOptions.workerSrc = chrome.runtime.getURL('lib/pdf.worker.min.mjs');

const $ = id => document.getElementById(id);
const PARALLEL = 2;
const LANGUAGES = {
  ar: { name: 'Modern Standard Arabic (العربية الفصحى), with no dialect words', rtl: true },
  fr: { name: 'French', rtl: false },
};

let book = null; // { pdf, name, size }
let controller = null;
let title = 'resume'; // the name the PDF is saved under

// What is done is kept here, so that a stopped work goes on where it was
const database = new Promise((resolve, reject) => {
  const request = indexedDB.open('summaryyou', 1);
  request.onupgradeneeded = () => request.result.createObjectStore('parts');
  request.onsuccess = () => resolve(request.result);
  request.onerror = () => reject(request.error);
});
async function store(mode, action) {
  const db = await database;
  return new Promise((resolve, reject) => {
    const request = action(db.transaction('parts', mode).objectStore('parts'));
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}
const load = key => store('readonly', s => s.get(key));
const save = (key, value) => store('readwrite', s => s.put(value, key));

chrome.storage.local.get(['key', 'language']).then(({ key, language }) => {
  if (key) $('key').value = key;
  if (language) document.querySelector(`input[value="${language}"]`).checked = true;
  refresh();
});
$('key').addEventListener('input', () => {
  chrome.storage.local.set({ key: $('key').value.trim() });
  refresh();
});
$('getKey').addEventListener('click', () => chrome.tabs.create({ url: 'https://aistudio.google.com/app/apikey' }));

function refresh() {
  const idle = !controller && Boolean($('key').value.trim());
  $('translate').disabled = !(idle && book);
  for (const button of document.querySelectorAll('[data-summary] button')) {
    const video = button.parentElement.dataset.summary === 'video';
    button.disabled = !(idle && (video ? $('link').value.trim() || $('video').files[0] : book));
  }
  $('stop').hidden = !controller;
}

async function open(file) {
  if (!file || controller) return;
  $('status').textContent = 'Ouverture du livre…';
  try {
    const pdf = await pdfjs.getDocument({
      data: await file.arrayBuffer(),
      cMapUrl: chrome.runtime.getURL('lib/cmaps/'),
      cMapPacked: true,
      standardFontDataUrl: chrome.runtime.getURL('lib/standard_fonts/'),
      wasmUrl: chrome.runtime.getURL('lib/wasm/'),
    }).promise;
    book = { pdf, name: file.name.replace(/\.pdf$/i, ''), size: file.size };
    $('fileName').textContent = `${file.name} — ${pdf.numPages} pages`;
    $('from').value = 1;
    $('to').value = pdf.numPages;
    $('from').max = $('to').max = pdf.numPages;
    $('range').hidden = false;
    $('status').textContent = '';
  } catch (error) {
    book = null;
    $('status').textContent = 'Impossible d\'ouvrir ce PDF (abîmé ou protégé par mot de passe).';
  }
  refresh();
}
$('file').addEventListener('change', () => open($('file').files[0]));
for (const type of ['dragover', 'dragleave', 'drop']) {
  $('drop').addEventListener(type, event => {
    event.preventDefault();
    $('drop').classList.toggle('over', type === 'dragover');
    if (type === 'drop') open(event.dataTransfer.files[0]);
  });
}

/** One page drawn as sent to the service. */
async function drawn(number) {
  const page = await book.pdf.getPage(number);
  const base = page.getViewport({ scale: 1 });
  const viewport = page.getViewport({ scale: Math.min(1100 / base.width, 1600 / base.height) });
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(viewport.width);
  canvas.height = Math.round(viewport.height);
  // "print" also draws when the tab is not the one in front
  await page.render({ canvas, canvasContext: canvas.getContext('2d'), viewport, intent: 'print' }).promise;
  page.cleanup();
  return canvas;
}
const jpeg = (canvas, fineness = 0.7) => canvas.toDataURL('image/jpeg', fineness).split(',')[1];
const picture = async number => jpeg(await drawn(number));

/** The page cut at its emptiest row near the middle, so that no line of writing is split. */
async function halves(number) {
  const canvas = await drawn(number);
  const { width, height } = canvas;
  const dots = canvas.getContext('2d').getImageData(0, 0, width, height).data;
  let cut = Math.round(height / 2);
  let least = Infinity;
  for (let y = Math.round(height * 0.35); y < height * 0.65; y++) {
    let dark = 0;
    for (let x = 0; x < width; x++) if (dots[(y * width + x) * 4] < 140) dark++;
    // Among equally empty rows the one nearest the middle
    const score = dark * height + Math.abs(y - height / 2);
    if (score < least) { least = score; cut = y; }
  }
  return [[0, cut], [cut, height - cut]].map(([top, high]) => {
    const part = document.createElement('canvas');
    part.width = width;
    part.height = high;
    part.getContext('2d').drawImage(canvas, 0, top, width, high, 0, 0, width, high);
    return jpeg(part, 0.8);
  });
}

/** Whether something is written or drawn on the page, and the text the file holds for it. */
async function original(number) {
  const page = await book.pdf.getPage(number);
  const viewport = page.getViewport({ scale: 200 / page.getViewport({ scale: 1 }).width });
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(viewport.width);
  canvas.height = Math.round(viewport.height);
  const context = canvas.getContext('2d', { willReadFrequently: true });
  await page.render({ canvas, canvasContext: context, viewport, intent: 'print' }).promise;
  const dots = context.getImageData(0, 0, canvas.width, canvas.height).data;
  let dark = 0;
  for (let i = 0; i < dots.length; i += 4) if (dots[i] < 140) dark++;
  const source = (await page.getTextContent()).items.map(item => item.str).join(' ');
  const area = canvas.width * canvas.height;
  // Mostly dark, as a cover or a full-page photograph is and a page of writing never is
  return { inked: dark > area * 0.005, plate: dark > area * 0.35, source };
}

/** Runs the jobs, a few at a time; after a failure those already started are still finished. */
async function together(jobs) {
  let next = 0;
  let failure = null;
  await Promise.all(Array.from({ length: PARALLEL }, async () => {
    while (next < jobs.length && !failure) {
      try {
        await jobs[next++]();
      } catch (error) {
        failure ??= error;
      }
    }
  }));
  if (failure) throw failure;
}

function chunks(from, to, size) {
  const result = [];
  for (let first = from; first <= to; first += size) {
    result.push(Array.from({ length: Math.min(size, to - first + 1) }, (_, i) => first + i));
  }
  return result;
}

function progress(done, total, text) {
  $('progress').hidden = false;
  $('progress').value = done / total;
  $('status').textContent = text;
}

const waiting = () => { $('status').textContent = 'Google est occupé ou la limite par minute est atteinte, nouvel essai bientôt…'; };

function request(count, language) {
  return `These are ${count} consecutive pages of a book, one picture per page. Translate ALL their text into ` +
    `${LANGUAGES[language].name}. Translate like an experienced literary translator: understand each sentence and ` +
    'give its real meaning as a native writer would write it, never word by word, with the natural word order and ' +
    "idioms of that language, keeping the author's tone and using the same term for the same thing. Stay faithful: " +
    'never summarize, skip or add anything, and leave no sentence in the original language. Keep the pages strictly ' +
    'apart: never move text from one page to another; a sentence cut at the edge of a page must read naturally in ' +
    `its two parts. Start every page, even a blank one, with a line '@@PAGE k', k being 1 to ${count}. ` +
    "Then, if the page shows them, '@@NUMBER' and the printed page number, and '@@HEADER' and the running header: never forget the page number, at the top or at the foot. " +
    "Then the main text: '# ' for chapter titles and the large title of a title page only, '## ' for section titles, '- ' for list items, one " +
    "'| cell | cell |' line per table row, one line per paragraph, and '@@RULE' where a horizontal line " +
    "separates parts of the text. Put '>> ' at the start of every line that is centred on the page. " +
    "Where a photograph, logo, drawing, map or chart stands, put a line '@@PHOTO ymin xmin " +
    "ymax xmax' with its box in thousandths of the page, in its place among the paragraphs. The writing that " +
    "is part of a picture or logo stays in the picture: do not write it again. Use no other writing system than " +
    `that of ${LANGUAGES[language].name}. Never add notes, brackets, explanations or a second version of a sentence. ` +
    (LANGUAGES[language].rtl ? 'Translate every word, also in quotations, titles and capitals, and write every name ' +
      'of a person or place in Arabic letters only, never followed by its original spelling; only web and e-mail ' +
      'addresses stay in Latin letters. ' : '') +
    "If the page has " +
    "footnotes or annexes set apart at its foot, put a line '@@NOTES' and then them, with the same reference marks. " +
    'Write these markers exactly as shown, each alone on its line, never translated. Return only this.';
}

/** Hands over each page as soon as it is good; one that did not come back well is asked again alone. */
async function translatePages(key, numbers, language, signal, ready) {
  const images = [];
  const originals = [];
  for (const number of numbers) {
    images.push(await picture(number));
    originals.push(await original(number));
  }
  const answer = await ask(key, request(numbers.length, language), images, signal, waiting);
  const found = splitPages(answer.text);
  if (numbers.length === 1 && !found.size) found.set(1, answer.text);
  // The page being written when the answer was cut off is not whole
  if (!answer.complete) found.delete(Math.max(...found.keys()));
  // The good pages first, so that nothing is lost if the quota ends while the others are asked again
  const doubtful = [];
  for (const [i, number] of numbers.entries()) {
    const text = found.get(i + 1);
    const { inked, source } = originals[i];
    if (text !== undefined && quality(text, LANGUAGES[language].rtl, inked, source) === GOOD) await ready(number, withoutStrays(text));
    else doubtful.push(i);
  }
  for (const i of doubtful) {
    const text = await settle(key, numbers[i], images[i], originals[i], found.get(i + 1), language, signal);
    if (text !== null) await ready(numbers[i], text);
  }
}

/** Asks a doubtful page again, with other models, then in two halves, then by its own text. */
async function settle(key, number, image, { inked, source }, first, language, signal) {
  const rtl = LANGUAGES[language].rtl;
  const judge = text => (text === undefined ? BAD : quality(text, rtl, inked, source));
  let shorter = ''; // translated, but with less writing than expected
  const one = async (prompt, pictures, attempt) => {
    const answer = await ask(key, prompt, pictures, signal, waiting, attempt);
    if (!answer.complete) return undefined;
    const text = splitPages(answer.text).get(1) ?? answer.text;
    if (quality(text, rtl, true, '') >= FLAWED && text.length > shorter.length) shorter = text;
    return text;
  };
  let best = judge(first) === BAD ? undefined : first;
  // A page with a few words left is asked once more, a missing one twice: the free quota is small
  for (let attempt = 1; attempt <= (best === undefined ? 2 : judge(best) === FLAWED ? 1 : 0); attempt++) {
    const again = await one(request(1, language), [image], attempt);
    if (judge(again) > judge(best)) best = again;
  }
  if (best === undefined) {
    // A page the service cuts off or refuses as a whole often passes in two halves
    const texts = [];
    for (const half of await halves(number)) {
      let text;
      for (let attempt = 0; text === undefined && attempt < 2; attempt++) {
        const answer = await one(request(1, language), [half], attempt);
        if (answer !== undefined && quality(answer, rtl, true, '') >= FLAWED) text = answer;
      }
      if (text === undefined) break;
      texts.push(text);
    }
    if (texts.length === 2 && judge(texts.join('\n')) > BAD) best = texts.join('\n');
  }
  if (best === undefined && source.length > 100) {
    // The pictures are refused: the text the file itself holds is sent instead
    const text = await one(`${request(1, language)}\n\nThere is no picture: here is the text of the page.\n\n${source}`, [], 0);
    if (judge(text) > BAD) best = text;
  }
  best ??= shorter || undefined;
  return best === undefined ? null : withoutStrays(best);
}

async function translate(key, from, to, language, signal) {
  const total = to - from + 1;
  const id = (n, version = 'page5') => `${book.name}|${book.size}|${language}|${version}|${n}`;
  const texts = new Map();
  for (let n = from; n <= to; n++) {
    let kept = await load(id(n));
    if (kept === undefined) {
      // Pages the previous version did well are not asked again
      const old = await load(id(n, 'page4'));
      if (old !== undefined && quality(old, LANGUAGES[language].rtl, false, '') > BAD) kept = old;
    }
    if (kept !== undefined) texts.set(n, kept);
  }
  const report = () => progress(texts.size, total, `${texts.size} pages traduites sur ${total}`);
  report();
  const missing = [];
  for (let n = from; n <= to; n++) {
    if (texts.has(n)) continue;
    // A cover or a plate stays as it is in the original: nothing is asked
    if ((await original(n)).plate) texts.set(n, '');
    else missing.push(n);
  }
  // Groups of up to 4 pages that follow each other
  const groups = [];
  for (const n of missing) {
    const group = groups.at(-1);
    if (group && group.length < 4 && group.at(-1) === n - 1) group.push(n);
    else groups.push([n]);
  }
  const ready = async (n, text) => {
    texts.set(n, text);
    await save(id(n), text);
    report();
  };
  try {
    await together(groups.map(group => () => translatePages(key, group, language, signal, ready)));
    // Those still missing are asked once more, one at a time
    for (const n of missing.filter(n => !texts.has(n))) await translatePages(key, [n], language, signal, ready);
  } finally {
    await showPages(texts, from, to, language);
  }
  const failed = [];
  for (let n = from; n <= to; n++) if (!texts.has(n)) failed.push(n);
  if (failed.length) {
    return `Terminé, sauf les pages ${failed.join(', ')} (laissées telles quelles). Appuyez sur « Traduire » pour les réessayer.`;
  }
}

/** The pictures of the page, at the places where the translation says or the file tells. */
async function placePictures(page, layout, content) {
  const marks = [...content.body, ...content.notes].filter(block => block.kind === 'photo');
  let rects = layout.pictures;
  if (!rects.length) {
    // A scanned page: only the service can tell where its pictures are
    rects = marks.filter(mark => mark.box).map(({ box: [top, left, bottom, right] }) => ({
      x: left / 1000 * layout.width, y: top / 1000 * layout.height,
      w: (right - left) / 1000 * layout.width, h: (bottom - top) / 1000 * layout.height,
    })).filter(r => r.w > 10 && r.h > 10 && r.w * r.h < layout.width * layout.height * 0.95);
    for (const mark of marks) mark.kind = 'gone';
    marks.filter(mark => mark.box).slice(0, rects.length).forEach((mark, i) => Object.assign(mark, { kind: 'photo', rect: rects[i] }));
  } else {
    marks.forEach((mark, i) => (rects[i] ? (mark.rect = rects[i]) : (mark.kind = 'gone')));
    // Pictures the translation did not mention go where their height on the page puts them
    for (const rect of rects.slice(marks.length)) {
      content.body.splice(Math.round(rect.y / layout.height * content.body.length), 0, { kind: 'photo', rect });
    }
  }
  const placed = [...content.body, ...content.notes].filter(block => block.kind === 'photo');
  const sources = await cut(page, placed.map(block => block.rect));
  placed.forEach((block, i) => { block.source = sources[i]; });
}

/** A picture keeps its size and stands in the middle of the text. */
function node(block, layout) {
  if (block.kind !== 'photo') return element(block);
  const holder = document.createElement('div');
  holder.dir = 'ltr';
  holder.className = 'photo';
  const image = document.createElement('img');
  image.src = block.source;
  image.alt = '';
  const room = layout.width - layout.left - layout.right;
  image.style.width = `${Math.min(block.rect.w, room)}pt`;
  holder.append(image);
  return holder;
}

/** The same margins and letters on every page: those most pages of the book have. */
async function layouts(from, to) {
  const all = new Map();
  for (let n = from; n <= to; n++) all.set(n, await measure(await book.pdf.getPage(n)));
  const measured = [...all.values()].filter(layout => layout.fill !== null);
  const usual = key => measured.map(layout => layout[key]).sort((a, b) => a - b)[Math.floor(measured.length / 2)];
  if (measured.length) {
    const shared = { size: usual('size'), left: usual('left'), right: usual('right'), top: usual('top') };
    for (const layout of all.values()) {
      // A chapter that opens low on its page keeps its blank head
      const top = layout.top > shared.top + layout.height * 0.08 ? layout.top : shared.top;
      Object.assign(layout, shared, { top });
    }
  }
  return all;
}

async function showPages(texts, from, to, language) {
  const result = $('result');
  result.replaceChildren();
  await Promise.all([document.fonts.load('12pt Amiri'), document.fonts.load('bold 12pt Amiri')]);
  const paper = new Map();
  const measured = await layouts(from, to);
  const contents = new Map();
  for (let n = from; n <= to; n++) contents.set(n, readPage(texts.get(n) ?? ''));
  // A number the file itself holds is exact; the others are deduced
  for (const [n, content] of contents) content.number = measured.get(n).number ?? content.number;
  numbered(contents);
  for (let n = from; n <= to; n++) {
    const page = await book.pdf.getPage(n);
    const layout = measured.get(n);
    const content = contents.get(n);
    const sheet = document.createElement('article');
    sheet.className = 'sheet page';
    sheet.dir = LANGUAGES[language].rtl ? 'rtl' : 'ltr';
    sheet.lang = language;
    const { width, height } = layout;
    // Each size of paper has its own name: a cover or a plate may be larger than the other pages
    const name = `p${Math.round(width)}x${Math.round(height)}`;
    paper.set(name, `@page ${name} { size: ${width}pt ${height}pt; margin: 0; }`);
    sheet.style.page = name;
    sheet.style.width = `${width}pt`;
    // A fraction less than the paper, so that rounding never adds a blank sheet
    sheet.style.height = `${height - 1}pt`;
    sheet.style.padding = `${layout.top}pt ${layout.right}pt ${layout.bottom}pt ${layout.left}pt`;

    // A page without writing, or one that could not be translated, is shown as it is
    if (!content.body.some(b => b.text) && !content.notes.length) {
      const [whole] = await cut(page, [{ x: 0, y: 0, w: width, h: height }]);
      const image = document.createElement('img');
      image.src = whole;
      image.className = 'whole';
      sheet.style.padding = '0';
      sheet.append(image);
      result.append(sheet);
      continue;
    }

    await placePictures(page, layout, content);
    const header = document.createElement('header');
    header.textContent = content.header;
    const text = document.createElement('div');
    text.className = 'text';
    const shown = blocks => blocks.filter(b => b.kind !== 'gone').map(b => node(b, layout));
    text.append(...shown(content.body));
    if (content.notes.length) {
      const notes = document.createElement('div');
      notes.className = 'notes';
      notes.append(...shown(content.notes));
      text.append(notes);
    }
    const footer = document.createElement('footer');
    footer.textContent = content.number;
    sheet.append(header, text, footer);
    result.append(sheet);
    await Promise.all([...sheet.querySelectorAll('img')].map(image => image.decode().catch(() => {})));
    fit(sheet, text, layout, language);
  }
  $('pageSize').textContent = [...paper.values()].join('\n');
}

/**
 * Letters like those of the original (Arabic ones a little larger, as printers set them), made
 * smaller only when the page would overflow, so that each page stays on its own sheet.
 */
function fit(sheet, text, layout, language) {
  const usual = layout.size ?? layout.width * 0.02;
  const start = usual * (LANGUAGES[language].rtl ? 1.15 : 1);
  const used = () => {
    const main = [...text.children].filter(c => !c.classList.contains('notes'));
    const notes = text.querySelector('.notes');
    return main.reduce((sum, c) => sum + c.offsetHeight + parseFloat(getComputedStyle(c).marginBottom), 0) +
      (notes ? notes.offsetHeight : 0);
  };
  const set = points => { sheet.style.fontSize = `${points}pt`; };
  let points = start;
  set(points);
  while (points > usual * 0.55 && used() > text.clientHeight) set(points -= 0.3);
  // Still too long: smaller pictures, then smaller letters, never a second sheet
  const images = [...text.querySelectorAll('img')];
  for (let share = 0.85; share > 0.35 && used() > text.clientHeight; share -= 0.15) {
    for (const image of images) image.style.maxHeight = `${layout.height * share * 0.6}pt`;
  }
  while (points > 3 && used() > text.clientHeight) set(points -= 0.3);
}

// What each length means
const LENGTHS = {
  short: 'Keep it short: 150 to 250 words, only the essential.',
  medium: 'Write 600 to 900 words, with headings, covering all the main points.',
  long: 'Write a long, detailed and explanatory summary. Follow the order of the content and explain every idea so ' +
    'that someone who has not read or seen it understands it fully, with the reasons, examples, names, dates and ' +
    'figures. Do not compress: at least 2000 words when the content allows it.',
};
const chosenLength = () => document.querySelector('input[name="length"]:checked').value;

async function summarize(key, from, to, language, signal) {
  const length = chosenLength();
  // A long summary is the detailed summaries of small parts one after the other: nothing is squeezed again
  const long = length === 'long';
  const groups = chunks(from, to, long ? 8 : 16);
  const rule = long
    ? 'Summarize them in detail and explain them: every idea, reason, example, name, date and figure, in order, ' +
      'so that the reader need not open the book. About a third of the length of the pages.'
    : groups.length === 1 ? LENGTHS[length] : 'Keep the main ideas, facts, names and arguments, in order.';
  const lang = summaryLanguage(language, 'book');
  const parts = [];
  let done = 0;
  const report = () => progress(done, groups.length + 1, `Lecture du livre : ${done} parties sur ${groups.length}`);
  report();
  await together(groups.map((group, i) => async () => {
    const id = `${book.name}|${book.size}|${language}|summary|${long ? 'long' : groups.length === 1 ? length : 'part'}|${group[0]}-${group.at(-1)}`;
    let text = await load(id);
    if (!text) {
      const images = [];
      for (const number of group) images.push(await picture(number));
      const answer = await ask(key,
        `These are pages ${group[0]} to ${group.at(-1)} of a book. Summarize them faithfully in ${lang}. ${rule} ` +
        "Use '## ' for headings and '- ' for list items. " +
        'Return only the summary.', images, signal, waiting);
      if (!answer.text) throw new Error(`Google n'a pas résumé les pages ${group[0]} à ${group.at(-1)}.`);
      text = answer.text;
      await save(id, text);
    }
    parts[i] = text;
    done++;
    report();
  }));
  let summary = parts[0];
  if (long) summary = parts.join('\n');
  else if (parts.length > 1) {
    progress(groups.length, groups.length + 1, 'Rédaction du résumé complet…');
    const answer = await ask(key,
      `Here are the summaries of the successive parts of one book. Write in ${lang} one well organized summary of ` +
      `the whole book. ${LENGTHS[length]} Use '## ' for headings and '- ' for list items. Return only the summary.` +
      '\n\n' + parts.join('\n\n'), [], signal, waiting);
    if (!answer.text) throw new Error('Google n\'a pas rédigé le résumé final.');
    summary = answer.text;
  }
  title = book.name;
  showSummary(summary);
}

const summaryLanguage = (language, what) =>
  language === 'own' ? `the language of the ${what} itself, without translating it` : LANGUAGES[language].name;

function showSummary(summary) {
  const sheet = document.createElement('article');
  sheet.className = 'sheet flow';
  const rtl = (summary.match(/\p{Script=Arabic}/gu)?.length ?? 0) > summary.length / 3;
  sheet.dir = rtl ? 'rtl' : 'ltr';
  if (rtl) sheet.lang = 'ar';
  sheet.append(...readPage(summary).body.map(element));
  $('result').replaceChildren(sheet);
  $('pageSize').textContent = '@page { size: A4; margin: 0; }';
}

async function summarizeVideo(key, language, signal) {
  const link = $('link').value.trim();
  const chosen = $('video').files[0];
  const youtube = chosen ? null : youtubeAddress(link);
  let stored = null;
  let part = { fileData: { fileUri: youtube } };
  try {
    if (!youtube) {
      progress(0, 3, chosen ? 'Envoi de la vidéo à Google…' : 'Téléchargement de la vidéo…');
      const blob = chosen ?? await download(link, signal);
      progress(1, 3, 'Envoi de la vidéo à Google…');
      stored = await upload(key, blob, signal, wait);
      part = { fileData: { fileUri: stored.uri, mimeType: stored.mimeType } };
    }
    progress(2, 3, 'Google regarde la vidéo… Cela peut prendre quelques minutes.');
    const answer = await ask(key,
      `Summarize this video faithfully in ${summaryLanguage(language, 'video')}. ${LENGTHS[chosenLength()]} ` +
      "Include names, figures and conclusions. Use '## ' for headings and '- ' for list items. " +
      'Return only the summary.', [], signal, waiting, 0, part);
    if (!answer.text) throw new Error('Google n\'a pas résumé cette vidéo.');
    title = chosen ? chosen.name.replace(/\.\w+$/, '') : 'resume video';
    showSummary(answer.text);
  } finally {
    if (stored) forget(key, stored);
  }
}

async function run(work, finished) {
  const key = $('key').value.trim();
  controller = new AbortController();
  $('result').replaceChildren();
  $('print').hidden = $('printHint').hidden = true;
  refresh();
  try {
    const report = await work(key, controller.signal);
    progress(1, 1, report ?? finished);
  } catch (error) {
    $('status').textContent = controller.signal.aborted
      ? 'Arrêté. Relancez pour continuer.'
      : `Arrêt : ${error.message} Relancez pour continuer : ce qui est fait est gardé.`;
  } finally {
    controller = null;
    const any = $('result').children.length > 0;
    $('print').hidden = $('printHint').hidden = !any;
    refresh();
  }
}

/** Runs a work on the chosen pages of the book. */
function onPages(work, language, finished) {
  const from = Math.max(1, Math.floor(Number($('from').value) || 1));
  const to = Math.min(book.pdf.numPages, Math.floor(Number($('to').value) || book.pdf.numPages));
  if (from > to) { $('status').textContent = 'Vérifiez les numéros de pages.'; return; }
  run((key, signal) => work(key, from, to, language, signal), finished);
}

$('translate').addEventListener('click', () => {
  const language = document.querySelector('input[name="language"]:checked').value;
  chrome.storage.local.set({ language });
  title = book.name;
  onPages(translate, language, 'Traduction terminée.');
});
for (const button of document.querySelectorAll('[data-summary] button')) {
  button.addEventListener('click', async () => {
    const { language } = button.dataset;
    if (button.parentElement.dataset.summary === 'book') return onPages(summarize, language, 'Résumé terminé.');
    // The browser only asks for the right to read a site straight after a click
    const link = $('link').value.trim();
    if (!$('video').files[0] && !youtubeAddress(link)) {
      if (!/^https?:\/\//.test(link)) { $('status').textContent = 'Collez un lien complet qui commence par https://'; return; }
      if (!await chrome.permissions.request({ origins: ['https://*/*', 'http://*/*'] })) {
        $('status').textContent = 'Sans cette autorisation, téléchargez la vidéo et choisissez le fichier.';
        return;
      }
    }
    run((key, signal) => summarizeVideo(key, language, signal), 'Résumé terminé.');
  });
}
$('link').addEventListener('input', () => {
  // The last choice wins: a link, or a file
  $('video').value = '';
  $('videoName').textContent = 'Ou choisir une vidéo téléchargée';
  refresh();
});
$('video').addEventListener('change', () => {
  const file = $('video').files[0];
  if (!file) return;
  $('link').value = '';
  $('videoName').textContent = file.name;
  refresh();
});
$('stop').addEventListener('click', () => controller?.abort(new Error('stop')));
$('print').addEventListener('click', () => {
  document.title = title;
  window.print();
});
addEventListener('beforeunload', event => { if (controller) event.preventDefault(); });
