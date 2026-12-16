# Vision — what is in a picture

Describe a picture: a pantry or fridge (with the groceries listed, one per line, with amounts), a
receipt or a handwritten note (transcribed). Kiwi's channels use it for the photos you send, the
same way they use the audio tool for voice messages: the photo becomes text for the assistant.

| Capability | Input | Result |
|---|---|---|
| `tool.vision.describe` | `file` (in the workspace: jpg, png, webp, gif; at most 20 MB); `question` (optional: what to look for) | The description |

Model: `openai/gpt-6-luna` by default, any OpenRouter model that reads images with `MK8_VISION_MODEL`.

## Setup: from the chat

You need an OpenRouter key, `OPENROUTER_API_KEY` — the same key Kiwi's agents may already use.
Without it, the tool answers that `OPENROUTER_API_KEY is not set`; Kiwi asks you for it and it
goes straight into the vault. Pictures are billed by OpenRouter on your key.

## Install

Ask Kiwi: *"install the tool-vision plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-vision), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` reads pictures in that
principal's areas (`helpers/Workspace.java`); no stamp: the workspace. A channel describing a photo
it received keeps it in the workspace's `.chat/photos/` only until it is described.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/tools/tool-vision`; it is tested by its `regression.json` (on an isolated kernel, at install) and the `VisionTests` suite.
