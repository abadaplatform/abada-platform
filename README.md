<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="brand/svg/abada-mark.svg">
  <img src="brand/svg/abada-mark-deep.svg" alt="Abada" width="88">
</picture>

# Abada

**Governed AI-driven business processes, on infrastructure you control.**

[![Release](https://img.shields.io/github/v/release/abadaplatform/abada-platform?color=34d399)](https://github.com/abadaplatform/abada-platform/releases)
[![CI](https://github.com/abadaplatform/abada-platform/actions/workflows/build-mvn.yml/badge.svg?branch=dev)](https://github.com/abadaplatform/abada-platform/actions/workflows/build-mvn.yml)
[![Licence: AGPL-3.0](https://img.shields.io/badge/licence-AGPL--3.0-34d399)](LICENSE)
[![PRs welcome](https://img.shields.io/badge/PRs-welcome-34d399)](CONTRIBUTING.md)

[Website](https://abadaplatform.com) ·
[Documentation](https://docs.abadaplatform.com) ·
[Quickstart](https://docs.abadaplatform.com/user/quickstart/) ·
[Use cases](https://docs.abadaplatform.com/user/use-cases/) ·
[Roadmap](docs/development/roadmap.md)

</div>

Abada is an open-source, self-hosted engine for business processes where AI agents,
deterministic rules and people work together. You describe the process, and Abada runs it from
start to finish. An agent can read the case, propose an answer or ask to use a tool. The engine
decides what that is allowed to change, and records it.

**Agents advise. Rules decide. Humans approve. PostgreSQL remembers.**

<p align="center">
  <a href="https://abadaplatform.com/#studio">
    <img src="docs/assets/studio-showcase.gif" alt="Abada Studio: a lead-triage process is designed and deployed, an agent step runs, a second person approves, and the audit trail keeps the record" width="800">
  </a>
  <br>
  <sub>Design, run, approve, audit. Recorded on 1.0.0-rc.6; newer screens are <a href="#a-look-at-studio">below</a>.
  <a href="https://abadaplatform.com/#studio">Watch in HD</a></sub>
</p>

## Try it

You need Docker with Compose v2.

```bash
curl -fsSL https://install.abadaplatform.com/install.sh | bash
```

Open `http://studio.localhost`, sign in as `alice` / `alice`, and Studio sets up a starter
process for you. To run its agent step, add a model provider in **Settings → AI Providers**:
Gemini, OpenAI, Anthropic, DeepSeek, OpenRouter or any OpenAI-compatible endpoint, including
one inside your network.

The installer sends one anonymous report when it finishes. Set `DO_NOT_TRACK=1` to turn it
off ([what it sends](https://docs.abadaplatform.com/user/privacy/)).

<details>
<summary>Windows, or from a clone of this repository</summary>

On Windows, follow the PowerShell steps in the
[quickstart](https://docs.abadaplatform.com/user/quickstart/).

From a clone:

```bash
git clone https://github.com/abadaplatform/abada-platform.git
cd abada-platform
./release/abada-platform doctor dev
./release/abada-platform up dev
```

Add `--telemetry` to start the bundled Grafana, Prometheus, Jaeger and Loki stack. Production
deployment is covered in [`release/README.md`](release/README.md).

</details>

## What you get

- **Agent answers are checked before they count.** The engine validates each answer against
  the schema and confidence threshold you declare. A malformed or weak answer goes to a
  person, or wherever you route it.
- **Agents that act, within limits.** Agents call tools on your MCP servers under a `read`,
  `write` or `approval_required` policy. A person approves the exact arguments of a risky
  call, and turns, tokens and spend are capped.
- **Rules that stay deterministic.** Conditions and decision tables are sandboxed
  [CEL](https://cel.dev), checked at deployment.
- **Work for people.** Task inbox, forms with file uploads, approve or reject with a comment,
  deadlines and escalation.
- **Durable execution.** State, timers and jobs live in PostgreSQL and survive restarts and
  engine failover. After a crash, an agent resumes from its journal and never repeats a write
  blindly.
- **An audit trail.** Every model call, decision and administrative change is recorded, and
  Studio shows the path each case took.
- **Improvement with approval.** Insight reports where people overrule an agent. A proposed
  change can be replayed on recent cases, takes effect only once approved, and can be rolled
  back in one click.
- **Your infrastructure.** PostgreSQL for state, RustFS (S3-compatible) for files, your OIDC
  provider and your model endpoint, all of which can run in your network. The running platform
  never contacts us and telemetry is off by default. The one public address it reads is a model
  price list, once a day, and you can switch that off.

[Concepts](https://docs.abadaplatform.com/concepts/) explains each capability, what the engine
guarantees and where that guarantee stops.

## A look at Studio

<table>
  <tr>
    <td width="50%"><img src="documentation/src/assets/screens/1.2/operations-overview.webp" alt="Operations overview: running and completed instances, open incidents, waiting tasks and AI cost"></td>
    <td width="50%"><img src="documentation/src/assets/screens/1.2/incident-retry.webp" alt="A failed agent step highlighted on the diagram, with Retry and Retry on another model"></td>
  </tr>
  <tr>
    <td>See what is running, blocked or waiting on you, and what the AI costs.</td>
    <td>Fix a failed step where it failed, on another model if needed.</td>
  </tr>
  <tr>
    <td><img src="documentation/src/assets/screens/1.2/decision-table-properties.webp" alt="A decision table edited in the properties panel, next to the process diagram"></td>
    <td><img src="documentation/src/assets/screens/1.2/admin-audit-details.webp" alt="The administration audit trail, with the details of a refused project update"></td>
  </tr>
  <tr>
    <td>Edit a process as a diagram or as YAML. Both are the same document.</td>
    <td>Know who changed what, refused attempts included.</td>
  </tr>
</table>

## A process is a YAML file

Processes are written in **APL**, the Abada Process Language, so you can review, diff and
version them like code. In this one, an agent ranks a sales lead, a rule routes it, and a
person sees every important or doubtful case.

```yaml
version: abada.io/v1
metadata:
  key: lead_triage
  name: Lead Triage
flow:
  entry: receive-lead
  nodes:
    - id: receive-lead
      type: webhook
      next: classify

    - id: classify
      type: agent
      model: gemini-3.6-flash
      prompt: |
        Company size: ${lead.companySize}.
        Classify the lead priority as HIGH, MEDIUM or LOW.
      result_variable: lead_priority
      output_schema:
        type: object
        required: [priority]
        properties:
          priority: { enum: [HIGH, MEDIUM, LOW] }
      confidence_threshold: 85
      on_low_confidence: sales-review    # weak answers go to a person
      on_invalid_output: sales-review    # so do malformed ones
      next: route

    - id: route
      type: condition
      rules:
        - if: "${lead_priority.priority == 'HIGH'}"
          then: sales-review
        - else: crm
          then: crm

    - id: sales-review
      type: human-input
      description: Review the lead
      assignees: [sales-director]
      next: end

    - id: crm
      type: engine-task
      service: crm.sync
      next: end

    - id: end
      type: end
```

More in [`examples/apl`](examples/apl): KYC onboarding, a refund agent with an approved write,
support triage with delegation, scanned invoices. Every node type is in the
[APL node reference](docs/reference/apl-node-reference.md). You can also import a
[documented subset of BPMN 2.0](docs/reference/bpmn-support.md); unsupported constructs are
rejected at deployment.

## How it works

```mermaid
flowchart LR
  subgraph infra["Your infrastructure"]
    studio["Studio<br/>design · tasks · operations"]
    engine["Engine<br/>processes · rules · agent contract"]
    db[("PostgreSQL<br/>state · history")]
    files[("RustFS<br/>task files")]
    worker["Agent worker"]
    workers["Your workers"]
    idp["Your OIDC provider"]
    tools["Your MCP servers"]
    model["Model endpoint<br/>(in-network or external)"]
  end
  studio --> engine
  engine --- db
  engine --- files
  worker -- "fetch · complete" --> engine
  workers -- "fetch · complete" --> engine
  worker --> model
  worker --> tools
  studio -. sign-in .-> idp
  engine -. token validation .-> idp
```

A model call never runs inside a workflow transaction. The agent worker calls the model and
reports back, and the engine validates the result before it enters process state
([runtime state](docs/architecture/runtime-state.md)).

| Directory | What it is |
| --- | --- |
| [`engine/`](engine) | The process engine and REST API. Java 21, Spring Boot. |
| [`studio/`](studio) | The web UI for authoring, tasks, operations and administration. React, TypeScript. |
| [`agent-worker/`](agent-worker) | Runs agent steps: calls models and MCP tools. |
| [`sdk/java/`](sdk/java) | Java client for writing your own workers (Apache-2.0). |

## Is it for you?

**Yes, if** an AI step must be checked before it changes data, people must approve some
decisions, and you need the record of it all in your own PostgreSQL, behind your own identity
provider.

**Look elsewhere if** you need very high throughput of pure code workflows (Temporal), full
BPMN 2.0, CMMN and DMN coverage (Flowable, Camunda), a no-code integration tool (n8n), or a
hosted service with an SLA today.

## Status

The current release is [`1.2.1`](docs/release-notes/1.2.1-release-notes.md), an evaluation
release. It is supported on self-hosted Docker Compose, with one or more engine instances. It
has not yet had an independent security review or a public-cloud production certification; the
[deployment support matrix](docs/reference/deployment-support.md) has the details.

**Next, in 1.3.0** (on the `dev` branch, planned for late January 2027):

- **Business Entities:** a process seals its result as a signed, versioned record that other
  processes can use, and that changes only through an approved request.
- **Git sync:** link a project to a branch of any Git server, read-only or both ways.
- **Kubernetes:** a Helm chart for the engine, Studio and the agent worker.
- **Messages and schedules:** start a process on a message, a date or a recurring schedule.

The [roadmap](https://github.com/abadaplatform/abada-platform/blob/dev/docs/development/roadmap.md)
lists what follows, and the [release notes](docs/release-notes/) what each version added.

## Documentation

| To | Read |
| --- | --- |
| Build your first process | [Tutorial: a reviewed AI reply](https://docs.abadaplatform.com/user/first-workflow/) |
| Give an agent tools | [Tutorial: an agent that acts](https://docs.abadaplatform.com/user/tutorial-agent-that-acts/) |
| Write APL | [Specification](docs/reference/apl-specification.md) and [node reference](docs/reference/apl-node-reference.md) |
| Write a worker or call the API | [Worker protocol](docs/reference/external-worker-protocol-v1.md) and [API v1](docs/reference/api-v1.md) |
| Run it in production | [Production guide](https://docs.abadaplatform.com/user/production/) and [observability](docs/operations/observability.md) |
| Understand the design | [Architecture](docs/architecture/overview.md) and [runtime semantics](docs/reference/runtime-semantics.md) |

## Contributing

Contributions of every size are welcome: a doc fix, an example process, a bug report from your
first install, a worker client in another language. Start with
[`CONTRIBUTING.md`](CONTRIBUTING.md) and the
[good first issues](https://github.com/abadaplatform/abada-platform/labels/good%20first%20issue).
Everyone taking part follows the [Code of Conduct](CODE_OF_CONDUCT.md).

Please report security issues privately, as described in [`SECURITY.md`](SECURITY.md).

If Abada looks useful to you, a star helps other developers find it.

## Licence

Copyright © 2025–2026 Patrick Bashizi.

Abada is licensed under the [GNU Affero General Public License v3.0 only](LICENSE), production
use included. The Java worker SDK in [`sdk/java`](sdk/java) is licensed under the
[Apache License 2.0](sdk/java/LICENSE). Releases up to and including `1.0.0-rc.5` were
published under the MIT License.
