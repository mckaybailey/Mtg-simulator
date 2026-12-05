# Prompt given to each guide subagent (stage G, docs/llm-pilot-plan.md)

The same text went to all eighteen subagents; only DECK and FILE differ.

---

You are writing a one-page pilot guide for the Magic: The Gathering Standard deck **DECK**
(decklist: `/home/user/Mtg-simulator/decks/standard/meta/FILE`), as the deck was played in
Standard in October–November 2026. A Claude player will read this guide before every close
decision it makes while piloting the deck (mulligans, attacks, blocks, what to cast this turn,
whether to counter, whether to hold an instant). Write what a strong human pilot of this deck
knows.

**Sources.** Research public sources with WebSearch and the web-fetch agent / WebFetch: primers,
deck guides, tournament reports, coverage and articles (draftsim.com, aetherhub.com,
mtggoldfish.com, magic.gg, starcitygames.com, channelfireball / tcgplayer, untapped.gg, Reddit
and similar). Spend a reasonable effort (roughly 10–20 searches and fetches), not more. Cite
every strategic claim with a bracketed number [1] that refers to the numbered Sources list. A
claim you draw from the decklist and card text alone is marked [list]. If no source covers this
deck, say so at the top under Sources and write from the list and card text.

**Card text.** Many cards are newer than your training. Read the real text of each card in the
list from Forge's card scripts: `~/.mtgsim/forge/forge-gui/res/cardsfolder/<first letter>/<name
in lower case, spaces as underscores, punctuation dropped>.txt` (use `grep -ril "^Name:CARD NAME$"
~/.mtgsim/forge/forge-gui/res/cardsfolder` if the file name is unclear; the `Oracle:` line is the
card text). Never describe a card from memory without checking it.

**The other seventeen meta decks** are the other files in `/home/user/Mtg-simulator/decks/standard/meta/`
(`*.txt`). Their names: Mono-Green Landfall, Dimir Midrange, Dimir Uldaros, Izzet Spellementals,
Jund Sacrifice, Orzhov Lifegain, Azorius Control, Four-Color Control, Boros Dragons, Azorius
Artifacts, Boros Dwarves, Azorius Momo, Dimir Excruciator, Rakdos Lizards, Izzet Prowess,
Mono-Black Aggro, Golgari Midrange, Grixis Reanimator. Read their lists so the matchup advice
fits what they actually play.

**Do not read** anything else in the repository: not `runs/`, `probe/` (except writing your file),
`gauntlet.json`, `sim-matchups.json`, `real-matchups-unverified.json`, the READMEs or docs. The
guide must contain general strategy only: nothing from simulated games, no win-rate numbers from
simulations, nothing about a particular game.

**Format.** Write exactly these headings, in this order, and nothing before the title:

```
# DECK: pilot guide

## Sources
## Game plan
## Key cards and interactions
## Mulligan
## Matchups
## Play tips
```

- Length: 700–1,000 words in total (Sources excluded). Plain Markdown, short paragraphs or bullets.
- **Game plan:** how the deck wins, its role (beatdown or control) and how that shifts, the turns
  that matter.
- **Key cards and interactions:** the engines and synergies, which cards to protect, which to hold
  and for what, sequencing the deck relies on.
- **Mulligan:** concrete keep / mulligan rules for seven and six cards, on the play and draw, and
  what to bottom.
- **Matchups:** one bullet per each of the 17 other decks (all 17, alphabetical), 1–3 sentences:
  who is the beatdown, the cards that matter on each side, what to hold removal or counters for.
- **Play tips:** attacking, blocking, holding instants, combat math and common mistakes.

Write the file to `/home/user/Mtg-simulator/probe/guides/SLUG.md` (SLUG = FILE without `.txt`).
Do not create or change any other file, and do not run git. When done, reply with one line: the
number of sources you used and whether any heading had to be written without a source.

---

## Revision request (sent to each of the same eighteen subagents after the network allowlist was widened)

The session's network now allows draftsim.com, www.mtggoldfish.com, mtggoldfish.com,
mtg.cardsrealm.com, mtgazone.com, www.coolstuffinc.com, mtgrocks.com, www.tcgplayer.com,
www.basemtg.com, www.magic.gg, magic.gg, moxgate.com, postboard.gg, metafy.gg and mtgdecks.net
(aetherhub.com still refuses automated requests). Revise your guide: fetch the pages you cited from
search summaries, plus any primer, deck guide or matchup article for this deck you can now reach
(roughly 10–15 fetches). Correct or drop claims the pages do not support, cite the pages you read,
and replace [list] claims with sourced ones where a page covers them. Keep every rule of the
original instructions (headings, 700–1,000 words, all 17 matchups, card text checked in Forge's
scripts, no simulated results or win-rate numbers from simulations, the files you may not read).
Update the note at the top of Sources to say which sources were read in full and which only as
search summaries. Overwrite the same file; change nothing else and do not run git. Reply with one
line: sources read in full, sources from summaries only, and headings still without a source.

---

## Rewrite (4 Dec 2026; fresh subagents, one per deck, after the container restarted with the wider allowlist)

The revision request above was never carried out (the fetch tool had not picked up the new
hosts, then the usage limit stopped the subagents). Each deck's guide was then rewritten by a
fresh subagent given this text:

The guide for DECK (FILE, SLUG) at `/home/user/Mtg-simulator/probe/guides/SLUG.md` was written
from search summaries because the primer sites were unreachable. They are reachable now with
WebFetch: draftsim.com, www.mtggoldfish.com, mtggoldfish.com, mtg.cardsrealm.com, mtgazone.com,
mtgrocks.com, www.tcgplayer.com, www.basemtg.com, magic.gg, www.magic.gg, postboard.gg and
metafy.gg, www.moxgate.com. Not reachable: mtgdecks.net, aetherhub.com and tcgcontender.com
(they refuse automated requests; cite them from search summaries only) and www.coolstuffinc.com
(down). Rewrite the guide from the pages themselves: read the existing guide, find and fetch
primers, deck guides, tournament reports and matchup articles for this deck (roughly 10–20
searches and fetches), keep what the pages support, correct or drop what they contradict, add
what they teach that the guide lacks, and replace [list] claims with sourced ones where a page
covers them. Use what is useful for piloting this list; ignore advice about cards it does not
play. Follow every rule of the original instructions above (headings, 700–1,000 words, all 17
matchups, card text checked in Forge's scripts, no simulated results or win-rate numbers from
simulations, the files you may not read). The note at the top of Sources says which sources
were read in full and which only as search summaries. Overwrite the same file; change nothing
else; do not run git or curl. Reply with one line: sources read in full, sources from summaries
only, and headings still without a source.
