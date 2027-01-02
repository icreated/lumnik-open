# GDPR & personal data

> Where personal data can live in a lumnik installation, what erasure does today, and what is
> not built.

lumnik is self-hosted software, not a service: no data reaches a lumnik cloud. You remain the
controller or processor of the data it touches. This page is an engineering map, not legal
advice.

## The posture, in three sentences

- **Nothing leaves your infrastructure by default.** The models run on your own machine (Ollama).
  If you choose a cloud provider instead, it receives:
    - each question, with the names and descriptions of the scope's columns;
    - **the rows the question returned**, up to a size [you can set](../rag/models.md#the-knobs) (6,000
      characters by default);
    - the facts of a decision, when someone asks to have it explained.
- **lumnik is a read-only mirror.** Ingestion writes no data back into a source. Two things are yours to choose:
  the API requests, which [must only read](../connectors/rest.md#the-manifest), and what becomes of
  [a file once read](../connectors/csv.md). Ask-to-SQL runs under a
  read-only database role behind [its guards](../transparency/ask-honesty.md). The hub keeps no
  conversation history.
- **Each tenant sees its own rows only.** The database itself enforces it ([RLS](rls.md)). Chat,
  search and entity reads are also limited to the user's scopes.

## Where personal data can live

| Store | What lands there | Lifecycle |
|---|---|---|
| `identity` schema | user accounts: login, display name, email | archive or soft-delete; the row stays until an operator deletes it |
| `connector.t_*` mirror tables | whatever your sources contain | kept until the connector is deleted; see the per-type list below |
| Chat content (Pro) | the text of your workflows, and the name, columns and row count of each file loaded with `lm csv ingest`. **No row** | replaced when you apply or load again; removed with the workflow or the connector |
| Dead letters | the raw payload of rows a run set aside, for any reason | kept with the connector; `lm dlq discard` marks an entry handled and keeps the payload |
| Event outbox | entity name, a key hash, the operation. A changed row of a table a [Workflow with entries](../apps/workflows-entries.md) follows also holds the values the Workflow reads: its status, and the columns its entries name. A decision also holds its message and its evidence: the values its Process names, which can be personal data (a customer's name in a message) | purged nightly past `LUMNIK_EVENTS_RETENTION_DAYS` (default 30). Except decisions: an open decision is kept, with its message and evidence, until someone acks it; an acked one goes one retention after its ack |
| Closed periods | each subject's key, its figures and its tier | kept for good: no command deletes a [close](../apps/periods.md) |
| Resolved identities | the source ids of each row, your corrections and their reasons | kept after the entity is deleted: only an operator can remove them, in the database |
| Metric results | the groups of a materialised metric (a customer, a product) and their figures | removed with `lm metric delete` |
| Search index | the fields your `SearchIndex` declares | removed with the index, or with its entity |
| Process memory | the key of each row inside a process's condition: an email, if it is the key | removed when the row leaves the condition, or with `lm process rm` |
| Delivered exports | the rows sent, in a file on your SFTP server or in your bucket | leaves lumnik: the hub never deletes a delivered file |
| Workflow journal | each document's key and its changes of state | removed with `lm workflow rm` |
| Emails | recipient, subject and text of each email sent or given up | purged nightly past `LUMNIK_EVENTS_RETENTION_DAYS` (default 30) |
| The hub's log, while mail is [mocked](../email.md#delivery-what-to-expect) (the default) | every email in full: recipient, subject and text | kept as long as your containers' logs. Set the SMTP settings, or remove the rules, before real data arrives |
| Audit trail | the acting user and what they wrote, read or exported. [What it records](index.md#the-audit-trail) | purged nightly past `LUMNIK_AUDIT_RETENTION_DAYS` (default 365, `0` = forever). No per-row erasure |
| Webhook payloads | the column values a `kind: Process` template references, posted to the tenant's target URL (n8n, Make, your endpoint); HMAC-signed when a secret is set, otherwise protected only by that URL's TLS | leaves lumnik; retention is the receiver's |
| Webhook delivery history | the posted payload and the receiver's response body, plus status and attempts | purged nightly past `LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS` (default 90, `0` = forever) |
| Keycloak | its own user store: credentials, sessions | your realm, your policies |
| Backups | whatever you back up | yours entirely |

How a change at the source reaches the mirror tables:

| Connector | Changed row | Row deleted at the source |
|---|---|---|
| `jdbc-generic` | replaced by source key | stays in the mirror |
| `rest-generic` (GraphQL, SOAP included) | replaced by its `unique_key` | stays in the mirror |
| `csv-file` reading one local file (no glob), or one remote file declared `refresh.snapshot` | replaced: the old version is removed by the next run that reads the whole file; a run that would remove more than 30 % of the rows is refused (`refresh.max_removed` changes the share) | removed the same way |
| `csv-file` reading a folder, a glob, or SFTP or S3 not declared a snapshot; `kafka` | **added as a new row; the old version stays** | stays in the mirror |

## The rights, in practice

**Access and portability**

- `lm entity get` gives structured access to one person's rows;
  [read-only SQL](../recipes/analyze-the-database.md) covers the rest.

    ```
    $ lm entity get Customer --filter email=jeanne.martin@example.com
    CUSTOMER_ID  NAME           EMAIL                      CITY  _CONFLICTS
    C-1001       Jeanne Martin  jeanne.martin@example.com  Lyon  {}
    ```

- **No one-click DSAR export.** Assembling an answer is a query your integrator writes.

**Rectification**

- Fix the data in the source. On a `jdbc-generic`, `rest-generic` or one-file `csv-file`
  connector, the mirror follows on the next run. On the others, **the old value stays** in the
  mirror next to the new one: erase it as below.
- Ingested rows cannot be edited in lumnik.

**Erasure of a person in your data**

```mermaid
flowchart LR
  s["1. erase in the<br/>source system"] --> e["2. lm entity delete"]
  e --> d["lm connector delete"]
  d --> r["3. connector, run,<br/>then the entity"]
  r --> a["4. ack the decisions<br/>that name the person"]
```

1. Erase in the source first; it is the system of record. **Save the entity and SearchIndex
   manifests** you will re-apply in step 3: no `lm` command gives them back once deleted.
2. Delete every entity that reads the connector's tables (`lm connector delete` names it), then
   delete the connector.
3. Put them back, in this order: the entity reads tables the run creates.
    1. `lm apply` the connector, then `lm connector run`. Wait for the run to end.
    2. `lm entity apply` the entity, then its SearchIndex.
    3. **Switch on again the Processes and the Workflows that step 2 switched off**, and only those. Until you do, they
       raise no decision. The list gives the reason, with the entity's name:

        ```bash
        lm process list | grep 'entity Customer was deleted'
        lm workflow list | grep 'entity Customer was deleted'
        ```

        Then `lm process enable NAME`, `lm workflow enable NAME`. One switched off without this reason was off before:
        leave it. `lm entity delete` also names the ones it switches off, before it asks you to confirm.

4. Ack every open decision that names the person. Search the whole decision, not only its message:

    ```bash
    lm inbox --limit 200 -o json |
      jq -r '.[] | select(tostring | test("martin"; "i")) | "\(.id)  \(.message)"'
    lm inbox ack ID
    ```

    The list stops at 200: with more, narrow it with `--process NAME`. An open decision is never
    deleted. An acked one is deleted [30 days after its ack](../apps/inbox.md#who-sees-which-decision),
    by default.

!!! danger "What these steps leave behind"
    - **A table another connector writes too** keeps the rows that one changed last
      ([who a shared row belongs to](../connectors/rest.md#who-a-shared-row-belongs-to)). In step 2, delete that
      connector as well.
    - **Closed periods and resolved identities** still hold the person. No `lm` command removes them: ask
      the operator of the database.
    - **A workflow's journal** keeps the document's key, which may name the person. `lm workflow rm NAME`
      removes the whole journal; then apply the workflow again.
    - **A metric's result** is computed again after step 3. Check with `lm metric get NAME` that the person
      is gone.
    - **Emails and webhook deliveries** go with the nightly purge
      ([how long each is kept](#where-personal-data-can-live)).
    - **The files your exports delivered** still hold the person, on the SFTP server or in the bucket.
      Delete them there.
    - **Backups** keep the person until you delete them.

!!! warning "Between steps 2 and 3, the screens are empty"
    Views, app screens and Search over that entity show nothing until you apply it again. An entity
    shared by several tenants goes for all of them: [Remove](../entities.md#remove).

```
$ lm connector delete erp-customers --dry-run
Error: API error 409: table connector.t_erp_customers feeds entity customer — remove the entity first (lm entity delete customer)
$ lm entity delete customer
Type 'delete' to delete entity customer — its view (for every tenant if the entity is shared), and search index customers: delete
deleted: customer
$ lm connector delete erp-customers
Type 'delete' to delete connector erp-customers (csv-file) — 3 rows of connector.t_erp_customers, its run history and RAG chunks: delete
deleted: erp-customers
```

```
lumnik=# SELECT count(*) FROM connector.t_erp_customers;
ERROR:  relation "connector.t_erp_customers" does not exist
```

- A table another connector also writes keeps that connector's rows.

**Erasure of a lumnik user account**

- `DELETE /api/tenants/{tid}/users/{id}` **archives** (`archived_at`); SCIM `DELETE`
  **soft-deletes** (`deleted_at`). `lm` has no command for either.
  [Deactivate vs erase](scim.md#the-scimv2users-contract)
- Either way the next request is refused with `403`, valid token or not, and the account drops
  out of listings.
- Neither deletes the row, and neither removes anything from the audit trail. Audit rows go
  only with the nightly retention purge.

## Not built yet, recorded not hidden

- **No automated hard-delete or pseudonymisation of user accounts.** An archived or
  soft-deleted user stays in the `identity` schema until an operator deletes the row.
- **No DSAR export endpoint.** Access is manual.
- **No deletion propagation** from sources to mirror tables. Erasure is the rebuild above.
- **No API to erase a dead-letter payload**, a closed period or a resolved identity.
- **The audit trail records only what its table lists.** It has no read surface and no per-row erasure.
  [Not recorded](index.md#not-recorded)
