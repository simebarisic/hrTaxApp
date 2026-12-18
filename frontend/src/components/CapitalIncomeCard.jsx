import { useState } from 'react'
import { BROKER_LABEL, fmtDate, fmtEur } from '../format.js'

/** Dividende (s porezom placenim u inozemstvu) i kamate po godinama. */
export default function CapitalIncomeCard({ years }) {
  const [openYear, setOpenYear] = useState(null)
  if (!years?.length) return null

  return (
    <section className="card">
      <h2>Dividende i kamate</h2>
      <p className="hint">
        Dohodak od kapitala oporezuje se po stopi od 12 %, odvojeno od kapitalne dobiti (nema izuzeća nakon 2 godine
        ni prijeboja s gubicima). Porez plaćen u inozemstvu na dividendu umanjuje hrvatski, ali najviše do 12 %.
        Ovo je procjena — način prijave i plaćanja provjeri na porezna-uprava.gov.hr.
      </p>
      <div className="year-grid">
        {years.map(y => (
          <div className="year-box" key={y.year}>
            <h3>{y.year}.</h3>
            <table>
              <tbody>
                <tr><td>Dividende bruto</td><td>{fmtEur(y.dividendsGrossEur)}</td></tr>
                <tr><td>Porez plaćen u inozemstvu</td><td>{fmtEur(y.withholdingEur)}</td></tr>
                <tr><td title="Strani porez umanjuje hrvatski najviše do 12 % bruto dividende">— od toga se uračunava</td><td>{fmtEur(y.foreignTaxCreditEur)}</td></tr>
                <tr><td>Porez na dividende</td><td>{fmtEur(y.dividendTaxDueEur)}</td></tr>
                <tr><td>Kamate</td><td>{fmtEur(y.interestEur)}</td></tr>
                <tr><td>Porez na kamate</td><td>{fmtEur(y.interestTaxDueEur)}</td></tr>
                <tr className="highlight"><td>Ukupno za platiti</td><td>{fmtEur(y.totalTaxDueEur)}</td></tr>
              </tbody>
            </table>
            {Object.keys(y.interestByBroker || {}).length > 0 && (
              <p className="hint small-gap">
                Kamate: {Object.entries(y.interestByBroker).map(([b, v]) => `${BROKER_LABEL[b] ?? b} ${fmtEur(v)}`).join(', ')}
              </p>
            )}
            {y.dividends.length > 0 && (
              <button className="link-btn" onClick={() => setOpenYear(o => o === y.year ? null : y.year)}>
                {openYear === y.year ? 'Sakrij' : 'Prikaži'} dividende ({y.dividends.length})
              </button>
            )}
          </div>
        ))}
      </div>

      {years.filter(y => y.year === openYear).map(y => (
        <div key={y.year}>
          <h3>Dividende {y.year}.</h3>
          <table className="data-table">
            <thead>
              <tr>
                <th>Datum</th><th>Broker</th><th>Papir</th><th className="num">Neto</th><th className="num">Porez u inozemstvu</th>
                <th className="num">Bruto</th><th className="num">HR porez 12 %</th><th className="num">Za platiti</th>
              </tr>
            </thead>
            <tbody>
              {y.dividends.map((d, i) => (
                <tr key={i}>
                  <td>{fmtDate(d.date)}</td>
                  <td>{BROKER_LABEL[d.broker] ?? d.broker}</td>
                  <td title={d.isin || ''}>{d.ticker || d.name || d.isin}</td>
                  <td className="num">{fmtEur(d.netEur)}</td>
                  <td className="num">{d.withholdingKnown ? fmtEur(d.withholdingEur) : <span className="muted" title="Export nema podatak o porezu po odbitku">nepoznat</span>}</td>
                  <td className="num">{fmtEur(d.grossEur)}</td>
                  <td className="num">{fmtEur(d.hrTaxEur)}</td>
                  <td className="num">{fmtEur(d.dueEur)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ))}

      {[...new Set(years.flatMap(y => y.notes))].map((n, i) => <p key={i} className="hint">{n}</p>)}
    </section>
  )
}
