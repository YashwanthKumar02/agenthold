# Changelog

Versions follow [Semantic Versioning](https://semver.org).

## Unreleased

### Added
- One command starts a complete demo: `docker compose -f demo.yaml up --build`.
- Postgres can carry the work by itself. Kafka is now optional.
- Apache 2.0 licence.

### Changed
- `agenthold.queue` is `postgres` by default. Set it to `kafka` to keep using Kafka.
