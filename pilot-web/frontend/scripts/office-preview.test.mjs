import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import JSZip from 'jszip';

import { parseXml, child, attr, textContent } from '../src/lib/office/ooxml-xml.ts';
import { parseThemeXml, resolveDrawingColor, applyExcelTint, safeFontFamily } from '../src/lib/office/ooxml-color.ts';
import {
  sanitizeDataUrlImage,
  sanitizeDocxCssText,
  sanitizeEmbeddedSvg,
  sanitizeInlineCssDeclarations,
} from '../src/lib/office/ooxml-sanitize.ts';
import { openOoxmlArchive, readMediaDataUrl, validateOoxmlZipArchive } from '../src/lib/office/ooxml-zip.ts';
import { parseStyledXlsx, columnIndexToLetters, formatExcelNumber } from '../src/lib/office/xlsx-parser.ts';
import { parseStyledPptx } from '../src/lib/office/pptx-parser.ts';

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

test('设计系统与渲染安全护栏：office-rich-preview.css 零 !important，Docx 离线净化后挂载', () => {
  const css = readFileSync(resolve(FRONTEND_ROOT, 'src/components/office/office-rich-preview.css'), 'utf8');
  assert.equal(css.includes('!important'), false, 'office-rich-preview.css 不得包含 !important');

  const docxTsx = readFileSync(resolve(FRONTEND_ROOT, 'src/components/office/DocxRichViewer.tsx'), 'utf8');
  assert.match(docxTsx, /validateOoxmlZipArchive\(/);
  assert.match(docxTsx, /const offBody = document\.createElement\('div'\)/);
  assert.match(docxTsx, /sanitizeRenderedDocxStyles\(/);
});

test('预览入口统一：聊天附件复用 OfficePreview，成果 PDF 复用 PdfPreview', () => {
  const userRow = readFileSync(resolve(FRONTEND_ROOT, 'src/components/thread/UserMessageRow.tsx'), 'utf8');
  assert.match(userRow, /import \{ OfficePreview, resolveRichOfficeKind \} from '\.\.\/office\/OfficePreview\.js'/);
  assert.match(userRow, /<OfficePreview kind=\{officeKind\} rawUrl=\{url\} fileName=\{name\} fallbackText=\{text\} embedded \/>/);

  const products = readFileSync(resolve(FRONTEND_ROOT, 'src/components/WorkProductsPanel.tsx'), 'utf8');
  assert.match(products, /import \{ PdfPreview \} from '\.\/files\/PdfPreview\.js'/);
  assert.match(products, /if \(\/\\\.pdf\$\/i\.test\(product\.filename\)\) return <PdfPreview url=\{rawUrl\} name=\{product\.filename\} \/>;/);
});
