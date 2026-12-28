# Batch Control documentation

Batch Control is a Jenkins plugin for teams that use Jenkins to run production batch jobs. It adds two independent
controls. **Run control** makes a job run only after a designated approver approves a run request. **Change control**
replaces standing change permissions with short, approved permission windows. Everything both controls do is
recorded in an audit history that auditors can filter, export and copy to a database outside Jenkins.

While both global switches are off, the plugin changes nothing in Jenkins.

## Start here

- [Getting started](getting-started.md): install the plugin, turn on run control and follow one approved run from
  request to build.
- [Concepts](concepts.md): the two controls, activation, the lifecycles of requests and permission windows, the
  roles, and what Batch Control does and does not stop.

## By role

| You are | Read |
|---|---|
| An administrator setting Batch Control up | [Getting started](getting-started.md), [Global settings](global-settings.md), [Authorization strategies](authorization-strategies.md), [Permissions](reference/permissions.md), [Configuration as Code](configuration-as-code.md) |
| A requester who runs or changes jobs | [Run approval](run-approval.md#use-run-approval), [Change control and permission windows](change-control.md) |
| An approver | [Run approval](run-approval.md#use-run-approval), [Approver sets](approver-sets.md), [Job activation](job-activation.md), [Change control and permission windows](change-control.md) |
| An auditor | [Audit history](audit-history.md), [CSV exports and monthly summaries](csv-and-monthly-summaries.md), [Change records](change-records.md), [Record export](record-export.md) |
| An operator who handles failures | [Incidents](incidents.md), [Run dashboard](dashboard.md) |

## Features

| Feature | What it does |
|---|---|
| [Run approval](run-approval.md) | A job runs only through an approved run request; every other run path is refused and recorded. |
| [Approver sets](approver-sets.md) | Who may decide a request, and what an approver sees. |
| [Job activation](job-activation.md) | Whether a job may run unattended (timer, upstream); activating and holding a job need approval. |
| [Change control and permission windows](change-control.md) | Temporary, approved permission to configure, create or delete one item. |
| [Change records](change-records.md) | Every creation, configuration change, deletion, rename and move, with a masked diff. |
| [Audit history](audit-history.md) | The filtered History screen over runs, incidents, change records and requests; storage and retention. |
| [CSV exports and monthly summaries](csv-and-monthly-summaries.md) | The four CSV exports and the monthly summary page. |
| [Run dashboard](dashboard.md) | The most recent builds of every job on one screen. |
| [Incidents](incidents.md) | Failed builds registered automatically, acknowledged, resolved and rerun. |
| [Mail notifications](mail-notifications.md) | E-mail to the people a request concerns. |
| [Chat and webhook notifications](chat-and-webhook-notifications.md) | Slack, Microsoft Teams, Google Chat and a signed generic webhook. |
| [Record export](record-export.md) | A continuous copy of the records in PostgreSQL, MySQL, MariaDB or a webhook receiver. |
| [Global settings](global-settings.md) | The switches and every setting on the Batch Control configuration page. |
| [Authorization strategies](authorization-strategies.md) | The matrix-based and role-based strategies that change control needs, their monitors and the administrator checks. |
| [Configuration as Code](configuration-as-code.md) | Setting up Batch Control with JCasC. |
| [Pipeline properties step](pipeline-step.md) | Setting a Pipeline job's Batch Control settings from its Jenkinsfile. |
| [REST API and external integration](rest-api.md) | The read endpoints, how Jenkins' own build endpoints answer, and the push integrations. |

## Reference

- [Permissions](reference/permissions.md): every permission Batch Control defines or checks.
- [Configuration as Code reference](reference/casc.md): every JCasC key, with types and defaults.
- [Webhook payloads](reference/webhook-payloads.md): the exact JSON the generic webhook and record export send.

## Related topics

- [Known limitations](../LIMITATIONS.md)
- [Specification](../SPEC.md) (Korean; the authority on behaviour)
- [Decisions](../DECISIONS.md)
- [User guide](../USER-GUIDE.md) (the earlier single-page guide)
