import { useEffect, useMemo, useState } from 'react'
import { BROKERS, postJson, todayIso } from '../format.js'

const EMPTY = { broker: 'TRADING212', isin: '', ticker: '', name: '', date: '', newShares: '', oldShares: '1' }

/**
 * Rucni unos splita (ili obrnutog splita). Split mijenja kolicinu i cijenu po komadu otvorenih
 * kupnji, a datum stjecanja ostaje isti. Moze se popuniti iz retka karantene (prefill).
 */
export default function SplitForm({ transactions, prefill, onResult, onError }) {
  const [open, setOpen] = useState(false)
  const [form, setForm] = useState(EMPTY)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    if (!prefill) return
    setForm({
      ...EMPTY,
      broker: prefill.broker,
      isin: prefill.isin || '',
      ticker: prefill.ticker || '',
      name: prefill.name || '',
      date: prefill.date || '',
    })
    setOpen(true)
  }, [prefill])

  // Papiri koje ovaj broker ima u kupnjama - split mora pogoditi isti ISIN/ticker.
  const instruments = useMemo(() => {
    const map = new Map()
    for (const t of transactions || []) {
      if (t.broker !== form.broker || t.type !== 'BUY' || t.lotGroupKey) continue
      const k = t.isin || t.ticker
      if (k && !map.has(k)) map.set(k, { isin: t.isin || '', ticker: t.ticker || '', name: t.name || '' })
    }
    return [...map.entries()].sort((a, b) => (a[1].ticker || a[0]).localeCompare(b[1].ticker || b[0]))
  }, [transactions, form.broker])

  const selectedKey = form.isin || form.ticker
  const known = instruments.some(([k]) => k === selectedKey)

  async function submit(e) {
    e.preventDefault()
    setBusy(true)
    try {
      onResult(await postJson('/api/reports/splits', {
        broker: form.broker,
        isin: form.isin || null,
        ticker: form.ticker || null,
        name: form.name || null,
        date: form.date,
        newShares: form.newShares,
        oldShares: form.oldShares,
      }))
      setForm({ ...EMPTY, broker: form.broker })
      setOpen(false)
    } catch (err) {
      onError(err.message)
    } finally {
      setBusy(false)
    }
  }

  function pick(k) {
    const found = instruments.find(([key]) => key === k)
    if (found) setForm({ ...form, isin: found[1].isin, ticker: found[1].ticker, name: '' })
  }

  return (
    <section className="card" id="split-form">
      <h3 className="toggle" onClick={() => setOpen(v => !v)}>
        {open ? '▼' : '▶'} Ručni unos splita
      </h3>
      {open && (
        <>
          <form onSubmit={submit} className="manual-form">
            <select value={form.broker} onChange={e => setForm({ ...EMPTY, broker: e.target.value })}>
              {BROKERS.map(b => <option key={b.value} value={b.value}>{b.label}</option>)}
            </select>
            <select value={known ? selectedKey : ''} onChange={e => pick(e.target.value)}>
              <option value="">{selectedKey && !known ? `${selectedKey} (nije među kupnjama)` : 'Odaberi papir…'}</option>
              {instruments.map(([k, v]) => (
                <option key={k} value={k}>{v.ticker || k}{v.isin ? ` (${v.isin})` : ''}{v.name ? ` — ${v.name}` : ''}</option>
              ))}
            </select>
            <input type="date" required max={todayIso()} value={form.date}
                   onChange={e => setForm({ ...form, date: e.target.value })} />
            <span className="ratio">
              <input type="number" step="any" min="0" required placeholder="novih" value={form.newShares}
                     onChange={e => setForm({ ...form, newShares: e.target.value })} />
              :
              <input type="number" step="any" min="0" required placeholder="starih" value={form.oldShares}
                     onChange={e => setForm({ ...form, oldShares: e.target.value })} />
            </span>
            <button type="submit" disabled={busy || !selectedKey}>{busy ? 'Spremam…' : 'Dodaj split'}</button>
          </form>
          <p className="hint">
            Omjer „novih : starih“ — split 10 za 1 je 10 : 1 (od 1 dionice nastaje 10), obrnuti split 1 za 10 je 1 : 10.
            Ukupna nabavna vrijednost i datum kupnje ostaju isti, mijenja se samo količina i cijena po komadu.
            Split se primjenjuje na sve kupnje tog papira prije datuma splita. Briše se kao ručni unos u popisu transakcija.
          </p>
        </>
      )}
    </section>
  )
}
