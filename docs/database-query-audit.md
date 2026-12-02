# Database query audit: public profiles and candidate search

## Results and reproduction

Tested on a disposable PostgreSQL 16 instance with Flyway seed data (not production). Run `REVIEW_DISPOSABLE_DB=true ./gradlew test` with `SPRING_DATASOURCE_*` pointing at a disposable database. `ReviewQueryPostgresTest` compares both author directions with the original per-row mapper, including totals and rounding. It also checks page boundaries when timestamps tie. `CandidateCategoryFetchPostgresTest` checks category membership and the number of collection fetches independently of the rest of the search.

| Workload | Before | After |
|---|---:|---:|
| Review page, 5 brand authors (items incl. author data + total count) | 7 statements | 2 |
| Review page, 4 KOL authors (same measurement) | 6 statements | 2 |
| Read categories for 50 candidate profiles in one persistence context, excluding root query | 50 statements | 1 |
| Rating input for a profile with 2,000 reviews | 2,000 ordered entity rows | 1 count/sum row |

`ReviewRepository.pageWithAuthors` uses direction-specific LEFT JOINs on unique user IDs. Missing profiles do not drop reviews; the existing Java mapper still handles blank/missing names. Spring Data can skip the count for short first pages. Offset/size and response shape remain unchanged. Reviews still sort newest first; ID descending now breaks ties that previously allowed a review to appear on two pages. Aggregation retains the same target predicate, decimal rounding and empty value. No cached rating is substituted for the public brand rating.

## PostgreSQL execution plans

Run `psql -X -v ON_ERROR_STOP=1 -f scripts/benchmark-review.sql` against a migrated test database. Five executions, fresh temporary fixture of 200,000 rows / 100 targets per execution, median PostgreSQL execution times (not HTTP timings):

| Query | Old plan | New plan |
|---|---|---|
| Latest 20 for one target | Bitmap heap scan of 2,000 rows + top-N sort: **3.540 ms** (excludes subsequent author queries) | Ordered index scan of 20 rows + indexed author joins, no sort: **0.077 ms** |
| Rating | Bitmap heap scan + sort, 2,000 rows returned: **3.474 ms** | Bitmap heap scan + aggregate, 1 row returned: **3.429 ms** |

The rating improvement is chiefly transfer and JVM allocation, not SQL latency: the aggregate must still read every matching rating. V53 replaces the old target-only index with `(target_id, created_at DESC, id DESC)` instead of permanently maintaining both. The benchmark uses synthetic author IDs, local storage, fixed query order and no concurrent load; neither latency nor speedup should be extrapolated to production. The migration uses ordinary transactional index creation; schedule a low-write window or plan a separate concurrent rollout for a large live table.

## Other findings and next measurements

- Public KOL search summaries already use denormalized values; product listings batch brand/category lookups. Do not collection-fetch-join paged lists. KOL detail uses a four-collection entity graph: Hibernate deduplicates entities but the SQL row count can multiply. Measure on the largest real profiles before splitting the fetch.
- Featured/candidate search builds a `Page` but only consumes content; a full first page can trigger an unnecessary total count. Candidate booking statistics also group three overlapping status sets. These and repeated admin overview counts are candidates for follow-up using actual endpoint traffic.
- A sequential scan for a broad aggregate or tiny table is not by itself a problem. No new speculative analytics or search indexes. In staging/production rank normalized statements by total execution time, calls and shared blocks read (`pg_stat_statements` if enabled); replay representative predicates with `EXPLAIN (ANALYZE, BUFFERS)` in staging, including deep offsets.
- Production Hikari settings are max 5 / min idle 1. There was no concurrency or wait-time evidence for changing them. Compare pool pending/acquire time, DB CPU and connection headroom under representative concurrency before tuning. Track p95 HTTP latency separately from database execution time.
