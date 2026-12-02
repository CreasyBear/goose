# Donor protocol facts

Facts about the WHOOP wire protocol taken from donor repositories, for the later work orders that cite them
(`wo-sim-scenarios`, `wo-hello-decoder`). Nothing here was observed on a strap by this project: every row is the donor's
own claim, at the commit named, and stays a claim until a synthetic or owner-run check of ours confirms it.

Reading authority: the owner's decision on issue #79 allows reading the permissively licensed donors named in each issue at
their pinned commits; donors with no licence or under the AGPL stay pattern only. Route: read-only fetch of the pinned
commit into a temporary directory; nothing from a donor was built or run. No code or text is copied into this file; the
Fact column is a one-line paraphrase.

## Donors

| Donor | Commit | Licence | Treatment |
|---|---|---|---|
| eugenehp/whoop-rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | facts read and paraphrased |
| LeonardSEO/wearable5.0 | 4361d069784b28bfcfd6ae278868e6d0fdb74820 | MIT | facts read and paraphrased |
| AyushRajSinghParihar/weaponized-curiosity | 0b6d2d300d75af92326ee7c7555494855384d3e3 | MIT | conceptual N-of-1 protocol design patterns (clean-room Kotlin) |
| google-ai-edge/gallery | e4624ebf590d9b20da531f4f60b0a03f03609321 | Apache-2.0 | Compose hold-to-talk audio/waveform and camera UX patterns (clean-room Kotlin) |
| tanarchytan/whoop-rs | 69eebfc760d0726a1e7feee1475ec1be1e76f20c | none (no licence file) | pattern only; not read |
| scandolo/openwhoop | 70df5ed3a3ffde7b9e32200de2cac811e612dd7d | none (no licence file) | pattern only; not read |
| mumer92/openwhoop | 55c5c1e2e02d3822c33e258838a57bb7d9e2ca53 | none (no licence file) | pattern only; not read |

The AGPL donors named in the work order are not read and have no row. A fact from a licence-less or AGPL donor may be
added only as a row marked `pattern only` whose Fact cell is the fact alone.

## Facts

Columns: ID, Fact (a paraphrase), Source path in the donor, Commit, Licence, Treatment. `scripts/check licence` checks each
row below that starts with `| F`: a source path, a 40-hex commit, a licence, and for a pattern-only row a Fact cell of at
most 160 characters with no code span.

