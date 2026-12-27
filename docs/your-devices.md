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
| `device.recovery` | device `to` is a recovery code; `mailbox` is its own mailbox, and `sealed` the packet (base64) that belongs there |

On each sync a device

1. fetches and sends the group's packets, then each board's. After joining, it sends
   nothing until it has fetched everything once;
2. deletes boards that are gone, and joins ones it was invited to. If a board is here
   already, its changes are kept and sent;
3. shares its own boards that aren't shared yet. If two devices did that for one board while
   apart, everybody uses the one with the lowest locked board id;
4. lets every group member into every board, and removes from each board whoever was
   removed from the group. The mailbox is told as well. This happens between fetching a
   board and sending to it, because a removal says how many of the device's packets count:
   without the latest ones, whoever they let in would be shut out too.

A device has one pair of keys for the group and all boards. They are only in its Keychain
or Keystore, never in a backup. A restored device still has its boards, and is added again.

## Recovery code

A code is one more device in the group, which only exists on paper. Everything about it
comes from 16 random bytes, the *secret*. `test/locked-sync/recovery/example.json` holds
an example.

- **Text.** The secret and the first 12 bits of SHA-256(`"scope recovery check v1"` ‖
  secret), 5 bits a letter from `0123456789ABCDEFGHJKMNPQRSTVWXYZ`, in seven groups of four.
  When reading, case, dashes and spaces don't matter, O is 0, and I and L are 1.
- **Keys.** HKDF(secret, no salt, info, 32), where info is `"scope recovery sign v1"` ‖ n
  for the signing key and `"scope recovery seal v1"` ‖ n for the other. n is one byte, 0, or
  the next number if those bytes aren't a P-256 private key.
- **Mailbox.** Its id is HKDF with info `"scope recovery mailbox v1"`, at the address of the
  group's mailbox. It holds one packet: nonce ‖ sealed ‖ tag, locked with HKDF info
  `"scope recovery key v1"`. Inside is the invitation from step 5 above, followed by spaces
  up to 2048 bytes.

*Making one:* once the person has saved it, the device adds the code's device to the group,
writes `device.recovery`, fills its mailbox, and lets it into every board like any other
device. Then it removes older codes and deletes their mailboxes. Once a day each device checks that
the packet is still there, puts it back if not, and tells that mailbox which devices there are.

*Using one:* the new device acts as the code's device for a moment, in a temporary place. It
fetches everything, adds a new device with keys of its own, and lets it into every board.
Then it goes on as that device, and once it has all boards, removes the code's device. If this
is cut short, the code can be used again. Two devices using one code at the same moment can
spoil it, because both would use the same packet numbers.

Mailboxes are emptied when no device used them for 180 days. A code can't bring back anything
after that, or if the mailbox's owner lost it while no device was left.

## Not covered

- Whoever has the recovery code can open all boards, until it is used or replaced.

- Any device on the list can add and remove others.
- A removed device keeps what it had. If it is offline, it finds out later.
- A mailbox learns which boxes share devices, and a hub's operator could connect them to
  internet addresses.
