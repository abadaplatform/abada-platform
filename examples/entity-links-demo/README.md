# Linked entities demo

A small company register. A **company** links its **owners**, and a **licence**
links the company: three levels of signed records. A company can change owner: the
process creates the new owner, then links them once someone else approves. No
agent, no model key and no external worker.

| File | What it is |
| --- | --- |
| `resources/person.entity.yaml` | An owner; the name is personal data (`pii`) |
| `resources/company.entity.yaml` | A company; `owners` is a list of links to persons |
| `resources/business_licence.entity.yaml` | A licence; `company` is one link |
| `processes/company-registration.apl.yaml` | Creates each owner in a loop (`entity-create` with `append_to`), then the company |
| `processes/ownership-transfer.apl.yaml` | Changes the company: creates the new owner, removes the one who leaves, asks for an approval |
| `processes/business-licence.apl.yaml` | Attaches the company and its first owner, then signs a licence |
| `forms/` | The forms of these processes |

## Run it

1. Zip this folder: `(cd examples/entity-links-demo && zip -qr ../../entity-links-demo.zip .)`
2. In Studio, create a project, then **Project** panel → **Import project folder** → pick the ZIP.
3. Open and **Deploy** the three processes, in any order.

**Register a company.** Start **Company registration demo**. In **Task Inbox**,
describe the company, then enter an owner with **The company has another owner**
ticked, and a second one with it unticked. The second form opens with the values of
the first owner: replace them. The process signs `PER-000001`, `PER-000002`, then
`CO-000001`, which links both.

**Sign a licence.** Start **Business licence demo**, complete **Ask for a
licence** with the key `CO-000001`, then **Check the request**. In **Operations → Entities**, select
`LIC-000001` and open its company, then an owner of that company.

**Change an owner.** You need two accounts: the person who asks cannot
approve. Both are in the `abada-task-user` group (`alice` and `bob` in the
local setup).

1. In **Operations → Entities**, select `CO-000001`, then **Propose a change** →
   **Ownership transfer demo**.
2. Complete **Describe the transfer**: the key of the owner who leaves, for
   example `PER-000001`, the new owner, and why.
3. With the second account, claim **Approve the transfer**. The owners
   show as **Added**, **Removed** and **Unchanged**. Approve.
4. `CO-000001` is at version 2. The licence still links version 1, the one it was
   signed with, and says that a newer version exists.

## Notes

An owner is signed as soon as their step runs. If the transfer is then rejected, the
company is unchanged, but the new person stays in the register.

See [Linking entities](../../docs/reference/business-entities.md#linking-entities).
