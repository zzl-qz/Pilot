import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import JSZip from 'jszip';

import { parseXml, child, attr, textContent } from '../src/lib/office/ooxml-xml.ts';
import { parseThemeXml, resolveDrawingColor, applyExcelTint, safeFontFamily } from '../src/lib/office/ooxml-color.ts';
import {
  isSafeSvgAttrValue,
  isUnsafeHtmlAttrName,
  sanitizeDataUrlImage,
  sanitizeDocxCssText,
  sanitizeEmbeddedSvg,
  sanitizeHyperlinkHref,
  sanitizeInlineCssDeclarations,
} from '../src/lib/office/ooxml-sanitize.ts';
import {
  createOfficeBufferCache,
  isUnsafeZipEntryPath,
  openOoxmlArchive,
  readMediaDataUrl,
  resolveRelTarget,
  validateOoxmlZipArchive,
} from '../src/lib/office/ooxml-zip.ts';
import { parseStyledXlsx, parseCellRef, columnIndexToLetters, formatExcelNumber } from '../src/lib/office/xlsx-parser.ts';
import { evaluateSimpleFormula, shiftSharedFormula } from '../src/lib/office/xlsx-format.ts';
import { parseStyledPptx, revokePresentationUrls } from '../src/lib/office/pptx-parser.ts';
import { formatSlideAspectLabel, resolvePptxKeyAction } from '../src/lib/office/pptx-text.ts';
import { resolveRichOfficeKind } from '../src/components/office/OfficePreview.tsx';

const FRONTEND_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

async function buildSampleXlsx() {
  const zip = new JSZip();
  zip.file(
    'xl/workbook.xml',
    `<?xml version="1.0" encoding="UTF-8"?>
    <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
              xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
      <sheets>
        <sheet name="季度汇总" sheetId="1" r:id="rId1"/>
      </sheets>
    </workbook>`,
  );
  zip.file(
    'xl/_rels/workbook.xml.rels',
    `<?xml version="1.0" encoding="UTF-8"?>
    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
    </Relationships>`,
  );
  zip.file(
    'xl/theme/theme1.xml',
    `<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <a:themeElements>
        <a:clrScheme name="Pilot">
          <a:dk1><a:srgbClr val="111827"/></a:dk1>
          <a:lt1><a:srgbClr val="FFFFFF"/></a:lt1>
          <a:dk2><a:srgbClr val="1F2937"/></a:dk2>
          <a:lt2><a:srgbClr val="F3F4F6"/></a:lt2>
          <a:accent1><a:srgbClr val="2563EB"/></a:accent1>
        </a:clrScheme>
      </a:themeElements>
    </a:theme>`,
  );
  zip.file(
    'xl/sharedStrings.xml',
    `<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
      <si><t>2026 Q4 财务概览</t></si>
      <si><r><t>增长</t></r><r><t>率</t></r></si>
    </sst>`,
  );
  zip.file(
    'xl/styles.xml',
    `<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
      <numFmts count="1">
        <numFmt numFmtId="164" formatCode="¥#,##0.00"/>
      </numFmts>
      <fonts count="2">
        <font><sz val="11"/><name val="Calibri"/></font>
        <font><b/><i/><u/><sz val="14"/><color rgb="FFFFFFFF"/><name val="Microsoft YaHei"/></font>
      </fonts>
      <fills count="3">
        <fill><patternFill patternType="none"/></fill>
        <fill><patternFill patternType="gray125"/></fill>
        <fill><patternFill patternType="solid"><fgColor theme="4"/></patternFill></fill>
      </fills>
      <borders count="2">
        <border/>
        <border><bottom style="medium"><color rgb="FF111827"/></bottom></border>
      </borders>
      <cellXfs count="4">
        <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
        <xf numFmtId="0" fontId="1" fillId="2" borderId="1"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>
        <xf numFmtId="10" fontId="0" fillId="0" borderId="0"/>
        <xf numFmtId="164" fontId="0" fillId="0" borderId="0"/>
      </cellXfs>
    </styleSheet>`,
  );
  zip.file(
    'xl/worksheets/sheet1.xml',
    `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
      <sheetPr><tabColor rgb="FF2563EB"/></sheetPr>
      <sheetViews><sheetView tabSelected="1" showGridLines="1"><pane ySplit="1" state="frozen"/></sheetView></sheetViews>
      <cols><col min="1" max="2" width="20"/></cols>
      <sheetData>
        <row r="1" ht="28">
          <c r="A1" t="s" s="1"><v>0</v></c>
          <c r="B1" s="1"/>
        </row>
        <row r="2">
          <c r="A2" t="s" s="0"><v>1</v></c>
          <c r="B2" s="2"><v>0.256</v></c>
        </row>
        <row r="3">
          <c r="A3" t="inlineStr"><is><t>总收入</t></is></c>
          <c r="B3" s="3"><f>SUM(C1:C5)</f></c>
        </row>
      </sheetData>
      <mergeCells count="1"><mergeCell ref="A1:B1"/></mergeCells>
    </worksheet>`,
  );
  return zip.generateAsync({ type: 'uint8array' });
}

