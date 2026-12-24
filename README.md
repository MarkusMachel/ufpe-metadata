# UFPE journal metadata: API collectors

Collects the metadata of articles published since 2020 in 61 UFPE journals from six official APIs: UFPE's harvesting service (OAI-PMH), Crossref, OpenAlex, DOAJ, ORCID and the DOI system.

Article pages and PDF files are collected by separate projects.

## Set up

Needs Docker and Java 21 (`brew install openjdk@21`).

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
cp .env.example .env        # then fill in CONTACT_EMAIL
docker compose up -d --wait
./gradlew installDist
alias ufpe=build/install/ufpe-metadata/bin/ufpe-metadata
```

The database listens only on this computer, on port 5433.

## Commands

| Command | What it does |
|---|---|
| `ufpe migrate` | Creates or updates the tables |
| `ufpe status` | Lists every run, with its requests done, pending and failed |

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
| `Settings.kt` | Reads `.env` |

The plan calls one of the tables `fetch`. That is a reserved word in PostgreSQL, so here it is `request`.
