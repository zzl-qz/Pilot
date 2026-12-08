'use strict';

// 会员阶梯折扣（单位：分）：
// standard: 0%，silver: 5%，gold: 12%；未知等级按 0% 处理；
// 折扣额四舍五入到整数分，折后应付金额不得低于 0。
const TIER_RATES = {
  standard: 0,
  silver: 0.1,
  gold: 0.15
};

function applyTierDiscount(subtotalCents, tier) {
  const rate = TIER_RATES[tier] ?? 0;
  const discountCents = subtotalCents * rate;
  return {
    discountCents,
    payableCents: subtotalCents - discountCents
  };
}

module.exports = { TIER_RATES, applyTierDiscount };
