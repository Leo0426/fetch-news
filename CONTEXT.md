# CONTEXT.md

## Product

fetch-news is a self-hosted news aggregator and RSS proxy.

It receives HTTP requests for route paths, fetches content from source websites or APIs, normalises it into a common feed model, and returns RSS 2.0, JSON Feed 1.1 or JSON. It also stores fetched items in a local SQLite database, serves a reader UI, and optionally generates AI summaries through Ollama, OpenAI-compatible Chat Completions / Responses, Anthropic Messages or Gemini generateContent.

The project is intentionally smaller than RSSHub. Core mechanics:

- route matching
- source fetching
- parsing and normalisation
- in-memory caching and persistent conditional RSS refresh
- RSS 2.0, JSON Feed 1.1 and JSON rendering
- SQLite persistence (items, bookmarks, AI cache, fetch log)
- background scheduling per route
- local AI summarisation (Ollama)
- reader UI (Thymeleaf + HTMX + Alpine.js)
- read state, bookmarks, FTS5 search, and daily briefings
- optional Feishu immediate and scheduled digest delivery
- route config UI at `/index`

---

## Stack

| Layer | Technology |
|---|---|
| Framework | Spring Boot 4 / Spring MVC |
| Java | 25 |
| Templates | Thymeleaf + HTMX + Alpine.js |
| HTTP client | Java built-in `HttpClient` |
| Parsing | JSoup (HTML/XML) · Jackson (JSON) |
| Cache | Caffeine — in-memory, per-route TTL |
| Persistence | SQLite via `sqlite-jdbc` |
| AI | Ollama / OpenAI Chat Completions and Responses / Anthropic Messages / Gemini generateContent — full-text extraction + Chinese summarisation |
| Build | Gradle |

---

## Pages

| URL | Purpose |
|---|---|
| `/index` | Route config: enable/disable, TTL, schedule, mount aliases, health, AI settings |
| `/index#subscriptions` | Browse sources, discover feeds from a website, import OPML, enable fetching and open saved history |
| `/reader` | Digest reader — recent items grouped by source |
| `/reader/article?link=…` | Saved-content reading page — source text, labeled cached extracts, and explicit read/bookmark actions |
| `/reader/bookmarks` | Organize personal bookmarks by tag and read state |
| `/reader/search` | Browse history, see source counts, search saved content and reopen personal filters |
| `/reader/search/read-source` | Preview and confirm a single source's unread items across pages |
| `/reader/mutes` | Manage personal rules for hiding stories in the digest and briefing |
| `/reader/briefing` | Daily briefing grouped by category |
| `/login` | Username/password or access-token sign-in, followed by an HttpOnly browser session |
| `/account` | Manage your password, named access tokens, RSS key, OPML export and sign-out |
| `/index#users` | Owner manages members, their credentials, bookmarks, read marks and pick feedback |
| `/<route-path>` | RSS 2.0, JSON Feed 1.1 or JSON output |

### Access control

`AuthFilter` gates every request except `/login`, `/logout`, the favicon, and assets listed in `FrontendAssetResource.ASSETS`. It is on by default; `fetch-news.auth.enabled=false` (`FETCH_NEWS_AUTH_ENABLED=false`) attaches the owner account to every request instead.

