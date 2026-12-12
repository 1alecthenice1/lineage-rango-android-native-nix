# Rounds: a photographed sheet becomes a checked record (build 34)

A technician walks the plant twice a day and fills in a sheet. The numbers are looked at once, against the limits
printed next to them, and filed. `extras/Rounds` turns the sheet into a record that is compared with its own history.

    photo → the user's board: NPU reads the print → every number compared with its history
          → the phone asks about the doubtful ones only → record → trends, limits ahead, shift report

Everything here runs on a **made-up site** (2N UPS, two generators, chillers, air handlers). No real facility, and
no work photos: whether readings may be photographed and where they may be processed is the employer's decision.

## What the app does

- **Photo, Pick or share** a sheet. A photo taken in the app is never saved to the gallery and is deleted from the
  cache once decoded (the app's own copy stays until the round is saved or discarded); one picked or shared is shown first with "Send this photo to your board?".
- **Review:** each doubtful reading with its line cut out of the photo, the number, and why ("usually around 540.5 V:
  a lost decimal point?"). Save stays locked until each is ticked as checked, corrected, or marked as not taken. A
  corrected number is compared with its history again: a tick counts only for a number whose warning was on screen.
  The board enforces the same rule, so nothing doubtful is stored silently.
- **No signal** (plant rooms): every photo is kept on the phone first. If the board can't be reached it waits there,
  listed at the top, until it has been read and saved or discarded; at most 20, in the app's private storage.
- **Report:** what needs attention, what to watch, with a small chart and the limit ahead. The last report stays
  readable without the board.
- **Type in a round** (build 35): the same points as a form, for handwritten sheets or none. "Usually around …" appears as
  soon as a number doesn't fit, from limits the phone already has, so it works without signal; every keystroke is kept until the
  round is saved.
- **Ask my manuals** (build 35): a finding becomes a question to the document library in Bench (docs/bench.md). Nothing is sent
  until the reader taps Ask.
- **Gauges that weren't read** (build 35) are named in the report, and a finding stays for up to six rounds without a new reading,
  marked "not read this time". Before, skipping a gauge made its finding disappear.
- **Planned work** (filters changed, tank refilled) can be logged, so it isn't mistaken for a fault.
- One permission: INTERNET. Plain HTTP to one address inside the encrypted tailnet; the board answers this phone only.

## What the board does

Limits (two rounds in a row), sudden changes, and trends that would reach a limit within 45 days, with the part
explained by load or weather taken out first. It also adds up what no single gauge shows: if one UPS could no longer
carry both loads, the redundancy is gone. This is arithmetic, not a language model.

Measured once on simulated sites that were not used for tuning (2026-12-12):

| | |
|---|---|
| Planted faults found, 100 sites × 60 days | 190 of 200 |
| With limit checks only | 77 of 200 |
| False alarms | 6 in 200 site-months |
| 36 sheets with narrow columns, 1,116 readings | 99.4 % read correctly; all 7 others asked about |
| 60 sheets with wide columns, as if photographed from a monitor, 1,860 readings | 98.3 %; 30 of the 31 others asked about |
| First real photo | 28 of 30; the other two asked about (fixed since, included above) |

## Limits

- Simulator and detector come from the same hands; real faults are messier. Slow battery ageing is missed most.
- Printed sheets only: the reader doesn't do handwriting. All but one of the photos so far are generated.
- A misreading smaller than a gauge's usual scatter can't be noticed (the one above: 74.1 read as 74.7).
- A finding says where to look. It is not a diagnosis and never an instruction to operate equipment.

Try it without a build: `steps/rounds-dev.sh` (allow network for the dev copy in its app info).
