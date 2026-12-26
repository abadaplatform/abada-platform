# Entity Types (Business Entities, B1)

Status: **B1 to B4 implemented** (resource kind, schema, rules,
validation, graphical editor in Studio; processes seal entities, attach them
and change them, see [`business-entities.md`](business-entities.md)).
([ADR-004](../adr/ADR-004-business-entities.md),
[task specifications](../development/business-entities-task-specs.md)).
Nothing in this page changes how existing processes deploy or run.

An **Entity Type** declares a family of Business Entities: typed fields with a
classification, how the business key is built, which processes may change an
entity and how many approvals a change needs, and retention.

## Where it lives

An Entity Type is a project resource of kind `ENTITY_TYPE`, a YAML file named
`<key>.entity.yaml` by convention, stored under `resources/` so the six locked
root folders and the Git sync layout do not change.

```http
POST /v1/projects/{projectId}/resources
{ "name": "customer_kyc.entity.yaml", "folderId": "<resources folder id>",
  "kind": "ENTITY_TYPE", "contentType": "application/yaml", "contentBase64": "..." }
```

The engine validates the document on every create and replace (`PUT`) and
rejects an invalid one with `400 INVALID_REQUEST`; `details.issues` lists
each problem as `{ path, message }`, `path` being a JSON Pointer into the
document. The type key (`metadata.key`) is unique per project. Other resource
kinds are not affected.

The resource is the editable draft. Deploying a process that creates
entities of this type pins an immutable copy in table `entity_types`: a new
type version only when the document changed, so editing the resource never
changes what an already deployed process seals.

## Document

The JSON Schema is `engine/src/main/resources/apl/entity-type-v1.schema.json`.
Example (`examples/entity-types/customer_kyc.entity.yaml`):

```yaml
version: abada.io/v1
kind: EntityType
metadata:
  key: customer_kyc
  name: Customer KYC file
  owner: compliance
business_key:
  template: "KYC-${country}-${seq:6}"     # or: from_start_input: case_ref
fields:
  - { name: full_name,   type: string, classification: pii, required: true }
  - { name: country,     type: string, required: true, pattern: "^[A-Z]{2}$" }
  - { name: risk_level,  type: enum, enum: [low, medium, high], classification: sensitive }
  - { name: status,      type: string, enum: [active, closed] }
  - { name: id_document, type: file, classification: pii }
change:
  defaults:
    approvals: { min: 1, four_eyes: true }
    sensitive_fields_need: 2
  processes:
    - { key: kyc_address_change, fields: [country] }
    - { key: kyc_risk_review, fields: [risk_level], approvals: { min: 2, four_eyes: true } }
retention: { years: 10, legal_hold: allowed }
```