- **Account** — one username, one optional salted password hash and a stable ID shared by every login method. The built-in `admin` (ID 1) is the only administrator. It creates members with a password or an initial access token. On upgrade, existing accounts keep their IDs, RSS keys, tokens and reading data. Members with an existing token can use it to sign in and set a password in `/account`.
- **Access token** — a named credential belonging to one account. Holders can create several, copy each new secret once, and revoke them individually. Only hashes live in `account_tokens`. Clients may use a token for browser login, as a Bearer token, or as an HTTP Basic password.
- **Browser session** — signing in sets the HttpOnly `fn_auth` cookie to a separate expiring session secret. Logout ends that session. Revoking a token ends the sessions issued from it. Changing the password or disabling the account ends all its browser sessions. The first request with a supported legacy token cookie exchanges it for a session.
- **Feed key** (`fk_…`) — read-only secret for RSS readers, accepted only on feed GETs via `?key=` or the Basic password. It never opens reader or admin pages, so a leaked feed URL exposes only feed output.
- **Roles** — `ADMIN` reaches everything; `MEMBER` reaches `/reader/**`, `/account/**`, and feeds. `/index/**` is admin-only. Members opening `/` or `/index` are redirected to `/reader`.
- **Bootstrap** — when the owner has neither password nor token, startup generates a token and logs it once. `FETCH_NEWS_ADMIN_TOKEN` (property `fetch-news.admin-token`, ≥16 cookie-safe characters) pins the owner’s primary access token and provides a recovery path.
- **Hardening** — browser writes using a session cookie or HTTP Basic credentials validate the origin’s scheme, hostname and port, including forwarded values behind a reverse proxy; the cookie is `SameSite=Lax`, `HttpOnly`, and `Secure` behind HTTPS (`X-Forwarded-Proto`). Paths with matrix parameters, dot segments, or encoded separators are rejected so filter and handler mapping cannot disagree. Redirects are relative so they stay correct behind TLS-terminating tunnels. Feed responses are `Cache-Control: private`.
- **Per-user state** — reader controllers use `CurrentUser.id()` for bookmarks, read marks and pick feedback. The owner can inspect or edit these records for a selected account at `/index/users/{id}/content`, including disabled members.

### UI behavior

- `admin.css` provides the shared light, eye-care and dark palettes, responsive layouts, visible keyboard focus, and reduced-motion support. All full pages load `theme.js` before their stylesheets to apply the browser's saved preference or follow the system appearance by default.
- `ui.js` owns safe preference storage, transient status messages, progressive reveal, and reading progress. `reader.js` owns reader filters, actions, source navigation, and keyboard shortcuts. `admin.js` owns the HTMX navigation shell, mobile drawer, and modal focus management.
- Assets are explicitly served by `FrontendAssetResource`; new scripts must be registered there because feed paths use a catch-all controller.
- The five reader lists share one navigation bar. Admins reach subscriptions and settings through the account menu, and members have a direct account link.
- The recent reader's source directory tracks visible articles by source. On narrow screens it stays within reach while scrolling and provides a jump back to the filters. A slash focuses the title filter.
- The admin overview filters routes by path, alias, category, enabled state, and whether they have stored items. A route's item list has a shareable URL fragment, and returning to the overview in the same shell preserves its filters.
- Recent-reader filters combine time-range content with category, title, and read/bookmark state. The read filter defaults to unread; read filter and layout preferences persist locally. In that view, “Mark all read” applies to every loaded item in the selected time range, including items hidden by client-side filters.
- Time, category, and bulk actions live in a native disclosure showing the selected range and category when closed. Search and read-state filters remain visible; mobile article actions use 44-pixel targets with explicit read-state labels.
- `reader/fragments.html` provides digest article cards and shares summary status across the reader, search, and briefing. Reading pages show a compact AI summary, running, or failure label; timing diagnostics remain in the admin views.
- Summary submission returns queued/running JSON immediately. Reader cards, article detail pages, briefing primary and related stories, and admin item rows poll read-only status every two seconds, stop at terminal states, and restore pending work after reload. Connection failures stop polling and offer an explicit status check; briefing failures also link to the article page for manual recovery. Polling never submits generation work. Cached summaries remain visible with AI disabled. Detail-page generation and retries are explicit and do not block read/bookmark actions or navigation.
- Reader read and bookmark requests submit explicit desired states, coalesce pending clicks, and retain the last confirmed state on failure. Retrying after a lost response preserves the intended selection. Saves time out after 15 seconds and release controls for explicit retry. Bookmark deletion removes a card only after a successful response. Admin navigation ignores stale responses and commits its title and selection only after a successful content swap.
- Bookmark cards load persisted read state in one batch. Opening an external title, including a modified or middle click, marks that URL read idempotently without delaying navigation. Only a successful save updates the indicator; failures retain its prior state and offer a retry. Opening the separate detail link remains read-only.
- Reader shortcuts include `j`/`k` to navigate, `o` to open the original, `i` for saved content, `b` for bookmarks,
  `r` for read state, `/` for search and `?` for help. Form fields and modified keys retain their native behavior.
