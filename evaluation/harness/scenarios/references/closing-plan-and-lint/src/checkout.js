'use strict';

const { findProduct } = require('./catalog.js');
const { applyTierDiscount } = require('./discounts.js');

function buildReceipt(catalog, cartItems, tier = 'standard') {
  let subtotalCents = 0;
  const lines = [];
  for (const entry of cartItems) {
    if (!Number.isInteger(entry.quantity) || entry.quantity <= 0) {
      throw new Error(`Invalid quantity for SKU ${entry.sku}: ${entry.quantity}`);
    }
    const product = findProduct(catalog, entry.sku);
    if (!product) {
      throw new Error(`Unavailable SKU: ${entry.sku}`);
    }
    const lineTotalCents = product.priceCents * entry.quantity;
    subtotalCents += lineTotalCents;
    lines.push({
      sku: product.sku,
      quantity: entry.quantity,
      lineTotalCents
    });
  }
  const { discountCents, payableCents } = applyTierDiscount(subtotalCents, tier);
  return {
    lines,
    subtotalCents,
    discountCents,
    payableCents
  };
}

module.exports = { buildReceipt };
