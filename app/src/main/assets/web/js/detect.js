// Finds rectangular pictures in a screenshot (e.g. images in Instagram comments or the enlarged
// preview). Two methods, combined:
//  1. Edges: a picture's border is a long, straight, sharp line. Text and blurred backgrounds
//     don't produce those, so this works on dimmed, blurred or colourful backgrounds.
//  2. Blobs: on a flat background, a picture is one large, densely filled region.
// The search runs on a small copy; each edge is then snapped to the exact pixel at full size.

const WORK_WIDTH = 400;
const TOLERANCE = 22; // how different (0-255 per channel) a pixel must be from the background
const EDGE = 26; // colour step (0-255, strongest channel) that counts as a sharp edge
const MAX_RESULTS = 9;

function makeCanvas(w, h) {
  const c = document.createElement('canvas');
  c.width = w;
  c.height = h;
  return c;
}

/** Most common colour, measured on a coarse 5-bit-per-channel histogram. */
function backgroundColor(data) {
  const counts = new Uint32Array(32768);
  for (let i = 0; i < data.length; i += 4) {
    counts[((data[i] >> 3) << 10) | ((data[i + 1] >> 3) << 5) | (data[i + 2] >> 3)]++;
  }
  let best = 0;
  for (let k = 1; k < counts.length; k++) if (counts[k] > counts[best]) best = k;
  return [((best >> 10) << 3) + 4, (((best >> 5) & 31) << 3) + 4, ((best & 31) << 3) + 4];
}

function differs(data, i, bg, tol = TOLERANCE) {
  return Math.abs(data[i] - bg[0]) > tol || Math.abs(data[i + 1] - bg[1]) > tol || Math.abs(data[i + 2] - bg[2]) > tol;
}

/** Morphological closing (dilate then erode, 3x3) to bridge thin dark lines inside photos. */
function close(mask, w, h) {
  const dil = new Uint8Array(mask.length);
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      let on = 0;
      for (let dy = -1; dy <= 1 && !on; dy++) {
        const yy = y + dy;
        if (yy < 0 || yy >= h) continue;
        for (let dx = -1; dx <= 1; dx++) {
          const xx = x + dx;
          if (xx >= 0 && xx < w && mask[yy * w + xx]) { on = 1; break; }
        }
      }
      dil[y * w + x] = on;
    }
  }
  const out = new Uint8Array(mask.length);
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      let all = 1;
      for (let dy = -1; dy <= 1 && all; dy++) {
        const yy = y + dy;
        if (yy < 0 || yy >= h) continue;
        for (let dx = -1; dx <= 1; dx++) {
          const xx = x + dx;
          if (xx >= 0 && xx < w && !dil[yy * w + xx]) { all = 0; break; }
        }
      }
      out[y * w + x] = all;
    }
  }
  return out;
}

/** Bounding boxes of 4-connected blobs, with how many mask pixels each holds. */
function blobs(mask, w, h) {
  const seen = new Uint8Array(mask.length);
  const stack = new Int32Array(mask.length);
  const found = [];
  for (let start = 0; start < mask.length; start++) {
    if (!mask[start] || seen[start]) continue;
    let top = 0;
    stack[top++] = start;
    seen[start] = 1;
    let minX = w, minY = h, maxX = 0, maxY = 0, count = 0;
    while (top) {
      const i = stack[--top];
      const x = i % w;
      const y = (i - x) / w;
      count++;
      if (x < minX) minX = x;
      if (x > maxX) maxX = x;
      if (y < minY) minY = y;
      if (y > maxY) maxY = y;
      if (x > 0 && mask[i - 1] && !seen[i - 1]) { seen[i - 1] = 1; stack[top++] = i - 1; }
      if (x < w - 1 && mask[i + 1] && !seen[i + 1]) { seen[i + 1] = 1; stack[top++] = i + 1; }
      if (y > 0 && mask[i - w] && !seen[i - w]) { seen[i - w] = 1; stack[top++] = i - w; }
      if (y < h - 1 && mask[i + w] && !seen[i + w]) { seen[i + w] = 1; stack[top++] = i + w; }
    }
    found.push({ x: minX, y: minY, w: maxX - minX + 1, h: maxY - minY + 1, count });
  }
  return found;
}

