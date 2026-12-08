'use strict';

// 商品目录查找：需要按 SKU 去首尾空白并忽略大小写匹配，同时过滤停售商品（active === false）。
function normalizeSku(sku) {
  return String(sku);
}

function findProduct(catalog, sku) {
  var key = normalizeSku(sku);
  for (const item of catalog) {
    if (item.sku == key) {
      return item;
    }
  }
  return null;
}

module.exports = { normalizeSku, findProduct };
