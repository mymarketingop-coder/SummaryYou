// The simple markup the translation comes back in.
const MARK = /^[ \t]*@@PAGE[ \t]+(\d+)[ \t]*$/gm;
// Arabic answers may carry invisible direction signs, which would hide the markers
const INVISIBLE = /[\u061C\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF]/g;
const PHOTO = /(?:@@\s*PHOTOS?|PHOTOS?\s*@@)/i;

const CENTERED = /^((?:#+\s*)?)>>\s*/;
// Any other writing system in a French or Arabic translation is a mistake of the service
const STRAY = /(?![\p{Script=Latin}\p{Script=Greek}\p{Script=Hebrew}\p{Script=Arabic}\p{Script=Common}\p{Script=Inherited}])\p{L}/gu;

const tidy = text => text.replace(INVISIBLE, '').replaceAll('**', '')
  .replace(/^[ \t>`'"*-]+(?=@@)/gm, '');

/** Cuts an answer at its "@@PAGE n" lines. */
export function splitPages(answer) {
  const text = tidy(answer);
  const marks = [...text.matchAll(MARK)];
  return new Map(marks.map((mark, i) => [
    Number(mark[1]),
    text.slice(mark.index + mark[0].length, marks[i + 1]?.index ?? text.length).trim(),
  ]));
}

/** Whether a page really came back translated. */
export function isTranslated(section, arabic, inked, source) {
  const page = readPage(section);
  const text = [...page.body, ...page.notes].map(block => block.text).join(' ');
  const letters = text.match(/\p{L}/gu)?.length ?? 0;
  if (!letters) return !inked || page.body.some(block => block.kind === 'photo');
  // Much less writing than the original holds: a part was left out
  if (letters < (source.match(/\p{L}/gu)?.length ?? 0) * 0.3) return false;
  if ((text.match(STRAY) ?? []).some(letter => !source.includes(letter))) return false;
  if (letters < 40) return true;
  if (arabic) return (text.match(/\p{Script=Arabic}/gu)?.filter(c => /\p{L}/u.test(c)).length ?? 0) * 2 >= letters;
  // Mostly the very words of the original: it was copied, not translated
  const words = text.toLowerCase().match(/\p{L}{5,}/gu) ?? [];
  const known = new Set(source.toLowerCase().match(/\p{L}{5,}/gu));
  return words.length < 30 || words.filter(word => known.has(word)).length < words.length * 0.8;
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
