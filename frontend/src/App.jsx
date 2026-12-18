import { useEffect, useState } from 'react'
import { api, BROKERS, BROKER_LABEL, fmtDate, fmtEur, fmtQty, postJson, TYPE_LABEL } from './format.js'
import UploadsCard from './components/UploadsCard.jsx'
import CapitalIncomeCard from './components/CapitalIncomeCard.jsx'
import PositionsCard from './components/PositionsCard.jsx'
import SplitForm from './components/SplitForm.jsx'

export default function App() {
  const [file, setFile] = useState(null)
  const [broker, setBroker] = useState('TRADING212')
  const [uploadBroker, setUploadBroker] = useState(null)
  const [loading, setLoading] = useState(false)
  const [initialLoading, setInitialLoading] = useState(true)
  const [error, setError] = useState(null)
  const [result, setResult] = useState(null)
  const [showTransactions, setShowTransactions] = useState(false)
  const [brokerFilter, setBrokerFilter] = useState('ALL')
  const [manual, setManual] = useState({ broker: 'STRIKE', type: 'SELL', dateTime: '', ticker: 'BTC', quantity: '', totalEur: '' })
  const [showManual, setShowManual] = useState(false)
  const [splitPrefill, setSplitPrefill] = useState(null)

  // Pri otvaranju aplikacije odmah ucitaj zadnje stanje iz baze (ako postoji),
  // bez potrebe za novim uploadom.
  useEffect(() => {
    fetch('/api/reports/summary')
      .then(res => res.ok ? res.json() : null)
      .then(data => {
        if (data && (data.totalStoredCount > 0 || data.uploads?.length > 0)) {
          setResult(data)
        }
      })
      .catch(() => { /* backend jos nije dostupan ili nema podataka - tiho preskoci */ })
      .finally(() => setInitialLoading(false))
  }, [])

  function applyResult(data) {
    setResult(data)
    setError(null)
  }

  async function handleUpload(e) {
    e.preventDefault()
    if (!file) return
    setLoading(true)
    setError(null)

    const formData = new FormData()
    formData.append('file', file)
    formData.append('broker', broker)

    try {
      applyResult(await api('/api/reports/upload', { method: 'POST', body: formData }))
      setUploadBroker(broker)
    } catch (err) {
      setError(err.message)
    } finally {
      setLoading(false)
    }
  }

  async function handleManual(e) {
    e.preventDefault()
    try {
      applyResult(await postJson('/api/reports/transactions', manual))
      setManual({ ...manual, quantity: '', totalEur: '' })
    } catch (err) {
      setError(err.message)
    }
  }

  async function handleDelete(t) {
    const what = t.type === 'SPLIT' ? 'ovaj ručno uneseni split' : 'ovu ručno unesenu transakciju'
    if (!window.confirm('Obrisati ' + what + '?')) return
    try {
      applyResult(await api('/api/reports/transactions/' + t.id, { method: 'DELETE' }))
    } catch (err) {
      setError(err.message)
    }
  }

  async function handleDeleteAll() {
    const n = result?.totalStoredCount ?? 0
    if (!window.confirm('Obrisati SVE spremljene transakcije (' + n + ', svi brokeri) i povijest uploadova? '
        + 'Ovo se ne može poništiti. Za brisanje samo jednog exporta koristi „Poništi“ u povijesti uploadova. '
        + 'Preporuka: prvo napravi backup (scripts/backup-db.sh).')) return
    setError(null)
    try {
      const res = await fetch('/api/reports/transactions', { method: 'DELETE' })
      if (res.ok) {
        setResult(null)
        setFile(null)
      } else {
        setError('Brisanje nije uspjelo.')
      }
    } catch (err) {
      setError('Ne mogu se spojiti na backend: ' + err.message)
    }
  }

  function prefillSplit(action) {
    setSplitPrefill({ broker: uploadBroker ?? broker, ...action })
    setTimeout(() => document.getElementById('split-form')?.scrollIntoView({ behavior: 'smooth' }), 0)
  }

  const transactions = result?.transactions ?? []
  const presentBrokers = [...new Set(transactions.map(t => t.broker))]
  const filteredTransactions = brokerFilter === 'ALL' ? transactions : transactions.filter(t => t.broker === brokerFilter)

  return (
    <div className="page">
      <header>
        <h1>Porez na kapitalnu dobit</h1>
        <p className="subtitle">
          Uploadaj export brokera (Trading212, Revolut, IBKR) ili Strike (Bitcoin) i dobij FIFO obračun,
          poreznu obvezu (12 %, izuzeće nakon 2 godine), dividende i kamate, otvorene pozicije
          i pripremljene podatke za JOPPD.
        </p>
      </header>

      <section className="card">
        <form onSubmit={handleUpload}>
          <select value={broker} onChange={(e) => { setBroker(e.target.value); setFile(null) }}>
            {BROKERS.map(b => <option key={b.value} value={b.value}>{b.label}</option>)}
          </select>
          <input
            key={broker}
            type="file"
            accept={BROKERS.find(b => b.value === broker)?.accept}
            onChange={(e) => setFile(e.target.files?.[0] ?? null)}
          />
          <button type="submit" disabled={!file || loading}>
            {loading ? 'Obrađujem...' : 'Izračunaj porez'}
          </button>
          {result && result.totalStoredCount > 0 && (
            <button type="button" className="danger" onClick={handleDeleteAll}>
              Obriši sve transakcije
            </button>
          )}
        </form>
        <p className="hint">{BROKERS.find(b => b.value === broker)?.hint}</p>
        <p className="hint">
          Napomena: aplikacija ne šalje ništa u ePoreznu automatski — samo priprema brojke
          za JOPPD koje sam prepisuješ ili predaješ knjigovođi/poreznom savjetniku. Podaci
          se trajno spremaju, a redoslijed uploada nije bitan — obračun se svaki put radi
          iznova nad cijelom poviješću. Isti export smiješ uploadati više puta (duplikati se preskaču).
        </p>
      </section>

      <section className="card">
        <h3 className="toggle" onClick={() => setShowManual(v => !v)}>
          {showManual ? '▼' : '▶'} Ručni unos kupnje/prodaje (npr. Bitcoin izvan Strikea ili papir prenesen od drugog brokera)
        </h3>
        {showManual && (
          <form onSubmit={handleManual} className="manual-form">
            <select value={manual.broker} onChange={(e) => setManual({ ...manual, broker: e.target.value })}>
              {BROKERS.map(b => <option key={b.value} value={b.value}>{b.label}</option>)}
            </select>
            <select value={manual.type} onChange={(e) => setManual({ ...manual, type: e.target.value })}>
              <option value="BUY">Kupnja</option>
              <option value="SELL">Prodaja</option>
            </select>
            <input type="datetime-local" required value={manual.dateTime}
                   onChange={(e) => setManual({ ...manual, dateTime: e.target.value })} />
            <input placeholder="Ticker (BTC)" required value={manual.ticker}
                   onChange={(e) => setManual({ ...manual, ticker: e.target.value })} />
            <input type="number" step="any" min="0" placeholder="Količina (npr. 0.015)" required value={manual.quantity}
                   onChange={(e) => setManual({ ...manual, quantity: e.target.value })} />
            <input type="number" step="any" min="0" placeholder="Ukupno EUR (s naknadom)" required value={manual.totalEur}
                   onChange={(e) => setManual({ ...manual, totalEur: e.target.value })} />
            <button type="submit">Dodaj</button>
          </form>
        )}
        {showManual && (
          <p className="hint">
            Iznos je ukupno u EUR: kod kupnje ono što si platio, kod prodaje ono što si primio (uključujući naknade).
            Vrijeme unesi po hrvatskom vremenu. Prijenos BTC-a na cold wallet NE unosiš — nije porezni događaj.
          </p>
        )}
      </section>

      <SplitForm transactions={transactions} prefill={splitPrefill} onResult={applyResult} onError={setError} />

      {initialLoading && <p className="hint">Učitavam spremljeno stanje…</p>}

      {error && <div className="card error">{error}</div>}

      {result && result.parsedTransactionCount > 0 && (
        <div className="card info">
          Uvezeno {result.newlyImportedCount} novih transakcija (od {result.parsedTransactionCount} u
          datoteci — ostatak je već bio spremljen). Ukupno u bazi: {result.totalStoredCount}.
        </div>
      )}

      {result && (
        <>
          {result.warnings?.length > 0 && (
            <section className="card warning">
              <h3>Upozorenja</h3>
              <ul>
                {result.warnings.map((w, i) => <li key={i}>{w}</li>)}
              </ul>
            </section>
          )}

          {result.skippedRows?.length > 0 && (
            <section className="card warning">
              <h3>Karantena — {result.skippedRows.length} redaka nije prepoznato</h3>
              <p className="hint">
                Ovi redci iz zadnjeg uploada izgledaju kao transakcije, ali parser ih nije
                uspio razumjeti — nisu uključeni u obračun. Provjeri ih ručno; ako je riječ o
                stvarnoj kupnji/prodaji, porezna osnovica trenutno je nepotpuna. Split unesi
                gumbom „Unesi split“ (omjer pročitaj kod brokera).
              </p>
              <table className="data-table">
                <thead>
                  <tr><th>Redak #</th><th>Sadržaj</th><th>Razlog</th><th></th></tr>
                </thead>
                <tbody>
                  {result.skippedRows.map((s, i) => (
                    <tr key={i}>
                      <td>{s.rowIndex}</td>
                      <td className="raw">{s.rawContent}</td>
                      <td>{s.reason}</td>
                      <td>
                        {s.corporateAction && (
                          <button type="button" className="small" onClick={() => prefillSplit(s.corporateAction)}>
                            Unesi split
                          </button>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </section>
          )}

          <UploadsCard coverage={result.coverage} uploads={result.uploads} onResult={applyResult} onError={setError} />

          <section className="card">
            <h2>Porezni sažetak po godinama — ukupno (za JOPPD)</h2>
            <p className="hint">
              Ovo je stvarna porezna obveza: zbroj svih dobitaka/gubitaka po godini PREKO svih
              brokera zajedno — Porezna uprava ne razlikuje kod kojeg je brokera dobitak nastao.
              Gubitak se ne prenosi u iduću godinu.
            </p>
            {result.taxYearSummaries.length === 0 && <p>Nema realiziranih prodaja.</p>}
            <div className="year-grid">
              {result.taxYearSummaries.map((y) => (
                <div className="year-box" key={y.year}>
                  <h3>{y.year}.</h3>
                  <table>
                    <tbody>
                      <tr><td>Oporezivi dobici</td><td>{fmtEur(y.totalTaxableGainsEur)}</td></tr>
                      <tr><td>Oporezivi gubici</td><td>{fmtEur(y.totalTaxableLossesEur)}</td></tr>
                      <tr><td>Neto porezna osnovica</td><td>{fmtEur(y.netTaxableBaseEur)}</td></tr>
                      <tr className="highlight"><td>Porez (12%)</td><td>{fmtEur(y.taxDueEur)}</td></tr>
                      <tr><td>Neoporezivi dobitak (&gt;2 god.)</td><td>{fmtEur(y.totalExemptGainEur)}</td></tr>
                    </tbody>
                  </table>
                </div>
              ))}
            </div>
          </section>

          {result.taxYearSummariesByBroker && Object.keys(result.taxYearSummariesByBroker).length > 1 && (
            <section className="card">
              <h2>Raščlamba po brokeru (uvid)</h2>
              <p className="hint">
                FIFO se primjenjuje ODVOJENO po brokeru — kupnja kod jednog brokera se nikad ne
                upari s prodajom kod drugog. Ovo je samo prikaz odakle dolazi koji dio dobiti;
                stvarna porezna obveza je zbroj iznad, ne zbroj ovih brojki (ne zbrajaj ih ručno —
                mogu se preklapati po definiciji izuzeća unutar iste godine).
              </p>
              {Object.entries(result.taxYearSummariesByBroker).map(([brokerName, summaries]) => (
                <div key={brokerName} className="broker-breakdown-box">
                  <h4>{BROKER_LABEL[brokerName] ?? brokerName}</h4>
                  <div className="year-grid">
                    {summaries.map((y) => (
                      <div className="year-box" key={y.year}>
                        <h3>{y.year}.</h3>
                        <table>
                          <tbody>
                            <tr><td>Oporeziva osnovica</td><td>{fmtEur(y.netTaxableBaseEur)}</td></tr>
                            <tr><td>Porez (12%)</td><td>{fmtEur(y.taxDueEur)}</td></tr>
                          </tbody>
                        </table>
                      </div>
                    ))}
                  </div>
                </div>
              ))}
            </section>
          )}

          <CapitalIncomeCard years={result.capitalIncome} />

          <PositionsCard positions={result.openPositions} />

          <section className="card">
            <div className="transactions-header">
              <h2>Priprema za JOPPD</h2>
              <div className="export-buttons">
                <a className="chip" href="/api/reports/export/xlsx">⬇ Excel</a>
                <a className="chip" href="/api/reports/export/pdf">⬇ PDF</a>
              </div>
            </div>
            <p className="hint">Excel i PDF sadrže i dividende i kamate (zaseban list/stranica).</p>
            {result.joppdSummaries.map((j) => (
              <div key={j.year} className="joppd-box">
                <h3>{j.year}. (okvirni rok: {fmtDate(j.rokPlacanja)})</h3>
                <p className="hint">{j.napomena}</p>
                {j.entries.length > 0 && (
                  <table className="data-table">
                    <thead>
                      <tr>
                        <th>Datum prodaje</th><th>Broker</th><th>Ticker</th><th>ISIN</th><th>Kol.</th>
                        <th>Nabavna vrij.</th><th>Prodajna vrij.</th><th>Dobit/gubitak</th>
                      </tr>
                    </thead>
                    <tbody>
                      {j.entries.map((e, i) => (
                        <tr key={i}>
                          <td>{fmtDate(e.sellDate)}</td>
                          <td>{e.broker}</td>
                          <td>{e.ticker}</td>
                          <td>{e.isin}</td>
                          <td>{e.quantity}</td>
                          <td>{fmtEur(e.costBasisEur)}</td>
                          <td>{fmtEur(e.proceedsEur)}</td>
                          <td className={Number(e.gainEur) < 0 ? 'neg' : 'pos'}>{fmtEur(e.gainEur)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                )}
                <p className="totals">
                  Ukupna osnovica: <strong>{fmtEur(j.ukupnaOsnovicaEur)}</strong> &nbsp;|&nbsp;
                  Porez: <strong>{fmtEur(j.ukupanPorezEur)}</strong>
                </p>
              </div>
            ))}
          </section>

          <section className="card">
            <div className="transactions-header">
              <button className="link-btn" onClick={() => setShowTransactions(s => !s)}>
                {showTransactions ? 'Sakrij' : 'Prikaži'} sve učitane transakcije ({result.totalStoredCount})
              </button>
              {presentBrokers.length > 1 && (
                <div className="broker-filter">
                  <button
                    className={brokerFilter === 'ALL' ? 'chip active' : 'chip'}
                    onClick={() => setBrokerFilter('ALL')}
                  >Svi</button>
                  {presentBrokers.map(b => (
                    <button
                      key={b}
                      className={brokerFilter === b ? 'chip active' : 'chip'}
                      onClick={() => setBrokerFilter(b)}
                    >{BROKER_LABEL[b] ?? b}</button>
                  ))}
                </div>
              )}
            </div>
            {showTransactions && (
              <table className="data-table">
                <thead>
                  <tr><th>Datum</th><th>Broker</th><th>Tip</th><th>Ticker</th><th className="num">Kol.</th><th>Cijena</th><th className="num">Ukupno (EUR)</th><th></th></tr>
                </thead>
                <tbody>
                  {filteredTransactions.map((t) => (
                    <tr key={t.id}>
                      <td>{fmtDate(t.dateTime)}</td>
                      <td>{BROKER_LABEL[t.broker] ?? t.broker}</td>
                      <td>{TYPE_LABEL[t.type] ?? t.type}</td>
                      <td title={t.isin || ''}>{t.ticker || t.isin || t.name}</td>
                      <td className="num">
                        {t.type === 'SPLIT' ? `${fmtQty(t.splitNew)} : ${fmtQty(t.splitOld)}` : fmtQty(t.quantity)}
                      </td>
                      <td>{t.pricePerShare ? `${t.pricePerShare} ${t.currency}` : ''}</td>
                      <td className="num" title={t.withholdingTaxEur != null ? `Porez po odbitku: ${fmtEur(t.withholdingTaxEur)}` : ''}>
                        {t.type === 'SPLIT' ? '' : fmtEur(t.totalEur)}
                      </td>
                      <td>
                        {t.externalId?.startsWith('MANUAL:') && (
                          <button type="button" className="small danger-outline" onClick={() => handleDelete(t)} title="Obriši ručni unos">✕</button>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </section>
        </>
      )}
    </div>
  )
}
