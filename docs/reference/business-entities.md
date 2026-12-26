# Business Entities (create, seal, attach)

Status: **B2 and B3 implemented.** A process in `create` mode seals a signed,
verifiable entity when it completes; another process attaches it, read only, at
start or mid-run. Change requests are B4, crypto-shredding and offline
verification are B5 ([ADR-004](../adr/ADR-004-business-entities.md),
[task specifications](../development/business-entities-task-specs.md)).
Nothing here changes a process without `metadata.entity`.

## Draft, then sealed

There is one concept, the **entity**, in one of two states:

| State | When | What it is |
| --- | --- | --- |
| **Draft** | The instance is still running | The mapping evaluated over the instance's current variables. Computed on every read: nothing is stored, hashed, signed or numbered, and the business key is only a preview. |
| **Sealed** | The instance completed | Version 1, stored, hashed, chained and signed. It can no longer be edited. |

A failed or cancelled instance leaves no entity. A draft is a view of the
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
    mode: create              # create | read (see Attaching an entity)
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
`entityFields`.

## At deployment

| Check | Code |
| --- | --- |
| `type`, `mode`, `seal_on` and `mapping` are well formed; every expression compiles | `ABADA-APL-ENTITY-001` |
| The type exists in the project; every mapped name is a declared top-level field; every required field is mapped or filled by a linked form field; at least one field is filled; no entity field is filled by two different form variables; `${variable}` mapped to a field has a compatible declared type (`metadata.variables`); a type whose key comes `from_start_input` names a declared variable when the process declares any | `ABADA-APL-ENTITY-002` |
| A change process listed by the type is not deployed in the project (warning) | `ABADA-APL-ENTITY-003` |
| The only form field linked to a required entity field can be left blank or hidden, or a task form is linked to another Entity Type and is not copied (warnings) | `ABADA-APL-ENTITY-004` |
| A form's link does not hold: unknown type or field, incompatible type, looser rule | `ABADA-FORM-002` |
| A linked entity `pattern` cannot be checked by the form (warning) | `ABADA-FORM-003` |

The deployment pins the type: an immutable copy goes to `entity_types` (a
new version only when the document changed) and the binding, with the type
version, is stored with the process version (`process_definitions.entity_binding`).
Editing the Entity Type resource afterwards changes nothing for that process
version; redeploying picks the new type up.

## Sealing

When an instance of that version **completes**, version 1 is sealed in the
same transaction as the command that completed it. A failed or cancelled
instance creates nothing; sealing runs once per instance.

1. Each mapping is evaluated and the values are checked against the pinned
   type: type, `required`, `enum`, `pattern`, lengths, bounds, sub-fields of
   objects (unknown keys refused), list items. Dates become `yyyy-MM-dd`,
   date-times ISO 8601 in UTC, files their reference
   `{fileId, name, contentType, size, sha256}` (never bytes). Integers must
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
instance never changes the entity.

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
  key: ${customer_ref}        # expression giving the business key
  mode: read                  # the only mode today
  result_variable: customer
  next: route
```

Either way the variable receives:

```json
{ "id": "…", "type": "customer_kyc", "key": "KYC-CD-000001", "version": 1,
  "data": { "country": "CD", "risk_level": "medium", "status": "active" } }
```

so later expressions read `${customer.data.risk_level}`.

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

## API

All routes are project-scoped and read-only; there is no direct write route.
Any project member may call them, except the instance route, which takes the
same access as reading the instance (project VIEWER, OPERATOR or OWNER).

| Route | Returns |
| --- | --- |
| `GET /v1/projects/{projectId}/entities?type=&key=&page=&size=` | Entities, newest first: id, type, business key, status, head version, creating instance. |
| `GET /v1/projects/{projectId}/entities/{entityId}` | One entity. |
| `GET /v1/projects/{projectId}/entities/{entityId}/versions/{n}` | The stored content with its hashes, signature and key id. `pii` values are decrypted for members with OPERATOR, MAINTAINER or OWNER; other members see `{"$pii": …}`. |
| `GET /v1/projects/{projectId}/entities/{entityId}/verify` | `{ valid, headVersion, versions[{version, contentIntact, chainIntact, signatureValid, keyId}], problems[] }`, recomputed from what is stored. |
| `GET /v1/projects/{projectId}/entities/signing-keys` | Public keys (X.509 SubjectPublicKeyInfo DER, base64), status and dates. |
| `GET /v1/projects/{projectId}/instances/{instanceId}/entity` | The entity the instance creates, draft or sealed, and the ones it read (below). |
| `POST /v1/projects/{projectId}/processes/{processKey}/start?entityKey=` | Starts an instance; `entityKey` names the entity a process in `read` mode starts on. |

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
- `attached` lists what the instance read, oldest first, in every state.
  `version` is what it read, `headVersion` the entity's version today;
  `activityId` is null when the instance started on the entity.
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
opens that version.

In the Designer, **Attach entity** is in the *Work* group of the palette.
Starting a process that declares `mode: read` asks for the entity, with the
keys of that type as suggestions.

Operations → a process → **Entities** opens the project's entities: filter by
type or business key, then pick one to see its data, the expression each field
came from, the process and instance that sealed it (**Open instance** goes to
that instance), the chain hash and signing key, and the sealed JSON. `pii`
fields show as *encrypted* for members who may not read them. **Verify** asks
the engine to recompute every hash, chain link and signature and lists any
problem it finds.

## Not yet

- Per-field provenance names the mapping expression and the instance; the
  node and the actor kind that wrote each variable need variable-writer
  tracking in the engine.
- `change` mode and the `entity-seal` node (B4). `read` is the only mode of
  `entity-attach`.
- A called process (`call-process`, `for-each`, `delegates`) cannot start on an
  entity: pass the key as an input and attach it inside.
- Retention, legal hold, crypto-shredding, offline verifier, key rotation
  command (B5).
