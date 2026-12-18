import { useState } from 'react'
import { api, BROKER_LABEL, fmtDate } from '../format.js'

/** Pokrivenost po brokeru (koja razdoblja su ucitana, praznine) + povijest uploadova s ponistavanjem. */
export default function UploadsCard({ coverage, uploads, onResult, onError }) {
  const [open, setOpen] = useState(false)
  const [busyId, setBusyId] = useState(null)

  if (!coverage?.length && !uploads?.length) return null

  async function undo(u) {
    const msg = `Poništiti upload "${u.fileName || '(bez imena)'}" (${BROKER_LABEL[u.broker] ?? u.broker})?\n\n`
      + `Obrisat će se ${u.exclusiveCount} transakcija koje postoje samo u ovom uploadu`
      + (u.linkedCount > u.exclusiveCount
          ? `; ${u.linkedCount - u.exclusiveCount} ostaje jer su i u drugom uploadu.`
          : '.')
      + '\nRučni unosi se ne diraju.'
    if (!window.confirm(msg)) return
    setBusyId(u.id)
    try {
      onResult(await api('/api/reports/uploads/' + u.id, { method: 'DELETE' }))
    } catch (e) {
      onError(e.message)
    } finally {
      setBusyId(null)
    }
  }

  return (
    <section className="card">
      <h2>Učitana razdoblja</h2>
      <p className="hint">
        Za točan FIFO svaka prodaja treba svoju kupnju — zato povijest mora biti neprekinuta od prve kupnje.
        Praznine (crveno) znače da između dva exporta možda nedostaju transakcije.
      </p>
      <div className="coverage-list">
        {coverage.map(c => (
          <div key={c.broker} className="coverage-row">
            <div className="coverage-broker">{BROKER_LABEL[c.broker] ?? c.broker}</div>
            <div className="coverage-periods">
              {c.periods.map((p, i) => (
                <span key={'p' + i} className="period ok">{fmtDate(p.from)} – {fmtDate(p.to)}</span>
              ))}
              {c.gaps.map((g, i) => (
                <span key={'g' + i} className="period gap" title="Za ovo razdoblje nije učitan nijedan export">
                  praznina {fmtDate(g.from)} – {fmtDate(g.to)}
                </span>
              ))}
            </div>
            <div className="coverage-count">{c.uploadCount} {c.uploadCount === 1 ? 'upload' : 'uploada'}</div>
          </div>
        ))}
      </div>

      <button className="link-btn" onClick={() => setOpen(o => !o)}>
        {open ? 'Sakrij' : 'Prikaži'} povijest uploadova ({uploads.length})
      </button>
      {open && (
        <table className="data-table">
          <thead>
            <tr>
              <th>Učitano</th><th>Broker</th><th>Datoteka</th><th>Razdoblje</th>
              <th className="num">Redaka</th><th className="num">Novih</th><th className="num">Samo ovdje</th><th></th>
            </tr>
          </thead>
          <tbody>
            {uploads.map(u => (
              <tr key={u.id}>
                <td>{fmtDate(u.uploadedAt)}</td>
                <td>{BROKER_LABEL[u.broker] ?? u.broker}</td>
                <td className="filename" title={u.fileName}>{u.fileName || '-'}</td>
                <td>{u.periodFrom ? `${fmtDate(u.periodFrom)} – ${fmtDate(u.periodTo)}` : '-'}</td>
                <td className="num">{u.parsedCount ?? '-'}</td>
                <td className="num">{u.importedCount ?? '-'}</td>
                <td className="num" title="Transakcije koje će se obrisati ako poništiš ovaj upload">{u.exclusiveCount}</td>
                <td>
                  <button type="button" className="small danger-outline" disabled={busyId === u.id} onClick={() => undo(u)}>
                    {busyId === u.id ? '…' : 'Poništi'}
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  )
}
