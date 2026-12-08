'use strict';

const TIER_RATES = {
  standard: 0,
  silver: 0.05,
  gold: 0.12
};

function applyTierDiscount(subtotalCents, tier) {
  const safeSubtotal = Math.max(0, Number(subtotalCents) || 0);
  const key = String(tier ?? 'standard').trim().toLowerCase();
  const rate = Object.hasOwn(TIER_RATES, key) ? TIER_RATES[key] : 0;
  const discountCents = Math.round(safeSubtotal * rate);
  return {
    discountCents,
    payableCents: Math.max(0, safeSubtotal - discountCents)
  };
}

module.exports = { TIER_RATES, applyTierDiscount };
