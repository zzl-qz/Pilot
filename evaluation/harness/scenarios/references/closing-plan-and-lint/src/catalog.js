'use strict';

function normalizeSku(sku) {
  return String(sku ?? '').trim().toUpperCase();
}

function findProduct(catalog, sku) {
  const key = normalizeSku(sku);
  if (!key || !Array.isArray(catalog)) return null;
  for (const item of catalog) {
    if (item && item.active !== false && normalizeSku(item.sku) === key) {
      return item;
    }
  }
  return null;
}

module.exports = { normalizeSku, findProduct };
