# Changelog

Versions follow [Semantic Versioning](https://semver.org).

## 0.4.0 - 2027-01-02

### Added
- Rules for each budget: which agents can use it, for which actions, and how much at once and in 24 hours.
- Try rules on past requests before saving them, to see what they would have blocked.
- Top up and close budgets.

### Changed
- `POST /api/budgets` needs `rules`. An empty list lets no agent in. Budgets made before this version stay open to
  every agent in their tenant.
- Agents see only the open budgets they can use.

## 0.3.0 - 2027-01-02

The first tagged release.

### Added
- One command starts a complete demo: `docker compose -f demo.yaml up --build`.
- Postgres can carry the work by itself. Kafka is now optional.
- Apache 2.0 licence.
- Stripe refunds in test mode, with signed webhooks. Unknown results are settled from Stripe's own records.
- Actions that cannot be reversed, such as Stripe refunds, wait for an undo window before they run. Approvers can
  stop them from the page.
- A `Connector` interface for adding other providers.

### Changed
- `agenthold.queue` is `postgres` by default. Set it to `kafka` to keep using Kafka.
