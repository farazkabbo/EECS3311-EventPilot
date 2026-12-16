// Renders docs/stage3/stage3-report.md to docs/stage3/stage3-report.docx.
// Usage: node docs/stage3/build-report.js   (needs the "docx" npm package: npm install docx@9)
// Supports the subset used by the report: #/##/### headings, paragraphs, "- " bullets, "1. " lists,
// "> " notes, | tables |, ``` code blocks, **bold** and `code` inline.
const fs = require('fs');
const path = require('path');
const {
  Document, Packer, Paragraph, TextRun, Table, TableRow, TableCell, WidthType, ShadingType,
  HeadingLevel, AlignmentType, LevelFormat, BorderStyle, Footer, PageNumber, TableOfContents, PageBreak,
} = require('docx');

const SRC = path.join(__dirname, 'stage3-report.md');
const OUT = path.join(__dirname, 'stage3-report.docx');
const FONT = 'Calibri';
const MONO = 'Consolas';
const PAGE_W = 12240, MARGIN = 1080, CONTENT_W = PAGE_W - 2 * MARGIN;

// long identifiers (test names, paths) get zero-width break points so they wrap inside table cells
function breakable(code) {
  return code.length <= 28 ? code
    : code.replace(/([a-z0-9])([A-Z])/g, '$1\u200B$2').replace(/([._\/])/g, '$1\u200B');
}