async function buildSamplePptx() {
  const zip = new JSZip();
  zip.file(
    'ppt/presentation.xml',
    `<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                     xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
      <p:sldSz cx="12192000" cy="6858000"/>
      <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
    </p:presentation>`,
  );
  zip.file(
    'ppt/_rels/presentation.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
    </Relationships>`,
  );
  zip.file(
    'ppt/theme/theme1.xml',
    `<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <a:themeElements>
        <a:clrScheme name="Deck">
          <a:dk1><a:srgbClr val="0F172A"/></a:dk1>
          <a:lt1><a:srgbClr val="FFFFFF"/></a:lt1>
          <a:accent1><a:srgbClr val="3B82F6"/></a:accent1>
        </a:clrScheme>
        <a:fontScheme name="Fonts">
          <a:majorFont><a:latin typeface="Inter"/><a:ea typeface="PingFang SC"/></a:majorFont>
          <a:minorFont><a:latin typeface="Inter"/><a:ea typeface="PingFang SC"/></a:minorFont>
        </a:fontScheme>
      </a:themeElements>
    </a:theme>`,
  );
  zip.file(
    'ppt/slideMasters/slideMaster1.xml',
    `<p:sldMaster xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <p:clrMap bg1="lt1" tx1="dk1" accent1="accent1"/>
      <p:cSld><p:spTree/></p:cSld>
    </p:sldMaster>`,
  );
  zip.file(
    'ppt/slideLayouts/_rels/slideLayout1.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rIdM" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
    </Relationships>`,
  );
  zip.file(
    'ppt/slideLayouts/slideLayout1.xml',
    `<p:sldLayout xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <p:cSld>
        <p:spTree>
          <p:sp>
            <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
            <p:spPr><a:xfrm><a:off x="635000" y="381000"/><a:ext cx="10160000" cy="1016000"/></a:xfrm></p:spPr>
          </p:sp>
        </p:spTree>
      </p:cSld>
    </p:sldLayout>`,
  );
  // 1x1 transparent PNG
  const pngBytes = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=',
    'base64',
  );
  zip.file('ppt/media/logo.png', pngBytes);
  zip.file(
    'ppt/media/icon.svg',
    '<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script><rect onload="evil()" width="10" height="10"/></svg>',
  );
  zip.file(
    'ppt/notesSlides/notesSlide1.xml',
    `<p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>重点强调跨平台零依赖能力</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
    </p:notes>`,
  );
  zip.file(
    'ppt/slides/_rels/slide1.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rIdL" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
      <Relationship Id="rIdImg" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/logo.png"/>
      <Relationship Id="rIdExt" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="https://evil.example/track.png" TargetMode="External"/>
      <Relationship Id="rIdNotes" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide1.xml"/>
    </Relationships>`,
  );
  zip.file(
    'ppt/slides/slide1.xml',
    `<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
      <p:cSld>
        <p:bg><p:bgPr>
          <a:gradFill>
            <a:gsLst>
              <a:gs pos="0"><a:srgbClr val="0F172A"/></a:gs>
              <a:gs pos="100000"><a:schemeClr val="accent1"/></a:gs>
            </a:gsLst>
            <a:lin ang="5400000"/>
          </a:gradFill>
        </p:bgPr></p:bg>
        <p:spTree>
          <p:sp>
            <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
            <p:spPr/>
            <p:txBody>
              <a:p><a:pPr algn="ctr"/><a:r><a:rPr b="1" sz="3600"><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></a:rPr><a:t>Pilot 架构演进</a:t></a:r></a:p>
            </p:txBody>
          </p:sp>
          <p:pic>
            <p:blipFill><a:blip r:embed="rIdImg"/></p:blipFill>
            <p:spPr><a:xfrm><a:off x="127000" y="127000"/><a:ext cx="635000" cy="635000"/></a:xfrm></p:spPr>
          </p:pic>
          <p:pic>
            <p:blipFill><a:blip r:embed="rIdExt"/></p:blipFill>
            <p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="127000" cy="127000"/></a:xfrm></p:spPr>
          </p:pic>
          <p:graphicFrame>
            <p:xfrm><a:off x="635000" y="2032000"/><a:ext cx="5080000" cy="1270000"/></p:xfrm>
            <a:graphic><a:graphicData><a:tbl>
              <a:tblGrid><a:gridCol w="2540000"/><a:gridCol w="2540000"/></a:tblGrid>
              <a:tr h="635000">
                <a:tc gridSpan="2"><a:txBody><a:p><a:r><a:t>核心指标</a:t></a:r></a:p></a:txBody><a:tcPr><a:solidFill><a:srgbClr val="1E293B"/></a:solidFill></a:tcPr></a:tc>
                <a:tc hMerge="1"/>
              </a:tr>
            </a:tbl></a:graphicData></a:graphic>
          </p:graphicFrame>
          <p:grpSp>
            <p:grpSpPr><a:xfrm><a:off x="1270000" y="3810000"/><a:ext cx="2540000" cy="1270000"/><a:chOff x="0" y="0"/><a:chExt cx="1270000" cy="635000"/></a:xfrm></p:grpSpPr>
            <p:sp>
              <p:spPr><a:xfrm><a:off x="127000" y="63500"/><a:ext cx="635000" cy="317500"/></a:xfrm><a:prstGeom prst="roundRect"/><a:solidFill><a:srgbClr val="10B981"/></a:solidFill></p:spPr>
              <p:txBody><a:p><a:r><a:t>分组卡片</a:t></a:r></a:p></p:txBody>
            </p:sp>
          </p:grpSp>
        </p:spTree>
      </p:cSld>
    </p:sld>`,
  );
  return zip.generateAsync({ type: 'uint8array' });
}

test('XML 解析器安全跳过 DOCTYPE/XXE 并正确解码命名空间与实体', () => {
  const xml = `<?xml version="1.0"?>
    <!DOCTYPE foo [<!ENTITY xxe "evil">]>
    <a:root xmlns:a="urn:test" a:id="42"><a:item>A &amp; B &lt;C&gt; &#x4E2D;</a:item></a:root>`;
  const parsed = parseXml(xml);
  assert.ok(parsed);
  assert.equal(parsed.local, 'root');
  assert.equal(attr(parsed, 'id'), '42');
  assert.equal(textContent(child(parsed, 'item')), 'A & B <C> 中');
});

test('OOXML 主题色、亮度变换与字体安全净化', () => {
  const theme = parseThemeXml(
    parseXml(`<a:theme><a:themeElements><a:clrScheme><a:accent1><a:srgbClr val="2563EB"/></a:accent1></a:clrScheme></a:themeElements></a:theme>`),
  );
  assert.equal(theme.colors.accent1, '#2563eb');
  assert.notEqual(applyExcelTint('#2563eb', 0.5), '#2563eb');
  const rgba = resolveDrawingColor(
    parseXml(`<a:solidFill><a:schemeClr val="accent1"><a:alpha val="50000"/></a:schemeClr></a:solidFill>`),
    theme,
  );
  assert.equal(rgba, 'rgba(37, 99, 235, 0.5)');
  assert.equal(safeFontFamily('Arial"; background:url(x)', theme).includes(';'), false);
  assert.equal(columnIndexToLetters(0), 'A');
  assert.equal(columnIndexToLetters(27), 'AB');
  assert.equal(formatExcelNumber(45292, 14, new Map(), false), '2024-01-01');
});

