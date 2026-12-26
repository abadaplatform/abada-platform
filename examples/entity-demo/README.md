# Business Entity demo

A process that builds a **customer file** in front of you, then signs it. No
agent, no model key and no external worker: two human tasks and one decision
table. A second process then **reads** that file to handle a complaint, and a third
**changes** it, with the approval of someone else.

| File | What it is |
| --- | --- |
| `resources/customer_file.entity.yaml` | The Entity Type: which fields a customer file has |
| `processes/customer-file.apl.yaml` | The process; `metadata.entity` names the type and maps what no form fills (risk and decision) |
| `forms/customer-identity.json` | The form of the first task, linked to the type: its three fields fill the entity without a mapping |
| `processes/customer-complaint.apl.yaml` | A process that attaches the sealed file, read only |
| `forms/complaint.json` | The form that asks for the key of the file |
| `processes/customer-update.apl.yaml` | A process that proposes a change of the sealed file; `change.processes` in the type says which fields it may touch |
| `forms/customer-update.json` | Its form, linked to the type: it opens with the values of today |

## Run it

1. Zip this folder: `(cd examples/entity-demo && zip -qr ../../entity-demo.zip .)`
2. In Studio, create a project, then **Project** panel → **Import project folder** → pick the ZIP.
3. Open **Customer file demo**, **Deploy**, then start it. No input is needed.
4. Open the instance and its **Entity** tab: the entity is a **Draft**, every
   field is waiting and its key reads `CF-${country}-######`.
5. In **Task Inbox**, complete **Identify the customer**. Back on the tab, the
   name, country, income and risk are filled in; the decision still waits.
6. Complete **Review the file**. The process ends and the entity is **Sealed**,
   for example `CF-CD-000001`, version 1. **Verify** checks its signature.

To see the link, open the form **customer-identity** in the project: its fields
carry a link icon, and **Entity** in the palette lists the fields of the
customer file you can still drag in.

## Read it from another process

1. Open **Customer complaint demo**, **Deploy**, then start it.
2. In **Task Inbox**, complete **Receive the complaint** with the key of the
   file, for example `CF-CD-000001`.
3. The step **Load the customer file** reads the entity. A file rated `high`
   goes to **Escalate the complaint**, any other to **Answer the customer**.
4. The **Entity** tab of the complaint shows the file under **Attached, read
   only**, with the version that was read. The variable `customer` holds the
   same data without `full_name`, which is personal data (`pii`).

With a key that does not exist, the step stops with the incident **Entity not
attached**: correct `customer_ref`, then retry.

## Change it, with an approval

You need two accounts: the person who asks for a change cannot approve it. Both
are members of the project, in the `abada-task-user` group (`alice` and `bob`
in the local setup).

1. Open **Customer update demo** and **Deploy** it. A warning says that the form
   leaves out `country`: the type does not let this process change it.
2. In **Operations → Entities**, select the file, then **Propose a change** →
   **Customer update demo**. The file stays at version 1 meanwhile, and no other
   change can start on it.
3. In **Task Inbox**, complete **Enter the new values**. The form opens with the
   name and the income of today: change the income, and say why.
4. Open **Approve the change** with the same account: the values are compared, and
   **approve** is disabled. With the second account, claim it and approve.
5. Back in **Entities**, the file is at version 2: what changed, why, who approved,
   and every earlier version. **Verify** checks the whole chain.

`sensitive_fields_need` is 1 here so that two accounts are enough. Without that
line, a change of `monthly_income` needs two approvals, and the process a second
approving step.

## Notes

The tasks go to the `abada-task-user` group. Rejecting also seals the file,
with the decision `reject`: what was decided is part of the record. Cancel the
instance instead, and no entity is created.

See [Business Entities](../../docs/reference/business-entities.md).
