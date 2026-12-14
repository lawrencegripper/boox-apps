# Contributing

This is a small personal project. Bug reports and focused PRs are welcome; for anything larger, open an issue first so we can agree on the shape.

- Run `make test-hub` and `make test-iroh` for hub changes, and `cargo clippy` in `rust/`.
- App changes: say which Boox model and firmware you tested on. Screenshots (`make screenshot`) help for anything visual.
- Keep the hub's HTTP contract (`/docs`, `/events`, `/messages`, ...) backwards compatible; tablets update less often than hubs.
- Never commit `android/debug.keystore`, `.build-host`, or anything from `~/.cache/reader/`.
