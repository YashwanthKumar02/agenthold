import { useEffect, useState } from 'react'
import { json, money, time } from './lib.js'

const STATE = {
  AWAITING_APPROVAL: 'waiting for approval',
  AUTHORIZED: 'allowed, not run yet',
  CAPTURE_PENDING: 'about to run',
  CAPTURE_UNKNOWN: 'result not known yet',
  CAPTURED: 'done',
  REVERSAL_FAILED: 'done, could not be undone',
}

/** What a person needs to decide: the agent's reason, the payment, and what happened to it before. */
export function RequestDetails({ hold, currency }) {
  const [context, setContext] = useState(null)
  const [error, setError] = useState('')

  useEffect(() => {
    json(`/api/holds/${hold.id}/context`).then(setContext, (e) => setError(e.message))
  }, [hold.id])

  const payment = context?.payment
  return (
    <div className="details">
      {hold.reason ? (
        <p>
          The agent&apos;s reason: <q>{hold.reason}</q>
        </p>
      ) : (
        <p>The agent gave no reason.</p>
      )}
      {error && <p role="alert">Could not load the earlier requests: {error}</p>}
      {context?.paymentUnavailable && (
        <p role="alert">Could not load the payment, so check it with your provider before you decide.</p>
      )}
      {payment && (
        <p>
          Payment of {money(payment.amount, payment.currency)} on {time(payment.createdAt)}
          {payment.description && `, ${payment.description}`}.{' '}
          {payment.refunded > 0 ? `${money(payment.refunded, payment.currency)} of it is already refunded.` : 'Nothing is refunded yet.'}
        </p>
      )}
      {context?.earlier.length > 0 ? (
        <>
          <p>Earlier on {hold.target}, through AgentHold:</p>
          <ul>
            {context.earlier.map((e) => (
              <li key={e.id}>
                {currency(e.budgetId) ? money(e.amount, currency(e.budgetId)) : 'An'} {e.action} by {e.agentId}, {time(e.createdAt)}:{' '}
                {STATE[e.status] ?? 'being undone'}
              </li>
            ))}
          </ul>
        </>
      ) : (
        context && <p>Nothing earlier on {hold.target} through AgentHold.</p>
      )}
    </div>
  )
}
