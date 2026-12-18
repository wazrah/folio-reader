const { chromium } = require('playwright');
const fs = require('fs');
const OUT = '/home/user/samples/out';
fs.mkdirSync(OUT, { recursive: true });
function parse(file) {
  const parts = fs.readFileSync(file, 'utf8').split(/^# /m).filter(Boolean);
  return parts.map(p => { const [num, title, ...paras] = p.trim().split('\n'); return { num, title, paras }; });
}
const esc = s => s.replace(/&/g, '&amp;').replace(/</g, '&lt;');
function book({ title, author, color, chapters, single }) {
  const cover = `<section class="cover" style="background:${color}"><div class="frame"><div class="t">${esc(title)}</div><div class="rule"></div><div class="a">${esc(author)}</div></div></section>`;
  const body = chapters.map(c => single
    ? `<section class="ch"><h1>${esc(c.num)}</h1><h2>${esc(c.title)}</h2>${c.paras.map(p => `<p>${esc(p)}</p>`).join('')}</section>`
    : `<section class="ch"><div class="cn">CHAPTER ${esc(c.num.toUpperCase())}</div><h1>${esc(c.title)}</h1>${c.paras.map(p => `<p>${esc(p)}</p>`).join('')}</section>`).join('');
  return `<!doctype html><html><head><meta charset="utf-8"><title>${esc(title)}</title><style>
    @page{size:5.5in 8.5in;margin:0.8in 0.6in 0.75in}
    
    body{font-family:'DejaVu Serif','Liberation Serif',serif;font-size:10.2pt;line-height:1.55;color:#2b2b2b;margin:0}
    .cover{margin:-0.8in -0.6in -0.75in;width:5.5in;height:8.5in;display:flex;align-items:center;justify-content:center;page-break-after:always;color:#f4efe8}
    .frame{width:4.3in;height:7.1in;border:1px solid rgba(244,239,232,.55);display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center}
    .t{font-size:24pt;line-height:1.25;padding:0 .3in}.rule{width:.7in;height:1px;background:rgba(244,239,232,.7);margin:.35in 0 .2in}.a{font-size:8pt;letter-spacing:2px;text-transform:uppercase}
    .ch{page-break-before:always}.ch:first-of-type{page-break-before:auto}
    .cn{font-size:8pt;letter-spacing:2px;color:#777;text-align:center;margin-top:.6in}
    h1{font-weight:normal;font-size:17pt;text-align:center;margin:.12in 0 .45in}
    h2{font-weight:normal;font-size:10pt;color:#666;text-align:center;margin:-.3in 0 .4in;letter-spacing:1px}
    p{margin:0;text-align:justify;text-indent:1.4em;hyphens:auto}
    h1+p,h2+p{text-indent:0}
  </style></head><body>${cover}${body}</body></html>`;
}
const hdr = t => `<div style="width:100%;font-family:'DejaVu Serif';font-size:6.5pt;letter-spacing:1px;color:#8a8a8a;text-align:center;padding-top:.32in">${t}</div>`;
const ftr = `<div style="width:100%;font-family:'DejaVu Serif';font-size:7pt;color:#8a8a8a;text-align:center;padding-bottom:.3in"><span class="pageNumber"></span></div>`;
(async () => {
  const b = await chromium.launch();
  const jobs = [
    { file: 'the-quiet-harbour.pdf', title: 'The Quiet Harbour', author: 'M. A. Rowan', color: '#64796A', chapters: parse('/home/user/samples/harbour.txt') },
    { file: 'field-notes-plain.pdf', title: 'Field Notes', author: 'Private copy', color: '#A0694F', chapters: parse('/home/user/samples/fieldnotes.txt'), single: true },
  ];
  for (const j of jobs) {
    const p = await b.newPage();
    const html = book(j);
    await p.setContent(html.replace(/<section class="ch">[\s\S]*$/, '</body></html>').replace('</style>', '.cover{margin:0!important}@page{margin:0}</style>'));
    await p.pdf({ path: `${OUT}/cover-${j.file}`, width: '5.5in', height: '8.5in', printBackground: true, pageRanges: '1', margin: { top: 0, right: 0, bottom: 0, left: 0 }, preferCSSPageSize: true });
    await p.setContent(html.replace(/<section class="cover"[\s\S]*?<\/section>/, ''));
    await p.pdf({ path: `${OUT}/body-${j.file}`, width: '5.5in', height: '8.5in', printBackground: true, displayHeaderFooter: true,
      headerTemplate: hdr(j.title.toUpperCase()), footerTemplate: ftr, preferCSSPageSize: true });
    await p.close();
  }
  await b.close();
})();
