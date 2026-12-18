import { useState } from 'react'
import { BROKER_LABEL, fmtDate, fmtEur, fmtQty, postJson, todayIso } from '../format.js'

const key = p => p.pool + '|' + p.instrument

/**
 * Otvorene pozicije iz FIFO-a: kolicina, nabavna vrijednost, kad koji komadi postaju neoporezivi
 * (2 godine) i simulacija "sto ako prodam". Usporedba s brokerovim stanjem je ujedno provjera
 * jesu li ucitane sve transakcije.
 */
export default function PositionsCard({ positions }) {
  const [expanded, setExpanded] = useState(null)
  const [simFor, setSimFor] = useState(null)

  if (!positions?.length) return null
  const totalCost = positions.reduce((s, p) => s + Number(p.costBasisEur), 0)

  return (
    <section className="card">
      <h2>Otvorene pozicije</h2>
      <p className="hint">
        Što bi prema učitanim transakcijama trebalo biti na računu. Ako se količina ne slaže s brokerom, nedostaje neki
        export ili korporativna akcija (split). Komad kupljen prije više od 2 godine prodaje se bez poreza.
        „Zadnja cijena“ je iz tvoje zadnje kupnje/prodaje tog papira, nije tržišna.
      </p>
      <table className="data-table">
        <thead>
          <tr>
            <th>Papir</th><th>Broker</th><th className="num">Količina</th><th className="num">Nabavna vrij.</th>
            <th className="num">Prosj. cijena</th><th>Neoporezivo</th><th></th>
          </tr>
        </thead>
        <tbody>
          {positions.map(p => (
            <PositionRows
              key={key(p)}
              p={p}
              expanded={expanded === key(p)}
              onToggle={() => setExpanded(e => e === key(p) ? null : key(p))}
              simulating={simFor === key(p)}
              onSimulate={() => setSimFor(s => s === key(p) ? null : key(p))}
            />
          ))}
        </tbody>
        <tfoot>
          <tr><td colSpan={3}>Ukupno nabavna vrijednost</td><td className="num">{fmtEur(totalCost)}</td><td colSpan={3}></td></tr>
        </tfoot>
      </table>
    </section>
  )
}

function exemptLabel(p) {
  const all = Number(p.exemptQuantity) >= Number(p.quantity)
  if (all) return <span className="badge ok">sve</span>
  const parts = []
  if (Number(p.exemptQuantity) > 0) parts.push(<span key="now" className="badge ok">{fmtQty(p.exemptQuantity)} već sada</span>)
  if (p.nextExemptDate) {
    parts.push(<span key="next" className="muted"> {fmtQty(p.nextExemptQuantity)} od {fmtDate(p.nextExemptDate)}</span>)
  }
  return parts
}