/** Moves each edge of `box` (full-res pixels) to where the picture actually starts. */
function refine(image, box, bg) {
  const pad = 6;
  const x0 = Math.max(0, Math.floor(box.x - pad));
  const y0 = Math.max(0, Math.floor(box.y - pad));
  const x1 = Math.min(image.width, Math.ceil(box.x + box.w + pad));
  const y1 = Math.min(image.height, Math.ceil(box.y + box.h + pad));
  const w = x1 - x0;
  const h = y1 - y0;
  const data = image.getContext('2d', { willReadFrequently: true }).getImageData(x0, y0, w, h).data;
  const rows = new Float32Array(h);
  const cols = new Float32Array(w);
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      if (differs(data, (y * w + x) * 4, bg)) { rows[y]++; cols[x]++; }
    }
  }
  // An edge row/column of a picture (even with rounded corners) is mostly non-background.
  const rowOn = (y) => rows[y] / w > 0.35;
  const colOn = (x) => cols[x] / h > 0.35;
  let top = 0, bottom = h - 1, left = 0, right = w - 1;
  while (top < bottom && !rowOn(top)) top++;
  while (bottom > top && !rowOn(bottom)) bottom--;
  while (left < right && !colOn(left)) left++;
  while (right > left && !colOn(right)) right--;
  return { x: x0 + left, y: y0 + top, w: right - left + 1, h: bottom - top + 1 };
}


// ---------- shared helpers ----------

function diff(d, i, j) {
  return Math.max(Math.abs(d[i] - d[j]), Math.abs(d[i + 1] - d[j + 1]), Math.abs(d[i + 2] - d[j + 2]));
}

/** Colour steps across each pixel: gy for horizontal lines, gx for vertical lines. */
function gradients(data, w, h) {
  const gy = new Uint8Array(w * h);
  const gx = new Uint8Array(w * h);
  for (let y = 1; y < h - 1; y++) {
    for (let x = 0; x < w; x++) gy[y * w + x] = diff(data, ((y + 1) * w + x) * 4, ((y - 1) * w + x) * 4);
  }
  for (let y = 0; y < h; y++) {
    for (let x = 1; x < w - 1; x++) gx[y * w + x] = diff(data, (y * w + x + 1) * 4, (y * w + x - 1) * 4);
  }
  return { gy, gx };
}

/** Runs of strong gradient along each line (allowing 2-px gaps): {pos, a, b, len}. */
function lineSegments(g, w, h, horizontal, minLen) {
  const lines = horizontal ? h : w;
  const length = horizontal ? w : h;
  const segs = [];
  for (let p = 1; p < lines - 1; p++) {
    let start = -1;
    let last = -1;
    const at = (q) => (horizontal ? g[p * w + q] : g[q * w + p]);
    for (let q = 0; q <= length; q++) {
      const on = q < length && at(q) >= EDGE;
      if (on) {
        if (start < 0) start = q;
        last = q;
      } else if (start >= 0 && (q - last > 2 || q === length)) {
        if (last - start + 1 >= minLen) segs.push({ pos: p, a: start, b: last, len: last - start + 1 });
        start = -1;
      }
    }
  }
  // Anti-aliased edges light up 2-3 neighbouring lines; keep the longest.
  segs.sort((s1, s2) => s2.len - s1.len);
  const kept = [];
  for (const sg of segs) {
    const dup = kept.some((k) => Math.abs(k.pos - sg.pos) <= 2
      && Math.min(k.b, sg.b) - Math.max(k.a, sg.a) >= 0.7 * Math.min(k.len, sg.len));
    if (!dup) kept.push(sg);
  }
  return kept;
}

/** Share of [lo, hi] covered by segments lying on line `pos` (±2). */
function coverage(byPos, pos, lo, hi) {
  let covered = 0;
  for (let p = pos - 2; p <= pos + 2; p++) {
    for (const sg of byPos.get(p) || []) covered += Math.max(0, Math.min(sg.b, hi) - Math.max(sg.a, lo));
  }
  return Math.min(1, covered / Math.max(1, hi - lo));
}

