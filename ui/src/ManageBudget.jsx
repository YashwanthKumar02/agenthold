import { useEffect, useRef, useState } from 'react'
import { api, json, minor, minorUnitsIn, money } from './lib.js'

const TRIAL_DAYS = 30
let nextKey = 0
const row = (rule = {}) => ({ key: nextKey++, agent: '', action: '', maxAmount: '', dailyLimit: '', ...rule })

export function ManageBudget({ budget, onChange }) {
  const { currency } = budget
  const path = `/api/budgets/${budget.id}`
  const [rows, setRows] = useState(null)
  const [agents, setAgents] = useState([])
  const [trial, setTrial] = useState(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const [closing, setClosing] = useState(false)
  const topUpKey = useRef(null)
  const panel = useRef(null)

  useEffect(() => {
    panel.current.scrollIntoView({ block: 'nearest' })
    Promise.all([json(`${path}/rules`), json('/api/agents')])
      .then(([rules, names]) => {
        const major = (amount) => (amount === null ? '' : String(amount / minorUnitsIn(currency)))
        setRows(
          rules.map((r) =>
            row({
              agent: r.agent ?? '',
              action: r.action ?? '',
              maxAmount: major(r.maxAmount),
              dailyLimit: major(r.dailyLimit),
            }),
          ),
        )
        setAgents(names)
      })
      .catch((e) => setMessage(`Could not load the rules: ${e.message}`))
  }, [path, currency])

  async function run(work) {
    setBusy(true)
    setMessage('')
    try {
      setMessage(await work())
    } catch (e) {
      setMessage(`Not done: ${e.message}`)
    }
    setBusy(false)
  }

  function change(changed) {
    setRows(changed)
    setTrial(null)
    setMessage('')
  }

  const rules = () =>
    rows.map((r) => ({
      agent: r.agent.trim() || null,
      action: r.action.trim() || null,
      maxAmount: r.maxAmount === '' ? null : minor(r.maxAmount, currency),
      dailyLimit: r.dailyLimit === '' ? null : minor(r.dailyLimit, currency),
    }))

  function submitRules(event) {
    event.preventDefault()
    const trying = event.nativeEvent.submitter?.value === 'try'
    run(async () => {
      if (trying) {
        setTrial(await (await api(`${path}/rules/trial`, 'POST', { rules: rules(), days: TRIAL_DAYS })).json())
        return ''
      }
      await api(`${path}/rules`, 'PUT', { rules: rules() })
      setTrial(null)
      await onChange()
      return rows.length ? 'Rules saved. They apply to new requests.' : 'Rules saved. No agent can use this budget now.'
    })
  }

  function topUp(event) {
    event.preventDefault()
    const form = event.currentTarget
    const amount = minor(new FormData(form).get('amount'), currency)
    run(async () => {
      // The same key until it works, so a retry after a lost answer cannot add the money twice.
      topUpKey.current ??= crypto.randomUUID()
      await api(`${path}/top-up`, 'POST', { amount }, { 'Idempotency-Key': topUpKey.current })
      topUpKey.current = null
      form.reset()
      await onChange()
      return `Added ${money(amount, currency)}.`
    })
  }

  const close = () =>
    run(async () => {
      await api(`${path}/close`, 'POST')
      await onChange()
      return ''
    })

  const why = ({ reason, limit }) =>
    ({
      NO_RULE: 'no rule allows it',
      OVER_MAX_AMOUNT: `over ${money(limit, currency)} at once`,
      OVER_DAILY_LIMIT: `over ${money(limit, currency)} in 24 hours`,
    })[reason]

  const step = 1 / minorUnitsIn(currency)
  const field = (r, name, label, props) => (
    <label>
      {label}
      <input
        value={r[name]}
        onChange={(e) => change(rows.map((other) => (other === r ? { ...r, [name]: e.target.value } : other)))}
        {...props}
      />
    </label>
  )
  const amountField = { type: 'number', min: step, step, placeholder: 'No limit' }

  return (
    <div className="manage" ref={panel}>
      <h2>Rules for {budget.name}</h2>
      <p className="empty">
        A request needs a rule that matches it, and must respect the limits of every rule that does. Amounts are in{' '}
        {currency}.
      </p>
      <datalist id="agents">
        {agents.map((name) => (
          <option key={name} value={name} />
        ))}
      </datalist>
      {rows && (
        <form className="rules" onSubmit={submitRules}>
          {rows.length === 0 && <p>No rules, so no agent can use this budget.</p>}
          {rows.map((r, i) => (
            <fieldset key={r.key}>
              <legend>Rule {i + 1}</legend>
              {field(r, 'agent', 'Agent', { list: 'agents', placeholder: 'Any agent', maxLength: 200 })}
              {field(r, 'action', 'Action', { placeholder: 'Any action', maxLength: 200 })}
              {field(r, 'maxAmount', 'Most at once', amountField)}
              {field(r, 'dailyLimit', 'Most in 24 hours, per agent', amountField)}
              <button
                type="button"
                className="plain"
                aria-label={`Remove rule ${i + 1}`}
                onClick={() => change(rows.filter((other) => other !== r))}
              >
                Remove
              </button>
            </fieldset>
          ))}
          <div className="actions">
            <button type="button" className="plain" onClick={() => change([...rows, row()])}>
              Add a rule
            </button>
            <button className="plain" value="try" disabled={busy}>
              Try on the last {TRIAL_DAYS} days
            </button>
            <button value="save" disabled={busy}>
              Save rules
            </button>
          </div>
        </form>
      )}
      <div role="status">
        {message && <p>{message}</p>}
        {trial && (
          <>
            <p>
              {trial.checked === 0
                ? `There were no requests in the last ${TRIAL_DAYS} days to try these rules on.`
                : trial.blocked === 0
                  ? `These rules would have allowed all ${trial.checked} past requests.`
                  : `These rules would have blocked ${trial.blocked} of ${trial.checked} past requests, worth ${money(trial.blockedAmount, currency)}.`}{' '}
              Nothing is saved yet.
            </p>
            {!trial.complete && <p>There were too many requests, so only the newest were tried.</p>}
          </>
        )}
      </div>
      {trial?.blocked > 0 && (
        <ul className="blocked">
          {trial.examples.map((b) => (
            <li key={b.holdId}>
              {money(b.amount, currency)} {b.action} on {b.target} by {b.agentId}: {why(b.refusal)}
            </li>
          ))}
          {trial.blocked > trial.examples.length && <li>And {trial.blocked - trial.examples.length} older ones.</li>}
        </ul>
      )}
      <form onSubmit={topUp}>
        <label>
          Add money, in {currency}
          <input
            name="amount"
            type="number"
            min={step}
            step={step}
            required
            onChange={() => (topUpKey.current = null)}
          />
        </label>
        <button disabled={busy}>Top up</button>
      </form>
      {closing ? (
        <div className="close">
          <p>Close {budget.name} for good? New requests will be refused. Existing ones can still finish.</p>
          <div className="actions">
            <button disabled={busy} onClick={close}>
              Close for good
            </button>
            <button className="plain" onClick={() => setClosing(false)}>
              Keep it open
            </button>
          </div>
        </div>
      ) : (
        <button className="plain close" onClick={() => setClosing(true)}>
          Close this budget
        </button>
      )}
    </div>
  )
}
