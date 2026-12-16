export function formatBalance(amount, fallback = '—') {
  if (!['number', 'string', 'bigint'].includes(typeof amount)) return fallback
  const parts = /^(-?)(\d*)(?:\.(\d{1,2}))?$/.exec(String(amount))
  if (!parts || !(parts[2] || parts[3])) return fallback
  const [, sign, whole, fraction = ''] = parts
  return sign + BigInt(whole || 0) + '.' + fraction.padEnd(2, '0')
}

export function isBalanceAmount(value, minimum = 0.01, maximum = 10000) {
  return typeof value === 'number' && value >= minimum && value <= maximum && formatBalance(value, null) !== null
}

export function parseBalanceInput(raw) {
  const expected = formatBalance(raw, null)
  const amount = Number(raw)
  // Check the entered amount again after conversion to the number sent in JSON.
  return expected !== null && formatBalance(amount, null) === expected ? amount : null
}

function formatInput(input) {
  const value = formatBalance(input.value, null)
  if (value !== null) input.value = value
}

function validateInput(input) {
  input.setCustomValidity(input.value && parseBalanceInput(input.value) === null ? '请输入最多两位小数的有效金额。' : '')
}

function validateAfterEdit(event) {
  validateInput(event.currentTarget)
}

function formatAfterBlur(event) {
  formatInput(event.currentTarget)
}

export const vBalanceInput = {
  mounted(input) {
    formatInput(input)
    validateInput(input)
    input.addEventListener('input', validateAfterEdit)
    input.addEventListener('blur', formatAfterBlur)
  },
  updated(input) {
    if (input !== input.ownerDocument.activeElement) formatInput(input)
    validateInput(input)
  },
  unmounted(input) {
    input.removeEventListener('input', validateAfterEdit)
    input.removeEventListener('blur', formatAfterBlur)
  },
}
