import * as pdfjs from './lib/pdf.min.mjs';
import { ask } from './gemini.js';
import { element, readPage, splitPages } from './pages.js';
import { cut, measure } from './layout.js';

pdfjs.GlobalWorkerOptions.workerSrc = chrome.runtime.getURL('lib/pdf.worker.min.mjs');

const $ = id => document.getElementById(id);
const PARALLEL = 3;
const LANGUAGES = {
  ar: { name: 'Modern Standard Arabic (العربية الفصحى), with no dialect words', rtl: true },
  fr: { name: 'French', rtl: false },
};

let book = null; // { pdf, name, size }
let controller = null;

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
  const ready = book && $('key').value.trim() && !controller;
  $('translate').disabled = !ready;
  $('summarize').disabled = !ready;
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

/** One page as a JPEG picture, so that scanned books work too. */
async function picture(number) {
  const page = await book.pdf.getPage(number);
  const base = page.getViewport({ scale: 1 });
  const viewport = page.getViewport({ scale: Math.min(1100 / base.width, 1600 / base.height) });
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(viewport.width);
  canvas.height = Math.round(viewport.height);
  // "print" also draws when the tab is not the one in front
  await page.render({ canvas, canvasContext: canvas.getContext('2d'), viewport, intent: 'print' }).promise;
  const data = canvas.toDataURL('image/jpeg', 0.7).split(',')[1];
  page.cleanup();
  return data;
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

/** One text per page. Fewer pages are sent at a time when the answer is cut off or incomplete. */
async function translatePages(key, numbers, language, signal) {
  const prompt = `These are ${numbers.length} consecutive pages of a book, one picture per page. ` +
    `Translate ALL their text into ${LANGUAGES[language].name}. Translate completely: never summarize, skip or ` +
    'add anything. Keep the pages strictly apart: never move text from one page to another, even when a ' +
    `sentence goes on to the next page. Start every page, even a blank one, with a line '@@PAGE k', k being 1 to ${numbers.length}. ` +
    "Then, if the page shows them, '@@NUMBER' and the printed page number, and '@@HEADER' and the running header. " +
    "Then the main text: '# ' for chapter titles, '## ' for section titles, '- ' for list items, one " +
    "'| cell | cell |' line per table row, one line per paragraph, and '@@RULE' where a horizontal line " +
    "separates parts of the text. Where a photograph, drawing, map or chart stands, put a line '@@PHOTO ymin xmin " +
    "ymax xmax' with its box in thousandths of the page, in its place among the paragraphs. If the page has footnotes or annexes set apart at its foot, put a line " +
    "'@@NOTES' and then them, with the same reference marks. Return only this.";
  const images = [];
  for (const number of numbers) images.push(await picture(number));
  const answer = await ask(key, prompt, images, signal, waiting);
  let found = splitPages(answer.text);
  if (numbers.length === 1 && found.size === 0) found = new Map([[1, answer.text]]);
  if (answer.complete && numbers.every((_, i) => found.has(i + 1))) return numbers.map((_, i) => found.get(i + 1));
  if (numbers.length > 1) {
    const half = Math.ceil(numbers.length / 2);
    return [
      ...await translatePages(key, numbers.slice(0, half), language, signal),
      ...await translatePages(key, numbers.slice(half), language, signal),
    ];
  }
  return [`${found.get(1) ?? ''}\n[Page ${numbers[0]} : non traduite entièrement]`];
}

async function translate(key, from, to, language, signal) {
  const total = to - from + 1;
  const id = n => `${book.name}|${book.size}|${language}|page2|${n}`;
  const texts = new Map();
  for (let n = from; n <= to; n++) {
    const kept = await load(id(n));
    if (kept !== undefined) texts.set(n, kept);
  }
  const report = () => progress(texts.size, total, `${texts.size} pages traduites sur ${total}`);
  report();
  const missing = [];
  for (let n = from; n <= to; n++) if (!texts.has(n)) missing.push(n);
  // Groups of up to 4 pages that follow each other
  const groups = [];
  for (const n of missing) {
    const group = groups.at(-1);
    if (group && group.length < 4 && group.at(-1) === n - 1) group.push(n);
    else groups.push([n]);
  }
  try {
    await together(groups.map(group => async () => {
      const translated = await translatePages(key, group, language, signal);
      for (const [i, n] of group.entries()) {
        texts.set(n, translated[i]);
        await save(id(n), translated[i]);
      }
      report();
    }));
  } finally {
    await showPages(texts, from, to, language);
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

/** A picture keeps its size and its side of the page, also in a right-to-left text. */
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
  image.style.marginLeft = `${Math.max(0, Math.min(block.rect.x - layout.left, room - block.rect.w))}pt`;
  holder.append(image);
  return holder;
}

async function showPages(texts, from, to, language) {
  const result = $('result');
  result.replaceChildren();
  await Promise.all([document.fonts.load('12pt Amiri'), document.fonts.load('bold 12pt Amiri')]);
  const paper = new Map();
  for (let n = from; n <= to; n++) {
    if (!texts.has(n)) continue;
    const page = await book.pdf.getPage(n);
    const layout = await measure(page);
    const content = readPage(texts.get(n));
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

    // A cover or a full-page picture without text is shown as it is
    if (layout.scan && !content.body.some(b => b.text) && !content.notes.length) {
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
 * smaller when the page would overflow and larger when a full page would be left half empty.
 */
function fit(sheet, text, layout, language) {
  const usual = layout.size ?? layout.width * 0.02;
  const start = usual * (LANGUAGES[language].rtl ? 1.15 : 1);
  const smallest = Math.min(usual * 0.6, 7);
  const used = () => {
    const main = [...text.children].filter(c => !c.classList.contains('notes'));
    const notes = text.querySelector('.notes');
    return main.reduce((sum, c) => sum + c.offsetHeight + parseFloat(getComputedStyle(c).marginBottom), 0) +
      (notes ? notes.offsetHeight : 0);
  };
  const set = points => { sheet.style.fontSize = `${points}pt`; };
  let points = start;
  set(points);
  while (points > smallest && used() > text.clientHeight) set(points -= 0.3);
  if (points === start && layout.fill > 0.85) {
    while (points < start * 1.12 && used() < text.clientHeight * 0.86) set(points += 0.3);
    while (used() > text.clientHeight) set(points -= 0.3);
  }
  // Even small letters are not enough: the sheet grows and prints on two
  if (used() > text.clientHeight) {
    sheet.style.height = 'auto';
    sheet.style.minHeight = `${layout.height - 1}pt`;
  }
}

async function summarize(key, from, to, language, signal) {
  const groups = chunks(from, to, 16);
  const lang = LANGUAGES[language].name;
  const parts = [];
  let done = 0;
  const report = () => progress(done, groups.length + 1, `Lecture du livre : ${done} parties sur ${groups.length}`);
  report();
  await together(groups.map((group, i) => async () => {
    const id = `${book.name}|${book.size}|${language}|summary|${group[0]}-${group.at(-1)}`;
    let text = await load(id);
    if (!text) {
      const images = [];
      for (const number of group) images.push(await picture(number));
      const answer = await ask(key,
        `These are pages ${group[0]} to ${group.at(-1)} of a book. Summarize them faithfully in ${lang}: the main ` +
        "ideas, facts, names and arguments, in order. Use '## ' for headings and '- ' for list items. " +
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
  if (parts.length > 1) {
    progress(groups.length, groups.length + 1, 'Rédaction du résumé complet…');
    const answer = await ask(key,
      `Here are the summaries of the successive parts of one book. Write in ${lang} one well organized summary of ` +
      "the whole book: first a short overview, then its main points chapter by chapter. Use '## ' for headings " +
      "and '- ' for list items. Return only the summary.\n\n" + parts.join('\n\n'), [], signal, waiting);
    if (!answer.text) throw new Error('Google n\'a pas rédigé le résumé final.');
    summary = answer.text;
  }
  const sheet = document.createElement('article');
  sheet.className = 'sheet flow';
  sheet.dir = LANGUAGES[language].rtl ? 'rtl' : 'ltr';
  sheet.lang = language;
  sheet.append(...readPage(summary).body.map(element));
  $('result').replaceChildren(sheet);
  $('pageSize').textContent = '@page { size: A4; margin: 0; }';
}

async function run(work, finished) {
  const key = $('key').value.trim();
  const language = document.querySelector('input[name="language"]:checked').value;
  const from = Math.max(1, Math.floor(Number($('from').value) || 1));
  const to = Math.min(book.pdf.numPages, Math.floor(Number($('to').value) || book.pdf.numPages));
  if (from > to) { $('status').textContent = 'Vérifiez les numéros de pages.'; return; }
  chrome.storage.local.set({ language });
  controller = new AbortController();
  $('result').replaceChildren();
  $('print').hidden = $('printHint').hidden = true;
  refresh();
  try {
    await work(key, from, to, language, controller.signal);
    progress(1, 1, finished);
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

$('translate').addEventListener('click', () => run(translate, 'Traduction terminée.'));
$('summarize').addEventListener('click', () => run(summarize, 'Résumé terminé.'));
$('stop').addEventListener('click', () => controller?.abort(new Error('stop')));
$('print').addEventListener('click', () => {
  document.title = book.name;
  window.print();
});
addEventListener('beforeunload', event => { if (controller) event.preventDefault(); });
