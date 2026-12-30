# How transfers run

What each platform does with a transfer, what happens when the system or the user stops it,
and how to start it again. For setup and a first upload see the [README](../README.md).

## On each platform

| | Android 14+ (API 34+) | Android 6 to 13 | iOS |
|---|---|---|---|
| Mechanism | A user-initiated data transfer job, one per direction, and a second while a `wifiOnly` transfer is queued ([Wi-Fi only](#wi-fi-only)) | A WorkManager worker promoted to a `dataSync` foreground service, one per direction | A background `URLSession` per direction, one connection per host |
| Upload | Read from the file in place: everything the session lacks in one request (`firebase-resumable`), each part or block, or the whole file (`put`) | Same | `firebase-resumable`: the whole file in one request when the server holds nothing, otherwise a temporary copy of the remaining bytes (a background session can't send a byte range). `s3-multipart`, `azure-blocks`: each part or block from a temporary copy of its range, one at a time while the app is on screen and every remaining one handed over at once when it leaves (the session still sends them one by one). `put`: the file in place. Copies are deleted when their task ends |
| Download | Streamed to `<path>.part`, resumed with `Range` | Same | A background download task, resumed from the system's resume data or with `Range`. While it runs the bytes are in the system's own temporary file |
| Locked, Doze, removed from Recents | Carries on | Carries on | Carries on in the system's transfer daemon, also after the app's process ends |
| Network drops with the app off-screen | The system stops the job and runs it again when the network is back | Reported `interrupted`: a foreground service can't be started again from the background, so start the transfer again at the next launch | The system often retries by itself; if it gives up, reported `interrupted` |
| Force-stopped, or stopped from the Task Manager (Android); swiped away (iOS) | Reported `interrupted` | Same | Reported `interrupted` at the next launch |
| Notification | The job's notification is its progress (channel, title and text from `notification`). Runs with notifications refused | The foreground service's notification | None |
| Limits | None on duration | The six-hour daily `dataSync` limit | Work started from the background may be deferred |

Some details:

- **Android, system stops.** A job the system stops (quota, device state) goes back in the queue
  and the system runs it again, which can take minutes; the next `upload()`, `download()` or app
  launch schedules it afresh straight away. If the app's process dies while a job runs, the
  system starts the job again once the device leaves Doze, and it carries on from the server's
  offset or the `.part` size.
- **Android, `firebase-resumable`.** The plugin asks the session how many bytes it holds and sends
  the rest in one `upload, finalize` request, streamed from the file. If that request is cut
  off (the network goes, the process is killed), the next try asks again and sends from what the
  session kept, which can be any amount of the cut request, none included (the Firebase Storage
  emulator keeps none). The Firebase Storage emulator (firebase-tools 15.30) refuses a request
  body over 130 MB (HTTP 413, reported `session-refused`), so on Android it takes a file only
  while 130 MB or less of it is still to send. A run that ends part-way leaves `bytes` at the
  offset the session last confirmed. A job run counts as headway only when that offset is past
  the one the run before ended on, and eight job runs in a row without headway end in
  `interrupted`.
- **Android, a request body.** For every protocol, a body read from the file that writes no
  64 KiB piece for 60 seconds, or a commit body not all written in 60 seconds, is ended and
  treated as a dropped connection. A `cancel()` or a system stop while a body read
  from the file (the `firebase-resumable` request, a `put`, a part or a block) is being written
  closes the connection within a quarter of a second on any link, writes nothing more, and is
  reported with its own reason. Bytes already handed to the device's network buffers still go
  out. From the body's last 64 KiB piece on (all of a body that small), and for the whole of an
  `s3-multipart` or `azure-blocks` commit, the request waits for its answer instead, since the
  server may still take it: closing the connection would not recall the bytes still buffered (on
  the Android emulator at 1 Mbit/s its TCP send buffer held about 0.5 MB, four seconds or more),
  and a commit is marked sent before its body goes. An upload whose last request is answered so
  is `finished`; a part or block answered so is kept, and the stop is reported before the next
  one or the commit.
- **Order.** On Android the queue runs in the order transfers were started, passing over a
  `wifiOnly` transfer while there is no allowed connection ([Wi-Fi only](#wi-fi-only)). On iOS every
  transfer is handed to the system at once (one connection per host keeps them one at a time),
  and the system picks the order. Each part-way iOS upload has its remainder copy made when it
  is started, so the disk it borrows adds up across a queue.
- **iOS resends.** The system may resend an upload by itself after a dropped connection, with
  the offset the request was made with. Unless the answer is a clean finalize of exactly the
  file's size, the plugin asks the session what it holds before believing it: a session still
  open is `interrupted` (start it again to carry on), a wrong-sized object is `size-mismatch`.
  The answer is recorded first, and the system's completion handler is held until it is in
  (the check gives up after 20 seconds, inside the roughly 30 seconds a relaunched app gets); if
  the app still ends first, the next launch checks again.
- **Stored on the device.** Each transfer's record is kept in the app's sandbox until `forget()`
  removes it: `no_backup/background-transfer/transfers.json` on Android (a store an earlier
  version kept under `files/` is moved there on the first launch) and
  `Library/Application Support/BackgroundTransfer/transfers.json` on iOS, a directory marked
  excluded from backups, which also covers the remainder copies and a download's resume data. So
  neither Android Auto Backup nor an iCloud or Finder backup carries the records to another
  device. The `headers` you pass are in the record only while the transfer is queued or running:
  they are dropped as soon as it finishes, fails, is cancelled or is interrupted (starting it again
  supplies them afresh). The URL stays, since the app reads it back from `list()`. On iOS the
  system's resume data for an interrupted download still embeds the original request, headers
  included, until the download is started again or cancelled.
- **Where the headers go.** Only to the host named in the URL. On Android a download follows a
  redirect on the same scheme, host and port (five hops at most) and refuses one anywhere else
  (`session-refused`, with the 3xx status); an upload never follows one, since the body would have
  to go again. On iOS the plain requests (the session query, ListParts, Get Block List) are held to
  the same rule; the background session follows redirects by itself and can't be stopped, so a task
  whose answer came from another host is reported `session-refused` when it ends, its file
  discarded, and the headers have by then reached that host once. Pass headers only with URLs that
  don't redirect.
- **Where the files may be.** The native side checks `path` itself, after resolving symbolic
  links, so a script that calls the plugin without the TypeScript wrapper gets the same refusals:
  inside the app's own directories (or the `allowedRoots` from the plugin's configuration), never
  the plugin's own storage, no `..`, and no download onto a symbolic link (checked again when the
  bytes land). The URL's scheme and the headers (one line each, no control characters) are checked
  natively too.

## Wi-Fi only

A transfer started with `wifiOnly: true` moves bytes only on an allowed connection: one the device
counts as neither mobile data nor metered. On Android that is the default network when it has the
system's "not metered" capability, so Ethernet counts and a Wi-Fi network marked as metered doesn't.
On iOS every request of the transfer has `allowsCellularAccess` and `allowsExpensiveNetworkAccess`
false, so neither cellular nor an expensive network (a Personal Hotspot) is used. Low Data Mode, Data
Saver and roaming are not considered. The option is in the stored record, so it holds for every run
the system starts, after the app's process ends and after a restart.

| | Android 14+ | Android 6 to 13 | iOS |
|---|---|---|---|
| Started with no allowed connection | Stays `queued`, with no notification, and runs once an allowed connection appears, with the app on screen, in the background or removed from Recents | `interrupted` (`network`) at once; start it again on an allowed connection and it carries on | A download, a `put` and an `s3-multipart` upload without `listPartsUrl` stay `queued` in the system and run once an allowed connection appears, with the app in the background or ended by the system too. An upload that asks the server first (`firebase-resumable`, `s3-multipart` with `listPartsUrl`, `azure-blocks`) is `interrupted` (`network`) within seconds and sends nothing, because the question is a plain request that can't wait in the background |
| The allowed connection goes part-way | No further request, retries included; back to `queued`, carrying on from where it stopped when an allowed connection returns | No further request, retries included; `interrupted` (`network`) | The task waits in the system or is `interrupted` (`network`), as after a dropped connection; nothing of it moves on mobile data. A session check that can't be asked ends as a check with no answer does |
| Other transfers in the same direction | Go past a waiting one: one started later without the option runs on mobile data, and the waiting one stays `queued` | Go past it, the interrupted one stays `interrupted` | The system orders the tasks, as for every transfer |
| On an allowed connection | The order is as before: oldest first, one at a time per direction | The same | As before |

How Android does it:

- **Two jobs per direction on Android 14+.** The job on any network runs the queue as before and
  passes over a `wifiOnly` transfer while there is no allowed connection. A second user-initiated
  job, with `NETWORK_TYPE_UNMETERED`, is scheduled whenever a `wifiOnly` transfer is queued, so the
  system starts it once such a network appears, even with the app closed; a user-initiated job can
  only be scheduled while the app is on screen, so it has to be scheduled then, beside the other.
  One job runs the queue at a time. While the other job of the direction runs it, a job that starts
  waits for it, and the two post their notification under one id, so one shows, naming the transfer
  that runs. The job on any
  network isn't scheduled while only `wifiOnly` transfers are queued, so a waiting transfer shows
  no notification.
- **Every request checks the connection.** A `wifiOnly` transfer's requests, retries included, open
  on the default network only when it is allowed at that moment, and are bound to it, so a request
  never moves to mobile data when Wi-Fi goes; with no allowed connection a request is refused
  before anything is sent and not tried again after a pause, and the run ends as after a dropped
  connection.
- **Below Android 14** the worker can't wait for a network, so a `wifiOnly` transfer with no allowed
  connection is reported `interrupted` when it is started or reached in the queue, and the worker
  goes on with the next transfer.

On iOS a download started again from the system's resume data keeps that attempt's request, network
limit included, so the resume data is used only when the earlier attempt had the same `wifiOnly`;
otherwise the download starts afresh with a request of its own.

To change the option of a `queued` or `running` transfer, `cancel()` it and start it again: starting
it again with the same `id` changes nothing. An upload then carries on from what the server holds; a
download starts from zero. No state or event says that a transfer waits for an allowed connection (iOS
doesn't tell a background session that a task waits): the record shows `wifiOnly: true` and `queued`,
and an app that wants to say why checks the connection itself.

## Starting a transfer again

Start transfers while the app is on screen: Android only lets a user-initiated job be scheduled
then, and iOS may defer background work started from the background.

Starting a transfer with the `id` of one that is `interrupted`, `failed` or `cancelled` starts
it again from where it stopped (an upload asks the server, or for `s3-multipart` without a
ListParts URL uses its own record of the parts sent; a `put` starts again from the first byte; a
download uses its `.part` file). Starting one that is `queued` or `running` changes nothing.
Starting an upload with the `id` of a `finished` one reports `failed` (`session-closed`) for
every protocol but `put`: start a new upload to send the file again.

## Why a transfer stopped

`reason` on a stopped transfer is one of:

| Reason | Meaning |
|---|---|
| `file-missing` | The file to upload isn't there |
| `disk-full` | No space for a download, or for the remainder copy an iOS upload needs to resume part-way |
| `session-refused` | HTTP 4xx, e.g. 403 when Firebase Storage security rules refuse the upload at finalize, or when a presigned URL or SAS token has expired or lacks a permission. `message` names the request (`part 2 of 3 HTTP 403`, `block 1 of 3 HTTP 403`, `PUT HTTP 403`, `complete HTTP 403`, `commit (Put Block List) HTTP 403`). Start a new upload |
| `session-expired` | HTTP 404 or 410: the session, upload ID or URL is gone. Start a new upload |
| `session-closed` | The upload can't be confirmed from here, so check the object on the server. `firebase-resumable`: the session was already closed when the upload started, which isn't proof the object was accepted (the Firebase Storage emulator closes a session whose finalize its rules refused). `s3-multipart` and `azure-blocks`: the commit was sent earlier and its answer never came (or S3 says the upload is no longer open); it may or may not have been applied |
| `size-mismatch` | The bytes that landed don't add up to the expected size |
| `network` | The connection dropped (with `interrupted`) |
| `stopped-by-system` | The system ended the work, or the user did from the Task Manager or by swiping the app away (with `interrupted`) |
| `cancelled` | `cancel()` was called |
| `server-error` | The server kept answering 5xx |
| `unknown` | Anything else; `message` has the detail |
