# Business Entities (create, seal, attach, link, change)

Status: **B2, B3 and B4 implemented.** A process in `create` mode seals a signed,
verifiable entity when it completes; another process attaches it, read only, at
start or mid-run; a process in `change` mode proposes the next version, which is
sealed once people approve it. An entity can link others, and a step can create one
mid-run. Crypto-shredding and offline
verification are B5 ([ADR-004](../adr/ADR-004-business-entities.md),
[task specifications](../development/business-entities-task-specs.md)).
Nothing here changes a process without `metadata.entity` or an entity step.

## Draft, then sealed

There is one concept, the **entity**, in one of two states:

| State | When | What it is |
| --- | --- | --- |
| **Draft** | The instance is still running | The mapping evaluated over the instance's current variables. Computed on every read: nothing is stored, hashed, signed or numbered, and the business key is only a preview. |
| **Sealed** | The instance completed | Version 1, stored, hashed, chained and signed. It can no longer be edited: a [change](#changing-an-entity) seals the next version beside it. |

A failed or cancelled instance leaves no entity, except those an
[`entity-create` step](#creating-an-entity-mid-run) had already sealed. A draft is a view of the
instance, not a record: it is absent from the project's entity list and must
not be used as evidence. To try it, import
[`examples/entity-demo`](../../examples/entity-demo/README.md).

## Declaring it in a process

```yaml
version: abada.io/v1
metadata:
  key: kyc_onboarding
  name: KYC onboarding
  entity:
    type: customer_kyc        # an Entity Type of the project (entity-types.md)
    mode: create              # create | read | change (see below)
    seal_on: end              # sealed when the instance completes
    mapping:                  # entity field: expression over the instance variables
      full_name: ${applicant.name}
      address:   ${applicant.address}
      country:   ${applicant.country}
      risk_level: ${risk_level}
      status:    ${"active"}
flow: { ... }
```

The mapping is an allow-list: only mapped fields enter the entity, never a
copy of the instance variables. Expressions are CEL, like conditions.

An **optional** field nobody filled does not stop the process: when its
variable (or a key of an object it reads) does not exist, is `null` or is an
empty text, the field is left out of the entity. A **required** field without
a value refuses the completion. So does any other failure of an expression, or
a value the type refuses, for optional fields too.

### Fields filled by a form

A task form can be linked to the Entity Type
([form schema](apl-node-reference.md#task-form-schema)). When a process uses
such a form and creates an entity of the same type, its linked fields need no
mapping line: the deployment adds `${variable}` for each of them and pins the
result with the process version. `mapping` then holds only what no form fills,
and may be left out altogether:

```yaml
  entity:
    type: customer_file
    mapping:
      risk_level: ${risk_level}   # set by a decision table, not by a form
```

- A mapping line written by hand wins over a link.
- Two form fields with different ids that fill the same entity field refuse
  the deployment; the same id in two forms (a later task corrects an earlier
  one) is fine.
- A linked field that can be left blank or hidden while the entity field is
  required is a deployment warning: without a value when the instance
  completes, the completing command is refused. An optional one is simply left
  out of the entity.
- Forms stay independent project resources. Without `entityType` a form
  behaves exactly as before.

`GET` of a process definition lists the fields its version fills in
`entityFields`, and those its `entity-create` steps fill, by type, in
`createdEntityFields`.

## At deployment

| Check | Code |
| --- | --- |
| `type`, `mode`, `seal_on` and `mapping`, and those of `entity-create` steps, are well formed; every expression compiles | `ABADA-APL-ENTITY-001` |
| The type exists in the project; every mapped name is a declared top-level field; every required field is mapped or filled by a linked form field; at least one field is filled; no entity field is filled by two different form variables; `${variable}` mapped to a field has a compatible declared type (`metadata.variables`); a linked Entity Type exists, and a link is not mapped to the variable of a step that reads or creates another type; a type whose key comes `from_start_input` names a declared variable when the process declares any | `ABADA-APL-ENTITY-002` |
| A change process listed by the type is not deployed in the project (warning) | `ABADA-APL-ENTITY-003` |
| The only form field linked to a required entity field can be left blank or hidden, or a task form is linked to another Entity Type and is not copied (warnings) | `ABADA-APL-ENTITY-004` |
| A form's link does not hold: unknown type or field, incompatible type, looser rule | `ABADA-FORM-002` |
| A linked entity `pattern` cannot be checked by the form, or a change process may not change a linked field, which is left out (warnings) | `ABADA-FORM-003` |
| In `change` mode, the process has fewer approving steps than the change can need | `ABADA-APL-ENTITY-005` |

The deployment pins the type: an immutable copy goes to `entity_types` (a
new version only when the document changed) and the binding, with the type
version, is stored with the process version (`process_definitions.entity_binding`).
Editing the Entity Type resource afterwards changes nothing for that process
version; redeploying picks the new type up.

## Sealing

When an instance of that version **completes**, version 1 is sealed in the
same transaction as the command that completed it. A failed or cancelled
instance seals nothing here; this sealing runs once per instance.

1. Each mapping is evaluated and the values are checked against the pinned
   type: type, `required`, `enum`, `pattern`, lengths, bounds, sub-fields of
   objects (unknown keys refused), list items. Dates become `yyyy-MM-dd`,
   date-times ISO 8601 in UTC, files their reference
   `{fileId, name, contentType, size, sha256}` (never bytes), linked entities
   [their link](#linking-entities). Integers must
   stay within ±2^53.
2. The business key is built from the template (`${field}` values, literals,
   `${seq:N}` zero-padded from a per-type counter that a rolled-back seal
   gives back) or taken from the start input. It must be unique per project
   and type (database constraint).
3. `pii` fields (a field that is `pii` or contains one) are encrypted with a
   data key of that entity (AES-256-GCM, entity id and field bound as
   associated data); the data key is stored wrapped with `ABADA_ENCRYPTION_KEY`
   in `entity_data_keys`. The stored value is `{"$pii": "<base64>"}`.
4. The content is written, canonicalised and signed (below), and the engine
   inserts `entities`, `entity_versions`, `entity_links` (`CREATED_BY`), an
   `entity.created` outbox event and an `ENTITY_SEALED` history entry.

If a value breaks the type, or the key already exists, the completing command
fails with the reason and rolls back: the task stays open and nothing is
sealed. Fix the data (or the type and redeploy) and complete again.

### Content (`abada.entity.v1`)

```json
{
  "format": "abada.entity.v1",
  "entity": { "id": "…", "type": "customer_kyc", "type_version": 1, "type_sha256": "…",
              "business_key": "KYC-CD-000001", "version": 1 },
  "data": { "country": "CD", "full_name": { "$pii": "…" }, "risk_level": "medium", "status": "active" },
  "system": { "instance_id": "…", "root_instance_id": "…", "process_key": "kyc_onboarding",
              "process_version": 1, "deployment_id": "…", "started_by": "alice",
              "started_at": "…", "ended_at": "…", "sealed_at": "…" },
  "provenance": { "country": { "source": "mapping", "expression": "${applicant.country}",
                               "instance_id": "…" } }
}
```

### Hashes and signature

```text
content_sha256 = SHA-256( JCS(content) )
chain_sha256   = SHA-256( JCS({ "content_sha256", "entity_id", "prev_chain_sha256" (null for v1), "version" }) )
signature      = Ed25519( the 32 bytes of chain_sha256 ), base64
```

JCS is the JSON Canonicalization Scheme, RFC 8785; hashes are lower-case hex.
The hash covers the stored content, `pii` ciphertext included, so erasing a
data key later (B5) leaves the chain verifiable. The signing key is an
Ed25519 installation key created on the first seal; its private part is
stored encrypted with `ABADA_ENCRYPTION_KEY` (the engine logs a warning when
that variable is not set and the public development key protects it). Each
version records the `key_id` that signed it.

### Append-only

On PostgreSQL, triggers refuse `UPDATE` and `DELETE` on `entity_versions`,
`entity_types` and `entity_links`, and `TRUNCATE` on the first two, for every
role including the table owner. Someone who can disable triggers can still
edit a row: verification detects it.

## Attaching an entity

A process reads a sealed entity in one of two ways. Both are read only: the
instance never changes the entity ([changing it](#changing-an-entity) is a mode of its own).

**At start**, when the process is about one entity:

```yaml
metadata:
  key: kyc_review
  name: KYC review
  entity:
    type: customer_kyc
    mode: read
    result_variable: customer
```

The start request names the entity:
`POST /v1/projects/{projectId}/processes/kyc_review/start?entityKey=KYC-CD-000001`.
Without `entityKey` the request is refused (`400`), as is an `entityKey` for a
process that does not declare `mode: read`. When the entity cannot be attached
(`422`), no instance is created. `mapping` and `seal_on` do not apply.

**Mid-run**, when the key is known later, or for several entities:

```yaml
- id: load_customer
  type: entity-attach
  entity_type: customer_kyc
  key: ${customer_ref}        # expression giving the business key, or a link
  mode: read                  # the only mode of this step
  result_variable: customer
  next: route
```

Either way the variable receives:

```json
{ "id": "…", "type": "customer_kyc", "key": "KYC-CD-000001", "version": 1,
  "data": { "country": "CD", "risk_level": "medium", "status": "active" } }
```

so later expressions read `${customer.data.risk_level}`.

`key` may also give a [link](#linking-entities) another entity holds, for example
`${company.data.owner}`. The step then reads the version that link names, not the
current one. To read the current version, give the text: `${company.data.owner.key}`.

`append_to` names a list variable that receives the entity too, created when it
does not exist. A loop uses it to gather several entities.

- **The version is pinned.** The instance reads the entity's current version
  and keeps it: a later version changes neither the variable nor the lineage. A
  step that runs again, in a loop, reads and records the version current then.
- **`pii` fields are left out** of `data`. Variables are stored in clear and
  would outlive the erasure of the entity's data key (B5). Members who may read
  them see them in the entity itself, from the **Entity** tab.
- **Integrity first.** The engine verifies the whole chain before it reads. An
  entity that fails, was erased or does not exist is not attached.
- **Lineage.** Each read is a row of `entity_links` (`READ_BY`, version,
  instance, step) and an `ENTITY_ATTACHED` history entry, written in the
  transaction that reads. Neither holds field values.
- **When a step cannot attach**, its token stops with the incident
  `ENTITY_NOT_ATTACHED`, which says why. Correct the variable, then retry.
- **Replay** of an instance (Insight) gives each step the version the original
  instance read, not the current one.
- **At deployment**, the Entity Type must exist in the project
  (`ABADA-APL-ENTITY-002`), and calling a process that starts on an entity is
  refused (`ABADA-APL-CALL-001`).

To try it, use the second process of
[`examples/entity-demo`](../../examples/entity-demo/README.md).

## Linking entities

A field of type `entity` links another entity of the project: a company and its
owner. A `list` of them links several. The linked entity may hold links of its
own, to any depth (licence, company, owners).

```yaml
fields:
  - { name: owner,  type: entity, entity_type: person }                    # one
  - { name: owners, type: list, items: { type: entity, entity_type: person } }  # several
```

The process maps the field to the variable of an `entity-attach` or
`entity-create` step (or a list of them), or to a link another entity already
holds:

```yaml
mapping:
  owner: ${new_owner}
```

What is stored and signed is the link, never a copy of the other entity:

```json
{ "id": "…", "type": "person", "key": "PER-000001", "version": 1, "chain_sha256": "…" }
```

- **A link keeps the version it was made with.** When the owner gets a version
  2, the company still says version 1, as signed. To move the link, change the
  company. Studio shows that a newer version exists.
- **The engine checks every link** against what is stored, because a form, a
  worker or a script can write a variable. It takes the `id` and `version`, reads
  the rest, and refuses an unknown entity, another type, another project, or a
  key or hash that disagrees. A list cannot hold the same entity twice.
- `chain_sha256` ties the link to one exact content. **Verify** checks the entity
  it is asked about; verify a linked entity on its own.
- A type may link itself (a person and their guardian). Versions never form a
  cycle: a linked version is always signed first.
- Personal data stays in the linked entity, encrypted there. A link carries its
  business key in clear.
- A form cannot fill a link: ask for the key, then attach the entity in the next step.

## Creating an entity mid-run

`metadata.entity` seals one entity when the process ends. An `entity-create`
step seals one as soon as it is reached, so that a later step, or the entity of
the process, can link it:

```yaml
- id: create_owner
  type: entity-create
  entity_type: person
  mapping:                      # like metadata.entity: form-linked fields need no line
    full_name: ${owner_name}
  result_variable: new_owner    # { id, type, key, version, data }, without pii fields
  append_to: owners             # optional: also add it to this list variable
  next: review
```

- Version 1 is checked, numbered, encrypted, chained and signed as in
  [Sealing](#sealing), in the transaction that runs the step.
- In the signed `system` object, `activity_id` names the step; there is no
  `ended_at`, since the instance goes on.
- A step reached again, in a loop, creates another entity.
- When the values break the type or the key exists, nothing is written and the token
  stops with the incident `ENTITY_NOT_CREATED`. Correct the variables, then
  retry. The message does not quote `pii` values.
- **The entity is final once signed.** It stays if the instance is cancelled
  or fails later, or if the change that was to link it is refused.
- **Replay** of an instance (Insight) hands each step what the original created
  and writes nothing.

### Example: a company changes owner

The process runs in `change` mode on the company. It creates the new owner,
then proposes the list without the one who leaves and with the one who arrives:

```yaml
metadata:
  entity:
    type: company
    mode: change
    result_variable: company
    mapping:
      owners: ${company.data.owners.filter(owner, owner.key != leaving_owner) + [new_owner]}
    reason: ${reason}
    approved_by:
      - { node: review, accept: approve }
```

The approver sees which owner is added and which is removed. The company's next
version links the new owner, and its version 1 still links the old one.

To try it, import
[`examples/entity-links-demo`](../../examples/entity-links-demo/README.md).

## Changing an entity

A sealed version is never edited. A change is a **change request**, carried by
a process: someone proposes values, other people approve them, and the engine
seals the next version. The Entity Type lists the processes that may do it, and
the fields each one may touch
([`change.processes`](entity-types.md)).

```yaml
metadata:
  key: kyc_risk_review
  name: KYC risk review
  entity:
    type: customer_kyc
    mode: change
    result_variable: customer       # the entity as it is today, like mode read
    mapping:                        # the fields this process proposes
      risk_level: ${proposed_risk}
    reason: ${reason}               # required: why it changes
    approved_by:                    # the steps that approve, and the outcome that does
      - { node: first_review, accept: approve }
      - { node: second_review, accept: approve }
```

It starts like a process in `read` mode, with `entityKey`, or from
`POST …/entities/{entityId}/change-requests`. Fields linked by a task form need
no mapping line, as in `create` mode.

### What the process may touch

- At deployment, a mapped field outside the `fields` the type allows for this
  process is refused, and so is a process the type does not list
  (`ABADA-APL-ENTITY-002`). `approved_by` must have at least as many steps as
  the approvals the change can need, counting `sensitive_fields_need` when the
  process fills a `sensitive` or `pii` field (`ABADA-APL-ENTITY-005`).
- In a linked form, the fields this process may not change are left out of its
  deployed copy, with the warning `ABADA-FORM-003`. The form resource is not
  modified, so one form can serve several processes.
- The other fields of the entity are carried over unchanged. A process cannot
  change the business key.

### The prefilled form

The task form opens with the values of today in its linked fields, or with the
values already proposed when the task comes back for a correction. `pii` values
are given to the task's form only, not to the `result_variable`. A `pii` field
left as it was is not written to the instance's variables.

A variable that was never set leaves the field as it is. `null` or an empty
text empties an optional field, and is refused for a required one. When every
value ends up as it was, there is nothing to change.

### Approvals

- A task named in `approved_by` shows the change: each field now and proposed,
  the reason, and the approvals given.
- With `four_eyes` (the default), the person who started the change and anyone
  who set its values cannot approve it. The same person never counts twice.
- Someone who cannot approve cannot take the approving task either: a claim, or
  a decision without a claim, is refused with the reason, and the task stays
  free for the others. So the person who asked for the change cannot reject it
  at that step; they ask a reviewer to, or an operator cancels the instance. A
  change that is only not ready yet can be taken, to send it back.
- An approval holds for the exact values and reason. If either changes later,
  the approvals given before no longer count.
- Studio sends back the `digest` of what the reviewer saw. The decision is
  refused when the values changed in between.
- Any other outcome of an approving step cancels the approvals given so far.
- An agent can propose the values (map its result, for example
  `${proposal.risk_level}`). It can never approve: approving steps are human
  tasks.

### Applying the change

When the instance completes, in the same transaction:

| Situation | Result | Status |
| --- | --- | --- |
| Enough approvals of the current values | The next version is sealed, chained to the previous one and signed | `COMMITTED` |
| The last decision of an approving step refused it | The entity is unchanged | `REJECTED` |
| Approvals missing, nothing to change, or the instance failed or was cancelled | The entity is unchanged, and the request says why | `ABANDONED` |

While the instance runs the request is `OPEN`. An entity has one open request at
a time: starting a second one is refused with `409` and the name of the process
that holds it. The version the change started from is checked again when it is
applied. If a value breaks the type, the completing command is refused like in
`create` mode, and the task stays open.

A new version follows the Entity Type pinned by the change process. A field the
type no longer declares is not carried over. A process deployed with an older
type than the entity's is refused at start (`422`): deploy it again.

The content of a version made by a change has one more object:

```json
"change": { "request_id": "…", "base_version": 1, "process": "kyc_risk_review",
            "reason": "New sanctions list", "requested_by": "alice",
            "approved_by": [ { "user": "bob", "activity": "first_review", "at": "…" },
                             { "user": "carol", "activity": "second_review", "at": "…" } ],
            "fields": [ "risk_level" ] }
```

It is covered by the hash and the signature like the rest. The proposed values are
kept as a JSON Patch (RFC 6902) in `entity_change_requests`, `pii` values
encrypted. `entity_change_decisions` holds every proposal, approval and refusal;
on PostgreSQL it is append-only. The instance's history gets
`ENTITY_CHANGE_REQUESTED` and `ENTITY_CHANGE_COMMITTED`, `_REJECTED` or
`_ABANDONED`, and the outbox an `entity.version.committed` event, without field
values.

To try it, use the third process of
[`examples/entity-demo`](../../examples/entity-demo/README.md).

## API

All routes are project-scoped. There is no direct write route: the only `POST`
on an entity starts a change process.
Any project member may call them, except the instance route, which takes the
same access as reading the instance (project VIEWER, OPERATOR or OWNER).

| Route | Returns |
| --- | --- |
| `GET /v1/projects/{projectId}/entities?type=&key=&page=&size=` | Entities, newest first: id, type, business key, status, head version, creating instance. |
| `GET /v1/projects/{projectId}/entities/{entityId}` | One entity; `openChangeRequestId` when a change is in progress. |
| `GET /v1/projects/{projectId}/entities/{entityId}/versions/{n}` | The stored content with its hashes, signature and key id. `pii` values are decrypted for members with OPERATOR, MAINTAINER or OWNER; other members see `{"$pii": …}`. `changeRequestId` and `reason` for a version made by a change. |
| `GET /v1/projects/{projectId}/entities/{entityId}/diff?from=&to=` | `{ from, to, changes[{name, label, classification, before, after}] }`, the fields that differ between two versions. |
| `GET /v1/projects/{projectId}/entities/{entityId}/change-processes` | The deployed processes that can change it: `[{ key, name, fields[] }]`. |
| `POST /v1/projects/{projectId}/entities/{entityId}/change-requests` | Body `{ process, variables? }`. Starts that process on the entity (OPERATOR) and returns `{ changeRequestId, processInstanceId }`. `409` when a change is in progress, `422` for a process that cannot change it. |
| `GET /v1/projects/{projectId}/entities/{entityId}/change-requests` | Its change requests, newest first. |
| `GET /v1/projects/{projectId}/entities/{entityId}/change-requests/{requestId}` | One request: status, reason, fields before and after, approvals, `digest`. |
| `GET /v1/projects/{projectId}/tasks/{taskId}/entity-change` | The change as the caller of the task sees it: `{ change, approveOutcome, refusal, message }`. `refusal` is why this person cannot approve now (`REQUESTER`, `AUTHOR`, `ALREADY_APPROVED`, `NOT_READY`), or null. All but `NOT_READY` also refuse the claim. |
| `POST /v1/projects/{projectId}/tasks/{taskId}/decision` | Accepts `entityChange`, the `digest` the reviewer saw. |
| `GET /v1/projects/{projectId}/entities/{entityId}/verify` | `{ valid, headVersion, versions[{version, contentIntact, chainIntact, signatureValid, keyId}], problems[] }`, recomputed from what is stored. |
| `GET /v1/projects/{projectId}/entities/signing-keys` | Public keys (X.509 SubjectPublicKeyInfo DER, base64), status and dates. |
| `GET /v1/projects/{projectId}/instances/{instanceId}/entity` | The entity the instance creates, draft or sealed, and the ones it read (below). |
| `POST /v1/projects/{projectId}/processes/{processKey}/start?entityKey=` | Starts an instance; `entityKey` names the entity a process in `read` or `change` mode starts on. |

### The entity of an instance

```json
{
  "state": "DRAFT", "typeKey": "customer_file", "typeVersion": 1,
  "businessKey": "CF-CD-######", "entity": null,
  "fields": [
    { "name": "country", "type": "string", "label": null, "required": true, "classification": "public",
      "expression": "${country}", "state": "READY", "blocking": false, "value": "CD", "problem": null }
  ],
  "attached": [
    { "entityId": "…", "typeKey": "customer_kyc", "businessKey": "KYC-CD-000001", "version": 1,
      "headVersion": 2, "activityId": "load_customer", "attachedAt": "…" }
  ]
}
```

- `state` is `NONE` (the process version declares no entity), `DRAFT`, `SEALED`
  (`entity` holds the summary, `fields` is empty: read the version) or
  `NOT_CREATED` (the instance ended without sealing).
- `change` is the change request the instance carries, in `change` mode; `state`
  is then `NONE`.
- `attached` lists what the instance read, oldest first, in every state.
  `version` is what it read, `headVersion` the entity's version today;
  `activityId` is null when the instance started on the entity.
- `created` lists what the instance's `entity-create` steps sealed, in the same shape.
- A field is `READY`, `WAITING` (no value yet; `problem` says why when the
  expression could not be evaluated) or `INVALID` (the Entity Type refuses the
  value, with the same check as the seal: completing now would fail).
- `blocking` is true when completing now would be refused because of that field.
  An optional field without a value never blocks.
- In a draft's `businessKey`, a field without a valid value stays as `${field}`
  and the sequence shows as `#`, one per digit. Reading a draft takes no number.
- `pii` values follow the rule above: other members get `{"$pii": null}` and no
  detail in `problem`. This covers the entity only. The instance's variables
  route still returns raw values to the members who may read the instance.

The `entity.created` event carries the entity id, type and version, business
key, chain hash, key id, process key and instance id, never field values.

## In Studio

An instance has an **Entity** tab, in the inspector on the canvas and in the
instance view in Operations. While the process runs it shows the draft: which
fields have a value, which still wait, and any value that would block the end.
Once the instance completes, the same tab shows the sealed entity.

Entities the instance read are listed in the same tab under **Attached, read
only**: key, type, the version read, the step that read it (or that the
instance started on it), and a line when a newer version exists. **Show data**
opens that version. Entities its steps created are under **Created on the way**.
Steps that create or read an entity and have not run yet are under **Steps to
come**, or **Steps not reached** once the instance has ended.

A link shows the key, type and version of the entity it names. Open it in place
to read that version, and the links it holds in turn. A line says when the
linked entity has a newer version. When a list of links changes, the approver
sees each entity as **Added**, **Removed**, **Updated** or **Unchanged**.

In the Designer, **Attach entity** and **Create entity** are in the *Work* group of the palette.
Starting a process that declares `mode: read` asks for the entity, with the
keys of that type as suggestions.

Operations → a process → **Entities** opens the project's entities: filter by
type or business key, then pick one to see its data, the expression each field
came from, the process and instance that sealed it (**Open instance** goes to
that instance), the chain hash and signing key, and the sealed JSON. `pii`
fields show as *encrypted* for members who may not read them. **Verify** asks
the engine to recompute every hash, chain link and signature and lists any
problem it finds.

**Changes**, under the data, lists what was asked, by whom and what became of
it. **Propose a change** offers the processes that can change this entity, with
the fields each one can touch. The first task is then in the **Task Inbox**: its
form is prefilled, and the approving task compares the values. A person who
cannot approve sees why, and **Claim** is disabled. After a change, the entity
shows what changed since the previous version, the reason and who approved, and
**Version** shows any earlier version. The **Entity** tab of the change
instance shows the same request.

## Not yet

- Per-field provenance names the mapping expression and the instance; the
  node and the actor kind that wrote each variable need variable-writer
  tracking in the engine.
- `read` is the only mode of `entity-attach`: a change is made on the entity the
  process starts on.
- Listing the entities that link a given one.
- Archiving an entity, and changing its business key.
- A called process (`call-process`, `for-each`, `delegates`) cannot start on an
  entity: pass the key as an input and attach it inside.
- Retention, legal hold, crypto-shredding, offline verifier, key rotation
  command (B5).
