#!/usr/bin/env python3
"""Puts the whole Chrome extension into one HTML file that opens in the browser, with nothing to install.

Usage: python3 web/build.py OUTPUT.html
"""
import base64
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent / 'extension'


def read(path):
    return (ROOT / path).read_text(encoding='utf-8')


def b64(path):
    return base64.b64encode((ROOT / path).read_bytes()).decode()


def replace(text, old, new):
    assert old in text, old
    return text.replace(old, new)


def module(path):
    text = re.sub(r'^import .*\n', '', read(path), flags=re.M)
    return re.sub(r'^export (?=(async |const |function |let ))', '', text, flags=re.M)


# Files that pdf.js asks for while reading some books (scanned pages, fonts left out of the file)
files = {p.name: b64(p.relative_to(ROOT)) for folder in ('cmaps', 'standard_fonts', 'wasm')
         for p in sorted((ROOT / 'lib' / folder).iterdir()) if p.suffix in ('.bcmap', '.pfb', '.ttf', '.wasm')}

code = ''.join(module(name) for name in ('gemini.js', 'pages.js', 'layout.js', 'video.js', 'app.js'))
code = replace(code, "pdfjs.GlobalWorkerOptions.workerSrc = chrome.runtime.getURL('lib/pdf.worker.min.mjs');",
               "pdfjs.GlobalWorkerOptions.workerSrc = script('worker');")
start = code.index('      cMapUrl:')
end = code.index('    }).promise;', start)
code = code[:start] + """      useWorkerFetch: false,
      BinaryDataFactory: Embedded,
      cMapUrl: 'cmaps/',
      cMapPacked: true,
      standardFontDataUrl: 'fonts/',
      wasmUrl: 'wasm/',
""" + code[end:]

head = """const bytes = text => Uint8Array.from(atob(text), c => c.charCodeAt(0));
const script = id => URL.createObjectURL(
  new Blob([bytes(document.getElementById(id).textContent)], { type: 'text/javascript' }));
const pdfjs = await import(script('pdfjs'));
const files = JSON.parse(document.getElementById('files').textContent);
class Embedded {
  async fetch({ filename }) {
    if (!files[filename]) throw new Error(`missing ${filename}`);
    return bytes(files[filename]);
  }
}
// The few things the extension asks the browser for
const chrome = {
  storage: { local: {
    async get() { try { return JSON.parse(localStorage.getItem('summaryyou')) ?? {}; } catch { return {}; } },
    async set(values) {
      try { localStorage.setItem('summaryyou', JSON.stringify({ ...await this.get(), ...values })); } catch {}
    },
  } },
  permissions: { request: async () => true },
  tabs: { create: ({ url }) => window.open(url) },
};
"""

css = read('app.css')
for font in ('Amiri-Regular.ttf', 'Amiri-Bold.ttf'):
    css = replace(css, f'url(fonts/{font})', f'url(data:font/ttf;base64,{b64("fonts/" + font)})')

html = read('app.html')
html = replace(html, '<link rel="stylesheet" href="app.css">', f'<style>\n{css}</style>')
html = replace(html, 'icons/48.png', f'data:image/png;base64,{b64("icons/48.png")}')
scripts = (f'<!-- pdf.js, Apache License 2.0, Mozilla. Amiri, SIL Open Font License. -->\n'
           f'<script type="text/plain" id="pdfjs">{b64("lib/pdf.min.mjs")}</script>\n'
           f'<script type="text/plain" id="worker">{b64("lib/pdf.worker.min.mjs")}</script>\n'
           f'<script type="application/json" id="files">{json.dumps(files)}</script>\n'
           f'<script type="module">\n{head}{code}</script>')
html = replace(html, '<script type="module" src="app.js"></script>', scripts)
pathlib.Path(sys.argv[1]).write_text(html, encoding='utf-8')