| Key | Meaning |
| --- | --- |
| `version`, `kind` | `abada.io/v1` and `EntityType`. |
| `metadata.key` | Type key, `^[a-z][a-z0-9_-]{0,127}$`, unique per project. Required. |
| `metadata.name` | Display name. Required. `description` and `owner` are optional. |
| `business_key` | Exactly one of `template` or `from_start_input` (name of the start input carrying the key). |
| `fields` | 1 to 200 fields. |
| `change.defaults` | `approvals.min` (1–10, default 1), `approvals.four_eyes` (default true), `sensitive_fields_need` (default 2, never below `approvals.min`). |
| `change.processes` | Every process allowed to change an entity of this type, each with the top-level `fields` it may change and an optional `approvals` override. A process not listed cannot change the entity. See [Changing an entity](business-entities.md#changing-an-entity). |
| `retention` | `years` (1–100) and `legal_hold` (`allowed` or `not_allowed`). Applied by B5. |

### Fields

| Property | Meaning |
| --- | --- |
| `name` | `^[a-z][a-z0-9_]{0,63}$`, unique among its siblings. |
| `type` | `string`, `number`, `integer`, `boolean`, `date`, `datetime`, `enum`, `object`, `list`, `file`, `entity`. |
| `required` | Default false. |
| `classification` | `public` (default), `sensitive` or `pii`. |
| `enum` | Allowed values; required for `enum`, allowed on `string`. |
| `pattern`, `min_length`, `max_length` | `string` only; `pattern` must compile. |
| `minimum`, `maximum` | `number` and `integer` only. |
| `fields` | Sub-fields of an `object`. |
| `entity_type` | Key of the Entity Type an `entity` field links to; required for `entity`, not allowed elsewhere. It may be the type itself. It must exist when a process that fills the field is deployed. See [Linking entities](business-entities.md#linking-entities). |
| `items` | Item type of a `list` (required): `type`, and `enum`, `fields` or `entity_type`; lists of lists are not supported. |
| `label`, `description` | Free text for editors. |

### Business-key template

A template mixes literals (letters, digits, `.`, `_`, `/`, `-`), `${field}`
and at most one `${seq:N}` (a per-type sequence of N digits, 1–12). It needs
at least one placeholder. A `${field}` must name a top-level field that is
`required`, of type `string`, `number`, `integer`, `enum` or `date`, and not
`pii`: a business key is immutable and cannot be erased, so it must not hold
personal data.

## Validation without saving

`POST /v1/apl/validate` validates a source that declares `kind: EntityType`
as an Entity Type (APL documents never carry `kind`, so the dispatch is
unambiguous; APL validation is unchanged):

```json
{ "source": "<yaml>", "projectId": "<optional>", "resourceId": "<optional>" }
```

The response is the usual `{ valid, processKey, issues[] }` plus `kind`
(`PROCESS` or `ENTITY_TYPE`) and `entityTypeKey`. With `projectId`, a key
already used by another Entity Type of the project is an error;
`resourceId` names the resource being edited, whose own key does not count.

| Code | Meaning |
| --- | --- |
| `ABADA-ENTITY-001` | The document breaks the JSON Schema. |
| `ABADA-ENTITY-002` | The document breaks a rule the schema cannot express (duplicate field, unknown field in a change process, business-key template, constraint on the wrong type). |
| `ABADA-ENTITY-003` | Another Entity Type of the project already uses the key. |

## Graphical editor in Studio

In the **Project** panel, **New resource** (**+**) on `resources/`, then
**Entity type**, designs a type
without writing YAML, and opening a `*.entity.yaml` file edits it. **Design**,
**Split** (both side by side, the default on a wide screen), **Code** and
**Preview** (a sample sealed entity) show one document:

- The YAML text is the only state. A graphical change is written into it, and
  lines it does not touch keep their bytes, comments included. A type opened
  and saved without a change is stored unchanged.
- A YAML edit that does not parse is kept as typed. The design shows the last
  version that did and cannot be edited until the text is fixed.
- The text is checked with `POST /v1/apl/validate` as it is edited; each
  problem is shown on its field and on its line. A type with errors is not
  sent for saving, and the engine checks again on every save.
- Renaming a top-level field also renames it in the business key and the
  change processes.
- Removing, renaming or retyping a field that the current version of a
  deployed process maps asks first and names the process. This is a guard in
  the editor, not an engine rule: deployed versions keep the type they pinned,
  and the next deployment creates a new type version and checks the mapping.
  Only changes that would stop that deployment are listed under the editor.

In a Git-managed project the file opens read-only, as other files do.

## Forms linked to a type

A task form can name an Entity Type and link its fields to the type's
top-level fields. In the form editor, choose the type under **Entity**, then
drag its fields into the form: label, type, choices and rules come from the
type. The type stays the only place where those rules are written. See
[linked forms](apl-node-reference.md#task-form-schema) and
[how they fill the entity](business-entities.md#fields-filled-by-a-form).

## Not yet

- A change process the type lists but the project has not deployed stays a
  deployment warning (`ABADA-APL-ENTITY-003`), not an error: the creating
  process and the change processes can be deployed in any order.
- Moving a field into another object is a YAML edit; the graphical editor
  reorders a field among its neighbours.

Types are exported and imported with the project folder
([`project-folder.md`](project-folder.md)).
