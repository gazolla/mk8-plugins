# tool-pdf — Native PDFBox & PAdES Digital Signature Tool

Native MK8 PDF tool built on Apache PDFBox `3.0.8` and Bouncy Castle (zero external Poppler/Ghostscript binaries). Pairs directly with `tool-render` (styled report generation) and `tool-vision` (OCR/extraction on rendered PNGs of scanned PDFs).

## Setup & Onboarding

- **Reading, page rendering, merging, splitting, and form-filling require zero secrets.**
- **Optional Vault secrets (`secrets`)**:
  - `PDF_KEYSTORE_B64`: base64-encoded PKCS#12 (`.p12` / `.pfx`) certificate for `tool.pdf.sign`.
  - `PDF_KEYSTORE_PASSWORD`: passphrase for the PKCS#12 keystore.
  - `PDF_KEY_PASSWORD`: optional separate private-key passphrase.
  - `PDF_DOCUMENT_PASSWORD`: default password for encrypted input PDFs (e.g., bank statements).
- **Optional environment variables (`envFrom`)**:
  - `PDF_KEYSTORE_PATH`: filesystem path to a `.p12`/`.pfx` file (alternative to `PDF_KEYSTORE_B64` / workspace `keystoreFile`).
  - `PDF_TSA_URL`: public RFC 3161 TSA URL.
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `defaultDpi`, `maxDpi`, `maxPagesPerExtract`, `maxPagesPerRender`, `maxChars`, `scannedCharThreshold`, `maxPdfBytes`, `defaultKeystorePath`, `defaultSignatureReason`, `defaultSignatureLocation`, `tsaUrl`, `timeoutSeconds`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.pdf.inspect` `{file, password?}` — returns page count, metadata, AcroForm fields, embedded signature verification status, and `looksScanned` flag.
- `tool.pdf.extract` `{op: "text|render_pages", file, startPage?, endPage?, dpi?, outputDir?, maxChars?, password?, announce?}` — extracts selectable text (reporting `looksScanned` when low text suggests a scan) or renders pages to workspace PNGs for `tool-vision`.

### Edit & Digital Sign (`guarded: true`, `sensitive: true`)
- `tool.pdf.edit` `{op: "merge|split|fill_form|stamp", output, file?, files?, startPage?, endPage?, fields?, flatten?, stampText?, password?, announce?}` — merges/splits workspace PDFs, fills AcroForm templates, or adds page stamps.
- `tool.pdf.sign` `{op: "sign|verify", file, output?, keystoreFile?, alias?, reason?, location?, contact?, tsaUrl?, password?, announce?}` — applies a PKCS#12 PAdES (`ETSI.CAdES.detached`) incremental signature or verifies CMS/ByteRange integrity.

## Safety

- All PDF and rendered PNG paths are strictly confined to the caller's authorized `Workspace` area and checked against symlinks and size bounds (`maxPdfBytes`).
- PAdES signing private keys stay inside the Vault (never passed through LLM prompts) and require explicit owner approval (`guarded: true`, `sensitive: true`).
- Extracted PDF text is wrapped under MK8's untrusted external-data `notice`.
