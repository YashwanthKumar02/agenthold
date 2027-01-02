import { useCallback, useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { History } from './History.jsx'
import { api, json, minor, money, time } from './lib.js'
import { ManageBudget } from './ManageBudget.jsx'
import { RequestDetails } from './RequestDetails.jsx'
import './style.css'


// Alerts link to one request.
const linked = new URLSearchParams(location.search).get('hold')

const DECIDED = { DENIED: 'was denied', VOIDED: 'was cancelled', EXPIRED: 'expired before anyone decided' }

let shown = false
function showOnce(element) {
  if (element && !shown) {
    shown = true
    element.scrollIntoView({ block: 'center' })
  }
}

/** Says what became of the request that an alert linked to, when it no longer waits. */
function LinkedRequest() {
  const [text, setText] = useState('')
  useEffect(() => {
    json(`/api/holds/${encodeURIComponent(linked)}`).then(
      (hold) =>
        setText(
          `The ${hold.action} on ${hold.target} ${DECIDED[hold.status] ?? 'was approved'}` +
            (hold.decidedBy ? `. ${hold.decidedBy} decided on ${time(hold.decidedAt)}.` : '.'),
        ),
      (e) => setText(`Could not open the request from your link: ${e.message}`),
    )
  }, [])
  return <p className="linked">{text}</p>
}

function App() {
  const [data, setData] = useState(null)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [busy, setBusy] = useState(null)
  const [managed, setManaged] = useState(null)
  // Goes up with each change made here, so that the history shows it.
  const [changes, setChanges] = useState(0)

  const load = useCallback(async () => {
    try {
      const me = await json('/api/me')
      const approver = me.roles.includes('approver')
      const [budgets, holds, queued, mismatches] = await Promise.all([
        json('/api/budgets'),
        approver ? json('/api/holds?status=AWAITING_APPROVAL') : [],
        approver ? json('/api/holds?status=CAPTURE_PENDING') : [],
        approver ? json('/api/mismatches') : [],
      ])
      // Only the ones still in their undo window.
      const stoppable = queued.filter((hold) => new Date(hold.runAt) > new Date())
      setData({ me, approver, budgets, holds, stoppable, mismatches })
      setError('')
    } catch (e) {
      setError(`Could not refresh: ${e.message}`)
    }
  }, [])

  useEffect(() => {
    load()
    const timer = setInterval(load, 5000)
    return () => clearInterval(timer)
  }, [load])

  async function changed() {
    await load()
    setChanges((n) => n + 1)
  }

  async function decide(hold, decision, label) {
    setBusy(hold.id)
    setNotice('')
    try {
      await api(`/api/holds/${hold.id}/${decision}`, 'POST')
      setNotice(`${label} ${hold.action} on ${hold.target}.`)
    } catch (e) {
      setNotice(`Not saved: ${e.message}`)
    }
    await changed()
    setBusy(null)
  }

  async function createBudget(event) {
    event.preventDefault()
    const form = event.currentTarget
    const { name, currency, amount, approvalAbove } = Object.fromEntries(new FormData(form))
    setNotice('')
    try {
      const created = await api('/api/budgets', 'POST', {
        name,
        currency,
        amount: minor(amount, currency),
        approvalAbove: minor(approvalAbove, currency),
        rules: [],
      })
      form.reset()
      setManaged((await created.json()).id)
      setNotice(`Created the ${name} budget. Add a rule below so that agents can use it.`)
    } catch (e) {
      setNotice(`Budget not created: ${e.message}`)
    }
    await changed()
  }

  async function signOut() {
    try {
      location.assign(await (await api('/logout', 'POST')).text())
    } catch (e) {
      setNotice(`Could not sign out: ${e.message}`)
    }
  }

  const admin = data?.me.roles.includes('admin')
  const managedBudget = admin && data.budgets.find((b) => b.id === managed && !b.closed)

  return (
    <>
      <header>
        <strong>AgentHold</strong>
        {data && (
          <span>
            {data.me.name}, {data.me.tenantId}
          </span>
        )}
        <button className="plain" onClick={signOut}>
          Sign out
        </button>
      </header>
      <main>
        <p role="status">{notice}</p>
        {error && <p role="alert">{error}</p>}
        {!data && !error && <p>Loading</p>}
        {data?.approver && <h1>Waiting for approval</h1>}
        {linked && data?.approver && !data.holds.some((h) => h.id === linked) && <LinkedRequest key={changes} />}
        {data?.approver && data.holds.length === 0 && <p className="empty">Nothing is waiting. New requests appear here.</p>}
        <ul className="holds">
          {data?.holds.map((hold) => {
            const budget = data.budgets.find((b) => b.id === hold.budgetId)
            const show = (amount) => (budget ? money(amount, budget.currency) : amount)
            return (
              <li
                key={hold.id}
                className={hold.id === linked ? 'linked' : undefined}
                ref={hold.id === linked ? showOnce : undefined}
              >
                <p className="amount">{show(hold.amount)}</p>
                <div className="what">
                  <h2>
                    {hold.action} on {hold.target}
                  </h2>
                  <p>
                    {hold.agentId} asked on {time(hold.createdAt)}. Expires {time(hold.expiresAt)}.
                  </p>
                  {budget && (
                    <p>
                      {budget.name} budget: {show(budget.available)} left with this set aside
                    </p>
                  )}
                  <RequestDetails
                    hold={hold}
                    currency={(id) => data.budgets.find((b) => b.id === id)?.currency}
                  />
                </div>
                <div className="actions">
                  <button disabled={busy !== null} onClick={() => decide(hold, 'approve', 'Approved')}>
                    Approve
                  </button>
                  <button className="plain" disabled={busy !== null} onClick={() => decide(hold, 'deny', 'Denied')}>
                    Deny
                  </button>
                </div>
              </li>
            )
          })}
        </ul>
        {data?.stoppable.length > 0 && (
          <section>
            <h1>About to run</h1>
            <p>These cannot be taken back once they run.</p>
            <ul className="holds">
              {data.stoppable.map((hold) => {
                const budget = data.budgets.find((b) => b.id === hold.budgetId)
                return (
                  <li key={hold.id}>
                    <p className="amount">{budget ? money(hold.amount, budget.currency) : hold.amount}</p>
                    <div className="what">
                      <h2>
                        {hold.action} on {hold.target}
                      </h2>
                      <p>
                        {hold.agentId} started this. It runs at {new Date(hold.runAt).toLocaleTimeString()}.
                      </p>
                    </div>
                    <div className="actions">
                      <button disabled={busy !== null} onClick={() => decide(hold, 'undo', 'Stopped')}>
                        Stop
                      </button>
                    </div>
                  </li>
                )
              })}
            </ul>
          </section>
        )}
        {data?.mismatches.length > 0 && (
          <section>
            <h1>Records that do not match the provider</h1>
            <ul className="mismatches">
              {data.mismatches.map((m) => (
                <li key={m.holdId + m.detail}>
                  <code>{m.holdId}</code>
                  <p>{m.detail}</p>
                </li>
              ))}
            </ul>
          </section>
        )}
        {data && (
          <section>
            <h1>Budgets</h1>
            {data.budgets.length === 0 ? (
              <p className="empty">No budgets yet.</p>
            ) : (
              <div className="scroll">
                <table>
                  <thead>
                    <tr>
                      <th>Name</th>
                      <th>Available</th>
                      <th>Held</th>
                      <th>Spent</th>
                      <th>Approval above</th>
                      {admin && <td />}
                    </tr>
                  </thead>
                  <tbody>
                    {data.budgets.map((b) => (
                      <tr key={b.id}>
                        <th scope="row">{b.name}</th>
                        {[b.available, b.held, b.spent, b.approvalAbove].map((amount, i) => (
                          <td key={i}>{money(amount, b.currency)}</td>
                        ))}
                        {admin && (
                          <td className="manager">
                            {b.closed ? (
                              'Closed'
                            ) : (
                              <button
                                className="plain"
                                aria-label={`Manage ${b.name}`}
                                aria-expanded={managed === b.id}
                                onClick={() => setManaged(managed === b.id ? null : b.id)}
                              >
                                Manage
                              </button>
                            )}
                          </td>
                        )}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
            {managedBudget && <ManageBudget key={managed} budget={managedBudget} onChange={changed} />}
            {admin && (
              <form onSubmit={createBudget}>
                <h2>New budget</h2>
                <label>
                  Name
                  <input name="name" required maxLength="200" />
                </label>
                <label>
                  Currency
                  <select name="currency" defaultValue="INR">
                    {Intl.supportedValuesOf('currency').map((code) => (
                      <option key={code}>{code}</option>
                    ))}
                  </select>
                </label>
                <label>
                  Amount
                  <input name="amount" type="number" min="0.01" step="0.01" required />
                </label>
                <label>
                  Needs approval above
                  <input name="approvalAbove" type="number" min="0" step="0.01" required />
                </label>
                <button>Create budget</button>
              </form>
            )}
          </section>
        )}
        {(data?.approver || admin) && <History budgets={data.budgets} changes={changes} />}
      </main>
    </>
  )
}

createRoot(document.getElementById('root')).render(<App />)
