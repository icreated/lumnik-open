# Backup & Restore (self-host)

> One command saves the hub's data and its users, without stopping anything. Another brings them back.
> `.env` is not covered.

The self-host stack holds its data in two databases of one PostgreSQL (`selfhost_pg18` volume). Both
are dumped hot, with no downtime:

| Database | Contents |
|---|---|
| `lumnik` | ALL hub data: ingested tables, RAG chunks, saved views, identities, audit |
| `keycloak` | the realms: users, password hashes, roles, signing keys |

## Take a backup

```bash
deploy/selfhost/backup.sh              # keeps the newest 7
deploy/selfhost/backup.sh --keep 30
deploy/selfhost/backup.sh --no-keycloak
```

Each step prints a `==>` line; the last ones are `==> done: backups/<UTC-stamp>` and a reminder
to back up `.env`. The snapshot lands at the repo root:

| File | Present when |
|---|---|
| `backups/<UTC-stamp>/lumnik.dump` | always |
| `backups/<UTC-stamp>/keycloak.dump` | unless you passed `--no-keycloak` |

**If a backup fails, nothing is kept of it.** The script says why and exits with an error. Your earlier backups stay.

`backups/` is readable by its owner only (files `600`, folders `700`), whatever your umask, and
each run tightens the snapshots an older version left open. One file holds every tenant's data,
the other Keycloak's password hashes and signing keys. Keep it that way when you copy them off
the machine. If another account ships `backups/` (an rsync user, a group), run the backup as
that account: it can no longer read files that `sudo ./deploy/selfhost/backup.sh` wrote.

**Not covered — back these up separately, off-machine:**

