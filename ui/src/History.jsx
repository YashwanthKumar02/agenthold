import { useEffect, useState } from 'react'
import { json, money, time } from './lib.js'

const PAGE = 50
const EVENT = {
  ALLOWED: 'asked, and the rules allowed it',
  REQUESTED: 'asked for approval',
  APPROVED: 'approved',
  DENIED: 'denied',
  VOIDED: 'cancelled',
  EXPIRED: 'let it expire',
  CAPTURE_PENDING: 'started',
  CAPTURED: 'confirmed it is done',
  FAILED: 'recorded that it failed',
  UNDO_REQUESTED: 'asked to undo',
  REVERSAL_PENDING: 'started undoing',
  REVERSED: 'confirmed it is undone',
  REVERSAL_FAILED: 'recorded that undoing failed',
  BUDGET_CREATED: 'created the budget',
  RULES_CHANGED: 'changed the rules',
  TOPPED_UP: 'added money',
  BUDGET_CLOSED: 'closed the budget',
}

export function History({ budgets, changes }) {
  const [text, setText] = useState('')
  const [query, setQuery] = useState('')
  const [entries, setEntries] = useState(null)
  const [more, setMore] = useState(false)
  const [message, setMessage] = useState('')
  const [check, setCheck] = useState(null)
  const [checking, setChecking] = useState(false)
  const q = encodeURIComponent(query)

  useEffect(() => {
    let current = true
    json(`/api/history?q=${q}`).then(
      (found) => {
        if (!current) return
        setEntries(found)
        setMore(found.length === PAGE)
        setMessage('')
      },
      (e) => current && setMessage(`Could not load the history: ${e.message}`),
    )
    return () => {
      current = false
    }
  }, [q, changes])

  async function older() {
    try {
      const found = await json(`/api/history?q=${q}&before=${entries.at(-1).id}`)
      setEntries([...entries, ...found])
      setMore(found.length === PAGE)
    } catch (e) {
      setMessage(`Could not load more: ${e.message}`)
    }
  }

  async function verify() {
    setChecking(true)
    setCheck(null)
    setMessage('')
    try {
      setCheck(await json('/api/history/check'))
    } catch (e) {
      setMessage(`Could not check: ${e.message}`)
    }
    setChecking(false)
  }

  function search(event) {
    event.preventDefault()
    setQuery(text)
  }

  return (
    <section>
      <h1>History</h1>
      <form className="search" role="search" onSubmit={search}>
        <label>
          Search by person, agent, payment or reason
          <input type="search" value={text} onChange={(e) => setText(e.target.value)} />
        </label>
        <div className="actions">
          <button>Search</button>
          <a className="button" href={`/api/history/export?q=${q}`} download>
            Download{query && ' these'}
          </a>
          <button type="button" className="plain" disabled={checking} onClick={verify}>
            Check for edits
          </button>
        </div>
      </form>
      <div role="status">
        {message && <p>{message}</p>}
        {check?.problems.length === 0 && <p>Checked {check.entries} entries. None were edited or removed.</p>}
        {check?.problems.map((p) => (
          <p key={p.budgetId}>
            {p.budget}: {p.detail}. Entries after this point cannot be trusted.
          </p>
        ))}
      </div>
      {entries?.length === 0 && <p className="empty">{query ? 'Nothing matches.' : 'Nothing has happened yet.'}</p>}
      <ul className="history">
        {entries?.map((e) => {
          const budget = budgets.find((b) => b.id === e.budgetId)
          return (
            <li key={e.id}>
              <time dateTime={e.createdAt}>{time(e.createdAt)}</time>
              <div>
                <p>
                  <strong>{e.actor ?? 'AgentHold'}</strong> {EVENT[e.event] ?? e.event}
                  {e.target && `: ${e.action} on ${e.target}`}
                  {e.amount !== null && budget && `, ${money(e.amount, budget.currency)}`}
                </p>
                <p className="empty">
                  {budget?.name ?? 'Another budget'}
                  {e.detail && `. ${e.detail}`}
                </p>
              </div>
            </li>
          )
        })}
      </ul>
      {more && (
        <button className="plain" onClick={older}>
          Show older
        </button>
      )}
    </section>
  )
}