test('XLSX 样式解析器保留主题背景色、边框、合并单元格、冻结行、数字格式与公式回退', async () => {
  const bytes = await buildSampleXlsx();
  const wb = await parseStyledXlsx(bytes, [
    { name: '季度汇总', totalRows: 3, truncated: false, rows: [['', ''], ['', ''], ['总收入', '¥1,234.50']] },
  ]);
  assert.equal(wb.sheets.length, 1);
  const sheet = wb.sheets[0];
  assert.equal(sheet.name, '季度汇总');
  assert.equal(sheet.tabColor, '#2563eb');
  assert.equal(sheet.frozenRows, 1);
  assert.equal(sheet.rowHeights[0], 37);

  const a1 = sheet.rows[0][0];
  assert.ok(a1);
  assert.equal(a1.value, '2026 Q4 财务概览');
  assert.equal(a1.colSpan, 2);
  assert.equal(a1.background, '#2563eb');
  assert.equal(a1.color, '#ffffff');
  assert.equal(a1.bold, true);
  assert.equal(a1.italic, true);
  assert.equal(a1.underline, true);
  assert.equal(a1.alignH, 'center');
  assert.equal(a1.borders?.bottom, '2px solid #111827');
  assert.equal(sheet.rows[0][1]?.hiddenByMerge, true);

  assert.equal(sheet.rows[1][0]?.value, '增长率');
  assert.equal(sheet.rows[1][1]?.value, '25.60%');

  // 公式无缓存值时自动回退后端 POI 估值
  assert.equal(sheet.rows[2][1]?.formula, 'SUM(C1:C5)');
  assert.equal(sheet.rows[2][1]?.value, '¥1,234.50');
});