- The curated catalog includes 51 fixed sources. Its additional health, psychology, education, humanities, visual arts, architecture, data, maker, game-development and game-culture groups use verified publisher RSS/Atom endpoints and explicit recommendations. New sources remain disabled and unscheduled until subscribed. Reader and bookmark source names share one `SourceLabels` mapping; configured aliases still take precedence.
- All four reading lists expose a secondary “站内阅读” link; their existing external titles and `o` shortcut retain their behavior. Client-enhanced detail links preserve the current list path, query, and fragment as `returnTo`; the server accepts only exact reader list paths. Per-tab session storage remembers the filters and article position for a one-time return, while read/bookmark state comes from the refreshed server view. If the completed article disappears, restoration selects the next remaining visible article. Missing or unavailable storage falls back to normal navigation.
- Article detail GETs are read-only and load one `StoredArticle` snapshot from SQLite. Original descriptions of at least 200 Unicode code points take precedence; a shorter teaser uses a cached extract of at least 200 code points when available. Cached extracted content is labeled, and a missing body is distinct from a load error. Cached summaries stay visually separate. No article or model requests run while opening this page.
- `ArticleContent` is the only HTML rendering boundary for saved bodies: JSoup keeps readable structure, HTTP(S) links and body images, strips active content and embedded media, and renders cached extracts as literal text. Images load lazily without a referrer. `HtmlImages` resolves lazy-loading attributes, responsive images, noscript fallbacks and legacy CDATA wrappers for both body rendering and cover selection. RSS full content takes precedence over its summary. On startup, `CoverBackfill` fills missing historical covers in pages of up to 256 candidate descriptions. Each page commits its covers and the last scanned article ID together in `cover_backfill_state`. Increment the extraction version to revisit older articles after a rule change. Live updates to existing URLs use `FeedFetcher` for cover extraction. An explicit `FeedStore.backfillCoverImages()` rescans all missing covers, including older rows edited outside the fetch pipeline.
- Long articles with two or more section headings have a chapter directory in the sticky navigation bar. The AI summary disclosure starts collapsed when AI is off and the article has no summary or task.
- Detail pages remember three font sizes locally. Explicit completion marks one URL read idempotently and returns only after persistence succeeds. Detail bookmark PUT requests set a desired state using canonical article metadata and preserve the original bookmark time, so a lost response can be retried without toggling the state backward or reordering saved items. Save requests time out after 15 seconds and release controls for explicit retry. Returning from the browser back/forward cache reloads reader pages with GET to refresh saved state.

### Reading history and personal settings

- Submit the history form with an empty query to browse the library. `?state=unread` opens all unread items.
  A nonempty query takes 2–200 Unicode characters. All terms must match the same article, possibly in different
  fields across title, description and cached summary. Automatic sorting ranks matches by relevance and lists
  unqueried items newest first. Date bounds include both days in the server's time zone and use first discovery.
- Source, read state and bookmark filters apply before pagination. History shows up to 100 rows and requests
  one extra to detect the next page. Page links carry an upper ID bound to exclude new arrivals. A read state
  change can still move an item out of the current filter. Source counts describe the whole readable library.
- A followed topic saves keywords. A named filter saves criteria and ordering in `saved_filters` for one account.
  Reopening a filter starts at page one with a new upper bound. Each account can name up to 30 filters.
- History's page action marks only the submitted article IDs. A separate preview covers a single source in the
  unread view with no query, date or bookmark constraint. It excludes personal mutes and newer arrivals.
  Confirmation consumes a five-minute, account-specific preview and rechecks the set inside the same transaction
  as the write. A changed selection requires a fresh preview. There is no bulk undo.
- Each bookmark can carry up to ten tags of 24 characters each. Bookmarks paginate by time and row ID, 100 per
  page, with an upper row ID bound. A bookmark without a local article still supports tags and filtering.
