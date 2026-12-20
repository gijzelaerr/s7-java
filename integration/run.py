"""Run the Java emulator tests and the s7-cli checks against python-snap7's server emulator.

python-snap7 must be importable (CI installs the commit in SNAP7_PIN). The emulator tests read
the emulator's address from S7_EMULATOR and the partner tests the interpreter from S7_PYTHON
(integration/partner_peer.py); both are skipped without them. Run ``mvn compile`` first:
the CLI checks run the classes in target/classes.
"""

import os
import pathlib
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent


def main() -> int:
    emulator = subprocess.Popen(
        [sys.executable, str(ROOT / "integration" / "emulator.py")],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        text=True,
    )
    try:
        assert emulator.stdout is not None
        line = emulator.stdout.readline().split()
        if len(line) != 2 or line[0] != "PORT":
            print("the emulator did not start", file=sys.stderr)
            return 1
        env = dict(os.environ, S7_EMULATOR=f"127.0.0.1:{line[1]}", S7_PYTHON=sys.executable)
        mvn = shutil.which("mvn") or shutil.which("mvn.cmd") or "mvn"
        status = subprocess.call([mvn, "-B", "-q", "test", "-Dtest=EmulatorTest,PartnerPeerTest", "-Dsurefire.failIfNoSpecifiedTests=false"],
                                 cwd=ROOT, env=env)
        if status != 0:
            return status
        return subprocess.call([sys.executable, str(ROOT / "integration" / "cli.py")], cwd=ROOT)
    finally:
        if emulator.stdin is not None:
            emulator.stdin.close()
        emulator.wait(timeout=30)


if __name__ == "__main__":
    sys.exit(main())
