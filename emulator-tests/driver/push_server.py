"""Stands in for the push server between the relay and the distributor app.

The relay connects here when it wants to wake the phone. It trusts only public
certificate authorities, so TLS with this server cannot complete and the push
itself never arrives: the attempt is what counts, and the driver then delivers
the wake through the distributor app. To the relay the push has failed, so it
hangs up on the client, which has to try again.
"""

import socket
import threading

from hosts import PUSH_ADDRESS, PUSH_HOST


class PushServer:
    def __init__(self, deliver):
        self.deliver = deliver
        self.attempts = 0
        self.listener = socket.create_server((PUSH_ADDRESS, 443))

    def start(self):
        threading.Thread(target=self._serve, daemon=True).start()

    def _serve(self):
        while True:
            connection, _ = self.listener.accept()
            with connection:
                connection.settimeout(5)
                try:
                    hello = connection.recv(4096)
                except OSError as error:
                    hello = repr(error).encode()
                # The TLS hello carries the name in the clear.
                if PUSH_HOST.encode() not in hello:
                    print(f"push server: not a push: {hello[:80]!r}", flush=True)
                    continue
            self.attempts += 1
            print(f"push server: attempt {self.attempts}", flush=True)
            self.deliver()
