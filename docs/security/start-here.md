# Users, roles and scopes — start here

<section class="lm-hero" markdown>
<p class="lm-eyebrow">Security, step by step</p>
<p class="lm-lead" markdown="span">Who may open lumnik, what they may do there, and which data they see. No Keycloak knowledge needed.</p>
<div class="lm-meta" markdown>
<div class="lm-meta-item" markdown>
<strong>Before this page</strong>

The hub [runs](../deploy.md), and you can [log in with `lm`](../quickstart/installer.md#2-log-in).
</div>
<div class="lm-meta-item" markdown>
<strong>You need</strong>

The `.env` file of the install: the passwords are in it.
</div>
<div class="lm-meta-item" markdown>
<strong>You get</strong>

Alice, a user who reads the sales data and nothing else. You check it yourself.
</div>
<div class="lm-meta-item lm-meta-item--accent" markdown>
<strong>In a hurry?</strong>

[Which roles do I give?](#which-roles-do-i-give) · [I am refused](#i-am-refused)
</div>
</div>
</section>

## Four words to know

Each time someone asks lumnik for something, the hub asks four questions.

| The question | The word | Example | Where you set it |
|---|---|---|---|
| Who are you? | **account** | `alice` | Keycloak |
| Which company are you from? | **tenant** | `1` | Keycloak, the account's *Tenant id* field |
| What may you do? | **role** | `lm_user` | Keycloak, the account's *Role mapping* tab |
| On which data? | **scope** | `sales` | in two places: [on the data and on the person](#a-scope-is-set-in-two-places) |

**Keycloak** is the program that keeps the accounts and checks the passwords. It is installed with lumnik. lumnik
itself stores no user password.

At login, Keycloak gives the person a **token**. Think of a badge: it carries the tenant, the roles and the scopes, and
nobody can change what is written on it. The hub reads the badge at each request.

```mermaid
flowchart LR
  alice(["Alice"]) -->|"1 · password"| kc["Keycloak<br/>accounts · roles"]
  kc -->|"2 · badge (token)<br/>tenant 1 · lm_user · scope:sales"| alice
  alice -->|"3 · request + badge"| hub["the hub"]
  hub -->|"4 · sales rows only"| alice
```

So you work in two places:

- **in Keycloak**, in a browser: accounts, roles. `lm` has no command for them;
- **with `lm`**, in a terminal: the data, and the scope each source belongs to.

## The accounts you already have

An install creates three. Do not mix them up:

| Account | Opens | Use it to | Password, in `.env` |
|---|---|---|---|
| `integrator` | lumnik | do your daily work: connect, load, publish | `INTEGRATOR_PASSWORD` |
| `hubadmin` | lumnik | operate the hub: create a tenant, pause it | `HUBADMIN_PASSWORD` |
| `admin` | Keycloak's console only | create accounts, give roles | `KEYCLOAK_ADMIN_PASSWORD` |

Do not give `integrator` to a business user: it can change everything. Create an account for each person.

## Which roles do I give?

| The person | Give them |
|---|---|
| reads all the company's data | `lm_user` |
| reads one domain only, sales for instance | `lm_user` + `scope:sales` |
| reads two domains | `lm_user` + `scope:sales` + `scope:warehouse` |
| sets lumnik up: the integrator | `lm_user` + `lm_integrator` + `lm_admin` |
| operates a hub that serves several companies | the three above + `lm_superadmin` |

**No role includes another.** `lm_admin` alone does not open the app, nor the connectors. That is why the integrator
has three.

What each role opens, in one line:

- `lm_user`: reading. The app, the views, the chat, the inbox.
- `lm_integrator`: most of `lm`. Connectors, runs, views, apps, exports.
- `lm_admin`: what is sensitive. Entities, processes, secrets, users.
- `lm_superadmin`: every tenant of the hub.

Command by command: [Which role for which gesture](role-management.md#which-role-for-which-gesture).

## A scope is set in two places

A **scope** is a name you choose for a domain of data: `sales`, `warehouse`, `payroll`. You write it twice:

1. **on the data**, with `lm`: this file belongs to `sales`;
2. **on the person**, in Keycloak: Alice holds the role `scope:sales`.

When the two names meet, Alice sees the data.

```mermaid
flowchart LR
  alice(["Alice<br/>scope:sales"]) -->|"reads"| orders[("orders<br/>scope sales")]
  dave(["Dave<br/>no scope role"]) -->|"reads"| orders
  dave -->|"reads"| stock[("stock<br/>scope warehouse")]
  bob(["Bob<br/>scope:warehouse"]) -->|"reads"| stock
```

Everyone below has `lm_user`:

| The person | holds | sees `orders` | sees `stock` |
|---|---|---|---|
| Alice | `scope:sales` | yes | no |
| Bob | `scope:warehouse` | no | yes |
| Carol | `scope:sales` and `scope:warehouse` | yes | yes |
| **Dave** | **no scope role** | **yes** | **yes** |

Three rules explain this table:

1. **No scope role means everything, not nothing.** Dave sees the whole company.
2. **A scope gives no right on its own.** With `scope:sales` and no `lm_user`, Alice is refused everywhere.
3. **The two names must be identical.** `scope:Sales` does not open `sales`. A scope is written in lowercase.

!!! warning "The trap: removing a scope can open more"
    Remove Alice's only scope role, and she does not lose access: she sees everything, like Dave. To close her
    access, [archive the user and disable the account](offboarding.md#the-clock).

A scope never opens another company's data: the tenant comes first, whatever the scopes.

## Do it: Alice reads the sales, and nothing else

You will load two small files, create Alice, then log in as her.

<div class="lm-rail" markdown>
<article class="lm-step" markdown>
<div class="lm-step__num">1</div>
<div markdown>
<div class="lm-kicker">With lm, as integrator</div>
<h3>Put each file in its scope</h3>

`orders.csv`:

```
order_no,customer,amount
C-1001,Atelier Morel,1250
C-1002,Garage Petit,480
```

`stock.csv`:

```
sku,label,qty
PMP-100,Dosing pump,12
VAN-200,Butterfly valve,0
```

`--scope` says which domain the file belongs to:

```bash
lm csv ingest orders.csv --scope sales --name orders
lm csv ingest stock.csv --scope warehouse --name stock
```

In a connector's manifest, the same thing is one line, `scopes: [sales]`, under `metadata`.
</div>
</article>
<article class="lm-step" markdown>
<div class="lm-step__num">2</div>
<div markdown>
<div class="lm-kicker">With lm, as integrator</div>
<h3>Give Alice something to open</h3>

A view is a list a business user can read. Save this as `orders-view.yaml`:

```yaml
kind: View
apiVersion: apps.lumnik.io/v1
metadata:
  name: orders
spec:
  scope: sales
  table: ext.orders
  title: Orders
  columns: [order_no, customer, amount]
```

Save the same for the stock as `stock-view.yaml`, with `name: stock`, `scope: warehouse`, `table: ext.stock`,
`title: Stock` and `columns: [sku, label, qty]`. Then:

```
$ lm view apply -f orders-view.yaml
applied: orders (scope sales)
$ lm view apply -f stock-view.yaml
applied: stock (scope warehouse)
```
</div>
</article>
<article class="lm-step" markdown>
<div class="lm-step__num">3</div>
<div markdown>
<div class="lm-kicker">In Keycloak, as admin</div>
<h3>Create the role <code>scope:sales</code></h3>

Open `http://localhost:8180/admin/` on the hub's machine. Sign in as `admin`. In the menu on the left, choose
**Manage realms**, then **lumnik**. A realm is a set of accounts, and lumnik's are in this one.

Then **Realm roles → Create role**. Type the name, and **Save**:

![Create role: the role name is scope:sales](img/keycloak-1-create-role.png){ width="560" }

You do this once per scope, not once per person.
</div>
</article>
<article class="lm-step" markdown>
<div class="lm-step__num">4</div>
<div markdown>
<div class="lm-kicker">In Keycloak, as admin</div>
<h3>Create Alice's account</h3>

**Users → Add user**. Fill in the username, the email, the names, and **Tenant id**. On a hub with one company, it
is `1`. Leave **Hub user id** empty. **Create**.

![Alice's account, Tenant id 1](img/keycloak-2-user.png){ width="560" }

Then the **Credentials** tab, **Set password**: 12 characters at least. Leave *Temporary* on, and Alice chooses her own at
her first login.

!!! note "lumnik Open asks for one more thing"
    On the open edition, the account also needs its **Hub user id**. Follow the *Edition* note in
    [Add a user](identity-admin.md#add-a-user), then come back.
</div>
</article>
<article class="lm-step" markdown>
<div class="lm-step__num">5</div>
<div markdown>
<div class="lm-kicker">In Keycloak, as admin</div>
<h3>Give her two roles</h3>

On Alice's page: **Role mapping** tab → **Assign role** → **Realm roles**. Tick `lm_user` and `scope:sales`, then
**Assign**:

![The two roles ticked: lm_user and scope:sales](img/keycloak-3-assign-roles.png){ width="560" }

The tab then shows what she holds. `default-roles-lumnik` is Keycloak's own: leave it.

![Alice's roles: lm_user, scope:sales, default-roles-lumnik](img/keycloak-4-role-mapping.png){ width="560" }
</div>
</article>
<article class="lm-step" markdown>
<div class="lm-step__num">6</div>
<div markdown>
<div class="lm-kicker">With lm, as Alice</div>
<h3>Log in as her</h3>

`lm` keeps one login per **context**. Make one for Alice, and yours stays as it is:

```bash
lm config set-context alice --server http://localhost:8080 \
    --oidc-issuer http://localhost:8180/realms/lumnik
lm login --context alice
```

Open the link in a **private window**: a normal one is already signed in as you. Sign in as `alice`, and answer **Yes**
when Keycloak asks to grant access to *lm CLI*. The terminal says `Logged in.`
</div>
</article>
<article class="lm-step" markdown>
<div class="lm-step__num">7</div>
<div markdown>
<div class="lm-kicker">With lm, as Alice</div>
<h3>Check what she sees, and what she does not</h3>

```
$ lm --context alice view list
NAME    SCOPE  TITLE
orders  sales  Orders
$ lm --context alice view orders
Orders

order_no  customer       amount
C-1001    Atelier Morel  1250
C-1002    Garage Petit   480
$ lm --context alice view stock
Error: access refused (403): scope not granted
$ lm --context alice connector list
Error: API error 403: missing role lm_integrator
```

<p class="lm-check" markdown="span">**You know it worked when:** the sales are there, the stock is not even in her list, and both refusals appear.</p>
</div>
</article>
</div>

Always make this last check with the real account. The refusal is the proof.

## Which command, from which account

| I want to | I use | As |
|---|---|---|
| create an account, a role, a scope role | Keycloak's console | admin |
| put a file in a scope | `lm csv ingest FILE --scope sales` | integrator |
| put a source in a scope | `scopes: [sales]` in its manifest, then `lm apply -f` | integrator |
| see or change a connector's scopes | `lm connector scope ls NAME`, `set`, `add`, `rm` | integrator |
| store a source's password | `lm secret set NAME`, then name it in the manifest | integrator |
| limit which connectors may read that password | `lm secret scope NAME sales` | integrator |
| create a tenant for another company | [Onboard a new tenant](identity-admin.md#onboard-a-new-tenant) | hubadmin |
| see what an account holds | Keycloak → **Users** → the person → **Role mapping** | admin |
| see what my own badge says | the command below | any account |

```bash
TOKEN=$(lm token --context alice)
curl -s http://localhost:8080/api/bff/v1/me \
    -H "Authorization: Bearer $TOKEN" | jq .roles
```

Look in `roles` for `lm_user` and `scope:sales`. The other names are Keycloak's own.

## I am refused

The sentence tells you which of the four questions failed.

| You read | It means | Do this |
|---|---|---|
| `401: missing or invalid tenant_id claim` | you are not logged in on this context, or the account's *Tenant id* is empty | `lm login`; then look at the account in Keycloak |
| `403: missing role lm_integrator` | the command is for an integrator | normal for a business user; else give the role |
| `403 (forbidden): … your account may lack the required role` | another role is missing | find the command in [the full table](role-management.md#which-role-for-which-gesture) |
| `access refused (403): scope not granted` | the data is in a scope the person does not hold | give `scope:<name>`, written exactly as on the data |
| `500` at a first login | *Tenant id* names a tenant that does not exist | correct the number in Keycloak |
| an empty list, and no error | the person holds a scope no data carries: often a capital letter | compare the two names |

!!! tip "I changed a role, and nothing changes"
    The old badge is valid for 5 minutes at most. Wait, or log in again: `lm login --context alice`.

Every case, with captures: [Troubleshooting](role-management.md#troubleshooting).

## Before you hand over

- Each person has their own account. Nobody else uses `integrator`.
- Each person who must not see everything holds **at least one** `scope:` role.
- You logged in with one account per scope, and saw a refusal.
- Source passwords are in `lm secret`, not in the manifests.
- Keycloak's console and port 9000 cannot be reached from outside
      ([before you expose the hub](index.md#before-you-expose-the-hub)).
- `.env` is saved in a safe place: it holds the keys that read the stored secrets.
- You know how to close an access: [someone leaves](offboarding.md#the-clock).

## Where to go next

| You want to | Read |
|---|---|
| look up a role or a refusal | [Roles & permissions](role-management.md) |
| add users, tenants, an administrator | [Tenants, users & scopes](identity-admin.md) |
| understand scopes in the chat and in entities | [Scopes](../rag/scopes.md) |
| limit an integrator to one domain | [A scope-bound integrator](role-management.md#a-scope-bound-integrator) |
| use the customer's own login system | [Bring your own IdP](byo-idp.md) |
| answer the customer's security officer | [Security overview](index.md) |
