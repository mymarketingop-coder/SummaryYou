// What the original page looks like: its margins, the size of its letters and its pictures.
import * as pdfjs from './lib/pdf.min.mjs';

const times = (a, b) => [
  a[0] * b[0] + a[2] * b[1], a[1] * b[0] + a[3] * b[1],
  a[0] * b[2] + a[2] * b[3], a[1] * b[2] + a[3] * b[3],
  a[0] * b[4] + a[2] * b[5] + a[4], a[1] * b[4] + a[3] * b[5] + a[5],
];

/** The rectangles of the pictures drawn on a page, in points from its top left corner. */
async function pictureRects(page, viewport) {
  const { fnArray, argsArray } = await page.getOperatorList();
  const { OPS } = pdfjs;
  let matrix = [1, 0, 0, 1, 0, 0];
  const stack = [];
  const rects = [];
  fnArray.forEach((fn, i) => {
    const args = argsArray[i];
    if (fn === OPS.save) stack.push(matrix);
    else if (fn === OPS.restore) matrix = stack.pop() ?? matrix;
    else if (fn === OPS.transform) matrix = times(matrix, args);
    else if (fn === OPS.paintFormXObjectBegin) {
      stack.push(matrix);
      if (args?.[0]) matrix = times(matrix, args[0]);
    } else if (fn === OPS.paintFormXObjectEnd) matrix = stack.pop() ?? matrix;
    else if (fn === OPS.paintImageXObject || fn === OPS.paintInlineImageXObject || fn === OPS.paintImageMaskXObject) {
      const corners = [[0, 0], [1, 0], [0, 1], [1, 1]].map(([u, v]) => viewport.convertToViewportPoint(
        matrix[0] * u + matrix[2] * v + matrix[4], matrix[1] * u + matrix[3] * v + matrix[5]));
      const x = Math.max(0, Math.min(...corners.map(c => c[0])));
      const y = Math.max(0, Math.min(...corners.map(c => c[1])));
      const w = Math.min(viewport.width, Math.max(...corners.map(c => c[0]))) - x;
      const h = Math.min(viewport.height, Math.max(...corners.map(c => c[1]))) - y;
      // Smaller ones are lines and ornaments
      if (w > viewport.width * 0.04 && h > viewport.height * 0.03) rects.push({ x, y, w, h });
    }
  });
  return rects.sort((a, b) => a.y - b.y);
}

const clamp = (value, low, high) => Math.min(high, Math.max(low, value));

export async function measure(page) {
  const viewport = page.getViewport({ scale: 1 });
  const { width, height } = viewport;
  const items = (await page.getTextContent()).items.filter(item => item.str?.trim() && item.height > 3);
  const layout = {
    width, height, size: null, fill: null,
    left: width * 0.1, right: width * 0.1, top: height * 0.085, bottom: height * 0.085,
  };
  if (items.length >= 8) {
    const sizes = items.flatMap(item => Array(Math.ceil(item.str.length / 10)).fill(item.height)).sort((a, b) => a - b);
    layout.size = sizes[Math.floor(sizes.length / 2)];
    const places = items.map(item => {
      const [x, y] = viewport.convertToViewportPoint(item.transform[4], item.transform[5]);
      return { left: x, right: x + item.width, top: y - item.height, bottom: y };
    });
    // The running header and the page number, at the very edges, do not set the margins
    const body = places.filter(p => p.top > height * 0.07 && p.bottom < height * 0.93);
    if (body.length >= 5) {
      layout.left = clamp(Math.min(...body.map(p => p.left)), width * 0.05, width * 0.2);
      layout.right = clamp(width - Math.max(...body.map(p => p.right)), width * 0.05, width * 0.2);
      layout.top = clamp(Math.min(...body.map(p => p.top)), height * 0.06, height * 0.3);
      layout.fill = clamp((Math.max(...body.map(p => p.bottom)) - layout.top) / (height - 2 * height * 0.085), 0, 1);
    }
  }
  // The printed page number: digits alone at the head or the foot, the lowest first
  layout.number = items
    .filter(item => /^\s*\d{1,4}\s*$/.test(item.str))
    .map(item => ({ text: item.str.trim(), y: viewport.convertToViewportPoint(item.transform[4], item.transform[5])[1] }))
    .filter(item => item.y < height * 0.08 || item.y > height * 0.88)
    .sort((a, b) => b.y - a.y)[0]?.text;
  const rects = await pictureRects(page, viewport);
  if (layout.fill === null) {
    // A title page or a dedication starts where it does in the original
    const tops = [
      ...items.map(item => viewport.convertToViewportPoint(item.transform[4], item.transform[5])[1] - item.height),
      ...rects.filter(r => r.h < height * 0.8).map(r => r.y),
    ].filter(y => y > height * 0.07 && y < height * 0.93);
    if (tops.length) layout.top = clamp(Math.min(...tops), height * 0.06, height * 0.6);
  }
  layout.scan = rects.some(r => r.w * r.h > width * height * 0.8);
  layout.pictures = rects.filter(r => r.w * r.h <= width * height * 0.8);
  return layout;
}

/** Cuts the given rectangles out of the page, as they look in the original. */
export async function cut(page, rects) {
  if (!rects.length) return [];
  const viewport = page.getViewport({ scale: 2 });
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(viewport.width);
  canvas.height = Math.round(viewport.height);
  await page.render({ canvas, canvasContext: canvas.getContext('2d'), viewport, intent: 'print' }).promise;
  return rects.map(({ x, y, w, h }) => {
    const part = document.createElement('canvas');
    part.width = Math.max(1, Math.round(w * 2));
    part.height = Math.max(1, Math.round(h * 2));
    part.getContext('2d').drawImage(canvas, x * 2, y * 2, w * 2, h * 2, 0, 0, part.width, part.height);
    return part.toDataURL('image/jpeg', 0.9);
  });
}
