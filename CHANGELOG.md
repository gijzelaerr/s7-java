# Changelog

## Unreleased

## 0.1.0 (2026-12-21)

First release: a pure Java port of python-snap7.

- `Client`: area, multi-variable and optimized reads and writes, SZL, CPU state and control, clock, block
  lists and information, upload, download and deletion, routed connections, session passwords,
  auto-reconnect, heartbeat and rate limiting, the force table, and the typed `dbRead*`/`dbWrite*` helpers.
- Typed values (`Util`), tag addresses in PLC4X and nodeS7 syntax (`Tags`, `readTag`, `writeTag`, `readTags`,
  CSV, JSON and TIA Portal XML tag tables) and DB specifications (`Db`).
- `Logo`, `Partner` (BSEND/USEND), `Ppi` (S7-200), `Discovery` (PROFINET DCP) and the `Server` emulator.
- The `s7-cli` command-line tool and a decoder oracle that passes all 56 kinds of the s7-lean conformance
  corpus.
