// Usage: node make-screenshots.js <out-dir> <raw-captures-dir>   (needs Playwright + Chromium, Inter font)
// Folio Play screenshots v3: same 5 slogans for phone and foldable; real emulator captures (play-store/raw).
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');
const R = require('path').resolve(process.argv[3]); // raw captures folder
const OUT = process.argv[2];
const iconFrag = fs.readFileSync(require('path').join(__dirname, 'icon_inner.svgfrag'), 'utf8');
const iconSvg = (size) => `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="13 13 82 82"><rect x="0" y="0" width="108" height="108" fill="#F4EFE8"/>${iconFrag}</svg>`;

const css = (w, h, s) => `
  *{margin:0;padding:0;box-sizing:border-box}
  html,body{width:${w}px;height:${h}px;overflow:hidden}
  body{font-family:Inter,sans-serif;position:relative;
    background:radial-gradient(120% 80% at 50% 0%,#7E9A84 0%,#62806B 45%,#4C6655 100%)}
  .orb{position:absolute;border-radius:50%;background:rgba(255,255,255,.06)}
  .cap{position:absolute;left:${s.capSide}px;right:${s.capSide}px;top:${s.capTop}px;text-align:center;color:#FBF8F2}
  .eyebrow{font-size:${s.eye}px;letter-spacing:${s.eye * .28}px;font-weight:600;color:#D4E4D7;margin-bottom:${s.eye}px}
  h1{text-wrap:balance;font-family:'Inter Display',Inter,sans-serif;font-size:${s.h1}px;line-height:1.08;font-weight:600;letter-spacing:-.02em}
  p{text-wrap:balance;margin:${s.h1 * .3}px auto 0;max-width:${s.pMax}px;font-size:${s.p}px;line-height:1.38;color:#E1EBE3}
  .dev{position:absolute;left:50%;transform:translateX(-50%);background:#121614;
    box-shadow:0 50px 100px rgba(18,28,22,.45),0 0 0 2px rgba(255,255,255,.08) inset}
  .dev img{display:block}
  .hinge{position:absolute;top:0;bottom:0;left:50%;width:2px;margin-left:-1px;background:rgba(0,0,0,.10)}
`;
const orbs = (w, h) => `<div class="orb" style="width:${w * .9}px;height:${w * .9}px;left:${-w * .35}px;top:${h * .42}px"></div>
  <div class="orb" style="width:${w * .7}px;height:${w * .7}px;right:${-w * .3}px;top:${-w * .2}px"></div>`;
const caption = (t, sub) => `<div class="cap"><div class="eyebrow">F O L I O</div><h1>${t}</h1><p>${sub}</p></div>`;

// img: capture file; iw/ih: its pixel size; screenH: height on canvas; kind: phone | fold | foldL
function shot({ w, h, s, img, iw, ih, screenH, top, kind, t, sub }) {
  const sw = Math.round(screenH * iw / ih);
  const pad = kind === 'phone' ? Math.round(sw * .035) : Math.round(Math.min(sw, screenH) * .018);
  const r = kind === 'phone' ? Math.round(sw * .1) : Math.round(Math.min(sw, screenH) * .035);
  const hinge = '';
  return `<!doctype html><html><head><style>${css(w, h, s)}</style></head><body>${orbs(w, h)}${caption(t, sub)}
    <div class="dev" style="top:${top}px;padding:${pad}px;border-radius:${r + pad}px"><div style="position:relative;border-radius:${r}px;overflow:hidden">
    <img src="file://${R}/${img}" style="width:${sw}px;height:${screenH}px">${hinge}</div></div></body></html>`;
}

function featureGraphic() {
  const s = { capSide: 0, capTop: 0, eye: 10, h1: 10, p: 10, pMax: 10 };
  return `<!doctype html><html><head><style>${css(1024, 500, s)}
    .left{position:absolute;left:64px;top:0;bottom:0;width:480px;display:flex;flex-direction:column;justify-content:center;color:#FBF8F2}
    .brand{display:flex;align-items:center;gap:18px;margin-bottom:28px}
    .brand svg{border-radius:26px;box-shadow:0 10px 26px rgba(18,28,22,.35)}
    .name{font-family:'Inter Display',Inter;font-size:46px;font-weight:600}
    .kind{font-size:19px;color:#D4E4D7;margin-top:2px}
    .left h1{font-size:40px;line-height:1.12;letter-spacing:-.6px}
    .left p{margin:16px 0 0;font-size:18px;color:#E1EBE3;max-width:none}
    .fd{position:absolute;right:70px;top:40px;padding:8px;border-radius:22px;background:#121614;transform:rotate(3deg);box-shadow:0 26px 60px rgba(18,28,22,.45)}
    .fd div{border-radius:14px;overflow:hidden}.fd img{width:336px;height:420px;display:block}
  </style></head><body>${orbs(1024, 500)}
    <div class="left"><div class="brand">${iconSvg(104)}<div><div class="name">Folio</div><div class="kind">PDF &amp; EPUB reader</div></div></div>
      <h1>Reads like a book.<br>Made for foldables.</h1><p>Two pages side by side · real page curl · no ads</p></div>
    <div class="fd"><div><img src="file://${R}/u-02-curl.png"></div></div></body></html>`;
}

