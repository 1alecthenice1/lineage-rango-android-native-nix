# Bench

An engineering reading app (build 28): computing infrastructure and hardware utilization, and
how software maps onto the hardware it runs on — across embedded systems, IoT, industrial
automation, RF and signals, infrastructure, silicon and critical facilities. It collects public sources, ranks them on
the phone, and asks Claude only when you tap.

## Sources

All public, no logins; checked by hand on 2026-12-05 (`Source.java`).

- **Blogs and magazines (32):** Hackaday, LWN, Interrupt (Memfault), Embedded.com, Embedded
  Artistry, Bootlin, Zephyr, CNX Software, Golioth, Pete Warden, IEEE Spectrum, Chips and Cheese,
  SemiAnalysis, SemiWiki, EE Journal, Ken Shirriff, bunnie, Phoronix, ServeTheHome,
  Cloudflare, Meta Engineering, Oxide, Jane Street, Marc Brooker, Dan Luu, Brendan
  Gregg, RTL-SDR.com, Daniel Estévez, GNU Radio, Industrial Cyber, SecurityWeek ICS/OT, RealPars.
- **Critical facilities and the data center industry (build 33, checked 2026-12-11):**
  DatacenterDynamics, Data Center Knowledge, Data Center Frontier, DataCenterPost, Uptime
  Institute Journal, Open Compute Project, EC&M (NEC, maintenance, power quality). Filtered by topic keywords:
  Consulting-Specifying Engineer, Schneider Electric, POWER magazine, Utility Dive. Not used:
  Mission Critical Magazine (no feed), NFPA news (feed gone), Eaton (403), Vertiv (feed stale
  since 2023), r/datacenter (Reddit blocks VPN addresses anyway).
- **Papers:** arXiv's API (cs.AR, eess.SP, eess.SY, cs.DC, cs.NI, cs.ET, cs.OS, cs.PF, cs.CR);
  arXiv's RSS is empty on weekends, the API isn't.
- **Discussion:** Hacker News through Algolia (keyword queries, ≥ 40 points, last 7 days),
  Lobsters tags, the PLCtalk and EEVblog forums (replies folded into their thread).
- **Talks:** FOSDEM (selected tracks; the 4 MB schedule is streamed), media.ccc.de (the 8.5 MB
  feed is streamed and cut off after 120 items).

Broad sources (magazines, Phoronix, CCC, …) keep only items that match a topic's keywords. A
source that fails sits out 30 minutes, doubling to 12 hours.

Removed in build 33: The Next Platform (its address no longer resolves) and the five
subreddits (Reddit answers anonymous feed requests from VPN addresses with 429, and the phone
is almost always on a VPN, so they were sitting out nearly all the time).

The same article from several places is one item: a blog post that is also on Hacker News shows
once, with the discussion attached. The item page shows the thread's best comments (Hacker News
in its ranked order, Lobsters by score).

## Ranking (on the phone)

- Items are embedded on the Tensor TPU by the same EmbeddingGemma server the art feed's search
  uses (256-dim Matryoshka cut of the 768-dim vectors).
- **For you:** relevance + freshness (3-day decay) + discussion quality, then a pick that spreads
  sources, and every 7th card is a surprise from the last four days.
- **Relevance:** before any saves, the best match against six topic seeds plus "software that
  fits its hardware"; then 60 % similarity to a profile of saved (weight 1) and opened (0.3)
  items + 40 % seeds; "Not for me" items push similar ones away.
- **Without the TPU** (Nix-on-Droid not running, or the dev copy) it falls back to keyword topics.
- **Search** by meaning (TPU) or keywords; **More like this** on every item.

## Claude on a tap

