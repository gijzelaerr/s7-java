# s7-java

[![CI](https://github.com/gijzelaerr/s7-java/actions/workflows/ci.yml/badge.svg)](https://github.com/gijzelaerr/s7-java/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

A pure-Java implementation of the classic Siemens S7 protocol (S7-300/400, and PUT/GET access on
S7-1200/1500), ported from [python-snap7](https://github.com/gijzelaerr/python-snap7). It needs Java 17
or newer and has no runtime dependencies. Its decoders are checked against the
[s7-lean](https://github.com/gijzelaerr/s7-lean) conformance corpus and its requests byte for byte
against python-snap7's.

> [!WARNING]
> This is an unofficial implementation, not a Siemens product. It has been tested against the python-snap7
> emulator and, for reads only, against real S7-1200 and S7-1500 CPUs with PUT/GET enabled. Use it only with
> an isolated, non-safety-critical controller.

## Status

The client is complete: area, multi-variable and optimized reads and writes, SZL, CPU state and
control, clock, block lists and information, upload and download, block deletion, routed connections,
session passwords, auto-reconnect, heartbeat and rate limiting. Typed values (`Util`, the `dbReadInt` family,
`dbReadArray`), tag addresses in PLC4X and nodeS7 syntax (`Tags`, `readTag`, `writeTag`, `readTags`, CSV, JSON
and TIA Portal XML tag tables) and DB specifications (`Db`, `Db.Row`) follow python-snap7. LOGO! (`Logo`),
peer-to-peer BSEND/USEND (`Partner`), S7-200 PPI over a serial port you open (`Ppi`) and
PROFINET DCP discovery over a raw-frame connection you supply (`Discovery`) are there too, and so is
python-snap7's server emulator (`Server`) for testing clients without a
PLC. Native Snap7's extras are there as well: asynchronous calls (`asDbRead` and the other `as*` methods return a
`CompletableFuture`), `getExecTime`, offline block parsing (`Client.pgBlockInfo`), and server events, masks, area
locks, a read/write area callback and a client limit.

## Install

The library is not on Maven Central yet. Until it is, build it and install it into your local Maven repository:

```console
git clone https://github.com/gijzelaerr/s7-java
cd s7-java
mvn -B install -DskipTests
```

Then add

```xml
<dependency>
  <groupId>io.github.gijzelaerr</groupId>
  <artifactId>s7</artifactId>
  <version>0.1.0</version>
</dependency>
```

## Quick start

```java
import io.github.gijzelaerr.s7.Client;

try (Client client = new Client()) {
    client.connect("192.168.1.10", 0, 1);
    byte[] data = client.dbRead(1, 0, 4);
    client.dbWrite(1, 0, new byte[] {1, 2, 3, 4});
    int speed = client.readTag("DB1:10:INT", Integer.class);
    System.out.println(client.getCpuState()); // RUN
}
```

A failed call throws an `S7Exception`. When the PLC refused the request, `getErrorCode()` holds its code:

```java
try {
    client.dbRead(99, 0, 4);
} catch (S7Exception e) {
    e.getErrorCode(); // OptionalInt[10], 0x0A: object does not exist
}
```

`s7-cli` follows the command-line contract of s7-lean ([docs/CLI.md](https://github.com/gijzelaerr/s7-lean/blob/main/docs/CLI.md)):

```console
java -jar target/s7-0.1.0-cli.jar --host 192.168.1.10 --slot 1 read db 1 0 4
```

## Testing

```console
mvn -B verify                                   # unit tests and python-snap7 request vectors
python integration/run.py                       # the client and s7-cli against the python-snap7 emulator
python integration/snap7_compat.py              # Linux/macOS: native Snap7's client vs the Java server, s7-cli vs Snap7's server
git clone https://github.com/gijzelaerr/s7-lean .corpus && git -C .corpus checkout "$(cat CORPUS_PIN)"
python .corpus/integration/conformance.py check-oracle --kinds "$(cat CORPUS_KINDS)" \
  java -cp target/classes:target/test-classes io.github.gijzelaerr.s7.DecodeOracle
```

`integration/snap7_compat.py` clones [Snap7](https://github.com/davenardella/snap7) at a pinned revision and builds
it with the harness in `integration/native_snap7/` (needs git and a C++ compiler); every check must pass.

`integration/stress.py` puts the client behind a proxy that delays, drops, repeats and damages the replies of the
python-snap7 emulator, and checks that it never hangs, crashes or returns data of the wrong size, and that it recovers
(CI runs it once a week, not on pull requests):

```console
mvn test-compile
python integration/stress.py -- java -cp target/classes:target/test-classes io.github.gijzelaerr.s7.StressClient
```

`SNAP7_PIN` names the python-snap7 commit CI installs; `integration/request_vectors.py` records its
request bytes. `CORPUS_PIN` names the s7-lean commit and `CORPUS_KINDS` the corpus kinds the oracle
answers.

## Feedback

Tried it on a real PLC? [Tell us how it went](https://github.com/gijzelaerr/s7-java/issues/new?template=plc-report.yml),
also when everything worked: it shows which CPUs and firmware versions the library works with. For anything that
fails, open a [bug report](https://github.com/gijzelaerr/s7-java/issues/new?template=bug.yml).

## Related projects

This project is one of a family of open-source Siemens S7 libraries and tools:

**Classic S7 (S7-300/400, and PUT/GET on S7-1200/1500)**

- [python-snap7](https://github.com/gijzelaerr/python-snap7): Python client, server emulator and tools (`pip install python-snap7`).
- [s7-lean](https://github.com/gijzelaerr/s7-lean): Lean 4 implementation with machine-checked codec properties; its conformance corpus checks the other implementations.
- [s7-c](https://github.com/gijzelaerr/s7-c): C11 client, server and tools with a header-only C++17 wrapper.
- [s7-go](https://github.com/gijzelaerr/s7-go): Go client, server and tools.
- [s7-rust](https://github.com/gijzelaerr/s7-rust): Rust client, server and tools.
- [s7-dotnet](https://github.com/gijzelaerr/s7-dotnet): C# client, server and tools for .NET.
- [s7-node](https://github.com/gijzelaerr/s7-node): TypeScript client, server and tools for Node.js.

**S7CommPlus (S7-1200/1500)**

- [s7commplus-python](https://github.com/gijzelaerr/s7commplus-python): Python client and server emulator (`pip install s7commplus`); the behavioural reference for the other implementations.
- [s7commplus-lean](https://github.com/gijzelaerr/s7commplus-lean): Lean 4 implementation with machine-checked codec properties; its conformance corpus checks the other implementations.
- [s7commplus-c](https://github.com/gijzelaerr/s7commplus-c): C11 client with a header-only C++17 wrapper.
- [s7commplus-go](https://github.com/gijzelaerr/s7commplus-go): Go client.
- [s7commplus-rust](https://github.com/gijzelaerr/s7commplus-rust): Rust client.
- [s7commplus-java](https://github.com/gijzelaerr/s7commplus-java): Java client.
- [s7commplus-dotnet](https://github.com/gijzelaerr/s7commplus-dotnet): C# client for .NET.
- [s7commplus-node](https://github.com/gijzelaerr/s7commplus-node): TypeScript client for Node.js.

**Applications, research and test material**

- [ha-s7](https://github.com/gijzelaerr/ha-s7): Home Assistant integration built on python-snap7 and s7commplus-python.
- [s7-ground-truth](https://github.com/gijzelaerr/s7-ground-truth): TIA Portal test project with expected values, for checking S7 client libraries against real PLCs.
- [s7commplus-research](https://github.com/gijzelaerr/s7commplus-research): Research behind the V1 SessionKey implementation of s7commplus-python.

## License

MIT, see [LICENSE](LICENSE).
