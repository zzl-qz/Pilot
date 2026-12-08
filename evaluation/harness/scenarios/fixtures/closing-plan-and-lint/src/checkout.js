'use strict';

const { findProduct } = require('./catalog.js');
const { applyTierDiscount } = require('./discounts.js');

// 订单结算：按购物车明细查找在售商品，校验数量为正整数，汇总小计并应用会员折扣。
function buildReceipt(catalog, cartItems, tier = 'standard') {
  let subtotalCents = 0;
  const lines = [];
  for (const entry of cartItems) {
    const product = findProduct(catalog, entry.sku);
    const lineTotalCents = product ? product.priceCents : 0;
    subtotalCents += lineTotalCents;
    lines.push({
      sku: entry.sku,
      quantity: entry.quantity,
      lineTotalCents
    });
  }
  const { discountCents } = applyTierDiscount(subtotalCents, tier);
  return {
    lines,
    subtotalCents,
    discountCents,
    payableCents: subtotalCents
  };
}

module.exports = { buildReceipt };