function groupByPos(segs) {
  const map = new Map();
  for (const sg of segs) {
    if (!map.has(sg.pos)) map.set(sg.pos, []);
    map.get(sg.pos).push(sg);
  }
  return map;
}

/** Share of pixels that differ from the region's most common colour (pictures are "full"). */
function fillShare(data, w, r, skip) {
  const inSkip = (x, y) => skip && x >= skip.x && x < skip.x + skip.w && y >= skip.y && y < skip.y + skip.h;
  const counts = new Map();
  for (let y = r.y; y < r.y + r.h; y++) {
    for (let x = r.x; x < r.x + r.w; x++) {
      if (inSkip(x, y)) continue;
      const i = (y * w + x) * 4;
      const k = ((data[i] >> 4) << 8) | ((data[i + 1] >> 4) << 4) | (data[i + 2] >> 4);
      counts.set(k, (counts.get(k) || 0) + 1);
    }
  }
  let mode = 0;
  let best = -1;
  for (const [k, c] of counts) if (c > best) { best = c; mode = k; }
  const bg = [((mode >> 8) << 4) + 8, (((mode >> 4) & 15) << 4) + 8, ((mode & 15) << 4) + 8];
  let off = 0;
  let total = 0;
  for (let y = r.y; y < r.y + r.h; y++) {
    for (let x = r.x; x < r.x + r.w; x++) {
      if (inSkip(x, y)) continue;
      total++;
      if (differs(data, (y * w + x) * 4, bg, 24)) off++;
    }
  }
  return total ? off / total : 0;
}

/** Share of pixels with sharp detail. Blurred backgrounds and plain frames score ~0. */
function busyShare(grad, w, r, skip) {
  let busy = 0;
  let total = 0;
  for (let y = r.y; y < r.y + r.h; y++) {
    for (let x = r.x; x < r.x + r.w; x++) {
      if (skip && x >= skip.x && x < skip.x + skip.w && y >= skip.y && y < skip.y + skip.h) continue;
      total++;
      const i = y * w + x;
      if (grad.gx[i] >= 20 || grad.gy[i] >= 20) busy++;
    }
  }
  return total ? busy / total : 0;
}

/** The area between outer and inner is a plain frame (a card, a blurred backdrop), not picture. */
function isFrame(data, grad, w, outer, inner) {
  return busyShare(grad, w, outer, inner) < 0.06 || fillShare(data, w, outer, inner) < 0.3;
}

function inset(r, f) {
  const dx = Math.round(r.w * f);
  const dy = Math.round(r.h * f);
  return { x: r.x + dx, y: r.y + dy, w: Math.max(1, r.w - 2 * dx), h: Math.max(1, r.h - 2 * dy) };
}

function iou(a, b) {
  const ix = Math.max(0, Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x));
  const iy = Math.max(0, Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y));
  const inter = ix * iy;
  return inter / (a.w * a.h + b.w * b.h - inter);
}

function contains(outer, inner, tol) {
  return inner.x >= outer.x - tol && inner.y >= outer.y - tol
    && inner.x + inner.w <= outer.x + outer.w + tol && inner.y + inner.h <= outer.y + outer.h + tol;
}

// ---------- method 1: straight edges ----------