**Explain** (core idea, software↔hardware mapping, what's new, limits) and **How would I use
this?** (on the reader's own hardware, from the editable *My hardware* text), with follow-ups.

- Through art-ask in Nix-on-Droid (`context: "article"`, its own instance `art-askd … bench`)
  on the user's own Claude login, Sonnet, no tools.
- Claude gets the title, the article text Bench fetches at that moment (scripts and navigation
  dropped, ≤ 24,000 characters), the top comments, and the hardware text for the second button.
- Answers live for the app session.
- Check on a computer: Ken Shirriff's DTL chip teardown, Explain in 10 s.

## More (build 28, second round)

- **Try it…** under a "How would I use this?" answer: an experiment folder
  (`~/experiments/<title>-<date>/README.md` with the article, links and Claude's plan) on the build host,
  proto or the phone, opened in Workstation with a draft first message (ws-agent `new_project`;
  Workstation accepts it only from Bench, which Android vouches for).
- **Notebook:** Save and every Claude answer append to `~/bench/notes/YYYY-MM.md` in
  Nix-on-Droid (`bench-note`, content passed as arguments). **Listen** reads an answer aloud
  with Android's on-device speech.
- **Offline:** while charging on Wi-Fi, a job refreshes sources and keeps the article text of
  the top 30 cards on disk; TPU embedding only when the phone is cool (thermal status ≤ light,
  battery < 40 °C).
- **Markers:** "mentions your hardware" (product names and part numbers from My hardware,
  case-sensitive) and "has code" (papers and talks that link a repository).
- **Themes:** this week's items clustered on the phone (k-means on the embeddings), labelled by
  typical title words, rising ones marked. **Connections in my saves:** one Claude request over
  the saved pieces — links across fields and a weekend experiment.
- **Suggested sources:** sites you save or open from at least twice that Bench doesn't read;
  their feed is found and checked, and added only on yes.
- **Your projects:** the build host's weekly upstream-watch findings as a feed, served read-only on the
  tailnet (port 8099 on tailscale0 only) and fetched through the phone's tailnet proxy.

## Privacy

- Nothing leaves the phone except the source fetches and, on a tap, the Claude question.
- Saved / opened / dismissed state and embeddings stay in the app's files.

## Permissions

- Privileged app (sepolicy 0003 lets priv apps reach the Nix app's sockets — no new rule).
- `INTERNET`, and Nix-on-Droid's `RUN_COMMAND`, pre-granted, to start the TPU server and art-ask.
- With LineageOS's restricted networking on, allow network for it in its app info.

## Development

`steps/bench-dev.sh` builds a dev copy on the build host and installs it next to the system app. It talks to
Claude over 127.0.0.1, so allow its network access. It can't reach the TPU server, so it ranks by
keywords.

## Documents: a long manual, read for a job (build 35)

Explain and "How would I use this?" see an article. A manual of 300 pages needs something else: somebody who knows what you are
working on and looks it up. **Documents** (first chip on the main screen; or share a PDF or a link to "Use for my job") keeps manuals,
standards and papers on the user's own board and asks: *What are you working on?*

The answer starts with **Helps**, **Helps in part** or **Doesn't help**, then says what matters for that job with page numbers, what to do
next, and what is not in the document and where to look instead. Follow-ups continue from there. It is told never to write a switching
sequence, only what the approved procedure has to cover.

1. The app sends the PDF to the board (after asking); the board turns it into text in a sandbox without network and keeps the text only.
   For a link the board fetches the page itself, from public addresses only.
2. A question goes to art-ask on the phone (context `document`). Claude sees the headings with their pages and names up to six pages
   and three searches, like a person using the contents page.
3. The board adds what its own search finds (word search, then EmbeddingGemma on the 40 best passages) and sends **whole pages**, about 10.
4. Claude answers from those, and may ask for one more search first.

**All documents at once:** the board ranks every page of the library and names up to five documents; Claude picks pages from their
contents pages; the answer cites document and page, like (A p. 71). Letters stay the same through a conversation. With seven
documents in the library, 13 of 14 questions were answered from fitting documents, or rightly turned down, at the first try; the fourteenth
failed because a long contents page had been cut too short, which was fixed and checked again (2026-12-12, $0.06 to 0.10 and about 20 s a question).

**Every page number is a link** to that page's text on the board: advice about equipment has to be checkable.

Measured on public manuals of 87 to 316 pages with nine questions not used for tuning (2026-12-12): 12 of 13 expected facts in the
answers, both questions the document couldn't answer recognised, no page number that hadn't been sent; about 14,000 tokens and 15 to 20 s
per question. The first 24,000 characters, which is what Explain uses, failed on four of four. The whole document did as well for 5 to 10
times the price (two questions).

Limits: PDFs with real text (no scans, no drawings), English, pages counted as in the PDF. What you may put in is up to whoever owns the
document: work documents need the employer's permission.

Checked on the phone with build 35 (2026-12-12): a finding in Rounds → Ask my manuals → answer from the fitting manual after about 35 s, page
numbers open their pages.