test('PPTX 矢量解析器保留渐变背景、占位符继承、内嵌图片、拦截外链、表格合并、分组坐标变换与备注', async () => {
  const bytes = await buildSamplePptx();
  const deck = await parseStyledPptx(bytes);
  assert.equal(Math.round(deck.widthPt), 960);
  assert.equal(Math.round(deck.heightPt), 540);
  assert.equal(deck.slides.length, 1);

  const slide = deck.slides[0];
  assert.match(slide.backgroundCss, /^linear-gradient\(180deg, #0f172a 0%, #3b82f6 100%\)$/);
  assert.equal(slide.notes, '重点强调跨平台零依赖能力');

  const title = slide.elements.find((e) => e.kind === 'shape' && e.paragraphs[0]?.runs[0]?.text === 'Pilot 架构演进');
  assert.ok(title && title.kind === 'shape');
  assert.equal(Math.round(title.box.x), 50);
  assert.equal(title.paragraphs[0].runs[0].fontSizePt, 36);
  assert.equal(title.paragraphs[0].runs[0].color, '#ffffff');

  // 仅保留本地内嵌 PNG，外链图片被严格拦截
  const images = slide.elements.filter((e) => e.kind === 'image');
  assert.equal(images.length, 1);
  assert.match(images[0].src, /^data:image\/png;base64,/);

  const table = slide.elements.find((e) => e.kind === 'table');
  assert.ok(table && table.kind === 'table');
  assert.equal(table.rows[0].cells[0].colSpan, 2);
  assert.equal(table.rows[0].cells[0].fill, '#1e293b');
  assert.equal(table.rows[0].cells[1].hidden, true);

  // 分组坐标等比缩放 2x：(10*2 + 100 = 120, 5*2 + 300 = 310, w=50*2=100)
  const grouped = slide.elements.find((e) => e.kind === 'shape' && e.paragraphs[0]?.runs[0]?.text === '分组卡片');
  assert.ok(grouped && grouped.kind === 'shape');
  assert.equal(Math.round(grouped.box.x), 120);
  assert.equal(Math.round(grouped.box.y), 310);
  assert.equal(Math.round(grouped.box.w), 100);
  assert.equal(grouped.fill?.css, '#10b981');

  // 嵌入 SVG 脚本与事件属性净化
  const archive = await openOoxmlArchive(bytes);
  const svgUrl = await readMediaDataUrl(archive, 'ppt/media/icon.svg');
  assert.ok(svgUrl && svgUrl.startsWith('data:image/svg+xml;base64,'));
  const decodedSvg = Buffer.from(svgUrl.slice('data:image/svg+xml;base64,'.length), 'base64').toString('utf8');
  assert.equal(decodedSvg.includes('<script'), false);
  assert.equal(decodedSvg.includes('onload='), false);
});

test('Zip 条目上限与非法包防护', async () => {
  const emptyZip = await new JSZip().generateAsync({ type: 'uint8array' });
  await assert.rejects(() => parseStyledXlsx(emptyZip), /缺少 xl\/workbook\.xml/);
  await assert.rejects(() => parseStyledPptx(emptyZip), /缺少 ppt\/presentation\.xml/);

  const hugeZip = new JSZip();
  for (let i = 0; i < 2005; i++) {
    hugeZip.file(`f${i}.txt`, 'x');
  }
  const hugeBytes = await hugeZip.generateAsync({ type: 'uint8array' });
  await assert.rejects(() => openOoxmlArchive(hugeBytes), /压缩包条目数超过安全上限/);
});

test('对抗安全测试：DOCX CSS 注入、外联泄露、样式逃逸与内联危险声明阻断', () => {
  const maliciousCss = `
    @import url("https://evil.example/a.css");
    @i/**/mport "https://evil.example/b.css";
    @font-face { font-family: Evil; src: url(https://evil.example/font.woff2); }
    body { background: u/**/rl(https://evil.example/leak); color: #222; }
    * { display: none; position: fixed; }
    .office-docx-mount+div { display: none; }
    .pilot-docx { --docx-accent1-color: #2563eb; --pilot-docx-font: Calibri; background: image-set("https://evil.example/a.png" 1x); color: \\75rl(https://evil.example/b); }
    .pilot-docx li::before { content: "\\a0"; }
    .pilot-docx p { color: #333; background-image: url("https://evil.example/p.png"); }
    @media screen { .card { border: 1px solid #ccc; } }
  `;
  const clean = sanitizeDocxCssText(maliciousCss, '.office-docx-mount');
  assert.equal(clean.includes('@import'), false);
  assert.equal(clean.includes('@font-face'), false);
  assert.equal(clean.includes('https://evil.example'), false);
  assert.equal(clean.includes('position: fixed'), false);
  assert.equal(clean.includes('image-set'), false);
  assert.equal(clean.includes('\\75rl'), false);
  assert.equal(/^body\s*\{/m.test(clean), false);
  assert.equal(/^\*\s*\{/m.test(clean), false);
  assert.equal(/^\.office-docx-mount\+div/m.test(clean), false);
  assert.match(clean, /--docx-accent1-color: #2563eb/);
  assert.match(clean, /--pilot-docx-font: Calibri/);
  assert.match(clean, /content: "\\a0"/);
  assert.match(clean, /\.office-docx-mount \.pilot-docx\s*\{/);
  assert.match(clean, /\.office-docx-mount \*\s*\{/);
  assert.match(clean, /\.office-docx-mount \.card\s*\{/);

  const cleanInline = sanitizeInlineCssDeclarations(
    'color: #111; position: fixed; background: url(https://evil/x.png); width: 100px; behavior: url(x.htc)',
  );
  assert.equal(cleanInline.includes('fixed'), false);
  assert.equal(cleanInline.includes('https://evil'), false);
  assert.equal(cleanInline.includes('behavior'), false);
  assert.match(cleanInline, /color: #111/);
  assert.match(cleanInline, /width: 100px/);

  // data URL 图片净化：拦截外链与 html，二次净化内嵌 SVG
  assert.equal(sanitizeDataUrlImage('https://evil.example/a.png'), null);
  assert.equal(sanitizeDataUrlImage('data:text/html;base64,PHNjcmlwdD48L3NjcmlwdD4='), null);
  const evilSvgB64 = Buffer.from('<svg><script>alert(1)</script><rect width="10" height="10"/></svg>').toString('base64');
  const safeSvgDataUrl = sanitizeDataUrlImage(`data:image/svg+xml;base64,${evilSvgB64}`);
  assert.ok(safeSvgDataUrl && safeSvgDataUrl.startsWith('data:image/svg+xml;base64,'));
  const decoded = Buffer.from(safeSvgDataUrl.slice('data:image/svg+xml;base64,'.length), 'base64').toString('utf8');
  assert.equal(decoded.includes('script'), false);
  assert.match(decoded, /<rect width="10" height="10"\/>/);
});

test('对抗安全测试：SVG 白名单重建阻断命名空间/自闭合/动画/外链/实体绕过', () => {
  const maliciousSvg = `
    <svg xmlns="http://www.w3.org/2000/svg" xmlns:svg="http://www.w3.org/2000/svg" viewBox="0 0 100 100">
      <defs><linearGradient id="g1"><stop offset="0%" stop-color="#111"/></linearGradient></defs>
      <script>alert(1)</script >
      <script/>
      <svg:script>alert(2)</svg:script>
      <svg:foreignObject width="100" height="100"><body><iframe src="https://evil"></iframe></body></svg:foreignObject>
      <style>@import url(https://evil.example/s.css);</style>
      <animate attributeName="href" to="&#x6a;avascript:alert(3)"/>
      <set attributeName="onmouseover" to="alert(4)"/>
      <image href="https://evil.example/track.png" width="10" height="10"/>
      <use xlink:href="https://evil.example/sprite.svg#a"/>
      <feImage href="https://evil.example/f.png"/>
      <rect width="80" height="40" fill="url(#g1)" stroke="url(https://evil.example/s)" onclick="evil()"/>
    </svg>
  `;
  const clean = sanitizeEmbeddedSvg(maliciousSvg);
  for (const forbidden of ['<script', '<foreignObject', '<iframe', '<style', '<animate', '<set', '<image', '<use', '<feImage', 'evil', 'onclick', 'javascript']) {
    assert.equal(clean.toLowerCase().includes(forbidden.toLowerCase()), false, `不应保留危险片段: ${forbidden}`);
  }
  assert.match(clean, /<linearGradient id="g1">/);
  assert.match(clean, /fill="url\(#g1\)"/);
});

test('对抗安全测试：流式 Zip 炸弹预检拦截高压缩比超大条目，XML 嵌套深度与 DOCTYPE 子集安全', async () => {
  // 22 MB 全 0 数据经 deflate 压缩后仅约 22 KB，模拟高压缩比 Zip 炸弹
  const bombZip = new JSZip();
  bombZip.file('word/document.xml', new Uint8Array(22 * 1024 * 1024));
  const bombBytes = await bombZip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' });
  assert.ok(bombBytes.byteLength < 256 * 1024, '炸弹压缩后应很小');
  await assert.rejects(() => validateOoxmlZipArchive(bombBytes), /超出安全上限/);

  // 嵌套 DOCTYPE [...] 子集跳过
  const doctypeXml = `<!DOCTYPE root [<!ENTITY a "1"><!ENTITY b "2">]><root><ok>yes</ok></root>`;
  const parsed = parseXml(doctypeXml);
  assert.equal(parsed?.local, 'root');
  assert.equal(textContent(child(parsed, 'ok')), 'yes');

  // 超深 XML 嵌套防栈溢出
  const deepXml = '<a>'.repeat(300) + 'x' + '</a>'.repeat(300);
  assert.throws(() => parseXml(deepXml), /嵌套深度超过安全上限/);
});

test('设计系统与渲染安全护栏：office-rich-preview.css 零 !important 与零硬编码色值，各渲染器生命周期安全', () => {
  const css = readFileSync(resolve(FRONTEND_ROOT, 'src/components/office/office-rich-preview.css'), 'utf8');
  assert.equal(css.includes('!important'), false, 'office-rich-preview.css 不得包含 !important');
  const cssNoComments = css.replace(/\/\*[\s\S]*?\*\//g, '');
  assert.equal(
    /#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\(/i.test(cssNoComments),
    false,
    'office-rich-preview.css 必须 100% 使用语义设计 Token，不得包含硬编码色值',
  );

  const docxTsx = readFileSync(resolve(FRONTEND_ROOT, 'src/components/office/DocxRichViewer.tsx'), 'utf8');
  assert.match(docxTsx, /validateOoxmlZipArchive\(/);
  assert.match(docxTsx, /const offBody = document\.createElement\('div'\)/);
  assert.match(docxTsx, /sanitizeRenderedDocxStyles\(/);
  assert.match(docxTsx, /revokeDomBlobUrls\(/);
  assert.match(docxTsx, /sanitizeHyperlinkHref\(/);

  const pptxTsx = readFileSync(resolve(FRONTEND_ROOT, 'src/components/office/PptxRichViewer.tsx'), 'utf8');
  assert.match(pptxTsx, /useBlobUrls:\s*true/);
  assert.match(pptxTsx, /revokePresentationUrls\(/);
  assert.match(pptxTsx, /resolvePptxKeyAction\(/);

  const richViewerTsx = readFileSync(resolve(FRONTEND_ROOT, 'src/components/office/OfficeRichViewer.tsx'), 'utf8');
  assert.match(richViewerTsx, /createOfficeBufferCache\(/);
  assert.match(richViewerTsx, /readBoundedResponseBuffer\(/);
});

test('XLSX 进阶格式：负数括号/零值/科学计数/千分位缩放/累计时长/1900闰年边界/共享富文本/合并边框/隐藏表与公式回退', async () => {
  const custom = new Map([
    [164, '[$¥-804]#,##0.00;([$¥-804]#,##0.00);"-"'],
    [165, '#,##0,'],
    [166, '0E+0'],
    [167, 'yyyy-mm-dd hh:mm:ss'],
    [168, '#,##0.0%'],
  ]);
  assert.equal(formatExcelNumber(-1234.5, 164, custom, false), '(¥1,234.50)');
  assert.equal(formatExcelNumber(0, 164, custom, false), '-');
  assert.equal(formatExcelNumber(2500000, 165, custom, false), '2,500');
  assert.equal(formatExcelNumber(12345, 11, custom, false), '1.23E+4');
  assert.equal(formatExcelNumber(12345, 166, custom, false), '1E+4');
  assert.equal(formatExcelNumber(12.345, 168, custom, false), '1,234.5%');
  // 日期与时长：1900-01-01（serial=1）、mm:ss（45）、[h]:mm:ss（46）、完整时间戳
  assert.equal(formatExcelNumber(1, 14, custom, false), '1900-01-01');
  assert.equal(formatExcelNumber(45292 + 0.5005208333, 167, custom, false), '2024-01-01 12:00:45');
  assert.equal(formatExcelNumber(5 / 1440, 45, custom, false), '05:00');
  assert.equal(formatExcelNumber(1.5, 46, custom, false), '36:00:00');

  const zip = new JSZip();
  zip.file(
    'xl/workbook.xml',
    `<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
               xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
      <sheets>
        <sheet name="隐藏辅助表" sheetId="1" state="hidden" r:id="rId1"/>
        <sheet name="深度隐藏表" sheetId="2" state="veryHidden" r:id="rId2"/>
        <sheet name="主表" sheetId="3" r:id="rId3"/>
        <sheet name="空表" sheetId="4" r:id="rId4"/>
      </sheets>
    </workbook>`,
  );
  zip.file(
    'xl/_rels/workbook.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
      <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/>
      <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet3.xml"/>
      <Relationship Id="rId4" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet4.xml"/>
    </Relationships>`,
  );
  zip.file(
    'xl/sharedStrings.xml',
    `<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
      <si>
        <r><t xml:space="preserve">收入 </t></r>
        <r><rPr><b/><color rgb="FFDC2626"/></rPr><t>重点</t></r>
      </si>
    </sst>`,
  );
  zip.file(
    'xl/styles.xml',
    `<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
      <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
      <fills count="1"><fill><patternFill patternType="none"/></fill></fills>
      <borders count="3">
        <border/>
        <border><top style="thin"><color rgb="FF111827"/></top><left style="thin"><color rgb="FF111827"/></left></border>
        <border><right style="medium"><color rgb="FF2563EB"/></right><bottom style="medium"><color rgb="FF2563EB"/></bottom></border>
      </borders>
      <cellXfs count="4">
        <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
        <xf numFmtId="0" fontId="0" fillId="0" borderId="1"/>
        <xf numFmtId="0" fontId="0" fillId="0" borderId="2"/>
        <xf numFmtId="4" fontId="0" fillId="0" borderId="0"/>
      </cellXfs>
    </styleSheet>`,
  );
  zip.file('xl/worksheets/sheet1.xml', `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>1</v></c></row></sheetData></worksheet>`);
  zip.file('xl/worksheets/sheet2.xml', `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>999</v></c></row></sheetData></worksheet>`);
  zip.file(
    'xl/worksheets/sheet3.xml',
    `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
      <sheetViews><sheetView><pane xSplit="1" ySplit="1" state="frozen"/></sheetView></sheetViews>
      <cols><col min="3" max="3" hidden="1"/></cols>
      <sheetData>
        <row r="1">
          <c r="A1" t="s" s="1"><v>0</v></c>
          <c r="B1" s="2"/>
        </row>
        <row r="2">
          <c r="A2"><v>100</v></c>
          <c r="B2" s="3"><f t="shared" si="0" ref="B2:B3">A2*2.5</f></c>
        </row>
        <row r="3">
          <c r="A3"><v>200</v></c>
          <c r="B3" s="3"><f t="shared" si="0"/></c>
        </row>
        <row r="4">
          <c r="A4" t="d"><v>2026-04-15T08:30:00</v></c>
          <c r="B4" s="3"><f>SUM(B2:B3)</f></c>
        </row>
        <row r="5">
          <c r="A5"><f>B5+1</f></c>
          <c r="B5"><f>A5+1</f></c>
        </row>
      </sheetData>
      <mergeCells count="1"><mergeCell ref="A1:B1"/></mergeCells>
    </worksheet>`,
  );
  zip.file('xl/worksheets/sheet4.xml', `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData/></worksheet>`);

  const bytes = await zip.generateAsync({ type: 'uint8array' });
  const wb = await parseStyledXlsx(bytes);
  // veryHidden 表在存在可见表时自动过滤，常规 hidden 表保留标记
  assert.equal(wb.sheets.length, 3);
  assert.equal(wb.sheets[0].name, '隐藏辅助表');
  assert.equal(wb.sheets[0].hidden, true);

  const main = wb.sheets[1];
  assert.equal(main.name, '主表');
  assert.equal(main.frozenRows, 1);
  assert.equal(main.frozenCols, 1);
  // 共享富文本保留空格与样式
  assert.equal(main.rows[0][0]?.value, '收入 重点');
  assert.equal(main.rows[0][0]?.runs?.length, 2);
  assert.equal(main.rows[0][0]?.runs?.[0].text, '收入 ');
  assert.equal(main.rows[0][0]?.runs?.[1].bold, true);
  assert.equal(main.rows[0][0]?.runs?.[1].color, '#dc2626');
  // 合并单元格自动继承末端右/下边框
  assert.equal(main.rows[0][0]?.borders?.top, '1px solid #111827');
  assert.equal(main.rows[0][0]?.borders?.right, '2px solid #2563eb');
  assert.equal(main.rows[0][0]?.borders?.bottom, '2px solid #2563eb');
  // 共享公式位移 + 轻量公式求值回退精度（无缓存 <v> 且无后端回退）
  assert.equal(main.rows[1][1]?.value, '250.00');
  assert.equal(main.rows[2][1]?.formula, 'A3*2.5');
  assert.equal(main.rows[2][1]?.value, '500.00');
  assert.equal(main.rows[3][0]?.value, '2026-04-15 08:30');
  assert.equal(main.rows[3][1]?.value, '750.00');
  // 循环公式安全终止而不死循环
  assert.equal(main.rows[4][0]?.value, '');
  // 空表安全解析
  const empty = wb.sheets[2];
  assert.equal(empty.rows.length, 0);
  assert.equal(empty.totalCols, 0);
});

test('PPTX 进阶能力：母版样式与独立rels背景继承、表格vMerge/边框、多run备注、画幅比例、blob回收与键盘防劫持', async () => {
  assert.equal(formatSlideAspectLabel(960, 540), '16:9');
  assert.equal(formatSlideAspectLabel(720, 540), '4:3');
  assert.equal(formatSlideAspectLabel(540, 960), '9:16');
  assert.equal(formatSlideAspectLabel(800, 300), '800×300');

  // 键盘翻页安全策略：严禁劫持输入框/IME/修饰键/弹窗/未聚焦区域
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', fullscreen: false, focusInsideViewer: true }), 'next');
  assert.equal(resolvePptxKeyAction({ key: 'ArrowLeft', fullscreen: false, focusInsideViewer: true }), 'prev');
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', fullscreen: false, focusInsideViewer: false }), null);
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', fullscreen: true, focusInsideViewer: false }), 'next');
  assert.equal(resolvePptxKeyAction({ key: 'Escape', fullscreen: true, focusInsideViewer: false }), 'exit-fullscreen');
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', isComposing: true, fullscreen: true, focusInsideViewer: true }), null);
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', keyCode: 229, fullscreen: true, focusInsideViewer: true }), null);
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', targetEditable: true, fullscreen: true, focusInsideViewer: true }), null);
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', metaKey: true, fullscreen: true, focusInsideViewer: true }), null);
  assert.equal(resolvePptxKeyAction({ key: 'ArrowRight', modalBlocking: true, fullscreen: false, focusInsideViewer: true }), null);

  const zip = new JSZip();
  const pngBytes = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=',
    'base64',
  );
  zip.file('ppt/media/master-bg.png', pngBytes);
  zip.file(
    'ppt/presentation.xml',
    `<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
      <p:sldSz cx="9144000" cy="6858000"/>
      <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
    </p:presentation>`,
  );
  zip.file(
    'ppt/_rels/presentation.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
    </Relationships>`,
  );
  zip.file(
    'ppt/slideMasters/_rels/slideMaster1.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rIdMasterBg" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/master-bg.png"/>
    </Relationships>`,
  );
  zip.file(
    'ppt/slideMasters/slideMaster1.xml',
    `<p:sldMaster xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
      <p:clrMap bg1="lt1" tx1="dk1"/>
      <p:txStyles>
        <p:titleStyle><a:lvl1pPr algn="ctr"><a:defRPr sz="4000" b="1"><a:solidFill><a:srgbClr val="1D4ED8"/></a:solidFill></a:defRPr></a:lvl1pPr></p:titleStyle>
      </p:txStyles>
      <p:cSld>
        <p:bg><p:bgPr><a:blipFill><a:blip r:embed="rIdMasterBg"/></a:blipFill></p:bgPr></p:bg>
        <p:spTree/>
      </p:cSld>
    </p:sldMaster>`,
  );
  zip.file(
    'ppt/slideLayouts/_rels/slideLayout1.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rIdM" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
    </Relationships>`,
  );
  zip.file(
    'ppt/slideLayouts/slideLayout1.xml',
    `<p:sldLayout xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <p:cSld><p:spTree>
        <p:sp>
          <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:nvPr><p:ph type="title" idx="1"/></p:nvPr></p:nvSpPr>
          <p:spPr><a:xfrm><a:off x="635000" y="381000"/><a:ext cx="7620000" cy="1016000"/></a:xfrm></p:spPr>
        </p:sp>
      </p:spTree></p:cSld>
    </p:sldLayout>`,
  );
  zip.file(
    'ppt/notesSlides/notesSlide1.xml',
    `<p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <p:cSld><p:spTree>
        <p:sp>
          <p:nvSpPr><p:cNvPr id="2" name="Num"/><p:nvPr><p:ph type="sldNum"/></p:nvPr></p:nvSpPr>
          <p:txBody><a:p><a:r><a:t>1</a:t></a:r></a:p></p:txBody>
        </p:sp>
        <p:sp>
          <p:nvSpPr><p:cNvPr id="3" name="Notes"/><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr>
          <p:txBody>
            <a:p><a:r><a:t>第一句</a:t></a:r><a:r><a:t>完整合并</a:t></a:r></a:p>
            <a:p><a:r><a:t>第二段</a:t></a:r></a:p>
          </p:txBody>
        </p:sp>
      </p:spTree></p:cSld>
    </p:notes>`,
  );
  zip.file(
    'ppt/slides/_rels/slide1.xml.rels',
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rIdL" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
      <Relationship Id="rIdNotes" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide1.xml"/>
    </Relationships>`,
  );
  zip.file(
    'ppt/slides/slide1.xml',
    `<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
      <p:cSld><p:spTree>
        <p:sp>
          <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:nvPr><p:ph idx="1"/></p:nvPr></p:nvSpPr>
          <p:spPr/>
          <p:txBody><a:p><a:r><a:t>继承母版样式</a:t></a:r></a:p></p:txBody>
        </p:sp>
        <p:graphicFrame>
          <p:xfrm><a:off x="635000" y="2032000"/><a:ext cx="5080000" cy="1270000"/></p:xfrm>
          <a:graphic><a:graphicData><a:tbl>
            <a:tblGrid><a:gridCol w="2540000"/><a:gridCol w="2540000"/></a:tblGrid>
            <a:tr h="635000">
              <a:tc rowSpan="5"><a:txBody><a:p><a:r><a:t>跨行</a:t></a:r></a:p></a:txBody><a:tcPr anchor="ctr"><a:lnT w="25400"><a:solidFill><a:srgbClr val="0F172A"/></a:solidFill></a:lnT></a:tcPr></a:tc>
              <a:tc><a:txBody><a:p><a:r><a:t>R1C2</a:t></a:r></a:p></a:txBody></a:tc>
            </a:tr>
            <a:tr h="635000">
              <a:tc vMerge="true"/>
              <a:tc><a:txBody><a:p><a:r><a:t>R2C2</a:t></a:r></a:p></a:txBody></a:tc>
            </a:tr>
          </a:tbl></a:graphicData></a:graphic>
        </p:graphicFrame>
      </p:spTree></p:cSld>
    </p:sld>`,
  );

  const bytes = await zip.generateAsync({ type: 'uint8array' });
  const deck = await parseStyledPptx(bytes, { useBlobUrls: true });
  assert.equal(formatSlideAspectLabel(deck.widthPt, deck.heightPt), '4:3');
  const slide = deck.slides[0];
  // 母版背景图通过 masterRels 正确解析为 blob: URL 并记入 objectUrls
  assert.equal(deck.objectUrls.length, 1);
  assert.match(deck.objectUrls[0], /^blob:/);
  assert.ok(slide.backgroundCss.includes(deck.objectUrls[0]));

  // idx 占位符继承了母版 txStyles 字号/颜色/居中对齐
  const title = slide.elements.find((e) => e.kind === 'shape');
  assert.ok(title && title.kind === 'shape');
  assert.equal(title.paragraphs[0].align, 'center');
  assert.equal(title.paragraphs[0].runs[0].fontSizePt, 40);
  assert.equal(title.paragraphs[0].runs[0].color, '#1d4ed8');

  // 表格 vMerge="true"、rowSpan 越界钳位至剩余行数(2)、独立上边框与垂直居中
  const tbl = slide.elements.find((e) => e.kind === 'table');
  assert.ok(tbl && tbl.kind === 'table');
  assert.equal(tbl.rows[0].cells[0].rowSpan, 2);
  assert.equal(tbl.rows[0].cells[0].verticalAlign, 'middle');
  assert.equal(tbl.rows[0].cells[0].borders?.top, '2px solid #0f172a');
  assert.equal(tbl.rows[1].cells[0].hidden, true);

  // 备注合并同段落多 run 且过滤 sldNum
  assert.equal(slide.notes, '第一句完整合并\n第二段');

  // blob: URL 彻底回收
  revokePresentationUrls(deck);
});

test('对抗安全与缓存测试：Zip Slip、CSS兄弟选择器/!important/@supports绕过、SVG命名空间切换、超链接与LRU总字节上限', async () => {
  // 1. Zip Slip 与关系路径穿越防护
  assert.equal(isUnsafeZipEntryPath('../evil.xml'), true);
  assert.equal(isUnsafeZipEntryPath('word/%2e%2e/evil.xml'), true);
  assert.equal(isUnsafeZipEntryPath('/etc/passwd'), true);
  assert.equal(isUnsafeZipEntryPath('C:\\Windows\\win.ini'), true);
  assert.equal(isUnsafeZipEntryPath('word/doc\0.xml'), true);
  assert.equal(isUnsafeZipEntryPath('word/document.xml'), false);
  assert.equal(resolveRelTarget('ppt/slides/slide1.xml', '../../../../etc/passwd'), '');
  assert.equal(resolveRelTarget('ppt/slides/slide1.xml', 'file:///etc/passwd'), '');
  assert.equal(resolveRelTarget('ppt/slides/slide1.xml', '../media/image%201.png'), 'ppt/media/image 1.png');

  const slipZip = new JSZip();
  slipZip.file('../../evil.xml', '<root/>');
  const slipBytes = await slipZip.generateAsync({ type: 'uint8array' });
  await assert.rejects(() => openOoxmlArchive(slipBytes), /非法路径条目/);

  // 2. CSS 对抗绕过：兄弟选择器作用域逃逸、!important 绕过 position:fixed、@supports url 泄露、保留合法 base64 与子选择器
  const bypassCss = `
    .office-docx-mount ~ * { display: none; }
    .office-docx-mount + div { opacity: 0; }
    .box { position: fixed !important; background: image("https://evil.example/a.png"); color: #111 !important; }
    @supports (background: url(https://evil.example/probe)) { .p { color: red; } }
    .pilot-docx > p { background-image: url("data:image/png;base64,iVBORw0KGgo="); color: #222; }
  `;
  const cleanCss = sanitizeDocxCssText(bypassCss, '.office-docx-mount');
  assert.equal(/^\.office-docx-mount\s*[+~]/m.test(cleanCss), false);
  assert.equal(cleanCss.includes('fixed'), false);
  assert.equal(cleanCss.includes('!important'), false);
  assert.equal(cleanCss.includes('evil.example'), false);
  assert.match(cleanCss, /\.office-docx-mount \.pilot-docx > p/);
  assert.match(cleanCss, /url\("data:image\/png;base64,iVBORw0KGgo="\)/);

  // 3. SVG 命名空间切换与反斜杠/未闭合 url 阻断
  const xhtmlSvg = `<svg xmlns="http://www.w3.org/1999/xhtml"><rect xmlns="http://www.w3.org/1999/xhtml" fill="url(https://evil" width="10" height="10"/></svg>`;
  const safeSvg = sanitizeEmbeddedSvg(xhtmlSvg);
  assert.equal(safeSvg.includes('xhtml'), false);
  assert.match(safeSvg, /^<svg xmlns="http:\/\/www\.w3\.org\/2000\/svg">/);
  assert.equal(isSafeSvgAttrValue('url(#ok)'), true);
  assert.equal(isSafeSvgAttrValue('url(https://evil'), false);
  assert.equal(isSafeSvgAttrValue('\\75rl(https://evil)'), false);

  // 4. HTML 危险属性与超链接协议实体/控制字符绕过拦截
  for (const dangerousAttr of ['srcdoc', 'formaction', 'action', 'onclick', 'onError', 'xmlns:xlink']) {
    assert.equal(isUnsafeHtmlAttrName(dangerousAttr), true, `应拦截属性 ${dangerousAttr}`);
  }
  for (const badHref of [
    'javascript:alert(1)',
    'java\tscript:alert(1)',
    '&#x6a;avascript:alert(1)',
    'data:text/html,<script>alert(1)</script>',
    'vbscript:msgbox(1)',
    'file:///etc/passwd',
    'https://user:pass@evil.example/x',
  ]) {
    assert.equal(sanitizeHyperlinkHref(badHref), null, `应拦截危险链接 ${badHref}`);
  }
  assert.deepEqual(sanitizeHyperlinkHref('https://example.com/doc'), { safeHref: 'https://example.com/doc', external: true });
  assert.deepEqual(sanitizeHyperlinkHref('#section-2'), { safeHref: '#section-2', external: false });
  assert.equal(resolveRichOfficeKind('docx'), null);
  assert.equal(resolveRichOfficeKind('dir/REPORT.DOCX?v=2'), 'docx');

  // 5. LRU buffer 缓存上限与总字节上限（防多份大文档撑爆内存）
  const cache = createOfficeBufferCache(4, 1000, 600);
  assert.equal(cache.set('a', new ArrayBuffer(400)), true);
  assert.equal(cache.set('b', new ArrayBuffer(400)), true);
  assert.equal(cache.stats().totalBytes, 800);
  // 命中 a 刷新热度后写入 c(400)，应按总字节上限驱逐最旧的 b
  assert.ok(cache.get('a'));
  assert.equal(cache.set('c', new ArrayBuffer(400)), true);
  assert.equal(cache.get('b'), undefined);
  assert.ok(cache.get('a'));
  assert.equal(cache.stats().totalBytes, 800);
  // 超过单文件缓存上限(600)直接跳过缓存，不撑爆内存也不误清已有缓存
  assert.equal(cache.set('huge', new ArrayBuffer(700)), false);
  assert.equal(cache.get('huge'), undefined);
  assert.equal(cache.stats().totalBytes, 800);

  // 6. 公式求值防栈溢出与累计区间上限 + 共享公式位移边界保护
  const deepParens = '('.repeat(5000) + '1' + ')'.repeat(5000);
  const deepUnary = '+'.repeat(5000) + '1';
  const depthOnlyParens = '('.repeat(80) + '1' + ')'.repeat(80);
  const depthOnlyUnary = '+'.repeat(80) + '1';
  assert.equal(evaluateSimpleFormula(deepParens, parseCellRef, () => 1), null);
  assert.equal(evaluateSimpleFormula(deepUnary, parseCellRef, () => 1), null);
  assert.equal(evaluateSimpleFormula(depthOnlyParens, parseCellRef, () => 1), null);
  assert.equal(evaluateSimpleFormula(depthOnlyUnary, parseCellRef, () => 1), null);
  // 两段各 6000 格，单段不超 10000 但累计 12000 超过 MAX_FORMULA_RANGE_CELLS，必须拦截返回 null
  assert.equal(evaluateSimpleFormula('SUM(A1:F1000, A1:F1000)', parseCellRef, () => 1), null);
  assert.equal(evaluateSimpleFormula('MIN(A1:A3)', parseCellRef, (r) => [9, -2, 4][r]), -2);
  assert.equal(evaluateSimpleFormula('MAX(A1:A3)', parseCellRef, (r) => [9, -2, 4][r]), 9);
  // 共享公式位移：保护函数名 LOG10、工作表名 SHEET2!/S2!、字符串字面量 "A1" 与绝对引用 $C$1
  assert.equal(shiftSharedFormula('LOG10(A1)+S2!A1+"A1"', 1, 0), 'LOG10(A2)+S2!A2+"A1"');
  assert.equal(shiftSharedFormula('SHEET2!B1+$C$1', 2, 1), 'SHEET2!C3+$C$1');
});

test('预览入口统一：聊天附件复用 OfficePreview，成果 PDF 复用 PdfPreview', () => {
  const userRow = readFileSync(resolve(FRONTEND_ROOT, 'src/components/thread/UserMessageRow.tsx'), 'utf8');
  assert.match(userRow, /import \{ OfficePreview, resolveRichOfficeKind \} from '\.\.\/office\/OfficePreview\.js'/);
  assert.match(userRow, /<OfficePreview kind=\{officeKind\} rawUrl=\{url\} fileName=\{name\} fallbackText=\{text\} embedded \/>/);

  const products = readFileSync(resolve(FRONTEND_ROOT, 'src/components/WorkProductsPanel.tsx'), 'utf8');
  assert.match(products, /import \{ PdfPreview \} from '\.\/files\/PdfPreview\.js'/);
  assert.match(products, /if \(\/\\\.pdf\$\/i\.test\(product\.filename\)\) return <PdfPreview url=\{rawUrl\} name=\{product\.filename\} \/>;/);
});