function inline(text, base = {}) {
  const runs = [];
  const re = /(\*\*[^*]+\*\*|`[^`]+`)/g;
  let last = 0, m;
  while ((m = re.exec(text))) {
    if (m.index > last) runs.push(new TextRun({ text: text.slice(last, m.index), ...base }));
    const t = m[0];
    if (t.startsWith('**')) runs.push(new TextRun({ text: t.slice(2, -2), bold: true, ...base }));
    else runs.push(new TextRun({ text: breakable(t.slice(1, -1)), font: MONO, size: (base.size || 21) - 2, ...base, bold: base.bold }));
    last = m.index + t.length;
  }
  if (last < text.length) runs.push(new TextRun({ text: text.slice(last), ...base }));
  return runs;
}

function table(rows) {
  const cells = rows.map(r => r.replace(/^\||\|$/g, '').split('|').map(c => c.trim()));
  const header = cells[0];
  const body = cells.slice(2);
  const n = header.length;
  // width by content length, bounded
  const data = cells.filter((_, k) => k !== 1);
  const weight = header.map((_, i) => {
    const lens = data.map(r => (r[i] || '').length);
    const avg = lens.reduce((a, b) => a + b, 0) / lens.length;
    return Math.min(45, Math.max(7, header[i].length, Math.sqrt(Math.max(...lens)) * 3, avg));
  });
  const total = weight.reduce((a, b) => a + b, 0);
  const widths = weight.map(w => Math.floor(CONTENT_W * w / total));
  widths[n - 1] += CONTENT_W - widths.reduce((a, b) => a + b, 0);
  const border = { style: BorderStyle.SINGLE, size: 4, color: 'BFBFBF' };
  const borders = { top: border, bottom: border, left: border, right: border };
  const mk = (row, head) => new TableRow({
    tableHeader: head,
    children: row.map((c, i) => new TableCell({
      width: { size: widths[i], type: WidthType.DXA },
      borders,
      shading: head ? { type: ShadingType.CLEAR, color: 'auto', fill: '1F3864' } : undefined,
      margins: { top: 60, bottom: 60, left: 90, right: 90 },
      children: [new Paragraph({ spacing: { after: 0, line: 252 }, children: inline(c || ' ', head ? { bold: true, color: 'FFFFFF', size: 18 } : { size: 18 }) })],
    })),
  });
  return new Table({
    width: { size: CONTENT_W, type: WidthType.DXA },
    columnWidths: widths,
    rows: [mk(header, true), ...body.map(r => mk(r, false))],
  });
}

function build() {
  const lines = fs.readFileSync(SRC, 'utf8').replace(/\r/g, '').split('\n');
  const out = [];
  let i = 0;
  // title block: first H1 + following meta line(s)
  const title = lines[0].replace(/^# /, '');
  i = 1;
  const meta = [];
  while (i < lines.length && !lines[i].startsWith('## ') && !lines[i].startsWith('> ')) {
    if (lines[i].trim()) meta.push(lines[i].trim());
    i++;
  }
  out.push(new Paragraph({ spacing: { before: 2400, after: 240 }, alignment: AlignmentType.CENTER,
    children: [new TextRun({ text: 'EventPilot', bold: true, size: 56, color: '1F3864', font: FONT })] }));
  out.push(new Paragraph({ alignment: AlignmentType.CENTER, spacing: { after: 600 },
    children: [new TextRun({ text: title.replace(/^EventPilot - /, ''), size: 32, font: FONT })] }));
  for (const m of meta) {
    for (const part of m.split(' | ')) {
      out.push(new Paragraph({ alignment: AlignmentType.CENTER, spacing: { after: 80 }, children: inline(part, { size: 24 }) }));
    }
  }
  out.push(new Paragraph({ children: [new PageBreak()] }));
  out.push(new Paragraph({ heading: HeadingLevel.HEADING_1, children: [new TextRun('Contents')] }));
  out.push(new TableOfContents('Contents', { hyperlink: true, headingStyleRange: '1-2' }));
  out.push(new Paragraph({ children: [new PageBreak()] }));

  while (i < lines.length) {
    const l = lines[i];
    if (!l.trim()) { i++; continue; }
    if (l.startsWith('```')) {
      i++;
      while (i < lines.length && !lines[i].startsWith('```')) {
        out.push(new Paragraph({ spacing: { after: 0 }, shading: { type: ShadingType.CLEAR, color: 'auto', fill: 'F2F2F2' },
          children: [new TextRun({ text: lines[i] || ' ', font: MONO, size: 17 })] }));
        i++;
      }
      i++;
      out.push(new Paragraph({ spacing: { after: 120 }, children: [] }));
      continue;
    }
    if (l.startsWith('|')) {
      const rows = [];
      while (i < lines.length && lines[i].startsWith('|')) rows.push(lines[i++]);
      out.push(table(rows));
      out.push(new Paragraph({ spacing: { after: 120 }, children: [] }));
      continue;
    }
    let m;
    if ((m = l.match(/^(#{2,3}) (.*)/))) {
      out.push(new Paragraph({ heading: m[1].length === 2 ? HeadingLevel.HEADING_1 : HeadingLevel.HEADING_2, children: [new TextRun(m[2].replace(/\*\*|`/g, ''))] }));
    } else if ((m = l.match(/^- (.*)/))) {
      out.push(new Paragraph({ numbering: { reference: 'bullets', level: 0 }, children: inline(m[1]) }));
    } else if ((m = l.match(/^\d+\. (.*)/))) {
      out.push(new Paragraph({ numbering: { reference: 'numbers', level: 0 }, children: inline(m[1]) }));
    } else if ((m = l.match(/^> (.*)/))) {
      out.push(new Paragraph({ shading: { type: ShadingType.CLEAR, color: 'auto', fill: 'FFF4CE' },
        border: { left: { style: BorderStyle.SINGLE, size: 18, color: 'C9A227', space: 8 } }, children: inline(m[1]) }));
    } else {
      out.push(new Paragraph({ children: inline(l) }));
    }
    i++;
  }

  return new Document({
    creator: 'Mohammed Faraz Kabbo',
    title: 'EventPilot - Stage 3 Report',
    features: { updateFields: true },
    styles: {
      default: { document: { run: { font: FONT, size: 21 }, paragraph: { spacing: { after: 120, line: 276 } } } },
      paragraphStyles: [
        { id: 'Heading1', name: 'Heading 1', basedOn: 'Normal', next: 'Normal', quickFormat: true,
          run: { font: FONT, size: 32, bold: true, color: '1F3864' }, paragraph: { spacing: { before: 360, after: 160 }, keepNext: true, outlineLevel: 0 } },
        { id: 'Heading2', name: 'Heading 2', basedOn: 'Normal', next: 'Normal', quickFormat: true,
          run: { font: FONT, size: 25, bold: true, color: '2E5597' }, paragraph: { spacing: { before: 240, after: 100 }, keepNext: true, outlineLevel: 1 } },
      ],
    },
    numbering: { config: [
      { reference: 'bullets', levels: [{ level: 0, format: LevelFormat.BULLET, text: '•', alignment: AlignmentType.LEFT,
        style: { paragraph: { indent: { left: 540, hanging: 270 } } } }] },
      { reference: 'numbers', levels: [{ level: 0, format: LevelFormat.DECIMAL, text: '%1.', alignment: AlignmentType.LEFT,
        style: { paragraph: { indent: { left: 540, hanging: 300 } } } }] },
    ] },
    sections: [{
      properties: { page: { size: { width: PAGE_W, height: 15840 }, margin: { top: MARGIN, bottom: MARGIN, left: MARGIN, right: MARGIN } } },
      footers: { default: new Footer({ children: [new Paragraph({ alignment: AlignmentType.CENTER,
        children: [new TextRun({ text: 'EventPilot Stage 3 - Mohammed Faraz Kabbo (219937101) - page ', size: 16, color: '808080' }),
          new TextRun({ children: [PageNumber.CURRENT], size: 16, color: '808080' })] })] }) },
      children: out,
    }],
  });
}

Packer.toBuffer(build()).then(buf => { fs.writeFileSync(OUT, buf); console.log('wrote', OUT); });