function edgeCandidates(grad, w, h, minSide) {
  const minLen = Math.round(minSide * 0.6);
  const hs = lineSegments(grad.gy, w, h, true, minLen);
  const vs = lineSegments(grad.gx, w, h, false, minLen);
  const vByPos = groupByPos(vs);
  const found = [];
  for (let i = 0; i < hs.length; i++) {
    for (let j = 0; j < hs.length; j++) {
      const top = hs[i];
      const bottom = hs[j];
      const height = bottom.pos - top.pos;
      if (height < minSide) continue;
      const a = Math.max(top.a, bottom.a);
      const b = Math.min(top.b, bottom.b);
      const width = b - a;
      // Top and bottom must line up (a long divider doesn't pair with a picture's edge).
      if (width < minSide || width < 0.7 * top.len || width < 0.7 * bottom.len) continue;
      const slack = Math.max(4, Math.min(40, Math.round(0.2 * Math.min(width, height)))); // rounded corners
      // Nearest strongly covered column, scanning outward from where the top/bottom lines end
      // (so a card's edge just outside the picture isn't picked). Coverage looks ±2 columns,
      // so the middle of the run of qualifying columns is used.
      const side = (from, to) => {
        const step = to >= from ? 1 : -1;
        let run = null;
        for (let x = from; step > 0 ? x <= to : x >= to; x += step) {
          if (x < 1 || x > w - 2) continue;
          const c = coverage(vByPos, x, top.pos, bottom.pos);
          if (c >= 0.7) {
            if (!run) run = { first: x, last: x, c };
            else { run.last = x; run.c = Math.max(run.c, c); }
          } else if (run) {
            break;
          }
        }
        return run && { x: Math.round((run.first + run.last) / 2), c: run.c };
      };
      // A picture as wide as the screen has no left/right edge inside the screenshot.
      const left = a <= 2 ? { x: 0, c: 1, border: true } : side(a + 2, a - slack - 2);
      const right = b >= w - 3 ? { x: w, c: 1, border: true } : side(b - 2, b + slack + 2);
      if (!left || !right || right.x - left.x < minSide) continue;
      // A picture's top/bottom edges end at its corners; longer lines belong to something else.
      if (Math.min(top.a, bottom.a) < left.x - 3 || Math.max(top.b, bottom.b) > right.x + 3) continue;
      found.push({
        x: left.x, y: top.pos, w: right.x - left.x, h: height,
        borders: (left.border ? 1 : 0) + (right.border ? 1 : 0),
        score: (left.c + right.c) / 2,
        method: 'edge',
      });
    }
  }
  return found;
}

/** Snaps each side to the strongest colour step at full resolution. */
function refineEdges(image, box, borders, scale) {
  const pad = Math.ceil(2.5 / scale) + 4;
  const x0 = Math.max(0, Math.floor(box.x - pad));
  const y0 = Math.max(0, Math.floor(box.y - pad));
  const x1 = Math.min(image.width, Math.ceil(box.x + box.w + pad));
  const y1 = Math.min(image.height, Math.ceil(box.y + box.h + pad));
  const w = x1 - x0;
  const h = y1 - y0;
  const d = image.getContext('2d', { willReadFrequently: true }).getImageData(x0, y0, w, h).data;
  const px = (x, y) => ((y - y0) * w + (x - x0)) * 4;
  const midX = [Math.round(box.x + box.w * 0.2), Math.round(box.x + box.w * 0.8)];
  const midY = [Math.round(box.y + box.h * 0.2), Math.round(box.y + box.h * 0.8)];
  const best = (from, to, score) => {
    let arg = Math.round((from + to) / 2);
    let max = -1;
    for (let v = from; v <= to; v++) {
      const sc = score(v);
      if (sc > max) { max = sc; arg = v; }
    }
    return arg;
  };
  const rowStep = (y, dy) => { // sum of steps between row y and y+dy across the middle
    let sum = 0;
    for (let x = midX[0]; x < midX[1]; x++) sum += diff(d, px(x, y), px(x, y + dy));
    return sum;
  };
  const colStep = (x, dx) => {
    let sum = 0;
    for (let y = midY[0]; y < midY[1]; y++) sum += diff(d, px(x, y), px(x + dx, y));
    return sum;
  };
  const clampY = (v) => Math.min(y1 - 2, Math.max(y0 + 1, v));
  const clampX = (v) => Math.min(x1 - 2, Math.max(x0 + 1, v));
  const ty = Math.round(box.y);
  const by = Math.round(box.y + box.h);
  const top = best(clampY(ty - pad), clampY(ty + pad), (y) => rowStep(y, -1)); // first picture row
  const bottom = best(clampY(by - pad), clampY(by + pad), (y) => rowStep(y, 1)); // last picture row
  let left = 0;
  let right = image.width - 1;
  if (!borders.left) left = best(clampX(Math.round(box.x) - pad), clampX(Math.round(box.x) + pad), (x) => colStep(x, -1));
  if (!borders.right) {
    const rx = Math.round(box.x + box.w);
    right = best(clampX(rx - pad), clampX(rx + pad), (x) => colStep(x, 1));
  }
  return { x: left, y: top, w: right - left + 1, h: bottom - top + 1 };
}

