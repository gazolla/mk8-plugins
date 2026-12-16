# tool-vision — Vision Description & Multi-Page Extraction

Describes workspace photos (`jpg`, `png`, `webp`, `gif`) cleanly for MK8 channels and performs structured multi-image extraction (for invoices, receipts, and scanned PDFs rendered via `tool-pdf`) over OpenRouter HTTPS APIs.

## Setup & Onboarding

- **Secret (`OPENROUTER_API_KEY`)**: stored in the encrypted Vault (shared with LLM agents).
- **Optional environment variables (`envFrom`)**:
  - `MK8_VISION_API`: OpenRouter-compatible chat completions URL override.
  - `MK8_VISION_MODEL`: Vision model ID override (defaults to `config.defaultModel`).
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `defaultModel`, `userAgent`, `defaultMaxTokens`, `maxTokensLimit`, `timeoutSeconds`, `maxFileBytes`, `maxFilesPerCall`, `maxResponseBytes`, `defaultPrompt`.

## Capabilities

- `tool.vision.describe` `{file, question?}` — backward-compatible single-image description returning plain text for channels (`telegram`, `discord`, `console`).
- `tool.vision.extract` `{files?, file?, prompt?, schemaJson?, model?, maxTokens?}` — multi-image vision extraction returning `{filesProcessed, model, text, data?}` (parses JSON when `schemaJson` is provided) with MK8's untrusted-data `notice`.

## Safety

- Endpoints are validated with `Net.requirePublic`; image paths stay strictly inside the caller's authorized `Workspace` area (`maxFileBytes`, `maxFilesPerCall`).
- Extracted document text carries the untrusted external-data `notice`.