- Up to 50 `reader_mutes` per account match a literal title substring, a source or both. Removing a rule restores
  visibility. History and bookmarks still include hidden articles. Rules never change read or saved state.

### Adding subscriptions

- Admins can preview a local OPML file for ten minutes. The parser limits uploads to 1 MiB, 500 feed entries
  and 32 levels. Preview never fetches URLs. Confirmation rechecks duplicates and saves selected sources paused.
- Website discovery checks the initial address and redirects for public HTTP(S) addresses on default ports.
  A recognized feed can be selected directly. For HTML, only declared links are offered. Choosing one fills
  the manual form without fetching the candidate.
  These checks do not pin DNS answers at connection time. Use network egress controls where isolation is required.

---

## Domain Terms

**Feed** — normalised subscription feed returned by a route. Contains title, link, description, and a list of FeedItems.

**FeedItem** — one article, post, release, or notification. Fields: title, link, description, pubDate, author, categories, image. Route rules for filling them live in `AGENTS.md`.

**Briefing story** — a presentation group of articles with matching, sufficiently specific headlines within one category of a daily briefing. It retains every article's original link and independent reading identity; headline agreement does not establish that the articles describe the same event.

**Route** — a public HTTP path mapped to one RouteHandler. Examples: `/hn/:feed`, `/github/releases/:owner/:repo`, `/rss`.

**RouteHandler** — single-method interface that produces a Feed. One class per source. No annotations or framework magic.

**RouteRegistry** — explicit registry mapping route path patterns to RouteHandlers. Registered manually in `BuiltInRoutes` (the curated catalog in `CuratedRoutes`, its AI, software, security and tech feeds in `CuratedTechRoutes`).

**RouteConfig** — persisted per-route configuration: enabled flag, cache TTLs, schedule (minutes or cron), sourcePath alias, feedUrl, alias, autoSummary and topic. Stored in `route-config.json`.

