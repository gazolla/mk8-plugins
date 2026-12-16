# Family care — medicines, chores in turns, important dates

Care for the household, reminded on time. Each person sees what is hers and her spaces'; with Kiwi
used by one person alone, everything is the owner's.

| Capability | What it does |
|---|---|
| `care.med.add` | a medicine: 💊 at each time with a 👍 Visto meaning *taken*; not confirmed in `after` minutes (30) → ⚠️ once to `escalate` |
| `care.chore.add` | a chore in turns (`diario`, `dias-uteis`, `semanal:<dia>`): 🧹 to whose turn it is, Visto = done, a point each time |
| `care.date.add` | an important date (`MM-dd`, or `yyyy-MM-dd` for the age): 🎂 7, 1 and 0 days ahead, at 09:00 |
| `care.done` | "tomei" / "lavei a louça": her open medicine or chore of today |
| `care.list` / `care.score` | what is set up (with today's doses and turns) / the chores' scoreboard |
| `care.reset` / `care.remove` | a scoreboard back to zero / removes one of hers |

**Who may remind whom.** Who asks comes from the kernel's `principal` stamp; whom she may reach,
from `person.list` asked in her own conversation: herself, the people she shares a space with, or
one of her spaces. A grandmother who does not use Kiwi is reminded through the family space, so
anyone there confirms. Medicines, chores and dates are set up in a private conversation.

**How it fits** (generic contracts only, no family code): notices are `owner.notify {to, ack}` —
the channels deliver them to that person's or that space's private conversations with a Visto
button (or `/visto <id>`), and answer `notice.ack {id}`. Without the family plugin there is no
stamp: everything is the owner's and notices go to him.

**Data**: `data/family-care.json` (occurrences are kept 60 days). **Config**: `dateHour` (09:00).
Doses past by more than 2 hours when Kiwi was off are not sent late.
