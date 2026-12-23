# REST API and external integration

> **Who uses it:** administrators, auditors, developers who connect Batch Control to other systems

Batch Control has no REST API for creating, deciding or listing requests: a request is created and
decided on the Batch Control screens, under the user's own Jenkins account. Other systems connect to
Batch Control in the ways this page lists: they read the history over HTTP, receive events as webhooks
or database rows, configure the plugin with Configuration as Code, or extend it in Java.

## How it works

| Surface | Direction | What it carries | Documented in |
|---|---|---|---|
| History read endpoints | Pull, HTTP `GET` | Monthly summary as JSON; run records, incidents, change records and requests as CSV | [Read endpoints](#read-endpoints) |
| Generic JSON webhook channel | Push | Each request event, signed JSON, best effort | [Chat and webhook notifications](chat-and-webhook-notifications.md), [Webhook payloads](reference/webhook-payloads.md) |
| Record export | Push | Every record and every state change, without loss: database rows or signed JSON batches | [Record export](record-export.md) |
| Configuration as Code | Configuration | The global configuration, channels, export targets and the authorization strategy variants | [Configuration as Code](configuration-as-code.md) |
| Jenkins' own build endpoints | Pull | Refused on jobs that require approval, with an answer a script can detect | [Build endpoints on jobs that require approval](#build-endpoints-on-jobs-that-require-approval) |
| `BatchControlNotifier` | Java extension point | Each request event, in another plugin's code | [Extension point for notifications](#extension-point-for-notifications) |

Choose by what the other system needs:

- **A ticket or approval system that must hear about every request:** a generic JSON webhook channel.
  Its deliveries are best effort: a message that may have reached the receiver is not sent again.
- **An audit store that must hold every record:** record export. Delivery is at-least-once, across
  restarts and outages.
- **A report or a dashboard that reads now and then:** the read endpoints.

## Authentication and request rules

Requests to Batch Control's URLs follow Jenkins' own rules:

- **Authenticate as a Jenkins user.** A script uses the user id and an API token with HTTP basic
  authentication. Each endpoint checks the permission of the user it runs as.
- **The `batch-control` URL space answers 404** to a user who may not open the Batch Control page, for
  example one who holds no Batch Control permission, so its existence is not disclosed.
- **Read endpoints accept only `GET` and `HEAD`.** `POST` gets `405` with `Allow: GET, HEAD` and the
  message `This URL is read-only; only GET is allowed`. `PUT`, `DELETE` and `PATCH` get `405` with
  `Allow: GET, HEAD, POST` and the message
  `Batch Control records are append-only; use the named POST endpoints`.
- **Every endpoint that changes state requires `POST`, a CSRF crumb and the permission the screen
  requires.** These are the screens' own form endpoints. They are not an API, and this page does not list
  them.

## Read endpoints

Every read endpoint lives under `/batch-control/history/` and requires `BatchControl/ViewHistory`.
Without it the answer is `403`.

### Monthly summary

```text
GET /batch-control/history/summary?month=YYYY-MM
```

Returns the month's counts as a JSON object, `Content-Type: application/json;charset=UTF-8`. Without
`month`, the current month. A `month` that is not `YYYY-MM` gets `400` with the message `The month
parameter must have the form YYYY-MM`.

```shell
curl -fsS -u "<user-id>:<api-token>" "https://jenkins.example.com/batch-control/history/summary?month=2026-12"
```

```json
{"runs":120,"success":110,"failure":6,"unstable":4,"incidentsOpen":3,"incidentsResolved":7,"requestsApproved":15,"requestsRejected":2}
```

| Key | Count for the month |
|---|---|
| `runs` | Run records of the month |
| `success`, `failure`, `unstable` | Run records of the month with that result |
| `incidentsOpen` | Incidents of the month whose status is `OPEN` |
| `incidentsResolved` | Incidents of the month whose status is `RESOLVED` |
| `requestsApproved` | Run requests decided in the month by an approval (status `APPROVED` or `EXECUTED`) |
| `requestsRejected` | Run requests rejected in the month |

> [!NOTE]
> These meanings describe the current behaviour and are not yet ratified. An acknowledged incident
> is counted neither as open nor as resolved, and a request that was approved and then expired or was
> invalidated is counted neither as approved nor as rejected. See
> [Known limitations](../LIMITATIONS.md#records-and-screens) item 28.

The same counts, with words instead of keys, are on the **History** screen's summary. See
[CSV exports and monthly summaries](csv-and-monthly-summaries.md) for how each count is made.

### CSV exports

```text
GET /batch-control/history/runs.csv
GET /batch-control/history/incidents.csv
GET /batch-control/history/changes.csv
GET /batch-control/history/requests.csv
```

Each returns `Content-Type: text/csv;charset=UTF-8`, starting with a UTF-8 byte order mark and the header
row. Cells whose first non-whitespace character is `=`, `+`, `-` or `@` are prefixed with `'`, so that a spreadsheet does not read
them as formulas.

The query parameters are those of the History screen:

| Parameter | Meaning |
|---|---|
| `from`, `to` | Dates as `YYYY-MM-DD`. Without them, the last 30 days up to today |
| `job` | Filter by job |
| `user` | Filter by user |
| `result` | Filter by result |
| `status` | Filter by status |

Answers other than `200`:

| Status | When |
|---|---|
| `400` | A date that is not a valid `YYYY-MM-DD`, or a start date after the end date. The body says which |
| `403` | The user lacks `BatchControl/ViewHistory` |
| `429` | Too many CSV exports are running on the instance. `Retry-After: 30` says when to try again |

```shell
curl -fsS -u "<user-id>:<api-token>" -o requests.csv \
  "https://jenkins.example.com/batch-control/history/requests.csv?from=2026-12-01&to=2026-12-31"
```

The columns of each file are described in [CSV exports and monthly summaries](csv-and-monthly-summaries.md).

## Build endpoints on jobs that require approval

While run control is on, Jenkins' own `build` and `buildWithParameters` endpoints refuse a job that
requires approval: the run has to go through a run request. Batch Control answers the refusal so that
both people and scripts notice it:

- A **script** gets HTTP `400` with the plain approval-required message as `text/plain`, and no redirect,
  so `curl -f` and API clients see a failure. A request counts as a script when its `Accept` header does
  not include `text/html` and either it has no `Accept` header, the header does not include `*/*`, or the
  request carries an `Authorization` header.
- A **browser** of a user who may request a run is redirected (`303`) to the job's **Request Run**
  form, with the submitted values filled in. Anyone else gets a page that explains the refusal.

A user without `Job/Build` gets Jenkins' own `403` before Batch Control is asked. See
[Run approval](run-approval.md) for which runs are refused.

## Push integrations

### Generic JSON webhook

A generic JSON webhook channel posts every subscribed request event to your URL as a fixed JSON document,
optionally signed with HMAC-SHA256. Set it up as described in
[Chat and webhook notifications](chat-and-webhook-notifications.md#generic-json-webhook); the body and
headers are in [Webhook payloads](reference/webhook-payloads.md#notification-body-schema-1). Use it to
open a ticket or to relay the request to another tool. The decision itself always stays in Jenkins.

### Record export

Record export writes every record into PostgreSQL, MySQL or MariaDB tables that the plugin fixes, or posts
it to a webhook as signed batches. Set it up as described in [Record export](record-export.md); the batch
format is in [Webhook payloads](reference/webhook-payloads.md#export-batch-body-schema-1).

## Configuration as Code

The global configuration, the chat and webhook channels, the record export targets and the Batch Control
authorization strategy variants round-trip through the
[Configuration as Code plugin](https://plugins.jenkins.io/configuration-as-code/), under
`unclassified: batchControl:` and the strategy's own key. See
[Configuration as Code](configuration-as-code.md) and the
[Configuration as Code reference](reference/casc.md).

## Extension point for notifications

Another plugin can receive every request event by implementing the extension point
`io.jenkins.plugins.batchcontrol.ops.BatchControlNotifier`. The shipped e-mail, chat and webhook
notifications are implementations of it.

```java
import hudson.Extension;
import io.jenkins.plugins.batchcontrol.ops.BatchControlNotifier;
import io.jenkins.plugins.batchcontrol.ops.Notification;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;

@Extension
public class TicketNotifier extends BatchControlNotifier {
    @Override
    public void notify(NotificationEvent event, Notification notification) {
        // event: REQUEST_CREATED, APPROVERS_CHANGED, APPROVED, REJECTED, EXPIRING,
        //        GRANT_EXPIRING, CANCELLED, EXPIRED or INVALIDATED
        // notification: getKind(), getRequestId(), getSubject(), getRequester(), getReason(),
        //               getRecipients(), getApprovers(), getActor(), getNotices(), getDetails(),
        //               getAction(), getUrl()
    }
}
```

- `notify` is called on a background thread after the change is saved. An exception it throws is logged
  and never affects the request or the other notifiers. Do not block for long: all notifiers share one
  thread.
- `getRecipients()` holds the Jenkins user ids the event is addressed to (the designated approvers for
  `REQUEST_CREATED` and `APPROVERS_CHANGED`, the requester for most others); see
  [Mail notifications](mail-notifications.md#events-and-recipients). A notifier is called only when the
  event has at least one recipient.
- Every value is plain text. A notifier that renders HTML must escape it.
- `getUrl()` is the request's page below the configured Jenkins URL, or `null` when none is configured.

## Limitations

### No API to create or decide requests

There is no REST endpoint to create, approve, reject or cancel a request, and no JSON listing of requests.
Requests are created and decided on the Batch Control screens. A system that needs the requests reads
them from record export or the `requests.csv` export.

### No export to the Audit Log plugin

Approval events are not sent to the [Audit Log plugin](https://plugins.jenkins.io/audit-log/). Use record
export or the generic webhook instead.

## Troubleshooting

When working with Batch Control's endpoints, you might encounter the following issues.

### `404` for every URL under `/batch-control/`

This issue occurs when the user the script authenticates as may not open the Batch Control page, for
example because the user holds no Batch Control permission.
To resolve it, grant the user `BatchControl/ViewHistory`, or use a user that holds it.

### `405` with `This URL is read-only; only GET is allowed`

This issue occurs when a read endpoint receives `POST`.
To resolve it, send `GET`.

### `405` with `Batch Control records are append-only; use the named POST endpoints`

This issue occurs when a Batch Control screen or read endpoint receives `PUT`, `DELETE` or `PATCH`.
To resolve it, send `GET` to a read endpoint.

### `429` with `Too many CSV exports are running; try again in a moment`

This issue occurs when several CSV exports run at the same time on the instance.
To resolve it, wait for the time `Retry-After` names, then send the request again.

### A script's `build` call fails with `400`

This issue occurs when the job requires approval while run control is on.
To resolve it, submit a run request for the job on its **Request Run** page; an approver's decision queues
the run.

## Related topics

- [Webhook payloads](reference/webhook-payloads.md)
- [Record export](record-export.md)
- [Chat and webhook notifications](chat-and-webhook-notifications.md)
- [CSV exports and monthly summaries](csv-and-monthly-summaries.md)
- [Run approval](run-approval.md)
- [Permissions reference](reference/permissions.md)
