# Locked mailbox

A mailbox holds a board's locked packets ([format](locked-sync-format.md)) until the
board's other devices fetch them. It has no key, so whoever runs it can't read a board,
change a packet or invent one.

It can see internet addresses, which boards share devices, how many devices a board has, when packets arrive and
their rough size. It can also lose or hide packets. Losing them loses no changes,
because every device has the whole board and sends it again.

It keeps packets, device public keys and random ids in one file. It writes no request
log. Addresses stay in memory, only to limit how much each one can ask, open and add.
A mailbox that no device used for 180 days is emptied. Its devices fill it again if they
come back.

## Run your own

You need a computer that stays on, a web address for it, and something that serves
https in front, because apps only talk to https addresses.

1. Install Scope: `npm install -g scope-kanban`
2. Start the mailbox, listening only on that computer:

   ```sh
   scope mailbox --file /var/lib/scope/mailbox.db --proxy --address https://mailbox.example.com
   ```

3. Put https in front. With [Caddy](https://caddyserver.com), this is the whole `Caddyfile`:

   ```
   mailbox.example.com {
     reverse_proxy 127.0.0.1:4330
   }
   ```

   The proxy may keep its own log of addresses; Caddy doesn't unless asked.
4. Check it: `curl https://mailbox.example.com` answers `{"service":"scope-mailbox",...}`.

Use `--proxy` only with a proxy in front. Without one, anybody could make up an address
and get around the limits. `--address` is what people enter in the app. Requests signed for
any other host are refused, so nobody can pass on ones that a device meant for them. `--limit-mb` is the most one board may keep (100) and
`--total-mb` the most for all of them (1000).

A Scope hub on Fly serves a mailbox at `/mailbox` when `SCOPE_MAILBOX` is `1`, for the host
in `SCOPE_MAILBOX_HOST`. Its file
is on the hub's own volume and isn't in the nightly backup.

## Interface

Bodies are JSON, and binary values are base64. A mailbox id is 32 random bytes as
lowercase hex, made by the device that creates it. Paths follow the mailbox's address.

| Request | Does |
|---|---|
| `GET /` | says what it is: `{service, version, limit}` |
| `PUT /boxes/ID` `{devices: [key]}` | creates it, for these devices, and answers `{made}` |
| `POST /boxes/ID/packets` `{packets: [packet]}` | adds packets; ones it has are skipped |
| `GET /boxes/ID/packets?after=N&wait=1` | `{made, packets, next, more}`; `wait` holds the answer for up to 25 seconds when there are none |
| `POST /boxes/ID/devices` `{add: [key], remove: [key]}` | lets devices in or shuts them out; a removed one can't be let in again |
| `DELETE /boxes/ID` | deletes everything but the id |
| `POST /meetings/ID` `{note}` | leaves a note for a device sharing the same QR code |
| `GET /meetings/ID?after=N&wait=1` | `{notes}`, once there are more than N |

A device's `key` is its public signing key. It uses the same one for all its boards. Requests about a box carry

```
Authorization: Scope-Device KEY TIME SIGNATURE
```

`TIME` is in milliseconds. `SIGNATURE` is ECDSA P-256 with SHA-256 (r ‖ s) over these
lines, joined by a line feed: `scope mailbox v1`, the host in lowercase (with its port,
if the address has one), `TIME`, the method, the path with its query, and the SHA-256 of
the body in hex. Times more than five minutes off are refused.

Packets are numbered from 1 in each mailbox, and `next` is the N to ask for next. `made`
changes when a mailbox was lost or emptied and then created again. A device that sees
another `made` starts over from 0 and sends every packet the mailbox doesn't have. A
`wait` may be answered at once when too many are open, so pause before asking again.

A packet is 1 KiB to 2 MiB, and one request holds at most 1000 packets and 4 MiB.

Errors are `{error, time}`:

| `error` | Means |
|---|---|
| `no_mailbox` | it isn't here; create it and send every packet again |
| `mailbox_deleted` | somebody deleted it on purpose; don't fill it again without asking |
| `not_a_device`, `device_removed` | this device may not use it |
| `mailbox_full`, `server_full` | no room; nothing of that request was kept |
| `packet_too_big`, `too_big` | split the request, or leave that packet out |
| `wrong_clock` | sign again using `time` |
| `slow_down` | try again after `Retry-After` seconds |
| `busy`, `too_slow` | try again later |

A meeting's id comes from the secret in a QR code. Notes are locked with that secret,
kept only in memory, and gone after five minutes. All of them are handed out, so if two
devices answer one code, the person is told and neither is added.
