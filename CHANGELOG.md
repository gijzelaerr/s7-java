# Changelog

## Unreleased

- Reading is up to 3 times as fast on an S7-1200 or S7-1500, for reads that take several requests: long reads now also
  send several requests at once, up to the number the PLC grants (an S7-1215C and an S7-1512SP: 3) and at most
  `setMaxParallel` (8). Before, only multi-variable reads did, by a number guessed from the PDU length, and they lost a
  millisecond waiting for the replies. The client asks for a PDU length of 960 instead of 480, which halves the
  requests of a long read or write on an S7-1500. Writes still go one at a time.
- Breaking: operations without a result return `void` (`CompletableFuture<Void>` for the `as*` calls) instead of an
  `int` that was always 0.
- Breaking: `readTag`, `dbReadArray` and the new `Db.Row.get(key, type)` take the Java type you expect
  (`client.readTag("DB1:10:INT", Integer.class)`) and refuse a value of another type; `readTagArray` reads an array
  tag. `readTags` takes a `List<Tag>`; `Tags.parseTag` makes a tag of an address.
- Breaking: `getCpuState` and `Szl.cpuState` return the enum `CpuState` instead of a string, and the server's
  `getCpuState` and `setCpuState` take it instead of a number.
- Breaking: timeouts, delays and durations are `java.time.Duration`: `setAutoReconnect`, `setHeartbeatInterval`,
  `connectRouted`, `waitAsCompletion`, `getExecTime`, `OperationListener`, `Partner`, `Discovery` and
  `Server.setIdleTimeout`. `setConnectTimeout` (5 seconds before) and `setReceiveTimeout` are new. `compress` and
  `copyRamToRom` now wait for the timeout they are given; before, they ignored it.
- Breaking: `mbWrite`, `ebWrite`, `tmWrite` and `ctWrite` have no `size` argument: they write all the data. `mbWrite`
  and `ebWrite` cut longer data off without an error before.
- Breaking: classes name their getters `getX()` or `isX()`; records and enums keep `x()`. `Client`: `isConnected`,
  `isUseOptimizer`, `getMaxParallel`, `getHost`; `Partner` and `Ppi.Client`: `getPduLength`; `RateLimiter`:
  `isEnabled`, `getRate`; `Db`: `getDbNumber`, `getData`.
- Breaking: `S7Exception.errorCode()` is now `getErrorCode()`, an `OptionalInt`, and every refusal by the PLC sets it;
  before, a refused item (such as a missing DB) had no code.
- Breaking: s7-cli is no longer in the library's jar but in `s7-<version>-cli.jar` (classifier `cli`), which runs with
  `java -jar`. The conformance oracle moved to the tests. `ServerJobs`, `PartnerFrames` and the connection handling of
  `IsoTcpConnection` are internal; `PartnerFrames.Received` is now `Partner.Received`.
- `setMaxParallel` is kept when the client connects; before, connecting replaced it.
- The client's timeout bounds a whole reply. Before, every byte or fragment that arrived restarted it, so a PLC that
  trickled its reply could hold a call for minutes.
- A connection that fails closes its socket at once; before, it stayed open until the garbage collector ran.
- After `connectRouted`, an automatic reconnect goes to the routed CPU again. Before, it connected to the gateway
  itself, so later reads and writes reached the wrong CPU.
- With a heartbeat, a request that overlapped a heartbeat probe could take its own reply for a stale one, time out and
  drop the connection.
- The client reassembles a PDU that the PLC splits over several COTP data TPDUs; before, it refused the first part.
- A timeout or an error reply during an optimized parallel read no longer leaves replies behind for later requests.
- A block list or SZL whose further fragments fail, or that has more than 100 of them, is an error; before, it was
  returned cut short.
- `connect` refuses a rack above 7 or a slot above 31, and closes a connection that is still open.
- `Partner.bSend` closes the connection when an acknowledgement does not arrive in time.
- Server: `stop` no longer waits for a client held up by `lockArea`, and a failed accept no longer ends the server.
- Breaking: `Client.readForceTable` and `Client.ForceEntry` are gone. SZL 0x0025 is not a force table: Siemens
  defines it as the assignment of process image partitions to OBs, with 4-byte records, and no S7 CPU reports
  forced bits through an SZL. `Client.readProcessImagePartitions()` (SZL 0x0025), `readProcessImagePartitions(ob)`
  (SZL 0x0225) and `Szl.processImagePartitions` read it as python-snap7's `read_process_image_partitions` does, and
  throw `S7ProtocolException` when the CPU refuses it, as S7-1200 and S7-1500 CPUs do.
- Native Snap7 features: asynchronous calls (`asDbRead` and the other `as*` methods return a `CompletableFuture`;
  `asJob` for any other operation; `setAsCallback`, `checkAsCompletion`, `waitAsCompletion`).
- `getPgBlockInfo` (and the new static `Client.pgBlockInfo`) reads native Snap7's `Cli_GetPgBlockInfo` layout: the
  header's flags, language, sub-block type, dates, local data and SBB lengths and the footer's author, family and
  name. It now throws `S7ProtocolException` for bytes that are not a whole block, where it returned zeros before.
- Server: Snap7's event set and queue (`setEventsCallback`, `setReadEventsCallback`, `pickEvent`, `clearEvents`,
  `Event.text`), event and log masks (`getMask`, `setMask`), `lockArea`/`unlockArea`, `setRwAreaCallback` and
  `setMaxClients`.
- Server: SZL 0x0000 lists its IDs with the SZL header and SZL 0x00A0 returns one diagnostic buffer entry, as
  native Snap7's client expects.
- Server: an uploaded block ends with Snap7's 56-byte footer, so Snap7's `Cli_GetPgBlockInfo` and `Cli_Download`
  accept it, and a downloaded block (header, MC7 code, footer) stores its MC7 code, so an upload downloads back.
  A download of plain bytes is stored as before.
- `Client.upload` returns the MC7 code the block header declares; `Client.readSzlList` returns the SZL IDs without
  the SZL header, as python-snap7 does.
- `integration/snap7_compat.py` (in CI) runs native Snap7's client against the Java server and s7-cli against
  Snap7's server.
- `Tags.renderPlc4x` keeps the number of elements of a BOOL array. `DB1.DBX9.4:BOOL[6]` was written as
  `DB1.DBX9.4:BOOL`, which reads back as a single bit.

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
