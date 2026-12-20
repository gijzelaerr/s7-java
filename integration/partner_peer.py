"""A python-snap7 Partner for the Java partner tests.

``partner_peer.py passive``: listens on a free port, prints ``PORT n`` and answers every
BSEND block with the block reversed (R-ID + 1) and every USEND frame with its blocks in
reverse order (R-ID + 1), until stdin closes.

``partner_peer.py active PORT``: connects to a Java partner on 127.0.0.1:PORT, sends a
3000-byte block (fragmented) with R-ID 7, waits for it back reversed and exits 0 if it is.
"""

import socket
import sys
import threading
import time

from snap7.partner import Partner

BLOCK = bytes((i * 7) % 256 for i in range(3000))


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def passive() -> int:
    partner = Partner(active=False)
    partner.port = free_port()
    # Partner.start_to starts the accept thread before it sets `running`, and the thread
    # stops at once when it sees `running` false: set it first.
    partner.running = True
    partner.start_to("127.0.0.1", "", 0x0100, 0x0102)
    print(f"PORT {partner.port}", flush=True)
    done = threading.Event()
    threading.Thread(target=lambda: (sys.stdin.read(), done.set()), daemon=True).start()
    while not partner.connected and not done.is_set():
        time.sleep(0.01)
    while not done.is_set():
        result = partner.b_recv()
        if result == 1:
            continue  # timeout
        if result != 0:
            break  # the Java partner closed the connection
        d1, d2, d3, d4, count = partner.get_u_recv_data()
        partner.r_id = partner.get_recv_r_id() + 1
        if count == 0:
            assert d1 is not None
            partner.set_send_data(bytes(reversed(d1)))
            partner.b_send()
        else:
            items = [d for d in (d1, d2, d3, d4) if d is not None][:count]
            items.reverse()
            partner.set_u_send_data(*items)
            partner.u_send(len(items))
    partner.stop()
    return 0


def active(port: int) -> int:
    partner = Partner(active=True)
    partner.port = port
    partner.r_id = 7
    partner.start_to("127.0.0.1", "127.0.0.1", 0x0100, 0x0102)
    partner.set_send_data(BLOCK)
    partner.b_send()
    for _ in range(50):
        if partner.b_recv() == 0:
            break
    ok = partner.get_recv_data() == bytes(reversed(BLOCK)) and partner.get_recv_r_id() == 8
    partner.stop()
    print("OK" if ok else "MISMATCH", flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    if sys.argv[1] == "passive":
        sys.exit(passive())
    sys.exit(active(int(sys.argv[2])))
