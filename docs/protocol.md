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

## Remote file access (post-connection, 远程文件)

Newer receivers append a capability flag to HELLO
(`HELLO <tag> <name> <code|-> R1`). Only then may the sender add one line
to the manifest preamble, right after `TOKEN`:

```
REMOTE <enabled 0|1> <level 0|1|2> <escaped scope label>
```

Older receivers never send `R1` and see the exact old byte stream; older
senders never send `REMOTE`, and the receiver treats its absence as "peer
needs an upgrade for remote browsing". After `ACCEPT` the receiver starts
its own ephemeral remote listener and advertises it on the control
channel (`REMOTE <port> <token> <enabled> <level> <escaped label>`), so
access is symmetric: the sender serves remote commands on its share
listener, the receiver on its advertised port. The approved session is
kept alive after `FINISH` until either side ends it (`ABORT` / socket
close); the beacon stops once the session is kept.

Remote commands (one per connection, token + approved-IP checked):

```
RLIST <token> <escaped path>
  -> ROK <level> <escaped label> <count> 0
     ENTRY d|f|l <size> <mtime> <escaped name> <escaped path>  x count
     END
RSTAT <token> <escaped path>
  -> ROK d|f <size> <mtime> <escaped path>
RGET <token> <offset> <len> <escaped path>
  -> OK <bytes> <file size>  then raw bytes (parallel ranges as usual)
RPUT <token> <size> <sha256|-> <mtime> <escaped dir> <escaped name>
  -> READY, client streams <size> bytes, then OK <escaped final path>
Errors: ERR <code> <escaped message>
  (not-approved / bad-token / bad-peer / remote-disabled / out-of-scope /
   not-found / bad-offset / sha-mismatch / short / io)
```

Scope is the privilege level the hosting user picked before connecting —
approval of the device is the consent, there is no per-item confirmation:
normal = read shared storage, write only `Download/ShareBridge`; ADB =
shell scope minus app-internal data; Root = whole device. Pseudo
filesystems are never writable. Paths are lexically normalized and
scope-checked before any file/shell access, upload names are cleaned to
one segment, shell arguments are always quoted, and uploads never
overwrite (collisions rename to `name (2).ext`). There is no remote
delete/rename. A Settings master switch （允许远程访问， default on) can
refuse all remote commands. Transport is still plaintext TCP: anyone who
can sniff the LAN can read the token and contents, so treat the network
as trusted.


## Scene test extensions (optional, capability-flagged)

The 「Scene 测试」 section reuses protocol v2 unchanged for pairing and
approval, and adds three opt-in extensions. A receiver advertises `S1`
as a fifth `HELLO` field (`HELLO <tag> <device> <code> R1 S1`); only
then may the sender emit a `SCENE 1 workers=8 chunk=<bytes>` line after
`TOKEN` (before `DIRS`) and push `HASH <index> <sha256>` lines on the
control channel as its parallel digester finishes each file, so the
manifest is never blocked on hashing. Receivers without `S1` see the
exact old byte stream; a Scene receiver talking to an older sender
falls back to manifest hashes and per-chunk connections, and says so.

- **Keep-alive GET**: a Scene receiver appends `K` to the range request
  (`GET <index> <start> <len> <token> K`) and reuses the connection for
  consecutive chunks, reading `OK <len>` + raw bytes per chunk. Senders
  that do not honour it close after the first chunk; the receiver
  retries that chunk once on a fresh connection and stops asking.
- **Diff/resume reports**: the receiver may send `SKIP <index> <bytes>`
  (identical file already present, followed by the usual `DONE`) and
  `RESUMED <index> <bytes>` (bytes reused from a `.part` bitmap) on the
  control channel. Older senders ignore unknown control lines.
- **App announcement**: a Scene sender with app bundles in the share
  emits one `APP <pkg> <versionCode> <escapedLabel> <escapedVersionName>
  <dirsCsv|->` line per bundle after the `SCENE` line (before `DIRS`),
  parsed from each bundle's `meta.json`. The receiver uses it for the
  per-app diff decision at confirm time; same-version apps it skips
  wholesale are reported with the usual per-item `SKIP` + `DONE`.
- Resume state is receiver-local: `<name>.part` plus a
  `<name>.part.bitmap` sidecar (`SBSCENE1 <size> <chunk> <sha256|-> <hex>`)
  in the destination directory. Normal-mode receives still delete any
  stale `.part` up front, as before.
