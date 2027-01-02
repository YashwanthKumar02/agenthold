# Changelog

Versions follow [Semantic Versioning](https://semver.org).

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
