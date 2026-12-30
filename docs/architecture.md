# Architecture — the why

Every other page describes a *what*. This one lists the design commitments everything else
hangs from — the page to read when evaluating lumnik.

## Read-only first

Ingestion is one-way. The hub has no function that writes data back into a source, not behind a flag, not for
administrators. Two things are yours to choose:

- **The requests sent to an API.** Some APIs are read with a `POST`; GraphQL and SOAP always are. The hub sends the one
  you declare, on every run, and cannot know what it does at the other end. Declare
  [one that only reads](connectors/rest.md#the-manifest).
- **What becomes of a file once it is read.** [`after_process`](connectors/csv.md) leaves it in place, archives it, moves
  it or deletes it, on the SFTP server or in the bucket you name.

On the hub's side:

- The hub lands the data in its own PostgreSQL.
- Fusion, chat, apps and events work on that copy.
- Your system of record stays the sole owner of its data.

The SQL that answers a chat question runs on a **separate, read-only database connection** — see
the next commitment.

## Isolation lives in the database

The database keeps each tenant's ingested rows apart: a query on them that forgets to filter still
returns one tenant's rows only. Three things are outside this protection: a wrong tenant in the user's
token, the decisions and definitions the hub filters itself, and its maintenance work, which sees every
tenant. Three database roles carry three trust levels:

- requests on your data run **under RLS**, on a role that owns nothing;
- SQL written by the model runs on a role that can **only read**;
- migrations, table creation, purges and the inbox run on a third role, which bypasses RLS.

Which work uses which role, and what RLS does not protect against:
[RLS & database roles](security/rls.md).

## Refusal over guessing

The system prefers a refusal to a plausible guess:

- on the way **in**, every row is counted: written, skipped, or set aside in the DLQ with
  its reason ([seeing what was ingested](transparency/ingestion-honesty.md));
- on the way **out**, guards stand between a question and its answer. An empty result
  is never phrased as a confident "there are none" ([when Ask refuses](transparency/ask-honesty.md));
- disagreements between sources are kept in the `_conflicts` ledger, never silently
  resolved ([entities](entities.md)).

## Declared over inferred

Where meaning enters the system, a human declares it. Connectors, entities, views,
processes and lifecycles are all **manifests** an integrator applies: validated,
refusable, versionable in git. A [workflow](apps/workflows.md) even says so in its manifest:
`provenance: declared` is required, and it is the only value accepted.

## One hub, optional extensions

```mermaid
flowchart LR
  subgraph core["the hub — runs on its own"]
    ing["connectors"] --> raw[("raw tables")]
    raw --> ent["entities"]
  end
  subgraph ext["extensions — discovered at boot"]
    rag["search · chat"]
    llm["LLM providers"]
  end
  ent -.->|"if present"| rag
  rag -.-> llm
```

A hub without the chat extension still ingests, fuses and serves. What needs a model says so:

```
$ lm view generate desk "les clients de Lyon" -o lyon.yaml
Error: API error 400: generation abstained: no chat model is available on this hub — view generation needs one
```

---

Ready to verify any of this against a running system? [Deploy](deploy.md) is one
command, and the [cheat sheet](cheat-sheet.md) is the minimum you need to poke at it.