| ID | Fact | Source path | Commit | Licence | Treatment |
|---|---|---|---|---|---|
| F01 | WHOOP 5 GET_DATA_RANGE (34) final body is revision 1 then sixteen little-endian u32 fields, 65 bytes; failure or timeout is revision 1 then 64 zero bytes | src/parse/responses.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F02 | In that body the u32 words are, in order: boundary, read page, write page, trim page, wrap state, capacity in pages, record estimate, a derived value, then four (seconds, fraction) clock pairs | src/parse/responses.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F03 | Body offsets 5, 9, 13, 21 are the read page, write page, trim page and capacity; 57 and 61 are the newest-page clock seconds and fraction; sentinels 0 and 0xFFFFFFFF mean no usable time; backlog is write minus trim wrapping through capacity | FINDINGS.md | 4361d069784b28bfcfd6ae278868e6d0fdb74820 | MIT | donor's own claim, from 589 replies in public captures |
| F04 | WHOOP 5 GET_HELLO (145) body: revision byte 1 or 3 at 0, battery in tenths of a percent as u32 at 1, Unix seconds u32 at 6 | src/parse/responses.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F05 | In the same hello body firmware is major, minor, patch bytes at 91, 92, 93 and a u32 build at 94, and u32 preparation bits at 103, so a decodable body is at least 107 bytes | src/parse/responses.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim; the 107 follows from the offsets |
| F06 | The hello's identity text blocks (offsets 14, 25, 49) carry personal device information and key material and are left unread by the donor's decoder | src/parse/responses.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F07 | A first PENDING hello reply is zero-filled except the revision; the caller waits for the final reply | src/parse/responses.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F08 | GET_HELLO schema lists the same fields and adds a fraction in ticks at offset 10, tagged noop-sourced evidence | protocol/whoop5_protocol.json | 4361d069784b28bfcfd6ae278868e6d0fdb74820 | MIT | donor's own claim |
| F09 | Neither donor documents a 109-byte hello; any such shape is unknown to the donors | src/parse/responses.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | absence in the donor, not a donor claim |
| F10 | Bond order WHOOP 5: connect, discover, subscribe to the notify characteristics, then write the fixed 16-byte CLIENT_HELLO command frame to the command characteristic with response | src/whoop_client.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F11 | Bond order WHOOP 4: same subscribe step, then one write-with-response of GET_BATTERY_LEVEL as the bond handshake; there is no fixed hello | src/whoop_client.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F12 | Some Android phones are refused SMP pairing by the strap; the donor lists this as open, referencing a NOOP issue | FINDINGS.md | 4361d069784b28bfcfd6ae278868e6d0fdb74820 | MIT | donor's own claim, unresolved |
| F13 | GATT WHOOP 4: custom service 61080001-8d6d-82b8-614a-1c8cb0f8dcc6, command characteristic 0002, notify 0003 (responses), 0004 (events), 0005 (fragmented data) | src/protocol/gatt.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F14 | GATT WHOOP 5 and MG: custom service fd4b0001-cce1-4033-93ce-002d5875f58a, command characteristic 0002, notify 0003, 0004, 0005, 0007 with no fixed role documented | src/protocol/gatt.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F15 | Standard services on both generations: Heart Rate 180D with measurement 2A37 works without a bond, Battery 180F, Device Information 180A; 2A25 serial is absent on WHOOP 4 | src/protocol/gatt.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F16 | Frame header check is CRC8 on WHOOP 4 and CRC16-Modbus on WHOOP 5; the inner record starts at offset 4 and 8 respectively | src/protocol/gatt.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F17 | R-R method A: 2A37 R-R values are u16 little-endian in 1/1024 s, converted to whole milliseconds as (ticks x 1000 + 512) / 1024 | src/parse/live.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim; contradicted by F18 |
| F18 | R-R method B: WHOOP 5 and MG send R-R in milliseconds in R18 and in 2A37, contrary to the Bluetooth profile; the 1/1024 s reading summed to 0.975 of elapsed time and the ms reading to 0.999 over the donor's captures | FINDINGS.md | 4361d069784b28bfcfd6ae278868e6d0fdb74820 | MIT | donor's own claim, from two public captures; contradicts F17 |
| F19 | 2A37 flags byte: bit 0 selects a 16-bit heart rate, bit 3 energy expended present (skipped), bit 4 R-R present | src/parse/live.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F20 | Positive HISTORICAL_DATA_RESULT (23) echoes 0x01 plus the verbatim 8-byte HISTORY_END token to advance trim; unacked END resends 4 times before the strap drops to idle and replays from trim on next SEND_HISTORICAL_DATA (22) | src/sim.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F21 | When ring backlog is at or below the complete floor (6 pages), SEND_HISTORICAL_DATA (22) emits HISTORY_COMPLETE immediately without streaming records; ABORT_HISTORICAL_TRANSMITS (20) returns to idle without advancing trim | src/sim.rs | 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221 | Apache-2.0 | donor's own claim |
| F22 | Keep-mode omits history acknowledgement so trim stays unchanged and sink durability completes before sending command 23. | README.md | 69eebfc760d0726a1e7feee1475ec1be1e76f20c | none (no licence file) | pattern only; sink-before-ack and keep-mode |
| F23 | Failure form of command 23 uses a two-zero-byte payload and some firmwares carry an expected packet count in HISTORY_END. | README.md | 70df5ed3a3ffde7b9e32200de2cac811e612dd7d | none (no licence file) | pattern only; verify on real strap |
| F24 | Negative command 23 requests chunk re-send without advancing trim and abort stops an active historical transmit. | README.md | 55c5c1e2e02d3822c33e258838a57bb7d9e2ca53 | none (no licence file) | pattern only; abort and negative ack |
| F25 | Re-reading acknowledged history via SET_READ_POINTER (33) or an older command 23 token during transfer is documented by donors and intentionally NOT implemented in goose (33 remains in CommandSendPolicy.FORBIDDEN) | FINDINGS.md | 4361d069784b28bfcfd6ae278868e6d0fdb74820 | MIT | donor's own claim; NOT implemented in goose |

F17 and F18 disagree on the unit; the donors do not reconcile them at these pins. A later work order that decodes R-R
must settle the unit by a synthetic or owner-run measurement, not by choosing a donor.

## Not done here

The Apache-2.0 simulated strap reference from `eugenehp/whoop-rs` is imported byte-identical at `third_party/whoop-rs-sim/src/sim.rs` (see `third_party/whoop-rs-sim/PROVENANCE.md`); no other donor file is imported. No strap, phone or capture was touched.
