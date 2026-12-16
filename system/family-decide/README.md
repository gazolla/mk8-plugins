# Family decide — secret santa, private polls, quick votes

Deciding together, without anyone seeing what is not hers.

| Capability | What it does |
|---|---|
| `decide.santa.draw` | secret santa for a space or people (3 or more; `exclude` pairs like `ana+pedro`): each person is told **only her own** match, in private |
| `decide.santa.mine` | "quem eu tirei?" — hers only, and only in a private conversation |
| `decide.poll.create` | mode `privada`: each one asked in private, answers secret (closes in 24 h); `rapida`: told to the space (60 min) |
| `decide.answer` | her answer (an option, its number, or open text); one per person, changeable while open |
| `decide.result` | counts per option (or the open answers, shuffled) and who has not answered — never who answered what |
| `decide.close` / `decide.list` | close now (the creator) / her open polls and draws |

A poll closes when everyone answered or at its time, and the result goes to its space (or its
people and the creator). The summary for the family is the assistant's, written from
`decide.result`: this plugin never calls a model.

**Privacy.** No capability returns the whole draw, not even to the organizer. Answers of a
private poll are only taken in private conversations.

**How it fits** (generic contracts only): who asks is the kernel's `principal` stamp; the
participants come from `person.list` in her conversation (only people she reaches); notices are
`owner.notify {to}`. It needs the house's people: with Kiwi used by one person alone it says so.

**Data**: `data/family-decide.json`. **Setup**: none.
