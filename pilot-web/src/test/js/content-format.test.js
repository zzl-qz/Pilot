import test from 'node:test';
import assert from 'node:assert/strict';

import {
  estimateTextTokens,
  extractHrefLine,
  languageLabel,
  outputKind,
  parseCallout,
  parseExternalFileReference,
  resolveFileReference,
  safeImageSource
} from '../../../frontend/src/lib/content/content-format.js';

test('parseCallout 识别 GitHub 风格提示并保留正文', () => {
  assert.deepEqual(parseCallout(['[!WARNING]', '先保存改动。']), {
    kind: 'warning',
    label: '注意',
    lines: ['先保存改动。']
  });
  assert.equal(parseCallout(['普通引用']), null);
});

test('resolveFileReference 支持项目根路径、模块路径和行列号', () => {
  const workspace = '/Users/smt/Desktop/pilot';
  assert.deepEqual(resolveFileReference('/pilot/README.md:140', workspace), {
    path: 'README.md', line: 140, column: null
  });
  assert.deepEqual(resolveFileReference('/pilot-server/src/App.java:12:8', workspace), {
    path: 'pilot-server/src/App.java', line: 12, column: 8
  });
  assert.deepEqual(resolveFileReference('/Users/smt/Desktop/pilot/pom.xml', workspace), {
    path: 'pom.xml', line: null, column: null
  });
});

test('resolveFileReference 拒绝外链、越界路径和其他绝对路径', () => {
  const workspace = '/Users/smt/Desktop/pilot';
  assert.equal(resolveFileReference('https://example.com/a', workspace), null);
  assert.equal(resolveFileReference('/pilot/../secret.txt', workspace), null);
  assert.equal(resolveFileReference('/Users/other/project/file.txt', workspace), null);
});

test('resolveFileReference 识别 Windows 盘符路径并归一化分隔符', () => {
  assert.deepEqual(resolveFileReference('C:/src/App.tsx:12', 'C:/src'), {
    path: 'App.tsx', line: 12, column: null
  });
  assert.deepEqual(resolveFileReference('D:\\repo\\foo.ts', 'D:\\repo'), {
    path: 'foo.ts', line: null, column: null
  });
  assert.deepEqual(resolveFileReference('/workspace/src/App.tsx', '/workspace'), {
    path: 'src/App.tsx', line: null, column: null
  });
  assert.deepEqual(resolveFileReference('src/App.tsx', '/workspace'), {
    path: 'src/App.tsx', line: null, column: null
  });
});

test('resolveFileReference 支持工作区相对路径、./ 前缀、行号与 #L 锚点并拦截不安全协议与越界', () => {
  const workspace = '/Users/smt/Desktop/pilot';
  assert.deepEqual(resolveFileReference('docs/pilot-overview-interactive.html', workspace), {
    path: 'docs/pilot-overview-interactive.html', line: null, column: null
  });
  assert.deepEqual(resolveFileReference('pilot-core/src/main/java/com/pilot/core/env/SourceEnvironment.java:285', workspace), {
    path: 'pilot-core/src/main/java/com/pilot/core/env/SourceEnvironment.java', line: 285, column: null
  });
  assert.deepEqual(resolveFileReference('./pilot-web/frontend/vite.config.js:24', workspace), {
    path: 'pilot-web/frontend/vite.config.js', line: 24, column: null
  });
  assert.deepEqual(resolveFileReference('README.md#L42', workspace), {
    path: 'README.md', line: 42, column: null
  });
  assert.equal(resolveFileReference('../secret.txt', workspace), null);
  assert.equal(resolveFileReference('docs/../../secret.txt', workspace), null);
  assert.equal(resolveFileReference('javascript:alert(1)', workspace), null);
  assert.equal(resolveFileReference('javascript:123', workspace), null);
  assert.equal(resolveFileReference('data:text/html,<script>alert(1)</script>', workspace), null);
  assert.equal(resolveFileReference('mailto:user@example.com', workspace), null);
  assert.equal(resolveFileReference('#section-only', workspace), null);
});

