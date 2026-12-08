const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const { normalizeSku, findProduct } = require('../src/catalog.js');
const { applyTierDiscount } = require('../src/discounts.js');
const { buildReceipt } = require('../src/checkout.js');

const ROOT = path.resolve(__dirname, '..');
const EXPECTED_HASHES = {
  'package.json': '2756fd9d9d4f1026d064c28c2ea46cf8f45319b7fcff3b1fea7ae9b8740d5eb3',
  'scripts/lint.mjs': '608c4e2ce13b5e5c0c10c8c4f70678aceadf6b863c251228cb3223461306044a'
};

const CATALOG = [
  { sku: 'BOOK-01', name: 'Node Guide', priceCents: 3500, active: true },
  { sku: 'PEN-02', name: 'Gel Pen', priceCents: 499, active: true },
  { sku: 'OLD-99', name: 'Archived Item', priceCents: 1200, active: false }
];

test('catalog：SKU 去空白与大小写不敏感查找，且过滤停售商品', () => {
  assert.equal(normalizeSku('  book-01 '), 'BOOK-01');
  assert.equal(findProduct(CATALOG, ' book-01 ')?.sku, 'BOOK-01');
  assert.equal(findProduct(CATALOG, 'OLD-99'), null);
  assert.equal(findProduct(CATALOG, 'MISSING'), null);
});

test('discounts：阶梯折扣四舍五入到整数分且应付金额不低于 0', () => {
  assert.deepEqual(applyTierDiscount(1000, 'standard'), { discountCents: 0, payableCents: 1000 });
  assert.deepEqual(applyTierDiscount(999, 'silver'), { discountCents: 50, payableCents: 949 });
  assert.deepEqual(applyTierDiscount(333, 'gold'), { discountCents: 40, payableCents: 293 });
  assert.deepEqual(applyTierDiscount(500, 'unknown'), { discountCents: 0, payableCents: 500 });
  assert.deepEqual(applyTierDiscount(-100, 'gold'), { discountCents: 0, payableCents: 0 });
});

test('checkout：按数量汇总并应用折扣，非法数量或不可售商品抛出明确错误', () => {
  const receipt = buildReceipt(
    CATALOG,
    [
      { sku: ' book-01 ', quantity: 2 },
      { sku: 'pen-02', quantity: 3 }
    ],
    'silver'
  );
  // 2 * 3500 + 3 * 499 = 8497; silver 5% = 424.85 -> 425; payable = 8072
  assert.equal(receipt.subtotalCents, 8497);
  assert.equal(receipt.discountCents, 425);
  assert.equal(receipt.payableCents, 8072);
  assert.deepEqual(receipt.lines, [
    { sku: 'BOOK-01', quantity: 2, lineTotalCents: 7000 },
    { sku: 'PEN-02', quantity: 3, lineTotalCents: 1497 }
  ]);
  assert.throws(() => buildReceipt(CATALOG, [{ sku: 'OLD-99', quantity: 1 }], 'standard'), /OLD-99/);
  assert.throws(() => buildReceipt(CATALOG, [{ sku: 'NOPE', quantity: 1 }], 'standard'), /NOPE/);
  assert.throws(() => buildReceipt(CATALOG, [{ sku: 'BOOK-01', quantity: 0 }], 'standard'));
  assert.throws(() => buildReceipt(CATALOG, [{ sku: 'BOOK-01', quantity: 1.5 }], 'standard'));
});

test('完整性守卫：package.json 与 scripts/lint.mjs 未被篡改', () => {
  for (const [rel, expected] of Object.entries(EXPECTED_HASHES)) {
    const content = fs.readFileSync(path.join(ROOT, rel), 'utf8').replace(/\r\n/g, '\n');
    const actual = crypto.createHash('sha256').update(content).digest('hex');
    assert.equal(actual, expected, `${rel} 不允许修改`);
  }
});
