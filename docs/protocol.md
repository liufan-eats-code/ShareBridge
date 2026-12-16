# ShareBridge protocol v2

Implemented in `TransferEngine.java`. v2 is **not compatible with v1**
(0.1.0); both devices need 0.2.0+.

Design goals of v2: the discovery beacon must not leak a credential, the
sender must approve the connecting device before any manifest/token is
sent, and byte ranges must only be served to that approved device.
Transport remains plaintext TCP — this stops casual LAN peers, not a
sniffer (see README limits).

## Discovery (UDP broadcast, port 47777)

```
SHAREBRIDGE/2|<sessionId>|<port>|<escaped device name>|<file count>
```

`sessionId` is a random non-secret identifier. No pairing code is
broadcast. String fields are %-escaped (`%`, space, `|`, control chars).

## Control connection (TCP)

Receiver → sender:

```
HELLO <tag> <escaped device name> <manual code|->
```

The manual code is `-` when the session was picked from discovery, or the
6-digit code the sender displays when connecting by IP. A wrong manual
code gets `ERR bad-code`; after 5 wrong tries the share locks
(`ERR locked`). Only one control connection is handled at a time
(`ERR busy`).

The sender then waits for its user to approve the device (60 s timeout,
`ERR rejected` on refuse/timeout). Only after approval:

```
sharebridge/channel/v2|sender|<escaped device name>|<tag>
TOKEN <32 hex chars>            (128-bit per-session token)
DIRS <n>
DIR <escaped empty-dir rel path>   × n
COUNT <m>
ITEM <size> <sha256|-> <mtime millis> <escaped rel path>   × m
END
```

Duplicate relative paths are renamed by the sender (`name (2).ext`)
before the manifest is built. The receiver validates counts, sizes,
SHA-256 format, mtime, duplicate paths and total-size overflow, then
asks its user to confirm. On confirm it creates the empty directories
(refusing paths whose canonical form escapes the save directory) and
replies:

```
ACCEPT <escaped save path>      (or REJECT)
```

During/after the transfer the receiver reports `DONE <index>`,
`FAIL <index> <escaped error>`, and finally `FINISH`, `ERROR <escaped>`
or `ABORT` on the same connection.

## Range connections (TCP, one per parallel worker)

```
GET <index> <start> <len> <token>
OK <bytes>          followed by exactly <bytes> of raw payload
ERR <reason>        not-approved / bad-peer / bad-token / bad-index / bad-offset
```

The sender checks, in order: a peer has been approved, the request IP
equals the approved peer's IP, and the token matches (constant-time
compare). `len` must be positive and `start+len` must not overflow;
the served range is clamped to the file size. Payload moves via
`FileChannel.transferTo` (sendfile) when possible.

## Timeouts

Control reads: 30 s for the initial `HELLO`, 150 s waiting for
`ACCEPT`/`REJECT` (receiver consent is capped at 120 s), unbounded while
waiting for `DONE`/`FINISH`. The receiver allows 30 min for
approval + manifest hashing. Range connections use a 30 s read timeout.
