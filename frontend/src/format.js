const EUR = new Intl.NumberFormat('hr-HR', { style: 'currency', currency: 'EUR' })
const DATE = new Intl.DateTimeFormat('hr-HR', { day: '2-digit', month: '2-digit', year: 'numeric' })
const QTY = new Intl.NumberFormat('hr-HR', { maximumFractionDigits: 8 })

export const BROKERS = [
  { value: 'TRADING212', label: 'Trading212', accept: '.csv,.pdf', hint: 'CSV (Menu → History → Export) ili PDF izvod aktivnosti (eksperimentalno).' },
  { value: 'REVOLUT', label: 'Revolut', accept: '.csv', hint: 'CSV: Trading → Statements → Tax Report, ili povijest transakcija (Account statement) od prve kupnje. Za isto razdoblje koristi samo jedan od ta dva formata.' },
  { value: 'STRIKE', label: 'Strike (Bitcoin)', accept: '.csv', hint: 'CSV export transakcija iz Strikea. Prijenosi na/s cold walleta NISU porezni događaj i preskaču se. Ako nešto ne prođe, vidi Karantenu ili koristi ručni unos ispod.' },
  { value: 'IBKR', label: 'Interactive Brokers', accept: '.csv', hint: 'CSV iz Flex Query (Reports → Flex Queries → Trades). Neverificirano na stvarnim podacima.' },
]

export const BROKER_LABEL = Object.fromEntries(BROKERS.map(b => [b.value, b.label]))

export const TYPE_LABEL = {
  BUY: 'Kupnja',
  SELL: 'Prodaja',
  DIVIDEND: 'Dividenda',
  INTEREST: 'Kamata',
  SPLIT: 'Split',
  OTHER: 'Ostalo',
}

export function fmtEur(v) {
  if (v === null || v === undefined) return '-'
  return EUR.format(Number(v))
}

export function fmtDate(v) {
  if (!v) return '-'
  // LocalDate ("2026-12-18") bi new Date() citao kao UTC ponoc - zato ga rastavljamo rucno.
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(v)
  return DATE.format(m ? new Date(+m[1], +m[2] - 1, +m[3]) : new Date(v))
}

export function fmtQty(v) {
  if (v === null || v === undefined) return '-'
  return QTY.format(Number(v))
}

export function todayIso() {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

/** fetch + JSON; greska iz backenda ({error}) postaje Error s tom porukom. */
export async function api(url, options = {}) {
  let res
  try {
    res = await fetch(url, options)
  } catch (err) {
    throw new Error('Ne mogu se spojiti na backend: ' + err.message)
  }
  const data = await res.json().catch(() => null)
  if (!res.ok) throw new Error(data?.error || `Greška (${res.status}).`)
  return data
}

export function postJson(url, body) {
  return api(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
}