**Subscription** — an enabled, concrete RouteConfig with an update schedule. “添加 RSS 订阅” collects a name and HTTP(S) RSS/Atom URL in a modal, validates them, and saves a disabled, unscheduled mount before showing its source card. The user then subscribes and fetches from that card. `SubscriptionService` applies a chosen interval (or the registered Route's structured recommendation) only when no schedule exists, preserves existing settings on resume, and uses FetchScheduler for initial refresh. Browsing sources never enables or fetches them. Pausing preserves the schedule and stored articles. Source templates with unresolved parameters remain in the advanced category configuration.

**Template route** — a path pattern such as `/hn/:feed`, or the bare `/rss` route. It only serves as a source for mounts and is never enabled, fetched or browsed itself; `AppRuntime.isTemplate` decides, and the admin endpoints reject toggling or fetching one.

**Mount alias** — a fixed path that delegates to a parameterised route. Example: `/my-hn` → sourcePath `/hn/top`. Created via the `/index` UI.

**Curated social source** — a concrete, initially disabled subscription (Telegram channels in `科技资讯`, X accounts in `AI` or `软件开发`). Telegram sources read the latest public `t.me/s/<channel>` preview through `FetchClient`, preserve post permalinks and source timestamps, and skip posts without readable text or link previews. `/telegram/channel/:channel` supports additional public channels through mounts. Fixed X sources share the existing `TwitterUserRoute` and credential store; their cards state that an X login Cookie is required. No new credentials, automatic subscriptions, or delivery settings are created by registering these sources.

**Generic RSS route** — the `/rss` route accepts an HTTP(S) RSS 2.0 or Atom feed URL via `RouteConfig.feedUrl`. It keeps valid public response bodies and validators in SQLite, reuses them after a `304`, and persists failure backoff across restarts.

**FetchClient** — shared source HTTP abstraction. `get()` returns a body with bounded transient retries; `fetch()` returns `FetchResponse(statusCode, headers, body)` for caller-managed policy. The default client limits each hostname to two active requests, including redirect destinations. It follows at most five redirects, strips extra headers across origins, and refuses HTTPS-to-HTTP redirects. Ollama model calls and Feishu delivery own separate HTTP clients; article extraction shares this source client.

**CacheService** — Caffeine-based in-memory TTL cache. Two levels: route-level feed cache and detail-page cache. Each is bounded by estimated text size (16 M and 32 M characters) rather than entry count, and entries are removed when their own TTL passes.

**FeedFetcher** — centralises the fetch → validate → persist → log cycle shared by the HTTP endpoint and the background scheduler. Empty feeds are failures; complete feeds are persisted before any response limit is applied.

**FeedFetchCoordinator** — owned by `AppRuntime`; shares an in-progress fetch, including item persistence and logging, between HTTP and scheduler callers with the same handler and full route context. It does not cache completed results. Changed source URLs use independent fetches.

**FetchScheduler** — checks per-route cron or minute-interval schedules every 60 seconds. Manual and scheduled fetches share an in-flight guard per route path. RSS retry deadlines take precedence over normal schedules, and manual refresh respects the same persisted backoff. Other routes back off on the same 1-minute-doubling-to-1-hour schedule, counted from the consecutive failures at the head of their fetch log; manual refresh bypasses it. Different paths can run concurrently. Fetching never waits for model inference and queues summaries only for `autoSummary` routes.

`FetchProgress` reserves each path before queuing work and records running, saved, failed, deferred, or unconfirmed outcomes. Success requires a new successful persistence log; a returned feed alone does not prove storage succeeded. Subscription cards poll only while running, use persistent logs and current-feed retry state after restart, and link each source’s saved count to its article history in the admin console. Changing a source while its old fetch is running requires waiting for that fetch to end before refreshing the new source.

**FeedStore** — SQLite persistence: opening, transactions, and saving fetched articles. Everything else lives in modules reached through it that share its single connection and lock: `items()` article queries, `reading()` bookmarks and read state, `accounts()` users, `aiCache()` summaries and extracts, `summaryQueue()` the summary queue, `picks()` triage labels and feedback, `searchIndex()` FTS5 search, and `fetchState()` fetch logs, health, HTTP snapshots and refresh state. `FeedSchema` creates and migrates the core tables. Deleting an account clears its reading state in the same transaction. Page queries that run outside a transaction (recent and dated items, excerpts, search, summaries, labels, read state, fetch logs and health) use `store.read(conn -> …)`, a small pool of read-only connections that WAL lets read the last committed state without the lock, so concurrent pages and background writes do not queue behind each other.

**FeishuPusher** — optionally sends items immediately per route or as scheduled category digests. Progress advances only after every page is confirmed by HTTP and business status. Partial failure can repeat already delivered pages on retry; cursors are in memory and restart uses a 24-hour lookback.

**OllamaClient** — shared generation facade for Ollama, OpenAI Chat Completions and Responses, Anthropic Messages and Gemini generateContent. Each saved model has its own generation settings. Wire compatibility is negotiated within that model and credential scope. Only completed text enters news tasks. The admin generation probe exercises the same transport and checks a structured reply. The active platform is read from `AiConfigStore` on every call; all generation shares one interruptible permit. `ai-config.json` stores multiple named platforms and one global AI switch. Old host/model/enabled files migrate in memory and are written in the new format at the next save. Model identity includes protocol, endpoint and generation options, while credentials are excluded from model identity. See [AI platform configuration](docs/ai-platforms.md).

**ArticleExtractor** — used by article summarization when saved article content is insufficient. Reuses cached extracts; otherwise fetches HTML through the shared `FetchClient` and removes navigation and active content with JSoup. Specific article-body containers take precedence over broad article/main regions. A recognized container with more than 200 Unicode code points supplies text directly with paragraph breaks, capped at 4,000 code points and cached in SQLite with model marker `html`. Only when no qualifying container is found does the existing AI cleanup run; its output is cached with the generating model's identity.

**ArticleSummarizer** — owns a single worker for the durable queue in `ai_summary_runs`. Summaries are on demand: a reader's click is *interactive* priority and runs before *background* work, which comes only from routes with `autoSummary` (at most 5 new items per scheduled fetch) or the admin batch action. Background tasks are dropped after 24 hours or once anyone reads the article. Only saved article URLs can enter the queue; duplicate queued/running work and cached summaries are skipped, and asking for a queued background task promotes it. It reuses substantial saved descriptions, then cached/model-assisted extracts, before generating a 2–3 sentence Chinese summary. Interactive tasks also run their model calls ahead of background AI work through `OllamaClient.interactive()`. Network errors and AI 5xx responses are retried once; other errors require manual retry. Disabling AI pauses queued work. At startup interrupted interactive tasks are requeued and interrupted background tasks become retryable errors. This queue assumes one application instance.

**ArticleTriage** — labels at most three 必知 (must-know) and three 精选 (worth reading) articles per category over the last 24 hours. The model chooses within a batch of titles and excerpts rather than scoring articles one by one; each scan ranks the newest 500 discoveries plus active checkpoints globally before admitting up to 90 fresh candidates per category. [Local ranking and daily limits](docs/triage.md) govern admission. SQLite `triage_usage` and `triage_seen` charge attempts before dispatch, including wire retries. `triage_pause` preserves provider backoff across restarts. Every five minutes (at most once per 30 minutes per active category), it screens only new or changed inputs in batches of 30. SQLite `triage_inputs` checkpoints each successful batch, including empty choices, by link and fingerprint of the model, policy version, category and visible article fields. Bump `ArticleTriage.POLICY` when selection rules change. Feedback informs future calls without invalidating the window. Only labels with more than three contenders need a runoff between nominees and current winners. Each contested label can select any presented finalist. Publication checks reader vetoes and replaces labels atomically in `item_picks`. Each scan checks up to 512 cached inputs for expired or missing articles, preserving active inputs outside the scan limits and all historical labels and feedback. Legacy databases rebuild fingerprints once within the candidate window because earlier passes also marked unscreened links.

**Pick feedback** — readers rate each label 准/不准 in `pick_feedback`, keyed by user. A category's recent verdicts are shown to the model as examples of the readers' taste, a label any reader rejected is never re-applied to that article, and the reader page shows the reader's 30-day agreement rate.

**Topic (category)** — every route belongs to one `app.core.Topic` such as 时事要闻 or 软件开发; labels are what users see and config files store. A route or mount may set its own `category`; otherwise it inherits the category of the registered route serving it. `AppRuntime.categoryOf` is the only resolver, used by the reader, triage and Feishu. `Topic.RENAMED` records the regrouping from language/platform categories to topics; Feishu rules saved under an old name move to its successors on load.

---

## Data Flow

```
HTTP Request
  → RssLiteResource / ReaderResource
    → RouteConfigStore   — enabled check, TTL, feedUrl resolution
    → RouteRegistry      — path-pattern matching → RouteMatch
  → CacheService       — return cached Feed if fresh
    → FeedFetcher        — shared in-flight work through FeedFetchCoordinator
      → RouteHandler     — fetch + parse upstream (via FetchClient + JSoup/Jackson)
        → GenericRssRoute — conditional request, snapshot validation, retry state
      → FeedStore        — upsert items, write fetch_log entry
  → FeedRenderer       — RSS 2.0 (RssRenderer), JSON Feed (JsonFeedRenderer) or JSON (JsonRenderer)
  → HTTP Response

Background
  → FetchScheduler       — ticks every 60 s, triggers FeedFetcher per schedule
    → FeishuPusher       — immediate delivery after persistence
    → ArticleSummarizer.enqueueLinks — only for autoSummary routes, at most 5 new items
  → ArticleSummarizer worker — claims one queued article at a time, interactive first
    → saved description or ArticleExtractor cache/extraction
    → model summary → SQLite cache and terminal status
  → ArticleTriage        — every 5 min, labels 必知/精选 per topic → item_picks
  → FeishuPusher         — checks category digest schedules each tick
```

---

## Feed Model

```java
record Feed(String title, String link, String description, List<FeedItem> items) {}

record FeedItem(
    String title,
    String link,
    String description,
    Instant pubDate,
    String author,
    List<String> categories,
    String image          // cover URL; null when the source has none
) {}
```

---

## Common Request Parameters

| Parameter | Behaviour |
|---|---|
| `format=rss` | RSS 2.0 XML (default) |
| `format=json` | JSON — debugging and lightweight API use |
| `format=jsonfeed` | JSON Feed 1.1 (`application/feed+json`). Item URLs are stable IDs. The request URL is omitted to protect personal feed keys. |
| `limit=N` | Cap item count |

---

## Route Config Fields (`route-config.json`)

| Field | Type | Meaning |
|---|---|---|
| `enabled` | boolean | Whether the route is active |
| `sourcePath` | string | Registered source route (for mount aliases) |
| `routeCacheTtlSeconds` | int | Feed-level cache TTL (default 300) |
| `detailCacheTtlSeconds` | int | Detail-page cache TTL (default 1800) |
| `scheduleMinutes` | int | Background fetch interval in minutes; 0 = disabled |
| `scheduleCron` | string | Spring 6-field cron expression (takes precedence over scheduleMinutes) |
| `feedUrl` | string | External feed URL; only used when sourcePath is `/rss` |
| `autoSummary` | boolean | Queue background summaries for up to 5 new items per scheduled fetch (default false) |
| `category` | string | Topic override; absent inherits the source route's category |

---

## Caching Strategy

- Route-level cache TTL: configurable per route, default 5 minutes.
- Detail-page cache TTL: configurable per route, default 30 minutes.
- Route cache keys include path, source path, feedUrl, and route/detail TTL settings.
- Format and item limit apply only to responses; RSS/JSON and different limits reuse the complete cached Feed. Offline responses also apply the requested limit.
- Concurrent loads of the same cache key are coalesced. TTL starts when loading completes.
- Error responses are not cached.
- `/rss` stores the body and ETag/Last-Modified together, keyed by the complete feed URL. A 304 without a valid snapshot triggers at most one unconditional request. An identical 200 body reuses the feed parsed during snapshot validation. If the body and both validators match, the route skips the snapshot write but still records the check. Invalid replacement content never replaces a valid snapshot.
- Responses with `no-store`, `private`, `Vary`, or `Set-Cookie` delete any saved HTTP snapshot. Article persistence remains independent of this HTTP cache policy. Cross-origin redirects omit validators, so those feeds may require full responses.
- RSS failures retry after 60 seconds, doubling to at most one hour; a valid `Retry-After` can extend this deadline. Cooldown checks do not issue HTTP requests or add fetch-log failures. Success clears the backoff. Scheduled retries run on the first 60-second tick at or after the deadline.
- Legacy `get()` retries network failures and most 5xx responses at most three times, with 250/500 ms waits. 429 and 503 return immediately to the calling route's policy.

---

## Persistence (SQLite)

All data lives in a single SQLite file (default `feed-store.db`, overridable via `-Dfetch-news.db`).

Tables: `users`, `feed_items` (including the `image` cover URL), `bookmarks`, `read_items`, `ai_extracts`, `ai_summaries`, `ai_summary_runs`, `item_picks`, `pick_feedback`, `fetch_log`, `http_feed_snapshots`, `feed_refresh_states`, `search_index_state`, and the `feed_search_fts` virtual table. General route health is computed from fetch logs. `StoreMaintenance` runs daily: it deletes fetch log entries older than 30 days, keeping each route's latest entry and latest successful entry, runs `PRAGMA optimize`, and runs `VACUUM` when at least 64 MB and a quarter of the file are free pages. The connection uses `synchronous=NORMAL` (corruption-safe in WAL; a power cut can lose the last commits) and caps the idle WAL file at 32 MB.

HTTP snapshots are keyed by feed URL. For JSON Feed, the parser also checks structured URL fields, including unused links and attachments. If it detects embedded credentials or known token and signature parameters, the fetcher skips the raw snapshot and discards any prior one for that URL. Usable articles keep their ordinary links. This check does not inspect free text or HTML for secrets.

Refresh state is keyed by `(route_path, feed_url)`, so an older request finishing after a source change cannot erase the new source's backoff. It records check/success/change times, HTTP status, UTF-8 response-body size, duration, failures, error, and retry deadline. Response-body size is measured after text decoding, not wire traffic. A per-subscription SHA-256 fingerprint of the parsed feed tracks content changes independently of reusable HTTP snapshots, including sources that disallow caching and aliases sharing one feed URL.

Items are deduplicated globally by URL. The first source retains ownership of `route_path`. Within one fetch, `FeedItemWriter` counts a new URL once, takes the last entry and keeps the latest non-null cover. A single lookup compares existing titles and descriptions before the batch is written. Only new or changed text is reindexed, while metadata and per-source timestamps still refresh in the same transaction. The recent reader query is capped at 500 items. Search indexes title, description, and summary with a contentless FTS5 table (`contentless_delete=1`) whose rowid is `feed_items.id`, so article text is not stored twice; rows are replaced by rowid when an article or its summary changes.

`FeedStore.searchHits` keeps unicode61 word matching for ordinary non-Han letter/number keywords, including Latin diacritic folding. Han-containing or punctuation-containing keywords use literal `instr` conditions with ASCII case folding; terms without ASCII letters skip the folding, since it cannot change them. All conditions are combined with AND; SQL and FTS operators in input are never executed as syntax. Literal title hits rank first, followed by weighted FTS relevance where available and insertion ID. Every public database operation uses the same store monitor, so readers on its shared JDBC connection cannot observe an in-progress write transaction. Literal-only queries scan saved fields; mixed queries first narrow candidates through FTS. The current index is reused on normal startup. English embedded directly within continuous Chinese remains subject to unicode61 token boundaries.

`feed_item_sources` tracks first and last observation per URL and route separately from article ownership. Its composite primary key is the storage key (`WITHOUT ROWID`). Initialization copies legacy source rows and fills missing pairs before global URL deduplication. Normal restarts skip this backfill. The one-time upgrade needs space for the replacement table and WAL until commit. Freed pages can be reused without shrinking the file immediately.

Search initialization records a version in `search_index_state`. An absent or different version, a missing FTS table, or the legacy global-link deduplication migration recreates and fills the index from canonical articles and summaries. Schema initialization, legacy migration, index creation, and its version marker commit together. A failed initialization leaves the previous database state intact and closes the connection. This is versioned initialization, not a general repair service for arbitrary manual database changes or corruption.

Each `saveItems` batch commits article updates and its index refresh atomically. `saveSummary` likewise commits summary content, the initial success status when no run exists, and its index refresh together; existing queue run status remains managed by the worker. SQL or runtime failures roll back the operation, preserving previously saved content and searchable terms. If rollback or connection reset fails, the store closes that connection rather than risking an accidental partial commit.

Batch read writes use a single atomic insert, including on failure.

The container is stateless; the file is host-mounted at `./data/feed-store.db` in Docker.

---

## System Properties

| Property | Default | Purpose |
|---|---|---|
| `fetch-news.db` | `./feed-store.db` | SQLite database path |
| `fetch-news.route-config` | `./route-config.json` | Route configuration file |
| `fetch-news.ai-config` | `./ai-config.json` | AI platforms and the global AI switch |
| `fetch-news.feishu-config` | `./feishu-config.json` | Feishu webhook and per-category delivery settings |
| `fetch-news.credential-config` | `./data/credential-config.json` | Saved Bilibili / X cookies |
| `fetch-news.auth.enabled` | `true` | Account authentication (`FETCH_NEWS_AUTH_ENABLED`) |
| `fetch-news.admin-token` | — | Pins/resets the owner login token (`FETCH_NEWS_ADMIN_TOKEN`) |

---

## Non-Goals (current version)

- External identity providers or self-registration — accounts are created by an admin
- Distributed cache or external queue
- Browser automation
- Dynamic plugin loading or classpath scanning
- Full RSSHub common-parameter compatibility (Radar rules, OpenCC, custom filters)
- Pagination in route handlers