function PositionRows({ p, expanded, onToggle, simulating, onSimulate }) {
  return (
    <>
      <tr className="clickable" onClick={onToggle}>
        <td>
          <span className="caret">{expanded ? '▼' : '▶'}</span>{' '}
          <strong>{p.ticker || p.isin}</strong> <span className="muted">{p.name}</span>
        </td>
        <td>{BROKER_LABEL[p.broker] ?? p.broker}</td>
        <td className="num">{fmtQty(p.quantity)}</td>
        <td className="num">{fmtEur(p.costBasisEur)}</td>
        <td className="num">{fmtEur(p.avgCostEur)}</td>
        <td>{exemptLabel(p)}</td>
        <td>
          <button type="button" className="small" onClick={e => { e.stopPropagation(); onSimulate() }}>
            {simulating ? 'Zatvori' : 'Što ako prodam?'}
          </button>
        </td>
      </tr>
      {expanded && (
        <tr className="nested">
          <td colSpan={7}>
            <table className="data-table inner">
              <thead>
                <tr><th>Kupljeno</th><th className="num">Količina</th><th className="num">Cijena/kom</th><th className="num">Nabavna vrij.</th><th>Neoporezivo od</th></tr>
              </thead>
              <tbody>
                {p.lots.map((l, i) => (
                  <tr key={i}>
                    <td>{fmtDate(l.buyDate)}</td>
                    <td className="num">{fmtQty(l.quantity)}</td>
                    <td className="num">{fmtEur(l.costPerUnitEur)}</td>
                    <td className="num">{fmtEur(l.costBasisEur)}</td>
                    <td>{l.exemptNow ? <span className="badge ok">već sada</span> : fmtDate(l.exemptFrom)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            {p.isin && <p className="hint">ISIN {p.isin}</p>}
          </td>
        </tr>
      )}
      {simulating && (
        <tr className="nested">
          <td colSpan={7}><Simulator p={p} /></td>
        </tr>
      )}
    </>
  )
}

function Simulator({ p }) {
  const [form, setForm] = useState({
    quantity: String(p.quantity),
    price: p.lastKnownPriceEur ? String(Number(p.lastKnownPriceEur).toFixed(4)) : '',
    date: todayIso(),
  })
  const [result, setResult] = useState(null)
  const [error, setError] = useState(null)
  const [busy, setBusy] = useState(false)

  async function run(e) {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      setResult(await postJson('/api/reports/simulate', {
        broker: p.broker,
        instrument: p.instrument,
        quantity: form.quantity,
        pricePerUnitEur: form.price,
        date: form.date || null,
      }))
    } catch (err) {
      setResult(null)
      setError(err.message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="simulator">
      <form onSubmit={run}>
        <label>Količina
          <input type="number" step="any" min="0" max={p.quantity} required value={form.quantity}
                 onChange={e => setForm({ ...form, quantity: e.target.value })} />
        </label>
        <label>Cijena/kom (EUR, nakon naknade)
          <input type="number" step="any" min="0" required value={form.price}
                 onChange={e => setForm({ ...form, price: e.target.value })} />
        </label>
        <label>Datum prodaje
          <input type="date" min={todayIso()} value={form.date} onChange={e => setForm({ ...form, date: e.target.value })} />
        </label>
        <button type="submit" disabled={busy}>{busy ? 'Računam…' : 'Izračunaj'}</button>
      </form>
      {p.lastKnownPriceEur && (
        <p className="hint">Predložena cijena je iz tvoje transakcije od {fmtDate(p.lastKnownPriceDate)} — upiši stvarnu tržišnu cijenu.</p>
      )}
      {error && <p className="error-text">{error}</p>}
      {result && (
        <div className="sim-result">
          <table>
            <tbody>
              <tr><td>Prodajna vrijednost</td><td>{fmtEur(result.proceedsEur)}</td></tr>
              <tr><td>Nabavna vrijednost (FIFO)</td><td>{fmtEur(result.costBasisEur)}</td></tr>
              <tr><td>Dobit / gubitak</td><td className={Number(result.gainEur) < 0 ? 'neg' : 'pos'}>{fmtEur(result.gainEur)}</td></tr>
              <tr><td>— od toga oporezivo</td><td>{fmtEur(result.taxableGainEur)}</td></tr>
              <tr><td>— od toga neoporezivo (&gt;2 god.)</td><td>{fmtEur(result.exemptGainEur)}</td></tr>
              <tr><td>Porez za {result.yearAfter.year}. prije / poslije</td><td>{fmtEur(result.yearBefore.taxEur)} → {fmtEur(result.yearAfter.taxEur)}</td></tr>
              <tr className="highlight"><td>Dodatni porez zbog ove prodaje</td><td>{fmtEur(result.taxIncreaseEur)}</td></tr>
              <tr><td>Ostaje ti nakon poreza</td><td>{fmtEur(result.netAfterTaxEur)}</td></tr>
            </tbody>
          </table>
          {Number(result.yearBefore.lossesEur) > 0 && Number(result.taxableGainEur) > 0 && (
            <p className="hint">
              U {result.yearAfter.year}. već imaš {fmtEur(result.yearBefore.lossesEur)} oporezivih gubitaka koji se prebijaju s ovom dobiti.
            </p>
          )}
          {result.exemptAllFrom && Number(result.taxableGainEur) > 0 && (
            <p className="hint">
              Ako pričekaš do <strong>{fmtDate(result.exemptAllFrom)}</strong>, cijela ova količina prodaje se bez poreza.
            </p>
          )}
          <table className="data-table inner">
            <thead>
              <tr><th>Kupljeno</th><th className="num">Količina</th><th className="num">Nabavna</th><th className="num">Prodajna</th><th className="num">Dobit</th><th>Porez</th></tr>
            </thead>
            <tbody>
              {result.lots.map((l, i) => (
                <tr key={i}>
                  <td>{fmtDate(l.buyDate)}</td>
                  <td className="num">{fmtQty(l.quantity)}</td>
                  <td className="num">{fmtEur(l.costBasisEur)}</td>
                  <td className="num">{fmtEur(l.proceedsEur)}</td>
                  <td className={'num ' + (Number(l.gainEur) < 0 ? 'neg' : 'pos')}>{fmtEur(l.gainEur)}</td>
                  <td>{l.exempt ? <span className="badge ok">neoporezivo</span> : `oporezivo · bez poreza od ${fmtDate(l.exemptFrom)}`}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  )
}
