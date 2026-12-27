# Locked sync format, version 1

How a board's changes are locked before they leave a device, and who can open them.
The JavaScript (`src/locked-board.js`), Swift (`App/Sources/Local/LockedBoard.swift`)
and Kotlin (`Android/app/src/main/java/com/briannadoubt/scope/local/LockedBoard.kt`)
versions follow this and are checked by the same files in `test/locked-sync/`.
The app sends them through a [mailbox](mailbox.md), to the devices on
[the person's list](your-devices.md). Nobody outside the project has reviewed this.

## Parts

- **Device.** Two P-256 key pairs, one to sign and one to receive keys. The private
  halves never leave the device. It uses the same ones for all its boards, so a
  mailbox that holds several can tell they belong to the same person. A device that lost
  a board's packets has to fetch its own before it sends, and one that was removed or
  restored from a backup gets new keys.
- **Key.** 32 random bytes that lock packets. A board has a *first key*, and gets a
  new key whenever a device is removed. Keys belong to one board.
- **Packet.** Some changes, or news about devices and keys, signed by one device and
  locked. Each device numbers its own packets on each board from 1.

`‖` joins bytes. Text in quotes is UTF-8 followed by one zero byte. Public keys are
65 bytes (X9.63, uncompressed). JSON holds ids as lowercase hex and other bytes as base64.

| Id | How it is made |
|---|---|
| Device | first 16 bytes of SHA-256(`"scope device v1"` ‖ signing key ‖ receiving key) |
| Board | SHA-256(`"scope board v1"` ‖ first device's signing key ‖ receiving key ‖ 16 random bytes) |
| Key | first 16 bytes of SHA-256(`"scope key id v1"` ‖ key) |

A board's id therefore proves which device started it.

## Packet

```
header     version (1 byte, = 1) ‖ key id (16) ‖ salt (32, random)
packet     header ‖ AES-256-GCM(inside) ‖ tag (16)
inside     signature (64) ‖ body length (4, big-endian) ‖ body ‖ zeros
```

- AES key (32) and nonce (12) = HKDF-SHA256(key, salt, info `"scope packet v1"` ‖ board id, 44 bytes).
  The header is the additional authenticated data.
- Signature = ECDSA P-256 with SHA-256 over
  *signed bytes* = `"scope signature v1"` ‖ board id ‖ header ‖ body, as r ‖ s.
- A packet's *fingerprint* is SHA-256(signed bytes).
- The inside is at least 1024 bytes, rounded up with [Padmé](https://petsymposium.org/popets/2019/popets-2019-0056.pdf)
  so its length says little about what is in it.

The body is a line of JSON, then one line per change, exactly as the change log holds it:

| Field | Meaning |
|---|---|
| `device`, `number`, `previous` | who made it, its number, and the fingerprint of that device's packet before it (`null` for number 1) |
| `seen` | the last packet used from each other device |
| `name` | the device's name; only next to changes |
| `start` | `{sign, seal, random}`: first packet of the board, from the device that started it |
| `add` | `[{sign, seal}]`: devices added |
| `remove` | `[{device, last}]`: devices removed, and the last packet of theirs that counts |
| `make` | `[key]`: ids of keys this device just made |
| `keys` | `[{key, to, sealed}]`: keys handed to devices |

`sealed` is HPKE (RFC 9180, base mode, DHKEM(P-256, HKDF-SHA256), HKDF-SHA256,
AES-256-GCM): the encapsulated key (65) ‖ ciphertext (48), with info
`"scope key v1"` ‖ board id ‖ receiving device id, and the key id as additional data.
An opened key that doesn't match its id is ignored.

Fields a version doesn't know are ignored. A packet with another version number is
kept until the app is updated.

Changes of kind `agent.heartbeat` are never put in packets.

### Reading it

JSON readers disagree about repeated fields, huge numbers and broken text, so one packet
could show two devices different boards. Every version therefore reads it by these rules,
and refuses a packet that breaks them:

- The whole body is valid UTF-8, with no byte-order mark.
- The first line is one JSON object with nothing around it and no spaces between its parts.
- Its numbers are whole, from 0 to 2147483647, with no sign, fraction, exponent or leading zero.
- No object has the same field twice, text has no half pairs (`\ud83d` alone), and
  objects and lists are at most 64 deep.

A line after it is a change if it is a JSON object with an `id` of 1 to 64 letters,
digits, `_` or `-`. There, spaces, tabs, any number and half pairs are fine, but repeated
fields and deeper nesting aren't. Other lines are ignored.

## Adding a device

The adding device makes a packet with `add` and every key except the first. It gives
the new device a *welcome*: the board id and the first key, sealed in the same way.
How the welcome and the public keys travel is the QR code's job (SCP-380).

## What counts

Every device works this out from the packets it holds, never from the order they came
in, so all members agree once they hold the same packets.

1. A packet that doesn't open, can't be read, or whose signature is wrong, is **refused**. One locked
   with a key that hasn't arrived, or from a device nobody has added yet, **waits**.
2. A device is **known** if a known device added it. The starting device is known.
3. A removal by a known device always counts, and can't be undone. If two devices
   remove each other, both are out. The lowest `last` is used.
4. If a device has two different packets with one number, or one whose `previous`
   doesn't match, it is **conflicting**, and none of its packets from that number on are used.
5. A device's packets are used up to the first missing number, `last`, or conflict,
   whichever comes first. They are used only if the packet that added the device is used too.
6. A **member** is a device whose adding packet is used and that hasn't been removed.
7. If used packets hold two versions of one change, the one whose SHA-256 is lowest is
   kept, also in each device's own change log.

News about devices and keys is locked with the first key, which every device has had,
so nobody can be left unable to read it. It holds only ids and sealed keys, so a removed
device that still gets packets sees that devices changed, but no names or tickets.

## Sending

A device sends only while it is a member, isn't conflicting and has all its own packets:

1. If this device has a key that no *member* has given to some other member, it hands it
   over. A removed device may have handed over something that doesn't open.
2. Changes are locked with a key that only members can have: a member made it (`make`, or
   the first key), and no member gave it to a device that is out by now. What removed
   devices say about keys is never relied on, or they could get changes locked with a key
   they know. If there is no such key, as after two removals at once, the device makes one
   and hands it out first. If there are several, the lowest id is used.
3. It sends **every change on its board that isn't in a used packet**, letter for letter. This covers new
   edits, a first upload, and changes that came from a device removed since: whoever
   already had them sends them again, so they don't disappear from some devices only.
   A change over 1 MiB is not sent. Apps refuse to make one.

Packets are saved in order before they are sent, and after a failed save the same ones
are saved again, so a number is never used twice. A device restored
from a backup gets new keys and has to be added again, for the same reason.

## Not covered

- Packets that wait are kept, since the missing piece may still come. Whatever carries
  packets has to limit how many a stranger can leave.
- A device that hasn't heard about a removal still locks with the old key.
- Members are trusted. One could say it made a key that a removed device made, or replace
  an old change by writing another version with a lower SHA-256.
- A removed device keeps what it had. By signing removals of its own, it can also stop
  the others syncing, though not read or change anything; they keep their boards and
  can start again. A mailbox that refuses its packets prevents this.
- Whoever stores packets sees their number, times, rough sizes and key ids, so also when
  the key changed.
