"""Names used by the run. `.test` is reserved (RFC 6761) and never resolves publicly."""

DOMAIN = "rouse-e2e.test"
RELAY_HOST = f"relay.{DOMAIN}"
# Where the emulator finds services on the machine that runs it.
HOST_FROM_EMULATOR = "10.0.2.2"
# The push endpoint the distributor app hands out. The address is reserved for
# documentation (RFC 5737); the workflow puts it on the runner's loopback. It
# has to look public, because the relay refuses internal push endpoints.
PUSH_HOST = f"push.{DOMAIN}"
PUSH_ADDRESS = "203.0.113.1"
LIVE_DOMAIN = "rousecontext.com"