// ---------- method 2: blobs on a flat background ----------

function blobCandidates(data, w, h, minSide) {
  const bg = backgroundColor(data);
  const raw = new Uint8Array(w * h);
  let bgPixels = 0;
  for (let i = 0; i < raw.length; i++) {
    raw[i] = differs(data, i * 4, bg) ? 1 : 0;
    if (!raw[i]) bgPixels++;
  }
  // Without a mostly flat background (e.g. a colourful blur) this method finds nonsense.
  if (bgPixels / raw.length < 0.35) return { found: [], bg };
  const found = blobs(close(raw, w, h), w, h)
    .filter((b) => b.w >= minSide && b.h >= minSide)
    .filter((b) => b.count / (b.w * b.h) >= 0.6) // solid, not a paragraph of text
    .filter((b) => b.w / b.h <= 6 && b.h / b.w <= 6)
    .map((b) => ({
      x: b.x, y: b.y, w: b.w, h: b.h, method: 'blob', score: 0.5,
      borders: (b.x <= 1 ? 1 : 0) + (b.y <= 1 ? 1 : 0) + (b.x + b.w >= w - 1 ? 1 : 0) + (b.y + b.h >= h - 1 ? 1 : 0),
    }));
  return { found, bg };
}

/**
 * @param {HTMLCanvasElement} image full-resolution screenshot
 * @returns {{rects: {x,y,w,h}[]}} largest first
 */
export function findPictures(image) {
  const scale = Math.min(1, WORK_WIDTH / image.width);
  const w = Math.max(1, Math.round(image.width * scale));
  const h = Math.max(1, Math.round(image.height * scale));
  const small = makeCanvas(w, h);
  const sctx = small.getContext('2d', { willReadFrequently: true });
  sctx.imageSmoothingQuality = 'high';
  sctx.drawImage(image, 0, 0, w, h);
  const data = sctx.getImageData(0, 0, w, h).data;
  const grad = gradients(data, w, h);
  const minSide = Math.max(20, Math.round(w * 0.12));

  const edges = edgeCandidates(grad, w, h, minSide);
  const { found: blobsFound, bg } = blobCandidates(data, w, h, minSide);

  // Keep picture-like boxes: varied colours inside, and not (almost) the whole screen.
  let cands = [...edges, ...blobsFound].filter((c) => {
    if (c.w * c.h > 0.85 * w * h) return false;
    if (c.method === 'blob') return true; // already checked for density
    return fillShare(data, w, inset(c, 0.08)) >= (c.borders ? 0.35 : 0.15);
  });

  // Near-duplicates: prefer edge results (exact on any background), then stronger edges.
  cands.sort((a, b) => (a.method === b.method ? b.score - a.score : a.method === 'edge' ? -1 : 1));
  const unique = [];
  for (const c of cands) if (!unique.some((u) => iou(u, c) > 0.8)) unique.push(c);
  cands = unique;

  // Nested boxes: a frame/card around a picture, or a panel inside a picture.
  const drop = new Set();
  for (const outer of cands) {
    for (const inner of cands) {
      if (outer === inner || drop.has(outer) || drop.has(inner)) continue;
      if (outer.w * outer.h <= inner.w * inner.h || !contains(outer, inner, 3)) continue;
      if (outer.borders > 0) drop.add(outer); // e.g. the area between two full-width bars
      else if (isFrame(data, grad, w, outer, inset(inner, -0.02))) drop.add(outer); // card/frame around it
      else drop.add(inner); // part of a bigger picture
    }
  }
  cands = cands.filter((c) => !drop.has(c));

  const rects = cands
    .map((c) => {
      const full = { x: c.x / scale, y: c.y / scale, w: c.w / scale, h: c.h / scale };
      if (c.method === 'blob') return refine(image, full, bg);
      return refineEdges(image, full, { left: c.x === 0, right: c.x + c.w >= w }, scale);
    })
    .filter((r) => r.w >= 16 && r.h >= 16)
    .sort((a, b) => b.w * b.h - a.w * a.h)
    .slice(0, MAX_RESULTS);
  return { rects };
}
