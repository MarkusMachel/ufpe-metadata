# UFPE journal metadata: API collectors

Collects the metadata of articles published since 2020 in 61 UFPE journals from six official APIs: UFPE's harvesting service (OAI-PMH), Crossref, OpenAlex, DOAJ, ORCID and the DOI system.

Article pages and PDF files are collected by separate projects.

## Set up

Needs Docker and Java 21 (`brew install openjdk@21`).

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
cp .env.example .env        # then fill in CONTACT_EMAIL, which is sent to the APIs
docker compose up -d --wait
./gradlew installDist
alias ufpe=build/install/ufpe-metadata/bin/ufpe-metadata
```

The database listens only on this computer, on port 5433.

## Commands

| Command | What it does |
|---|---|
| `ufpe migrate` | Creates or updates the tables |
| `ufpe journals` | Adds or updates the journals listed in `journals.json` |
| `ufpe harvest` | Harvests every article from UFPE's portal, in MARCXML and Dublin Core |
| `ufpe crossref` | Collects what was deposited in Crossref, reading the full XML of each article |
| `ufpe doaj` | Collects which journals DOAJ lists, and their articles |
| `ufpe match` | Links the records of Crossref and DOAJ to the harvested articles |
| `ufpe status` | Lists every run, with its requests done, pending and failed |

A collection that stops continues when the same command is run again. Once it finishes, the next one starts a new run and keeps the old results.

Tests: `./gradlew test`. They use a temporary database, never the real one.

## How it is organised

| File | What it does |
|---|---|
| `db/migration/V1__initial_schema.sql` | The fourteen tables |
| `Fetcher.kt` | Makes requests: speed limit, retries, resuming |
| `Originals.kt` | Saves every answer exactly as received |
| `Runs.kt` | Starts, continues and finishes a collection |
| `RateLimiter.kt` | Minimum time between requests, one per API |
| `Secrets.kt` | Removes keys and email before an address or error is saved |
| `OaiCollector.kt`, `CrossrefCollector.kt`, `DoajCollector.kt` | Which requests to make to each API, and when a list is complete |
| `OaiRecord.kt`, `CrossrefRecord.kt`, `DoajRecord.kt` | The fields of each source, and how to read them |
| `Records.kt` | Saves the values found |
| `Articles.kt` | Creates the articles and links every source to them |
| `Settings.kt` | Reads `.env` |

## What the APIs do not say

- OAI-PMH sends its errors with HTTP 200.
- An article that was removed and published again is harvested twice, once as deleted. It is only really deleted if it has no other record.
- In OJS 3.3, MARCXML never carries the keywords: field 653 holds disciplines and subjects. Its date is the issue's, while Dublin Core sends the article's.
- MARCXML puts an author's website and ORCID in the same subfield.
- Crossref's JSON shows only the first abstract, even when the journal deposited one per language. The XML has them all.
- Crossref answers 404 both for an unknown journal and for an expired cursor.
- DOAJ returns at most 50 articles per page and refuses to go past 1,000 results, so longer lists are read year by year.

## Note

The plan calls one of the tables `fetch`. That is a reserved word in PostgreSQL, so here it is `request`.
