# Your devices, version 1

How a person adds a device with a QR code, and how their devices then share every board.
Boards are locked as in [the locked format](locked-sync-format.md) and carried by
[mailboxes](mailbox.md). `test/locked-sync/meeting/example.json` holds an example to check
other versions against. Nobody outside the project has reviewed this yet.

## Adding a device

One device shows a code and the other scans it. Either can be the new one.

```
scope://add-device?r=ROLE&s=SECRET&k=KEY&m=MAILBOX
```

`ROLE` is `share` if the device showing it has the boards, or `join` if it wants in.
`SECRET` is 16 random bytes and `KEY` a new P-256 public key (33 bytes, compressed), both
base64url without padding. `MAILBOX` is where to meet, left out if it is
`https://scope-hub.fly.dev/mailbox`. No board key is in the code.

Below, `a` showed the code and `b` scanned it. `‖` joins bytes, and text in quotes ends
with one zero byte. HKDF uses SHA-256, and AES-256-GCM is nonce ‖ sealed ‖ tag.

- Meeting id (32) ‖ note key (32) = HKDF(`SECRET`, no salt, info `"scope meeting v1"`, 64).
- Notes go to that [meeting](mailbox.md#interface), each locked with the note key. Inside is
  JSON: `from` (`a` or `b`), `step`, and base64 values.

| Step | From | Holds |
|---|---|---|
| 1 | b | `commit` = SHA-256(`"scope meeting promise v1"` ‖ b's new public key ‖ b's nonce) |
| 2 | a | `nonce`, 16 random bytes |
| 3 | b | `key` and `nonce`, which must match step 1 |
| 4 | the new device | `sealed`: `{name, sign, seal}`, its name and public keys |
| 5 | the other one | `sealed`: `{invitation: {welcome, mailbox}}`, or `{}` for no |

After step 3 both work out 69 bytes = HKDF(ECDH of the two keys, salt SHA-256(`"scope
meeting so far v1"` ‖ a's key ‖ b's key ‖ b's nonce ‖ a's nonce), info `"scope meeting keys
v1"`): a key for what `a` sends (32), one for what `b` sends (32), and 5 bytes whose
lowest 6 bits each pick an emoji from the list in `App/Sources/Local/Meeting.swift`.

The person compares the emoji and agrees on the device that has the boards, after
unlocking it. Because `b` promises its key before it sees `a`'s nonce, somebody in between
gets one blind try in 2³⁰. If a meeting ever has two different notes for one step, both
devices stop and nothing is added. It ends after five minutes.

A photo of the code lets somebody answer it only while it is shown. Then the person sees
two answers, or different emoji.

## The list of devices

The person's devices are the members of a locked board of their own, the *group*, which
never shows. Adding a device to the group invites it to every board. Its packets hold
lines like a board's, `{id, kind, board, ...}`, in order of `id`:

| `kind` | Means |
|---|---|
| `device.board` | `to` may open `board`: `locked`, `key` and `sealed` are its welcome, `mailbox` is `{address, id}` |
| `device.mailbox` | `board` moved to `mailbox`; every device fills the new one |
| `device.board_gone` | `board` was deleted on all devices |
| `device.here` | nothing; it carries the device's new name |

On each sync a device

1. fetches and sends the group's packets, then each board's;
2. deletes boards that are gone, and joins ones it was invited to. If a board is here
   already, its changes are kept and sent;
3. shares its own boards that aren't shared yet. If two devices did that for one board while
   apart, everybody uses the one with the lowest locked board id;
4. lets every group member into every board, and removes from each board whoever was
   removed from the group. The mailbox is told as well.

A device has one pair of keys for the group and all boards. They are only in its Keychain
or Keystore, never in a backup. A restored device still has its boards, and is added again.

## Not covered

- Any device on the list can add and remove others.
- A removed device keeps what it had. If it is offline, it finds out later.
- A mailbox learns which boxes share devices, and a hub's operator could connect them to
  internet addresses.
