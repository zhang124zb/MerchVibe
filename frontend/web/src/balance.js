const wholeBalanceFormat = new Intl.NumberFormat('zh-CN')

function balanceCents(value) {
  if (!['number', 'string', 'bigint'].includes(typeof value)) return null
  const parts = /^(-?)(\d+)(?:\.(\d{1,2}))?$/.exec(String(value))
  if (!parts) return null
  const [, sign, whole, fraction = ''] = parts
  const cents = BigInt(whole) * 100n + BigInt(fraction.padEnd(2, '0'))
  return sign ? -cents : cents
}

export function formatBalance(value) {
  const cents = balanceCents(value)
  if (cents === null) return '—'
  const amount = cents < 0n ? -cents : cents
  const sign = cents < 0n ? '-' : ''
  return sign + wholeBalanceFormat.format(amount / 100n) + '.' + (amount % 100n).toString().padStart(2, '0')
}

export function isBalanceAmount(value) {
  return typeof value === 'number' && value >= 0 && balanceCents(value) !== null
}

export function sumBalances(...values) {
  let total = 0n
  for (const value of values) {
    const cents = balanceCents(value)
    if (cents === null) return null
    total += cents
  }
  return Number(total) / 100
}

export function exceedsBalance(price, balance) {
  const priceCents = balanceCents(price)
  const balanceAvailableCents = balanceCents(balance)
  return priceCents !== null && balanceAvailableCents !== null && priceCents > balanceAvailableCents
}
