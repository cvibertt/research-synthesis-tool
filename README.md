# Research Synthesis Tool (JavaFX desktop)

A native desktop app for building SLR extraction sheets from PDFs with AI assistance. Runs fully locally.

## Requirements
- **JDK 17 or later** — https://adoptium.net/
- **Maven 3.8+** — https://maven.apache.org/download.cgi
- `.env` in this folder with `OPENAI_API_KEY=sk-...` (optional: `OPENAI_MODEL=gpt-4o-mini`)

Make sure `java -version` and `mvn -v` both work from the command line.

## Run
Double-click **`run.bat`** (or from a terminal: `mvn javafx:run`).

First run downloads dependencies (~2 minutes). Subsequent launches are fast.

## Layout
- **Left — PDFs**: click Upload, pick multiple PDFs. Click a PDF to view it. Use ◀ ▶ to paginate. **Drag a rectangle over any text** on the page — the text inside is captured. Click a spreadsheet cell on the right, then press **↪ Send Selection → Cell**.
- **Center — Extraction Sheet**: editable rows (one per PDF), editable columns. Default SLR columns are provided. Use `+ Column`, `Rename Col`, `Delete Col`. Click **Auto-Extract All** to have the AI fill everything for every PDF. Click **Export .xlsx** to save.
- **Right — Chat**: ask anything. Saying *"extract the primary outcome and p-value from each paper"* will auto-add columns (if missing) and run extraction. General questions/summaries stay as chat.

The dividers between panels are draggable.

## Files
- `pom.xml` — Maven config
- `src/main/java/app/Main.java` — entire app
- `.env` — your API key
- `uploads/` — saved PDFs (auto-created)

## Marker (best-in-class table extraction)
The app can optionally preprocess each PDF through [Marker](https://github.com/VikParuchuri/marker), which converts scientific PDFs to structured Markdown with tables preserved in pipe-syntax. When available, extraction quality on table-heavy papers improves dramatically.

Install once:
```
pip install marker-pdf
```
Verify `marker_single --help` works from a terminal.

On upload, the app runs Marker in the background for each PDF and switches to the Markdown output as soon as it's ready — no UI blocking. Chat pane shows progress per file.

`.env` toggles:
- `MARKER_ENABLED=true` (default — set `false` to skip)
- `MARKER_CMD=marker_single` (override if the binary is elsewhere, e.g. `/path/to/venv/bin/marker_single`)

Marker output is cached under `marker_out/<pdf_id>/` so re-runs are fast.

## Notes
- Up to 120k chars of each PDF are sent to the model per extraction call (handles full papers).
- **Vision mode (default on)**: page images are also sent so the model can read tables, figures, and charts that text extraction misses. Disable or tune via `.env`:
  - `PDF_VISION=false` — text-only (cheaper, faster)
  - `PDF_VISION_MAX_PAGES=10` — how many pages to send as images (default 10)
  - `PDF_VISION_SCALE=1.3` — render scale (higher = sharper but larger payload)
- All PDFs stay on your machine; only extracted-text snippets and rendered page images go to OpenAI.
- Default model is `gpt-4o-mini` (vision-capable). Set `OPENAI_MODEL=gpt-4o` in `.env` for higher quality.