const SL = [
  ['library', 'A calm home for your books', 'PDFs and EPUBs in one quiet library. Pick up right where you left off.'],
  ['curl', 'Turns like a real book', 'Drag a corner and the page curls. Unfold for two pages side by side.'],
  ['text', 'Read any PDF as flowing text', 'Text view lays the words out again to fit your screen, at the size you like.'],
  ['paper', 'Paper colours that are easy on the eyes', 'Ivory, Kindle, Sepia, Night and more, for PDFs and EPUBs.'],
  ['highlight', 'Highlight, translate, or ask AI', 'Pick any text to highlight it, translate it, or ask Claude, ChatGPT or Gemini.'],
  ['password', 'Locked PDFs open straight away', 'Remember the password, kept encrypted on your phone.'],
];
// raw capture number for each slide (captures were taken before Text view was added)
const RAW = { library: '01', curl: '02', text: '06', paper: '03', highlight: '04', password: '05' };
const P = { capSide: 80, capTop: 110, eye: 26, h1: 76, p: 35, pMax: 880 };
const SQ = { capSide: 110, capTop: 56, eye: 24, h1: 66, p: 31, pMax: 1120 };
const LS = { capSide: 200, capTop: 56, eye: 24, h1: 70, p: 32, pMax: 1300 };
const TL = { capSide: 90, capTop: 110, eye: 26, h1: 78, p: 35, pMax: 980 };

const jobs = [];
SL.forEach(([k, t, sub], i) => {
  const n = String(i + 1).padStart(2, '0');
  jobs.push([`phone/${n}-${k}.png`, 1080, 1920, shot({ w: 1080, h: 1920, s: P, img: `f-${RAW[k]}-${k}.png`, iw: 884, ih: 2208, screenH: 1270, top: 585, kind: 'phone', t, sub })]);
});
const FOLD = { library: '1x1', curl: '1x1', text: '1x1', paper: '1x1', highlight: '4x3', password: '10x16' };
SL.forEach(([k, t, sub], i) => {
  const n = String(i + 1).padStart(2, '0');
  const r = FOLD[k];
  const name = `foldable/${n}-${r === '10x16' ? '' : 'inner-'}${r}-${k}.png`;
  if (r === '1x1') jobs.push([name, 1440, 1440, shot({ w: 1440, h: 1440, s: SQ, img: `u-${RAW[k]}-${k}.png`, iw: 1768, ih: 2208, screenH: 1050, top: 330, kind: 'fold', t, sub })]);
  if (r === '4x3') jobs.push([name, 1920, 1440, shot({ w: 1920, h: 1440, s: LS, img: `u-${RAW[k]}-${k}-landscape.png`, iw: 2208, ih: 1768, screenH: 1010, top: 350, kind: 'foldL', t, sub })]);
  if (r === '10x16') jobs.push([name, 1200, 1920, shot({ w: 1200, h: 1920, s: TL, img: `u-${RAW[k]}-${k}.png`, iw: 1768, ih: 2208, screenH: 1250, top: 590, kind: 'fold', t, sub })]);
});
jobs.push(['graphics/feature-graphic-1024x500.png', 1024, 500, featureGraphic()]);

(async () => {
  const browser = await chromium.launch();
  for (const [name, w, h, html] of jobs) {
    const page = await browser.newPage({ viewport: { width: w, height: h }, deviceScaleFactor: 1 });
    fs.writeFileSync(require('path').join(require('os').tmpdir(), 'folio-shot.html'), html);
    await page.goto('file://' + require('path').join(require('os').tmpdir(), 'folio-shot.html'));
    await page.waitForFunction(() => [...document.images].every(i => i.complete && i.naturalWidth > 0), null, { timeout: 15000 }).catch(async () => console.log("NOT LOADED", name, await page.evaluate(() => [...document.images].map(i => i.src + " " + i.naturalWidth))));
    await page.waitForTimeout(200);
    const out = path.join(OUT, name);
    fs.mkdirSync(path.dirname(out), { recursive: true });
    await page.screenshot({ path: out });
    await page.close();
  }
  await browser.close();
  console.log('done', jobs.length);
})();
