# Kiwi Finance — Invoice Triage, Bookkeeping & Document Signing

Built around the real-world **document synergy** (`gmail` -> `tool-pdf` -> `tool-vision` -> `tool-sqlite` / `tool-postgres` -> `tool-compute` -> `tool-render` -> `tool-pdf.sign`): ingests supplier invoices and receipts, checks duplicates, verifies totals deterministically with `BigDecimal`, generates paginated A4 reports, and applies PKCS#12 PAdES signatures under explicit owner approval.

## 1. Included Plugins

| Role | Plugins |
| :--- | :--- |
| **Front door & agents** | `assistant`, `planner`, `researcher`, `steward`, `troubleshooter`, `writer` |
| **Ingestion & channels** | `gmail`, `gmail-watch`, `email-sender-tool`, `telegram`, `console`, `dashboard` |
| **Document & OCR bridge** | `tool-pdf` (text, `render_pages` PNGs, merge/split/form-fill, PAdES sign/verify), `tool-vision` (multi-page JSON extraction), `tool-render` (A4/Letter PDF reports & charts) |
| **Ledger & reconciliation** | `tool-sqlite` (local ledger + CSV import/export), `tool-postgres` (external accounting DB), `tool-compute` (`BigDecimal`), `tool-filesystem`, `tool-notion`, `tool-datetime`, `tool-search` |
| **Platform & safety** | `vault`, `budget`, `context`, `heartbeat`, `workflow`, `triage`, `platform`, `plugin-installer`, `mk8-registry`, `mcp` |

## 2. Install & Onboarding Notes

```bash
jbang mk8 new kiwi-finance ledger-bot
jbang mk8 onboard ledger-bot
jbang mk8 start ledger-bot
```

- **Automated billing emails in `gmail-watch`:** By default, `gmail-watch` enables `peopleOnly: true`, which ignores `no-reply@` invoices and mailing lists. Once running, tell Kiwi:
  *"Configure gmail-watch to include invoices (`peopleOnly: false` and `notifyQuery: \"has:attachment (invoice OR receipt OR statement OR bill)\"`)."*
- **PAdES Digital Signing (optional):** Store `PDF_KEYSTORE_B64` (base64 `.p12`/`.pfx`) and `PDF_KEYSTORE_PASSWORD` in the Vault when ready to sign reports or approval memos.

## 3. End-to-End Document Playbook

1. **Ingest:** Save PDF/image invoice attachments from `gmail` (`tool.gmail.attachments`) or send receipt photos via Telegram.
2. **Extract:** Call `tool.pdf.extract {op: "text"}`; when `looksScanned: true`, call `tool.pdf.extract {op: "render_pages"}` and pass rendered PNGs to `tool.vision.extract` with a JSON schema (`vendor, taxId, invoiceNumber, date, currency, total`).
3. **Deduplicate & Store:** Query/insert into `ledger.sqlite` via `tool-sqlite` (checking `vendor + invoiceNumber` duplicates) or bulk-import bank statements with `tool.sqlite.import_csv`.
4. **Report & Approve:** Reconcile totals with `tool-compute`, export CSVs via `tool.sqlite.export`, generate a paginated A4 summary PDF with `tool-render`, and optionally approve `tool.pdf.sign` before filing or mailing a draft.
