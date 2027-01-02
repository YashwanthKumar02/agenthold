#!/bin/sh
# A scripted stand-in for an AI agent: one small refund that runs at once, and one that needs a person.
set -eu

token() {
  curl -sf http://localhost:8180/realms/agenthold/protocol/openid-connect/token \
    -d grant_type=client_credentials -d "client_id=$1" -d "client_secret=$2" |
    sed 's/.*"access_token":"\([^"]*\)".*/\1/'
}
api() { # method, path, then any curl options
  method=$1 path=$2
  shift 2
  curl -sS --fail-with-body -X "$method" "http://localhost:8080$path" \
    -H "Authorization: Bearer $agent" -H 'Content-Type: application/json' "$@"
}
field() { sed "s/.*\"$1\":\"\([^\"]*\)\".*/\1/"; }
status() { api GET "/api/holds/$1" | field status; }
refund() { # order, amount in paise, reason
  api POST /api/holds -H "Idempotency-Key: $run-$1" \
    -d "{\"budgetId\":\"$budget\",\"taskId\":\"$run\",\"action\":\"refund\",\"target\":\"$1\",\"amount\":$2,\"reason\":\"$3\"}" | field id
}
settle() { # hold
  api POST "/api/holds/$1/capture" >/dev/null
  for _ in $(seq 30); do
    now=$(status "$1")
    case $now in
      CAPTURED) return ;;
      CAPTURE_*) sleep 1 ;;
      *) break ;;
    esac
  done
  echo "Agent: expected the refund to finish, but it is $now" >&2
  exit 1
}

curl -sf --retry 90 --retry-delay 1 --retry-all-errors http://localhost:8081/actuator/health/readiness >/dev/null 2>&1
run="demo-$(date +%s)"
agent=$(token demo-setup dev-only-setup-secret)
budget=$(api POST /api/budgets \
  -d '{"name":"Customer refunds","currency":"INR","amount":1000000,"approvalAbove":100000,
       "rules":[{"agent":"service-account-support-agent","action":"refund","maxAmount":500000,"dailyLimit":800000}]}' | field id)

agent=$(token support-agent dev-only-agent-secret)
small=$(refund order-1041 45000 "One of two mugs arrived cracked.")
settle "$small"
echo "Agent: refunded INR 450.00 on order-1041. It was under the limit, so nobody had to approve it."

refused=$(refund order-1043 600000 "The customer asked for more than the order was worth." 2>/dev/null || true)
case $refused in
  *"at most 500000 at once"*) echo "Agent: INR 6,000.00 on order-1043 was refused. The budget's rules allow INR 5,000.00 at once." ;;
  *) echo "Agent: expected the rules to refuse the refund, but got $refused" >&2; exit 1 ;;
esac

large=$(refund order-1042 250000 "The lamp arrived broken, and the customer sent a photo. They want a refund, not a new one.")
[ "$(status "$large")" = AWAITING_APPROVAL ] || { echo "Agent: the large refund did not wait for a person" >&2; exit 1; }
echo "Agent: INR 2,500.00 on order-1042 needs a person."
for _ in $(seq 30); do
  curl -s http://mailpit:8025/api/v1/messages | grep -q "$large\|order-1042" && mailed=yes && break
  sleep 1
done
[ "${mailed:-}" = yes ] || { echo "Agent: no email about it was sent" >&2; exit 1; }
echo "       Open the email at http://localhost:8025 and follow its link, or open http://localhost:8080."
echo "       Sign in as asha with the password dev-only, and decide."
[ "$WAIT_FOR_APPROVAL" = yes ] || exit 0

for _ in $(seq 240); do # the agent's token lasts five minutes
  now=$(status "$large")
  [ "$now" = AWAITING_APPROVAL ] || break
  sleep 1
done
case $now in
  AUTHORIZED) settle "$large" && echo "Agent: approved, and refunded." ;;
  DENIED) echo "Agent: denied, so the money went back to the budget." ;;
  *) echo "Agent: stopped waiting. You can still decide, but nobody will run the refund." ;;
esac
