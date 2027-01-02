import { useCallback, useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { api, json, minor, money } from './lib.js'
import { ManageBudget } from './ManageBudget.jsx'
import './style.css'

const time = (value) => new Date(value).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })

function App() {
  const [data, setData] = useState(null)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [busy, setBusy] = useState(null)
  const [managed, setManaged] = useState(null)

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

  async function decide(hold, decision, label) {
    setBusy(hold.id)
    setNotice('')
    try {
      await api(`/api/holds/${hold.id}/${decision}`, 'POST')
      setNotice(`${label} ${hold.action} on ${hold.target}.`)
    } catch (e) {
      setNotice(`Not saved: ${e.message}`)
    }
    await load()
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
    await load()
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
        {data?.approver && data.holds.length === 0 && <p className="empty">Nothing is waiting. New requests appear here.</p>}
        <ul className="holds">
          {data?.holds.map((hold) => {
            const budget = data.budgets.find((b) => b.id === hold.budgetId)
            const show = (amount) => (budget ? money(amount, budget.currency) : amount)
            return (
              <li key={hold.id}>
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
            {managedBudget && <ManageBudget key={managed} budget={managedBudget} onChange={load} />}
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
      </main>
    </>
  )
}

createRoot(document.getElementById('root')).render(<App />)
