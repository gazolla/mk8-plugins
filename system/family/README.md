# Family — Kiwi for a household

Several people talk to the same Kiwi, each in her own conversations: who is in the house (`admin`,
`member` or `child`, plus optional family `relation` in English such as `dad`, `mom`, `son`,
`daughter`, `grandpa`, `grandma`, `uncle`, `aunt`, `cousin`), spaces of people, and recados between
them. Everything that knows what a person is lives here; the rest of Kiwi only applies a generic
access policy.

| Capability | What it does |
|---|---|
| `person.list` | who is in the house (a member sees only the people she shares a space with) |
| `person.add` / `person.update` / `person.remove` | the people of the house (admin; `guarded`) |
| `space.set` | a space and who is in it (admin; `guarded`) |
| `space.notify` | a recado, delivered only in that person's conversations |
| `access.policy` | the house's access policy (for plugins that need it at start) |

**How it fits** (no other plugin knows about the family):

- It is the Kiwi's `accessPolicy` provider: it publishes `access.policy` — principals with their
  sessions, accounts, `guarded` (admins) and `notices` (admins). The kernel's `AccessInterceptor`
  refuses a `guarded` capability (approvals, keys, installs, people) called from a member's
  conversation; the channels let in the registered accounts and send the system's notices only to
  admins; the context keeps one profile per person.
- The channels introduce themselves (`channel.accounts`: their session prefix and the accounts
  they allow by their own configuration); the first time, every one of those accounts is the
  owner's — the registry starts with her as admin ("Dono": `person.update` gives her real name).
- A recado is `owner.notify {to}`: the channels deliver it only to that person's accounts.

**Data**: `data/family/users.json`. **Setup**: none. Remove the plugin and Kiwi is one owner again.

## Access

`person.invite {name, spaces?, role?, relation?}` (guarded) returns a one-time code — 8 characters, valid
24 hours. The person sends `/entrar <code>` to Kiwi in a private conversation on any channel; the
channel publishes `channel.join {account, code}`, and the family adds her with that account (the
publishing channel's: no channel speaks for another), in the invite's spaces (including the house's
admins in `familia` so recados work both ways at once), then publishes the
new policy and asks the assistant (`chat.prompt`) to welcome her in her conversation and to tell
whoever invited her, in the one the invite was made in. A code that is not valid is answered with
`channel.refused {channel, account, reason}`, which the channel says with its own text. A code is spent on use; five wrong tries in an hour from one account
are refused, even with the right code. A removed person's sessions go to `revokedSessions` (the
kernel refuses them at once, routines included) until she is added again. The policy carries each
principal's `home` and `areas` (her id and her spaces). A group is tied to a space with `/espaco <space>` sent in it by an admin who is a member (`channel.link`; `-` unties it); the policy lists it in `groups`, and there each person reaches only that space. The answer goes to her in private. A recado (`space.notify`, `voice` to have it spoken) is kept in `data/family/recados.json` until seen: `notice.ack` from her channel marks it and tells whoever sent it; an unseen one is brought up once when she next talks to Kiwi an hour or more later (`chat.prompt`). `recado.list`: hers.

## A child

A person with role `child` (legacy `crianca` also accepted) is never an admin. Her principal in the policy carries generic fields
the rest of Kiwi applies without knowing what a child is:

- `deny` (default `config.childDeny`, `["external"]`): the kernel refuses her, from any of her
  conversations, every capability tagged so (`external` sends outside the house; add `web` to keep
  her off the open internet). The refusal says `denyNote` — "peça para <her guardians>" — and the
  assistant offers to leave them a recado.
- `quiet` (default `config.childQuiet`, `21:00-07:00`; `-` for none): the channels keep her
  messages from the assistant then; notices to her still arrive.
- `guidance` (`config.childGuidance`, with her name, age and guardians): how the assistant talks
  with her, from `context.status`.

`person.update {id, quiet?, deny?, guardians?, born?}` (an admin) sets them; guardians are adults
who share a space with her (none named: the house's admins).

