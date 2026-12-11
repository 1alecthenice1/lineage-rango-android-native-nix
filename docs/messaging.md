# Messaging (build 29+)

The ROM ships LineageOS's Messaging (AOSP Messaging, `packages/apps/Messaging`), patched by
`patches/packages/apps/Messaging/0001-*.patch`. SMS/MMS only — RCS needs Google Messages
(Google's Jibe servers serve no other client).

| Feature | How |
|---|---|
| **Copy code** | When the newest text in a notification carries a one-time code, the notification gets "Copy 482917". The detector (`rango/Otp.java`) wants 4–8 digits (or 3+3 with a dash/space) near *code / OTP / verification / PIN / login …*, and skips amounts, times, dates, phone, card and order numbers. On 26 hand-picked cases and 5,753 test texts it never took a non-code for a code. The clip is marked sensitive (hidden in the clipboard preview). |
| **Send later** | Long-press Send → In 1 hour / Tonight / Tomorrow morning / pick a date and time (the old SIM / subject action is in the same menu). Each scheduled message is stored in the app's preferences with an exact alarm (`USE_EXACT_ALARM`). Alarms are re-armed after a reboot or update, and a message whose time passed while the phone was off goes out then. A bar above the compose box lists them: Send now / Edit / Cancel. Text only: attachments live in a scratch area that gets cleared. Sending keeps any newer draft in that conversation (`insertNewMessageKeepingDraft`; normal sending clears the draft). |
| **Scam warning** | See below. |
| **Read with Claude** | Long-press a picture → *Read with Claude* opens [Read with Claude](art-feed-claude.md) on it (several pictures go as pages, up to 6). |
| **Look** | Always dark: per-app night mode plus an Everforest palette (`res/values-night/rango_everforest.xml`), muted per-contact bubble tints, green-tinted own bubbles. |

## Scam warning

When an SMS or MMS (group texts too) arrives from someone who isn't a contact, its text is embedded **on the phone's
TPU**. The embedding server is Nix-on-Droid's EmbeddingGemma 2 (`tpu-embedd`, the same one the
art feed and Bench use). A logistic regression shipped in the APK (`res/raw/rango_scam_model`,
768 weights + bias, 3 KB) then scores the embedding. Nothing leaves the phone. Only a flag and
the sender are stored, never the text or the score.

The text score alone mistakes real business texts (codes, bank alerts, pharmacy notices) for
scams. So the sender decides first:

- contacts, and senders you marked **Not a scam**, are never checked;
- a code message without a link is never flagged;
- short codes (3–6 digits, letter names) need a score of 0.97 — businesses use them;
- other senders (10-digit numbers, email addresses) are flagged from 0.85.

A flagged text gets "⚠ Possible scam" in the notification and a warning line in the bubble, and
its links and numbers can't be tapped. Long-press → *Not a scam* trusts the sender and removes
its warnings. The notification waits at most 2.5 s for the verdict. If the TPU server has to
start first and the verdict comes later, the notification is updated quietly.

**Your own labels.** Long-press → *Mark as scam* or *Not a scam* keeps that text's embedding
(768 numbers, never the text) with your label in Messaging's private files, at most 500, oldest
dropped first. When a new text's embedding is within cosine 0.90 of one you labelled, your label
decides instead of the shipped model — the filter adapts to the scams you actually get, without
retraining and without anything leaving the phone. (Contacts are still never checked.)

**Training and evaluation.**

- Training data: the UCI SMS Spam Collection (2011, ham 4,827 / spam 747) plus 117
  modern US smishing and everyday texts written for this purpose (toll, parcel, bank, government,
  job offers, wrong-number openers, crypto, prizes, codes, appointments, deliveries, bank alerts).
  No real user messages were used.
- On a separate held-out set of 62 texts written afterwards in different wording (32 scams /
  30 normal), the text score gives **AUC 0.88**. At 0.85 it catches **21 of 32 scams** and
  flags **2 of 30 normal texts**.
- Both false alarms were business texts (a WhatsApp code, an Amex purchase alert). The sender
  rules above remove those in practice; that part is reasoned, not measured.
- **Not caught:** wrong-number openers ("Hi Kevin, it's Sophia…") and family-emergency texts
  score like real messages. No text classifier separates them; be careful with any first
  message from an unknown number.

**Why Messaging became privileged.** The embedding server accepts only `priv_app` peers
(`patches/system/sepolicy` 0003). Messaging used to run as `untrusted_app`; it requests no
privileged permissions, so the move needs no allowlist. It still can't run commands in
Nix-on-Droid: it parses MMS from strangers, so it doesn't get `RUN_COMMAND`. When the server
isn't running, Messaging sends one broadcast to NixBridge (`TpuEmbedStart`, signature
permission `lineage.rango.permission.START_TPU_EMBED`), which runs exactly
`tpu-embedd start --quiet`. Without Nix-on-Droid or the model nothing is flagged.

**Limits.** Only the text of an MMS is checked, not its pictures. The weights (and your labelled
examples) belong to one embedding
model: a different `tpu-embedd` model needs retraining.
