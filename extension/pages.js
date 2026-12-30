// The simple markup the translation comes back in.
const MARK = /^[ \t]*@@PAGE[ \t]+(\d+)[ \t]*$/gm;
// Arabic answers may carry invisible direction signs, which would hide the markers
const INVISIBLE = /[\u061C\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF]/g;
const PHOTO = /(?:@@\s*PHOTOS?|PHOTOS?\s*@@)/i;

const CENTERED = /^((?:#+\s*)?)>>\s*/;
// Any other writing system in a French or Arabic translation is a mistake of the service
const STRAY = /(?![\p{Script=Latin}\p{Script=Greek}\p{Script=Hebrew}\p{Script=Arabic}\p{Script=Common}\p{Script=Inherited}])\p{L}/gu;

// A name written in Arabic and then again as in the original: "ماري (Marie)"
const ORIGINAL = /(\p{Script=Arabic}[»"'’]?)\s*[([]\s*\p{Script=Latin}[\p{Script=Latin}\s'’.\-]*[)\]]/gu;

const tidy = text => text.replace(INVISIBLE, '').replaceAll('**', '')
  .replace(/^[ \t>`'"*-]+(?=@@)/gm, '').replace(ORIGINAL, '$1');

/** Cuts an answer at its "@@PAGE n" lines. */
export function splitPages(answer) {
  const text = tidy(answer);
  const marks = [...text.matchAll(MARK)];
  return new Map(marks.map((mark, i) => [
    Number(mark[1]),
    text.slice(mark.index + mark[0].length, marks[i + 1]?.index ?? text.length).trim(),
  ]));
}

const ADDRESS = /(https?:\/\/|www\.)\S+|\S+@\S+/g;
export const BAD = 0, FLAWED = 1, GOOD = 2;

/** How well a page came back: BAD is not a translation, FLAWED has a few things left to mend. */
export function quality(section, arabic, inked, source) {
  const page = readPage(section);
  const text = [...page.body, ...page.notes].map(block => block.text).join(' ');
  const letters = text.match(/\p{L}/gu)?.length ?? 0;
  if (!letters) return !inked || page.body.some(block => block.kind === 'photo') ? GOOD : BAD;
  // Much less writing than the original holds: a part was left out
  if (letters < (source.match(/\p{L}/gu)?.length ?? 0) * 0.3) return BAD;
  const stray = (text.match(STRAY) ?? []).some(letter => !source.includes(letter));
  if (arabic) {
    const translated = text.match(/\p{Script=Arabic}/gu)?.filter(c => /\p{L}/u.test(c)).length ?? 0;
    if (letters >= 40 && translated * 2 < letters) return BAD;
    // Names and words still written as in the original
    const left = text.replace(ADDRESS, '').match(/\p{Script=Latin}{3,}/gu)?.length ?? 0;
    return stray || left >= 5 ? FLAWED : GOOD;
  }
  // Mostly the very words of the original: it was copied, not translated
  const words = text.toLowerCase().match(/\p{L}{5,}/gu) ?? [];
  const known = new Set(source.toLowerCase().match(/\p{L}{5,}/gu));
  if (words.length >= 30 && words.filter(word => known.has(word)).length >= words.length * 0.8) return BAD;
  return stray ? FLAWED : GOOD;
}

export const withoutStrays = section => section.replace(STRAY, '');

/**
 * The service sometimes forgets a page number. Those it did read tell how the printed numbers follow
 * the pages of the file, which gives the missing ones. Takes and changes a Map of page number to content.
 */
export function numbered(pages) {
  const read = [...pages].filter(([, page]) => /^\d+$/.test(page.number)).map(([n, page]) => [n, page.number - n]);
  const times = new Map();
  for (const [, shift] of read) times.set(shift, (times.get(shift) ?? 0) + 1);
  const [shift, count] = [...times].sort((a, b) => b[1] - a[1])[0] ?? [0, 0];
  if (count < 2) return pages;
  const agreeing = read.filter(entry => entry[1] === shift).map(entry => entry[0]);
  for (const [n, page] of pages) {
    // Chapter openings print no number: they get theirs too, up to the end of the book
    if (n >= Math.min(...agreeing) && /^\d*$/.test(page.number)) page.number = String(n + shift);
  }
  return pages;
}

export function readPage(section) {
  const page = { number: '', header: '', body: [], notes: [] };
  let target = page.body;
  for (const raw of tidy(section).split('\n')) {
    let line = raw.trim();
    const centered = CENTERED.test(line);
    line = line.replace(CENTERED, '$1');
    if (!line) continue;
    if (line.startsWith('@@NUMBER')) page.number = line.slice(8).trim();
    else if (line.startsWith('@@HEADER')) page.header = line.slice(8).trim();
    else if (line.startsWith('@@NOTES')) target = page.notes;
    else if (PHOTO.test(line)) {
      // Four numbers out of 1000: top, left, bottom, right
      const box = (line.match(/\d+/g) ?? []).map(Number);
      target.push({ kind: 'photo', text: '', box: box.length === 4 ? box : null });
      // A caption written on the same line is kept, the marker never shows
      const rest = line.replace(PHOTO, '').replace(/[\d\[\](),.:;@|'"`-]+/g, ' ').trim();
      if (/\p{L}{3,}/u.test(rest)) target.push({ kind: 'text', text: rest });
    }
    else if (line.startsWith('@@RULE')) target.push({ kind: 'rule', text: '' });
    else if (line.startsWith('|') && /^[|\-: ]+$/.test(line)) continue;
    else if (line.startsWith('# ')) target.push({ centered, kind: 'title', text: line.slice(2) });
    else if (line.startsWith('##')) target.push({ centered, kind: 'section', text: line.replace(/^[# ]+/, '') });
    else if (line.startsWith('- ') || line.startsWith('* ')) target.push({ centered, kind: 'item', text: '• ' + line.slice(2) });
    else if (line.startsWith('|')) target.push({ centered, kind: 'item', text: line.replace(/^\||\|$/g, '').replaceAll('|', ' — ') });
    else target.push({ centered, kind: 'text', text: line });
  }
  return page;
}

/** Text only, never HTML: what a book or the service says cannot run in the extension. */
export function element(block) {
  if (block.kind === 'rule') return document.createElement('hr');
  const tag = block.kind === 'title' ? 'h3' : block.kind === 'section' ? 'h4' : 'p';
  const node = document.createElement(tag);
  node.textContent = block.text;
  if (block.kind === 'item') node.className = 'item';
  if (block.centered) node.classList.add('center');
  return node;
}