- `.env` — it holds three keys the backup does not:

    | Key | Without it |
    |---|---|
    | `LUMNIK_SECRET_MASTER_KEY`, `LUMNIK_CRYPTO_SECRET_KEY` | the secrets stored in the hub cannot be read: type them again ([the master key](../security/rls.md#secrets-at-rest-the-master-key)) |
    | `LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET` | new records are not matched to the customers they belong to ([changing it](../entities-resolution.md#operating-it)). Put the old one back: until then the hub resolves nothing |

    Copy the file again each time you change a password in it.

- Host-level config (reverse proxy, cron entries).

The dump grows with the [unpurged mirror](sizing.md#storage-the-sizing-question-this-page-does-not-answer);
`--keep N` is the only retention on backups themselves.

### Started with other keys { #started-with-other-keys }

A hub started with a new `.env` on old data runs, and says which key is not the right one: in its log at startup, and to
an `lm_integrator` who asks for its health.

```
ERROR LUMNIK_SECRET_MASTER_KEY is not the key 2 of the 2 values it protects were stored with: ERP_PW (tenant 1), SFTP_PW (tenant 1). Put the old key back, or enter them again. See docs/operations/backup-restore.md#started-with-other-keys
```

```
$ curl -s https://your-hub.example.com/api/platform/health -H "Authorization: Bearer $(lm token)" | jq -c .keys
{"status":"wrong","wrong":["LUMNIK_SECRET_MASTER_KEY"]}
```

A run or an export that needs the secret says it too:

```
✖ run failed: secret ERP_PW cannot be read with this hub's LUMNIK_SECRET_MASTER_KEY: put back the key it was stored with, or set it again (lm secret set ERP_PW -)
```

- **You have the old `.env`:** put it back at the repo root, then `deploy/selfhost/up.sh`.
- **You lost it:** enter each secret again with `lm secret set`. Wait a minute, then ask again: `keys` is `ok`.
- **`keys` says `unknown`:** the hub has not finished checking. Ask again.
- **You restored a backup older than v1.28.0 with a new `.env`:** the hub has taken the new
  `LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET` as the right one, and refuses the old one when you put it back. Put the old `.env`
  back, stop every hub on that database, make it forget the other secret, then start again:

    ```bash
    docker compose -f docker-compose.selfhost.yml stop hub
    docker compose -f docker-compose.selfhost.yml exec -T postgres psql -U lumnik -d lumnik -c 'DELETE FROM platform.key_witness'
    deploy/selfhost/up.sh
    ```

## Cron example

```bash
# nightly at 03:10, keep 14 days
10 3 * * *  cd /opt/lumnik && deploy/selfhost/backup.sh --keep 14 >> /var/log/lumnik-backup.log 2>&1
```

**Look at the date of the newest folder** from time to time: a night that failed leaves none.

Ship `backups/` to another machine (rsync, restic, object storage): a backup on the database's
own disk is only half a backup.

## Check a snapshot

Do it after copying a backup to another machine, or for one taken before v1.24.0:

```bash
for db in lumnik keycloak; do
  docker compose -f docker-compose.selfhost.yml exec -T postgres \
    pg_restore -f /dev/null < backups/<UTC-stamp>/$db.dump && echo "$db: whole"
done
```

You want `whole` for both, or for `lumnik` alone if you back up with `--no-keycloak`. Otherwise that backup cannot be restored: use another one.

## Restore

Same machine (roll back data):

```bash
deploy/selfhost/restore.sh backups/<UTC-stamp>
```

The script checks the backup, shows the disk space, then waits for Enter:

```
==> reading the snapshot to its end
    the live databases take 15 MB; 8939 MB are free for the restored copy beside them
!! This OVERWRITES the hub database (and Keycloak's, if present in the snapshot)
   with backups/<UTC-stamp>. Press Enter to continue, Ctrl-C to abort.
```

- **The hub is down** during the restore, and sign-in for a moment at the end.
- **You get the data of the backup.** What was created since is gone, users included.
- **If something goes wrong, or you press Ctrl-C, you keep the data you had.** The hub starts again on it, and the
  script says `the stack keeps the data it had`.
- **Leave room on the disk** for a second copy of the data while it runs.
- It ends with `==> done.` and the hub started again.

Fresh machine (disaster recovery):

1. Install Docker, clone the repo, put your saved `.env` at the repo root.
2. `deploy/selfhost/up.sh` — creates the roles and empty databases.
3. `deploy/selfhost/restore.sh backups/<UTC-stamp>`.

Check it worked:

```bash
lm migration status     # every schema at the snapshot's version, PENDING 0
lm run list             # your last runs, as they were at the snapshot
```

Restore onto the **same public address**: on another one, every user is refused until you move them
([why, and the fix](../security/byo-idp.md#keep-the-same-public-address)).

**After a restore, the hub goes on by itself**: its decisions, webhooks, emails and exports. What was still to be sent at
the time of the backup is sent. Its log says once `This database was restored`.

**The hub does not know what happened after the backup.** Check three things:

- **What left after the backup can leave a second time.** A webhook keeps its `X-Lumnik-Event-Id`: a receiver that
  [deduplicates on it](../outputs.md) drops the second one. An email arrives twice.
- **An export whose file is already at the partner's ends in `collision`.** The file there is not touched.
  `lm export list` shows it.
- **What was new after the backup is read again** from the sources, at each connector's next run.

### The numbers your receivers keep

After a restore, two numbers become 14 digits long: an event's (`X-Lumnik-Event-Id`) and a metric result's
(`${generation}`, in a file's name). So none is given twice: after `total-3.csv` comes `total-31276800000001.csv`. A
receiver that stores them needs a 64-bit type.

| You restore | What to do |
|---|---|
| with `restore.sh`, on the same machine | nothing |
| with `restore.sh`, on another machine | nothing, unless an earlier restore ran on a server whose clock was ahead. In doubt, [give the numbers](#give-the-numbers-yourself) |
| with your own `pg_restore` | [give the numbers](#give-the-numbers-yourself) before you start the hub |
| a volume snapshot | avoid it: the hub gives the same numbers a second time. Restore a `pg_dump` into a new database |

One number does start again from the backup: the count of a document's entries, `${entry_seq}`. An entry already delivered
after the backup ends in `collision`.

### Give the numbers yourself

Take the highest numbers your receivers hold, the event's first:

```bash
deploy/selfhost/restore.sh --sent-up-to 31276800000412,31276800000009 backups/<UTC-stamp>
```

`restore.sh` asks for them itself when it cannot read the live database. It stops there, and changes nothing.

Without `restore.sh`, write them on the restored database, as its superuser:

```sql
ALTER DATABASE lumnik SET lumnik.sent_up_to = '31276800000412,31276800000009';
```

Keep the hub stopped while you restore, as `restore.sh` does.

## What this does NOT give you

- Point-in-time recovery: it is a nightly snapshot, not WAL archiving.
- Kubernetes (cloud edition): use your cluster's volume snapshots, with
  [one limit](#the-numbers-your-receivers-keep); only the `pg_dump` part carries over. Dump both databases, `lumnik` and `keycloak`: the chart's Keycloak keeps its realm there.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `backup.sh` exits: `!! --keep must be a positive integer >= 1 (got: 0)` | `--keep 0` or a non-numeric value | Pass a positive integer. |
| `backup.sh` exits: `!! pg_dump of lumnik failed: no snapshot was kept`, or `produced an empty file` | the database could not be read (stack down, container restarted) | Check the stack (`docker compose -f docker-compose.selfhost.yml ps`) and retry. |
| `backup.sh` exits: `!! the dump of lumnik cannot be read back: no snapshot was kept` | the dump was cut short, most often by a full disk | Free some space (`df -h .`) and retry. |
| `restore.sh` exits: `!! backups/<UTC-stamp>/lumnik.dump is damaged or cut short: nothing was changed` | the backup is damaged | Restore an earlier one. [Check it](#check-a-snapshot) first. |
| `restore.sh` exits: `!! an earlier restore was cut off after it put its data in place` | the machine stopped at the very end of that restore. You are on the restored data; the data from before it is still there, under the names the message gives | If the restored data is right, delete each older copy the message names: `docker compose -f docker-compose.selfhost.yml exec postgres sh -c 'dropdb -U "$POSTGRES_USER" lumnik_before_restore'`. |
| `restore.sh` appears to hang | it waits for Enter (`Press Enter to continue, Ctrl-C to abort`) | Press Enter to proceed. |
| `restore.sh` exits: `!! backups/<UTC-stamp> holds Keycloak's store from before it moved to PostgreSQL (keycloak-data.tgz).` | the snapshot was taken while Keycloak kept its own file, before [Keycloak moved to PostgreSQL](upgrade.md#keycloak-runs-in-production-mode-on-postgresql); nothing was changed | Check out the release that took it, restore with its scripts, then come back and run `up.sh`: it moves the realm. |
| Users who logged in before a restore are refused: `another account of this tenant already has this login` | the public origin/issuer changed between backup and restore | [Keep the same public address](../security/byo-idp.md#keep-the-same-public-address). |