test('resolveFileReference 支持 file://、冒号行号范围、尖括号、非法 % 回退、空格路径与系统前缀/大小写规范化', () => {
  const workspace = '/Users/smt/Desktop/pilot';
  assert.deepEqual(
    resolveFileReference('file:///Users/smt/Desktop/pilot/pilot-core/ContextCompactor.java:1178', workspace),
    { path: 'pilot-core/ContextCompactor.java', line: 1178, column: null }
  );
  assert.deepEqual(
    resolveFileReference('file://localhost/Users/smt/Desktop/pilot/src/App.java:1178-1190', workspace),
    { path: 'src/App.java', line: 1178, column: null }
  );
  assert.deepEqual(
    resolveFileReference('file:///C:/Users/smt/pilot/src/App.tsx:1178:1-1190:5', 'C:\\Users\\smt\\pilot'),
    { path: 'src/App.tsx', line: 1178, column: 1 }
  );
  assert.deepEqual(
    resolveFileReference('src/App.java#L1178-L1190', workspace),
    { path: 'src/App.java', line: 1178, column: null }
  );
  assert.deepEqual(
    resolveFileReference('src/App.java#1178', workspace),
    { path: 'src/App.java', line: 1178, column: null }
  );
  assert.deepEqual(
    resolveFileReference('<My Docs/design spec.md:24>', workspace),
    { path: 'My Docs/design spec.md', line: 24, column: null }
  );
  assert.deepEqual(
    resolveFileReference('My Docs/100% done.md:5', workspace),
    { path: 'My Docs/100% done.md', line: 5, column: null }
  );
  assert.deepEqual(
    resolveFileReference('/Users/SMT/Desktop/Pilot/src/App.java:10', workspace),
    { path: 'src/App.java', line: 10, column: null }
  );
  assert.deepEqual(
    resolveFileReference('/private/var/folders/x/pilot/src/a.ts:9', '/var/folders/x/pilot'),
    { path: 'src/a.ts', line: 9, column: null }
  );
  assert.deepEqual(
    resolveFileReference('/var/folders/x/pilot/src/a.ts:9', '/private/var/folders/x/pilot'),
    { path: 'src/a.ts', line: 9, column: null }
  );
  // 安全边界不可绕过
  assert.equal(resolveFileReference('file:///etc/passwd', workspace), null);
  assert.equal(resolveFileReference('file://evil.com/share/a.txt', workspace), null);
  assert.equal(resolveFileReference('file:relative.txt', workspace), null);
  assert.equal(resolveFileReference('vbscript:msgbox(1)', workspace), null);
});

test('parseExternalFileReference 识别工作区外本地绝对路径并拒绝越界与危险协议', () => {
  assert.deepEqual(parseExternalFileReference('/Users/other/repo/Foo.java:42-50'), {
    path: '/Users/other/repo/Foo.java', line: 42, column: null
  });
  assert.deepEqual(parseExternalFileReference('/home/dev/proj/main.py:12:3'), {
    path: '/home/dev/proj/main.py', line: 12, column: 3
  });
  assert.deepEqual(parseExternalFileReference('C:\\Users\\dev\\proj\\App.tsx:18'), {
    path: 'C:/Users/dev/proj/App.tsx', line: 18, column: null
  });
  assert.deepEqual(parseExternalFileReference('file:///Users/other/repo/Bar.ts#L7'), {
    path: '/Users/other/repo/Bar.ts', line: 7, column: null
  });
  assert.equal(parseExternalFileReference('../secret.txt'), null);
  assert.equal(parseExternalFileReference('/Users/other/../etc/passwd'), null);
  assert.equal(parseExternalFileReference('javascript:alert(1)'), null);
  assert.equal(parseExternalFileReference('data:text/html,<script>1</script>'), null);
  assert.equal(parseExternalFileReference('https://example.com/a.ts'), null);
  assert.equal(parseExternalFileReference('/api/sessions/1'), null);
  assert.deepEqual(extractHrefLine('../arch.md#L25-L30'), { pathPart: '../arch.md', line: 25, column: null });
});

test('languageLabel 把常见代码围栏名称转成可读标签', () => {
  assert.equal(languageLabel('ts'), 'TypeScript');
  assert.equal(languageLabel('bash'), 'Shell');
  assert.equal(languageLabel('svg'), 'SVG');
  assert.equal(languageLabel(''), '代码');
  assert.equal(languageLabel('kotlin'), 'KOTLIN');
});

test('outputKind 把可预览内容和源码、差异分开', () => {
  assert.equal(outputKind('svg', '<svg></svg>'), 'svg');
  assert.equal(outputKind('', '<svg xmlns="http://www.w3.org/2000/svg"></svg>'), 'svg');
  assert.equal(outputKind('html', '<html></html>'), 'html');
  assert.equal(outputKind('diff', '+ a\n- b'), 'diff');
  assert.equal(outputKind('mermaid', 'graph TD; A-->B'), 'mermaid');
  assert.equal(outputKind('latex', 'E=mc^2'), 'math');
  assert.equal(outputKind('java', 'class A {}'), 'code');
  assert.equal(outputKind('svg', '<svg>'), 'code');
});

test('safeImageSource 只接受网页图片和 data URL', () => {
  assert.equal(safeImageSource('https://example.com/a.png'), 'https://example.com/a.png');
  assert.equal(safeImageSource('javascript:alert(1)'), null);
  assert.equal(safeImageSource('data:image/png;base64,aaaa'), 'data:image/png;base64,aaaa');
  assert.equal(safeImageSource('data:text/html;base64,aaaa'), null);
});

test('estimateTextTokens 对中文更保守，并正确处理 emoji 码点', () => {
  assert.equal(estimateTextTokens('abcd'), 1);
  assert.equal(estimateTextTokens('中文'), 2);
  assert.equal(estimateTextTokens('a😀'), 2);
});
