# Audio — speech to text and text to speech

Transcribe a recorded file (a voice note, a meeting, a podcast) or turn a text into an **MP3**.
Both go through [OpenRouter](https://openrouter.ai)'s audio API with your own key. Kiwi's
channels (Telegram, Discord) also use it to understand voice messages and answer them by voice.

| Capability | Input | Result |
|---|---|---|
| `tool.audio.transcribe` | `file` (in the workspace: ogg/opus, mp3, wav, m4a, flac, webm; at most 25 MB); `language` (optional, improves accuracy) | The text |
| `tool.audio.speak` | `text` (plain sentences, at most 4,000 characters); `output` (an `.mp3` in the workspace); `language` (pt-BR by default); `voice`; `preview` | The MP3, sent to the owner's chat unless `preview` |

Models, chosen with environment variables:

| Purpose | Default | Variable |
|---|---|---|
| Transcription | `openai/whisper-large-v3-turbo` | `MK8_TRANSCRIBE_MODEL` |
| Speech | `microsoft/mai-voice-2.1-flash` | `MK8_SPEECH_MODEL` |
| Voice | the model's first voice for the language | `MK8_SPEECH_VOICE` |

## Setup: from the chat

You need an OpenRouter key, `OPENROUTER_API_KEY`. It may be the same key Kiwi's agents already
use. Without it, the tool answers that `OPENROUTER_API_KEY is not set`. Kiwi then asks you for the
key, and it goes straight into the vault, never into the conversation.

1. Go to <https://openrouter.ai/keys> and choose **Create Key**.
2. Paste the key when Kiwi asks. An environment variable of the same name also works.

Audio is billed by OpenRouter on your key. Files must be inside the workspace: a path outside it
is refused.

## Install

Ask Kiwi: *"install the tool-audio plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-audio), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`, `Workspace.locate`): a relative path is in her home area,
`<area>:path` in another of her areas (a space she shares); the primary's home is `workspace/`
itself, any other area `areas/<area>/`. A conversation of nobody the policy knows has no files.
No stamp: `workspace/`, exactly as before.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/audio`.
