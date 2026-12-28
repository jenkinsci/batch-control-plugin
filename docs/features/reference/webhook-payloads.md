# Webhook payloads

> **Who uses it:** administrators and developers who write a receiver for Batch Control's webhooks

Batch Control posts JSON to two kinds of webhook. This page documents the exact request a receiver gets
from each: the headers, every field of the body, how the body is signed and how to check the signature.

| Webhook | Set up in | Event header | Body |
|---|---|---|---|
| Generic JSON webhook channel | [Chat and webhook notifications](../chat-and-webhook-notifications.md) | `X-Batch-Control-Event: <event>` | One request event, [notification schema 1](#notification-body-schema-1) |
| Record export webhook target | [Record export](../record-export.md) | `X-Batch-Control-Event: export` | A batch of record events, [export batch schema 1](#export-batch-body-schema-1) |

Both use the same header names and the same signature scheme. They differ in what is retried and how a
receiver recognises a duplicate, so read the section of the webhook you receive.

## Common request properties

Every delivery of either webhook is one HTTP request with these properties:

- Method `POST`, protocol HTTP/1.1.
- `Content-Type: application/json; charset=utf-8`, and the `User-Agent` that Jenkins sets on its own
  outgoing HTTP requests.
- The body is compact JSON in UTF-8, without line breaks or indentation. The examples on this page are
  indented for reading; the signature covers the bytes exactly as sent.
- Redirects are not followed. A `3xx` answer counts as a failure.
- The response body is never read. Only the HTTP status matters: any `2xx` is success.
- The connect timeout is 5 seconds and the request timeout 10 seconds, for both webhooks. They are the
  system properties `io.jenkins.plugins.batchcontrol.ops.WebhookPoster.connectTimeoutSeconds` and
  `io.jenkins.plugins.batchcontrol.ops.WebhookPoster.requestTimeoutSeconds`.

## Headers

| Header | Notification channel | Record export target |
|---|---|---|
| `X-Batch-Control-Event` | The event name, for example `REQUEST_CREATED`; `TEST` from **Send test message** | `export`; `export-test` from **Send test batch** |
| `X-Batch-Control-Delivery` | The body's `deliveryId`. The same on every retry of one delivery | A UUID per HTTP request. A retry carries a different one |
| `X-Batch-Control-Timestamp` | Only when the channel has a signing credential: the Unix time, in seconds, at which the delivery was signed | Always: the Unix time, in seconds, at which the request was signed |
| `X-Batch-Control-Signature` | Only when the channel has a signing credential: `sha256=<hex>` | Always: `sha256=<hex>` |

## Signing

The signature is `sha256=` followed by the lowercase hexadecimal HMAC-SHA256 of the string
`<timestamp>.<body>`:

- the key is the signing secret, the value of the signing Secret text credential, encoded in UTF-8;
- `<timestamp>` is the value of `X-Batch-Control-Timestamp`;
- `<body>` is the raw request body, byte for byte.

A notification channel signs only when you choose a **Signing secret credential**; without one, its
deliveries carry neither header. A record export webhook target always signs: it cannot be saved without
a signing secret. If the signing credential cannot be found, is not Secret text or holds an empty value,
the delivery fails rather than going out unsigned.

When the signature is computed differs between the two webhooks:

| Webhook | Signed | Consequence for the receiver |
|---|---|---|
| Notification channel | Once per delivery, before the first attempt. A retry repeats the first attempt's timestamp and signature | With the default delays the last retry starts within about two minutes of the first attempt, so allow a few minutes of age |
| Record export target | Again for every attempt | A retry carries a fresh timestamp, signature and delivery id |

### Verify a signature

To verify a delivery:

1. Read the raw body before any JSON parsing.
1. Check that `X-Batch-Control-Timestamp` is a number and close to the current time. Refuse an old
   timestamp, so that a recorded delivery cannot be replayed.
1. Compute the HMAC-SHA256 of the timestamp, a `.` and the raw body, keyed with the signing secret.
1. Compare `sha256=<hex>` with `X-Batch-Control-Signature` in constant time.

In Python:

```python
import hashlib
import hmac
import time

MAX_AGE_SECONDS = 300  # five minutes


def is_authentic(secret: str, headers, body: bytes) -> bool:
    """headers: the request headers (a case-insensitive mapping in most frameworks);
    body: the raw request body, exactly as received, before any JSON parsing."""
    timestamp = headers.get("X-Batch-Control-Timestamp", "")
    signature = headers.get("X-Batch-Control-Signature", "")
    if not (timestamp.isascii() and timestamp.isdigit()):
        return False
    if abs(time.time() - int(timestamp)) > MAX_AGE_SECONDS:
        return False
    mac = hmac.new(secret.encode("utf-8"), timestamp.encode("ascii") + b"." + body, hashlib.sha256)
    return hmac.compare_digest("sha256=" + mac.hexdigest(), signature)
```

`secret` is the signing credential's value exactly as stored. To create one, use a random value, for
example the output of `openssl rand -hex 32`, and store it as a Secret text credential with scope
**System**.

## Notification body (schema 1)

A generic JSON webhook channel posts one request event per delivery. The layout is fixed: there are no
templates, and the field set is a contract with receivers. Unlike the Slack, Microsoft Teams and Google
Chat messages, it always names the designated approvers, also after a decision.

### Fields

The fields appear in this order:

| Field | Type | Value |
|---|---|---|
| `schema` | number | `1` |
| `deliveryId` | string | A UUID for this delivery, also sent as `X-Batch-Control-Delivery`. The same on every retry |
| `event` | string | `REQUEST_CREATED`, `APPROVERS_CHANGED`, `APPROVED`, `REJECTED`, `EXPIRING`, `GRANT_EXPIRING`, `CANCELLED`, `EXPIRED` or `INVALIDATED`; `TEST` from the test button |
| `title` | string | The event's title as the channel's check boxes show it, for example `New request awaiting a decision` ([Events](#event-names-and-titles)) |
| `kind` | string | `RUN` (run request), `GRANT` (change request or permission window) or `ACTIVATION` (activation or hold request) |
| `action` | string or `null` | For `ACTIVATION`: `ACTIVATE` or `HOLD`. Otherwise `null` |
| `requestId` | string | The request's id. For `GRANT_EXPIRING`, the id of the change request the window came from. `TEST` from the test button |
| `subject` | string or `null` | The job's full name (`RUN`, `ACTIVATION`) or the change request's scope (`GRANT`) |
| `requester` | string or `null` | The requester's user id. For `GRANT_EXPIRING`, the window holder's user id |
| `approvers` | array of strings | The designated approvers' user ids, for every event. Empty when they are unknown, for example a window whose change request cannot be read |
| `actor` | string or `null` | The user id of who caused the event: the approver for `APPROVED` and `REJECTED`, the canceller for `CANCELLED`. `null` for every other event |
| `notices` | array of strings | Fixed sentences from the plugin, for example `The requester does not have Build permission on this job.` on a run request's `REQUEST_CREATED` and `APPROVERS_CHANGED` when the requester lacks `Job/Build` on the job |
| `url` | string or `null` | The request's page below the configured Jenkins URL; `null` when no Jenkins URL is set under **Manage Jenkins** > **System** > **Jenkins Location** |
| `sentAt` | string | When the event was handed to the channel: ISO 8601 in UTC, to the second |
| `reason` | string or `null` | Only when the channel has **Include the request's reason and details** on: the reason the requester typed |
| `details` | array of strings | Only when the channel has **Include the request's reason and details** on: `Label: value` lines (see below) |

The request page in `url` is `<Jenkins URL>batch-control/requests/<id>/` for a run request,
`batch-control/grants/<id>/` for a change request or window, and `batch-control/activations/<id>/` for an
activation or hold request. The test message links to `<Jenkins URL>batch-control/`.

The `details` lines, each only when it applies:

| Line | Present on |
|---|---|
| `Why it ended: <reason>` | `CANCELLED`, `EXPIRED`, `INVALIDATED`, first. A cancel reads `Why it ended: Cancelled by <user id>` |
| `Window: ended at once — <reason>` | A change request's `APPROVED` whose window ended at once because its item was deleted, first |
| `Item kind: <kind>` | Change requests and windows |
| `Actions: <CREATE, CONFIGURE, DELETE>` | Change requests and windows |
| `Duration: <n> minutes` | Change requests (not `GRANT_EXPIRING`) |
| `Name restriction (Create): <pattern>` | Change requests and windows with a Create name restriction |

Values are sent as they were stored: user ids, not display names, and user-written text without the
invisible characters the chat formats insert. A receiver that shows them as HTML, Markdown or chat text
must escape them itself.

### Event names and titles

| `event` | `title` |
|---|---|
| `REQUEST_CREATED` | `New request awaiting a decision` |
| `APPROVERS_CHANGED` | `Request routed to new approvers` |
| `APPROVED` | `Request approved` |
| `REJECTED` | `Request rejected` |
| `EXPIRING` | `Pending request expires soon` |
| `GRANT_EXPIRING` | `Change window ends soon` |
| `CANCELLED` | `Request cancelled` |
| `EXPIRED` | `Request expired` |
| `INVALIDATED` | `Request invalidated` |
| `TEST` | `Test message from Batch Control` |

### Example: a run request awaiting a decision

A channel without **Include the request's reason and details**:

```json
{
  "schema": 1,
  "deliveryId": "0b8e1f4e-6d0c-4c55-9a43-2f1d0e7c9a11",
  "event": "REQUEST_CREATED",
  "title": "New request awaiting a decision",
  "kind": "RUN",
  "action": null,
  "requestId": "4b58b0bc-6d14-48ef-a402-664300e11d7d",
  "subject": "payments/nightly-settlement",
  "requester": "alice",
  "approvers": ["bob", "carol"],
  "actor": null,
  "notices": [],
  "url": "https://jenkins.example.com/batch-control/requests/4b58b0bc-6d14-48ef-a402-664300e11d7d/",
  "sentAt": "2026-12-17T01:40:12Z"
}
```

### Example: an approved run request, with the reason

A channel with **Include the request's reason and details** on:

```json
{
  "schema": 1,
  "deliveryId": "6f2d4c1a-9a7e-4f43-b0d8-5e1c2a9b7f30",
  "event": "APPROVED",
  "title": "Request approved",
  "kind": "RUN",
  "action": null,
  "requestId": "4b58b0bc-6d14-48ef-a402-664300e11d7d",
  "subject": "payments/nightly-settlement",
  "requester": "alice",
  "approvers": ["bob", "carol"],
  "actor": "bob",
  "notices": [],
  "url": "https://jenkins.example.com/batch-control/requests/4b58b0bc-6d14-48ef-a402-664300e11d7d/",
  "sentAt": "2026-12-17T01:42:07Z",
  "reason": "Vendor file came late; rerun for 2026-12-16.",
  "details": []
}
```

### Example: the test message

**Send test message** posts this fixed sample. It contains no real request data and never includes
`reason` or `details`. It is signed when a **Signing secret credential** is chosen on the form, saved or
not:

```json
{
  "schema": 1,
  "deliveryId": "c3a1e0f2-0d55-4b8e-9b6e-7f0c1d2e3a44",
  "event": "TEST",
  "title": "Test message from Batch Control",
  "kind": "RUN",
  "action": null,
  "requestId": "TEST",
  "subject": "example/sample-job",
  "requester": "sample-requester",
  "approvers": ["sample-approver"],
  "actor": null,
  "notices": ["This is a test message; there is nothing to decide."],
  "url": "https://jenkins.example.com/batch-control/",
  "sentAt": "2026-12-17T01:30:00Z"
}
```

`TEST` is none of the nine request events. Answer it with a `2xx` and otherwise ignore it.

### Answering a notification delivery

- Answer `2xx` once the delivery is accepted, a duplicate `deliveryId` included.
- Answer within the request timeout (10 seconds) and do slow work afterwards. A delivery that gets no
  answer in time is not sent again, because the receiver may already have it: it is lost and counts as
  a failed delivery.
- Batch Control retries a delivery at most twice, after 2 and 10 seconds, and only after a refused
  connection, a connection not made within the connect timeout, a host name that cannot be resolved, a
  `429` (its `Retry-After`, in seconds or as an HTTP date, is honoured up to 30 seconds) or a `5xx`. Any
  other answer is final.
- Drop duplicates by `deliveryId` (or `X-Batch-Control-Delivery`).

The full delivery rules are in [Chat and webhook notifications](../chat-and-webhook-notifications.md#retries-and-failure-handling).

## Export batch body (schema 1)

A record export webhook target posts batches of record events. A batch holds up to 100 events and stays
within 1 MiB. **Send test batch** posts a batch with an empty `events` list and
`X-Batch-Control-Event: export-test`.

### Batch fields

| Field | Type | Value |
|---|---|---|
| `schema` | number | `1` |
| `source.instanceId` | string | The Jenkins instance id. With `eventId` it identifies an event |
| `source.rootUrl` | string or `null` | The configured Jenkins URL. When none is set, it is `null` in a delivery; in a **Send test batch** body it is the URL of the page that sent the test |
| `target` | string | The target's name as configured in Batch Control, or `test` in a **Send test batch** body |
| `events` | array | The events, in delivery order. Empty in a test batch |

### Event fields

The fields of one event appear in this order:

| Field | Type | Value |
|---|---|---|
| `eventId` | string | Stable across resends. `<stream>/<YYYY-MM>/<offset>-<hash>` for a record or a journal line (the offset zero-padded to 12 digits, the hash 8 hex digits of the line's SHA-256); `snapshot/<entity>/<key>/<hash>` for a current state sent by a start point or a resend (the hash 16 hex digits). A different record never gets the id of another |
| `category` | string | `RUN`, `CHANGE`, `REQUEST` (run, grant and activation requests) or `ENTITY` (grants, activation states, incidents) |
| `entity` | string | `runRecord`, `changeRecord`, `runRequest`, `grantRequest`, `activationRequest`, `grant`, `activationState` or `incident` |
| `key` | string | The record's or entity's key: a run id (`<job>#<build>`), a change record id, a request, grant or incident id, or a job's full name for an activation state |
| `op` | string | `APPEND` (a run or change record), `UPSERT` (an entity after a change), `DELETE` (an entity removed by a change, such as the activation state of a deleted job) or `SNAPSHOT` (a current state) |
| `transition` | object or `null` | For an entity with a status (requests and incidents): `{"from": "<status>", "to": "<status>"}`. `from` is left out on a creation, and when the plugin first notes an entity's status because the first target was added. `null` for every other event, and for snapshots |
| `recovered` | `true` | Present only on an event rebuilt after a crash or a failed write ([Limitations](../../LIMITATIONS.md#record-export) item 73) |
| `previousKey` | string | Present only on a rename or move: the old key |
| `position` | object or `null` | `{"stream": "runs" \| "changes" \| "entities", "month": "YYYY-MM", "offset": <byte offset>}`; `null` for a snapshot |
| `at` | string | When the change happened, ISO 8601 in UTC. For a snapshot, when the entity was read |
| `data` | object | The record or entity after the change (below) |

### Example batch

```json
{
  "schema": 1,
  "source": { "instanceId": "f3b1c2d4e5a6978812345678abcdef01", "rootUrl": "https://jenkins.example.com/" },
  "target": "audit-copy",
  "events": [
    {
      "eventId": "runs/2026-12/000000048211-3f9a1c2e",
      "category": "RUN",
      "entity": "runRecord",
      "key": "etl/nightly#42",
      "op": "APPEND",
      "transition": null,
      "position": { "stream": "runs", "month": "2026-12", "offset": 48211 },
      "at": "2026-12-19T01:02:03.640Z",
      "data": {
        "runId": "etl/nightly#42",
        "jobFullName": "etl/nightly",
        "number": 42,
        "causeType": "APPROVED_REQUEST",
        "result": "SUCCESS",
        "startedAt": "2026-12-19T01:01:10.512Z",
        "durationMs": 53128,
        "user": "alice",
        "parameters": { "DATE": "2026-12-18", "API_TOKEN": "********" },
        "abortedBy": null,
        "runRequestId": "4b58b0bc-6d14-48ef-a402-664300e11d7d",
        "appendedAt": "2026-12-19T01:02:03.640Z"
      }
    },
    {
      "eventId": "entities/2026-12/000000009120-7b02d4e1",
      "category": "REQUEST",
      "entity": "runRequest",
      "key": "4b58b0bc-6d14-48ef-a402-664300e11d7d",
      "op": "UPSERT",
      "transition": { "from": "PENDING", "to": "APPROVED" },
      "position": { "stream": "entities", "month": "2026-12", "offset": 9120 },
      "at": "2026-12-19T01:00:41.207Z",
      "data": { "...": "the run request after the change; fields below" }
    }
  ]
}
```

### The `data` object

`data` holds the exported fields under the plugin's own names in camelCase. Times are ISO 8601 strings in
UTC, enums their names, lists arrays and nested values objects. Every text is the masked text the plugin
stores and shows: parameters as on the History screens, secret values as `********`. No typed parameter
value and no configuration snapshot is ever exported.

| `entity` | `data` fields, in order |
|---|---|
| `runRecord` | `runId`, `jobFullName`, `number`, `causeType` (`USER`, `TIMER`, `UPSTREAM`, `APPROVED_REQUEST`, `SCM`, `OTHER`), `result`, `startedAt`, `durationMs`, `user`, `parameters` (name to masked text), `abortedBy`, `runRequestId`, `appendedAt` |
| `changeRecord` | `id`, `type` (for example `CREATE`, `CONFIGURE`, `CONFIG_CHANGE`, `RETENTION`), `target`, `user`, `at`, `grantId`, `detail`, `hasDiff`; `diff` only on a target that includes diffs |
| `runRequest` | `id`, `jobFullName`, `parameters`, `reason`, `requester`, `approvers`, `decidedBy`, `status`, `createdAt`, `decidedAt`, `decisionComment`, `selfApproved`, `approverChanges`, `incidentId`, `executedRunId`, `executedAt`, `queuedAt`, `invalidationReason` |
| `grantRequest` | `id`, `scope`, `itemKind`, `actions`, `durationMinutes`, `reason`, `requester`, `approvers`, `decidedBy`, `selfApproved`, `createNamePattern`, `approverChanges`, `status`, `createdAt`, `decidedAt`, `decisionComment` |
| `activationRequest` | `id`, `jobFullName`, `action` (`ACTIVATE` or `HOLD`), `reason`, `requester`, `approvers`, `decidedBy`, `selfApproved`, `approverChanges`, `status`, `createdAt`, `decidedAt`, `decisionComment` |
| `grant` | `id`, `grantRequestId`, `user` (the holder), `scope`, `itemKind`, `actions`, `grantedAt`, `expiresAt`, `revokedAt`, `revokedBy`, `revokedReason`, `createdItems`, `createNamePattern`, `changedItems` |
| `activationState` | `jobFullName`, `activated`, `activatedBy`, `activatedAt`, `requestId`, `deactivatedBy`, `deactivatedAt` |
| `incident` | `id`, `runId`, `jobFullName`, `result`, `status` (`OPEN`, `ACKNOWLEDGED`, `RESOLVED`), `transitions`, `logTail` only on a target that includes console tails, `rerunRequestIds`, `resolvedByRunId`, `parameters`, `createdAt`, `runStartedAt` |

The nested objects:

| Field | Shape |
|---|---|
| `scope` | `{"type": "ITEM", "fullName": "<item>"}` |
| `itemKind` | `{"descriptorId": "...", "displayName": "...", "iconClassName": "..."}` |
| `approverChanges[]` | `{"fromApprovers": [...], "toApprovers": [...], "by": "<user id>", "at": "<time>"}` |
| `transitions[]` | `{"status": "<status>", "by": "<user id>", "at": "<time>", "comment": "<text>"}` |

Size marks, only when they apply:

| Field | Meaning |
|---|---|
| `diffTruncated: true` | The change record's diff was cut so that the event fits within 1 MiB |
| `logTailTruncated: true` | The incident's console tail was cut, from the start, so that the event or its journal line fits within 1 MiB |

### Answering a batch

- Store every event of the batch, then answer `2xx`. A `2xx` is the promise that the whole batch is kept.
- Recognise duplicates by `source.instanceId` together with `eventId`, never by `X-Batch-Control-Delivery`,
  which changes on every attempt. Delivery is at-least-once, so an event already stored is a normal
  duplicate: keep the first copy.
- Anything but `2xx` (a `3xx`, a `4xx`, a `5xx` or no answer in time) sends the same events again after
  2 seconds, 10 seconds, 1 minute and then every 5 minutes, without limit. A `429` with `Retry-After` is
  honoured up to 5 minutes.
- A receiver that writes PostgreSQL must replace U+0000 (`\u0000` in the JSON), which PostgreSQL `text`
  and `jsonb` cannot hold, for example with U+FFFD as the database kind does, and keep the event's id
  ([Limitations](../../LIMITATIONS.md#record-export) item 79).

A receiver in Python that stores a batch in one transaction:

```python
import json


def handle(secret: str, headers, body: bytes, store) -> int:
    """Returns the HTTP status to answer. store: your storage, with transactions."""
    if not is_authentic(secret, headers, body):  # from "Verify a signature" above
        return 401
    batch = json.loads(body)
    instance_id = batch["source"]["instanceId"]
    with store.transaction():
        for event in batch["events"]:  # empty in a test batch
            # an event already stored is a normal duplicate: keep the first copy
            store.insert_if_absent(instance_id, event["eventId"], event)
    return 204  # only after every event is stored
```

A receiver that wants the same tables as the database kind applies the mapping rules of
[`DESIGN-RECORD-EXPORT.md` section 11](../../DESIGN-RECORD-EXPORT.md#11-the-tables).

## Related topics

- [Chat and webhook notifications](../chat-and-webhook-notifications.md)
- [Record export](../record-export.md)
- [Mail notifications](../mail-notifications.md)
- [REST API and external integration](../rest-api.md)
