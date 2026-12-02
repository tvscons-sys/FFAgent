# FF AI Support Assistant Backend

Phase 1 builds the document-ingestion and semantic-search foundation. The backend uses FastAPI,
LangChain, LangGraph, and local persistent ChromaDB. Source documents live in the repository-level
`data/` folder. Ingestion is incremental: re-running it upserts stable chunk IDs and does not delete
existing files from the collection.

## Planned flow

```text
data/ -> loaders -> splitter -> embeddings -> ChromaDB -> LangChain retriever -> LangGraph answer flow
```

Excel files use one row per chunk, with the column headers copied into each row chunk and the
workbook/sheet/row stored as metadata. PDFs use hybrid chunking: preserve headings, procedures,
and tables first, then split long narrative sections by token size. This prevents a troubleshooting
step or table row from being separated from the context needed to understand it.

PowerPoint files will be indexed slide by slide. Each slide chunk preserves the slide number,
title, body text, and table text as metadata so answers can cite the correct slide.

The pipeline dispatches chunking by document type: Excel rows and PPTX slides are kept intact,
while PDF, DOCX, TXT, and Markdown units use the reusable hybrid narrative splitter. Adding a new
PDF to `data/` and rerunning `python -m scripts.ingest_documents` automatically loads, chunks,
embeds, and upserts only the resulting stable records.

The ingestion route is currently a placeholder. Implement the pipeline modules in `app/rag/`
before connecting the Android `/chat` request.

## Local setup

```powershell
cd backend
py -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -r requirements.txt
Copy-Item .env.example .env
uvicorn app.main:app --reload --host 0.0.0.0 --port 8000
```

Health check: `GET http://127.0.0.1:8000/health`

## Chat session context

`POST /chat` accepts optional `session_id` (1 to 128 characters) and `history`, an
oldest-to-newest list of up to 10 earlier messages. Each message has a `role` of `user` or
`assistant` and `text` of 1 to 4,000 characters. Send the current question separately in
`query`, not as the last history message. Invalid or oversized values receive HTTP 422;
the backend does not truncate them. Existing requests may omit both fields.

Android chat uses `POST /chat/stream` with the same request body. It returns Server-Sent
Events (`text/event-stream`): `token` events append text as Gemini generates it, followed
by a `done` event containing the normal chat response metadata. If generation fails, an
`error` event is sent. The existing JSON `POST /chat` endpoint remains available for
clients that do not support streaming.

```json
{
	"query": "Is that correct?",
	"session_id": "local-session-1",
	"history": [
		{"role": "user", "text": "What is my tyre pressure?"},
		{"role": "assistant", "text": "The recorded front tyre pressure was 29 psi."}
	]
}
```

Sessions and their history remain client-managed. `session_id` is accepted as client metadata;
it is not stored, used to retrieve history, or returned in the response. For recognized
referential follow-ups, the recent chain of user questions informs intent classification and
document retrieval. The Android app limits this history to the currently selected issue
thread. History is untrusted context, not a source of verified telemetry or manufacturer
guidance. The routing heuristic can still miss ambiguous follow-ups; prior messages are
translated assuming the current response language.
Existing chat metrics continue to record the current question and answer.

`POST /chat/title` accepts `messages` in the same role/text format, with 1 to 10 messages,
and returns a short generated `title`. The Android app sends up to 10 recent messages to
the configured Gemini model after successful replies for automatically named chats. The
title stays on the device; a manually renamed chat is not automatically retitled. If title
generation fails, the existing title remains. Existing conversations are retitled after a
subsequent successful reply, not retroactively.

The Android client classifies each new message against the chat's known issue threads via
`POST /chat/issue`. Clear follow-ups reuse the matching issue; a new problem gets its own
issue ID, and ambiguous classifications ask the customer to choose a thread or start a new
issue. Message history sent for follow-up is restricted to that issue. For unresolved
issues, the app sends only that issue's messages to `POST /chat/ticket-summary` and shows
the editable summary before submission. `POST /tickets` accepts `issue_id` and returns the
original reference on retries for the same issue; another issue in the same chat can still
raise a separate ticket. The Android app also persists each issue's ticket reference and
disables repeat submission only for that issue.

## Personalized telemetry POC

The telemetry POC stores the supplied CSV's raw columns and values in `storage/vehicle_telemetry.sqlite3`.
Import or refresh the local database from the `backend` directory:

```powershell
python -m scripts.import_telemetry "C:\path\to\telemetry.csv"
```

Start Redis locally and configure `REDIS_URL`. Vehicle snapshots are cached as JSON under
`vehicle:{VIN}` for `TELEMETRY_CACHE_TTL_SECONDS` (60 seconds by default). Chat requests may include
`vehicle_vin`; when omitted, `TELEMETRY_DEFAULT_VIN` is used. Explicitly refresh a snapshot with
`POST /telemetry/{VIN}/refresh`.

The default query window starts at `2026-06-19 00:00:00` Asia/Kolkata, represented by
`TELEMETRY_DELIVERY_START_UTC=2026-06-18 18:30:00`, and ends at the current UTC time. This reproduces
the provided query's date filter. The imported CSV is a static POC export and must not be described as
live CBP telemetry. SQLite is isolated behind `TelemetryProvider` so a CBP-backed provider can replace
it without changing chat or context assembly.

Run ingestion from the `backend` directory after starting ChromaDB or using the local persistent
store:

```powershell
python -m scripts.ingest_documents
```

Search the indexed chunks semantically before adding generation:

```powershell
python -m scripts.search_documents "How to unlock the bike manually?"
```

Results include a relevance score, source, location, and chunk text. The default score threshold is
configured by `RAG_SCORE_THRESHOLD`.

Use `python -m scripts.ingest_documents --rebuild` only when intentionally resetting the local
Chroma collection. The normal command is incremental and preserves existing records.