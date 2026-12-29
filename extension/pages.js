// The simple markup the translation comes back in.
const MARK = /^[ \t]*@@PAGE[ \t]+(\d+)[ \t]*$/gm;

/** Cuts an answer at its "@@PAGE n" lines. */
export function splitPages(answer) {
  const marks = [...answer.matchAll(MARK)];
  return new Map(marks.map((mark, i) => [
    Number(mark[1]),
    answer.slice(mark.index + mark[0].length, marks[i + 1]?.index ?? answer.length).trim(),
  ]));
}

export function readPage(section) {
  const page = { number: '', header: '', body: [], notes: [] };
  let target = page.body;
  for (const raw of section.replaceAll('**', '').split('\n')) {
    const line = raw.trim();
    if (!line) continue;
    if (line.startsWith('@@NUMBER')) page.number = line.slice(8).trim();
    else if (line.startsWith('@@HEADER')) page.header = line.slice(8).trim();
    else if (line.startsWith('@@NOTES')) target = page.notes;
    else if (line.startsWith('@@PHOTO')) {
      // Four numbers out of 1000: top, left, bottom, right
      const box = (line.match(/\d+/g) ?? []).map(Number);
      target.push({ kind: 'photo', text: '', box: box.length === 4 ? box : null });
    }
    else if (line.startsWith('@@RULE')) target.push({ kind: 'rule', text: '' });
    else if (line.startsWith('|') && /^[|\-: ]+$/.test(line)) continue;
    else if (line.startsWith('# ')) target.push({ kind: 'title', text: line.slice(2) });
    else if (line.startsWith('##')) target.push({ kind: 'section', text: line.replace(/^[# ]+/, '') });
    else if (line.startsWith('- ') || line.startsWith('* ')) target.push({ kind: 'item', text: '• ' + line.slice(2) });
    else if (line.startsWith('|')) target.push({ kind: 'item', text: line.replace(/^\||\|$/g, '').replaceAll('|', ' — ') });
    else target.push({ kind: 'text', text: line });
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
  return node;
}
