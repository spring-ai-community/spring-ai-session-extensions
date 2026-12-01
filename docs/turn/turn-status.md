# Turn Status

A turn is one piece of work a harness does on a session: from a user's message to the model's last answer, with every tool call in between.
`spring-ai-session-turn` records in the session's log whether a turn runs, under which run id, and why the last one ended.

This solves three problems that a plain conversation log has:

- **Two harnesses can run one session at the same time.** Two instances, or two browser tabs, append their messages in between each other's. With a turn status, the second one is refused.
- **A running turn cannot be stopped from elsewhere.** A stop button on another instance has nothing to write to. With a turn status, it records a stop that the running harness reads.
- **A turn that waits for a person is lost on a restart.** A tool call that needs a confirmation pauses the turn, and the pause lives only in memory. With a turn status, the question is in the log, and any instance can resume the turn with the answer.

The module works with any Spring AI session store, because it uses only what every store has: events of its own type, a read by type, and a version-checked append.

## Using it

Add the dependency, with its version from the [BOM](../index.md#installation):

```xml
<dependency>
    <groupId>org.springaicommunity</groupId>
    <artifactId>spring-ai-session-turn</artifactId>
</dependency>
```

Create the turn service on a Spring AI `SessionService`, and run each turn between `start` and `end`:

```java
TurnService turns = new TurnService(sessionService);

TurnStatus turn;
try {
    turn = turns.start(sessionId, runId);
}
catch (TurnInProgressException ex) {
    return busy(ex.getRunId());                     // another turn runs: refuse, a 409 for example
}
catch (TurnParkedException ex) {
    return ask(turns.pendingQuestion(sessionId));   // the session waits for an answer
}

try {
    // run the turn: call the model, run tools, append messages (see "Appending within a turn")
    turns.end(sessionId, turn, StopReason.END_TURN);
}
catch (TurnNoLongerRunsException ex) {
    // another writer ended the turn first, a stop for example: nothing is left to end
}
catch (RuntimeException ex) {
    try {
        turns.end(sessionId, turn, StopReason.ERROR);
    }
    catch (TurnNoLongerRunsException ended) {
        // as above
    }
    throw ex;
}
```

`busy` and `ask` stand for what your application does.
A refused start writes nothing and owns no turn.
That is why it stays outside the second `try`: there is no turn to end.

`end` ends only the turn the caller holds.
When that turn no longer runs, because a stop ended it for example, `end` writes nothing and throws `TurnNoLongerRunsException`, which carries the status as it stands.

From anywhere else, a UI or another instance:

```java
turns.status(sessionId);                     // RUNNING under run-7, or IDLE with a stop reason
turns.stop(sessionId, "user pressed stop");  // ends the running turn
```

`TurnService` keeps no state. It reads and writes through the `SessionService`, so you can create one per call or keep one.

For a harness that writes its work to the log step by step, with a pause for a person and a retry after the harness died, see [a harness that writes its own steps](#a-harness-that-writes-its-own-steps).

## What the log holds

Every change is an event in the session's log.

| Event type | Written when | Payload |
|---|---|---|
| `TURN.STATUS` | A turn starts, ends, parks, resumes or is replaced by a restart | `status`, `runId`, `stopReason` |
| `TURN.STOP` | Someone asks the running turn to stop | `reason` |
| `TURN.QUESTION` | A turn stops to wait for an answer | `kind`, `value` |
| `TURN.ANSWER` | The answer arrives and the turn goes on | `questionEventId`, `value` |

None of these events carries a message.
The session's active view holds message events only, so these events never reach a prompt, and a compaction never covers them.
They stay in the log as the record of the session's turns.

The status of a session is its newest `TURN.STATUS` event.
A session without one is `IDLE`.
There is no status column and no second store: the log is the only source.

## Status and stop reasons

A session is `RUNNING` while a turn runs, and `IDLE` otherwise.
An idle session tells why its last turn ended:

| Stop reason | Meaning | Written by |
|---|---|---|
| `END_TURN` | The turn ran to its end. | `end` |
| `ERROR` | The turn failed. | `end` |
| `CANCELLED` | The client stopped listening, a cancelled stream for example. Nobody asked the session to stop, so there is no `TURN.STOP` event. | `end` |
| `STOPPED` | Someone called `stop`. A `TURN.STOP` event sits right before it. | `stop` |
| `REQUIRES_ACTION` | The turn is parked on a question and waits for an answer. A `TURN.QUESTION` event sits right before it. | `park` |
| `SUPERSEDED` | A new turn of the same run replaced the turn. The `TURN.STATUS` event that starts the new turn follows right after it, so an idle session never has this reason. | `restart` |

`end` refuses `STOPPED`, `REQUIRES_ACTION` and `SUPERSEDED` with an `IllegalArgumentException`.
Each of the three promises an event that only its own method writes.
A session that is parked without a question could neither start nor resume.

## What each method does in each state

For the methods of the turn service, a session is in one of three states:

- **Idle.** No turn runs and no question is open. The status is `IDLE` with any stop reason but `REQUIRES_ACTION`, or the session has no status yet.
- **Running.** A turn runs. The status is `RUNNING`.
- **Parked.** A turn stopped on a question and waits for the answer. The status is `IDLE` with `REQUIRES_ACTION`. See [a turn that waits for a person](#a-turn-that-waits-for-a-person).

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Idle
    Idle --> Running : start, restart
    Running --> Running : restart
    Running --> Idle : end, stop
    Running --> Parked : park
    Parked --> Running : resume
```

| Method | Idle | Running | Parked |
|---|---|---|---|
| `start` | Starts a turn. | Throws `TurnInProgressException`. | Throws `TurnParkedException`. |
| `restart` | Starts a turn. | Replaces the turn, when it runs under the same run id. Otherwise throws `TurnInProgressException`. | Throws `TurnParkedException`. |
| `end` | Throws `TurnNoLongerRunsException`. | Ends the turn, when it is the caller's. Otherwise throws `TurnNoLongerRunsException`. | Throws `TurnNoLongerRunsException`. |
| `park` | Throws `TurnNoLongerRunsException`. | Parks the turn, when it is the caller's. Otherwise throws `TurnNoLongerRunsException`. | Throws `TurnNoLongerRunsException`. |
| `append` | Throws `TurnNoLongerRunsException`. | Appends the events, when the turn is the caller's. Otherwise throws `TurnNoLongerRunsException`. | Throws `TurnNoLongerRunsException`. |
| `stop` | Records the request. | Records the request and ends the turn with `STOPPED`. | Records the request. The question stays open. |
| `resume` | Throws `IllegalStateException`. | Throws `TurnInProgressException`. | Records the answer and runs the turn again. |

`status` and `pendingQuestion` only read.

`end`, `park` and `append` write only for the turn the caller holds. In every other case they write nothing and throw `TurnNoLongerRunsException`, which carries the status as it stands.

Two rules of the parked state are easy to miss:

- **`start` refuses a parked session.** A new turn would leave the question open. Resume the session instead.
- **`stop` does not close a question.** A parked session has no turn to stop, so the session stays parked. To close the question, resume with an answer that says the person moved on.

## The run id

Every turn runs under a run id.
The run id names the harness run that owns the turn: a request, a job, an agent run.
The session does not interpret it.

- **`start` and `resume` take a run id.** When you pass `null`, they generate a random UUID. The returned status carries the run id either way.
- **`restart` requires a run id.** It replaces a running turn only when that turn has the same run id. See [starting a run again](#starting-a-run-again).
- **`end`, `park` and `append` take the turn, not the run id.** The turn is the status that `start`, `restart` or `resume` returned. A run id may repeat, so only that status tells one turn from a later one under the same run id.
- **`stop` takes no run id.** It ends whatever turn runs, so a stop button does not need to know the owner.
- **A refused start names the owner.** `TurnInProgressException.getRunId()` returns the run id of the turn that runs.
- **An idle session keeps the run id of its last turn**, next to the stop reason.

A resume does not have to use the run id of the turn that parked.
The turn often resumes on another instance, or hours later, under a run of its own.
Pass the old run id to keep one run id across the pause, or pass `null` for a new one.

```java
TurnStatus parked = turns.park(sessionId, turn, question);           // IDLE, run-1, REQUIRES_ACTION

turns.resume(sessionId, parked.runId(), answer);                     // RUNNING under run-1 again
turns.resume(sessionId, null, answer);                               // or RUNNING under a new run id
```

## How a change is written

Every method that changes the status follows the same steps.
It reads the log's version, then the current status, and decides.
Then it appends its events with the version it read.
If another writer appended in between, the store refuses the append, and the method reads again and decides again.
After five refused attempts it gives up with an `IllegalStateException`.

This is what makes two concurrent starts safe: both read the same version, both try to append, and the store accepts exactly one.

The activity of `start`:

```mermaid
flowchart TD
    A([start sessionId, runId]) --> B[Read the log's version]
    B --> C[Read the newest TURN.STATUS event]
    C --> D{Does a turn run?}
    D -- yes --> E([Throw TurnInProgressException<br/>with the running run id])
    D -- no --> F{Is the session parked?}
    F -- yes --> G([Throw TurnParkedException])
    F -- no --> H[Append TURN.STATUS RUNNING<br/>against the version read]
    H --> I{Did the store accept it?}
    I -- yes --> J([Return RUNNING under the run id])
    I -- no --> K{Fifth attempt?}
    K -- no --> B
    K -- yes --> L([Throw IllegalStateException])
```

`end`, `stop`, `append`, `park` and `resume` follow the same loop with their own decision:

- **`end`** writes only while the caller's turn runs. Otherwise it writes nothing and throws `TurnNoLongerRunsException`. So a harness ends only its own turn: a late `end` never ends a later turn, and a stop that landed first stands.
- **`stop`** writes the `TURN.STOP` event and, when a turn runs, the `TURN.STATUS` event that ends it, in one append.
- **`append`** writes the caller's events only while the caller's turn runs, and no status event. See [appending within a turn](#appending-within-a-turn).
- **`park`** and **`resume`** are described below.

## Events of your own in a transition

A harness often has events of its own that belong to a transition: the last messages of a turn, the result of a run, a checkpoint to resume from.
Written in a second append, they can be lost in a crash while the status is already in the log, or the other way round.

`start`, `restart`, `end`, `park` and `resume` therefore take a `TurnEventContributor`.
The service calls it inside its write and appends what it returns together with its own events, in one version-checked append:

```java
turns.end(sessionId, turn, StopReason.END_TURN,
        (current, next) -> List.of(lastReply, checkpoint));
```

Either the turn ended and its last reply and checkpoint are in the log, or nothing was written.

The contributor gets two statuses:

- **`current`** is the status as read in this attempt: what a turn starts from, or the running turn that ends.
- **`next`** is the status about to be written. Its `eventId()` is the id of the status event. For a turn that starts, that id identifies the turn, so the contributed events can name the turn they belong to.

A harness can decide inside the write what a starting turn is:

```java
TurnStatus turn = turns.start(sessionId, runId, (current, next) -> {
    // next carries the effective run id, also when the caller passed none
    boolean continues = current.stopReason() == StopReason.ERROR
            && Objects.equals(current.runId(), next.runId());
    return List.of(attemptEvent(sessionId, next.eventId(), continues));
});
```

`attemptEvent` stands for an event of your own type.
The decision cannot be written against a log that has moved on: an append that lands after the version read makes the store refuse the write, and the service reads again and calls the contributor again.

The rules:

- **It is called once per attempt.** A refused append is repeated after a fresh read, with the fresh status. The contributor must have no side effects.
- **It is not called when nothing is written.** A refused `start`, `restart` or `resume` throws before it. `end` and `park` write nothing when the turn no longer runs, and then throw `TurnNoLongerRunsException`: the work of a turn that another writer ended is not recorded, and the harness must learn of it.
- **It can refuse.** An exception from the contributor leaves the log as it was and reaches the caller. Use it for rules of your own, "only the run that parked may resume" for example.
- **The order is fixed.** When a turn starts or resumes, the status event comes first and the contributed events follow. When it ends or parks, the contributed events come first and the status event is last. Everything a turn wrote sits between the status event that started it and the one that ended it.
- **Any type but the turn's own.** Message events and events of your own types, all of the same session. A `TURN.*` event is refused with an `IllegalArgumentException`.

A turn that no longer runs is refused in the same way with and without a contributor.
Returning the status as it stands would not be enough to tell: a later turn may have ended with the same stop reason, and the caller would take that end for its own and believe its events were recorded.

```java
try {
    turns.end(sessionId, turn, StopReason.END_TURN, (current, next) -> List.of(lastReply, checkpoint));
}
catch (TurnNoLongerRunsException ex) {
    // the turn was ended from outside: lastReply and checkpoint are not in the log
    // ex.getStatus() says how the session stands now
}
```

`TurnNoLongerRunsException` is an `IllegalStateException`, like the exception for a write that kept losing to other appends. A retry helps for that one and not for this one, so catch it first.
It also speaks for one call only. When an earlier call failed without a known outcome, a store timeout for example, and did end the turn, the call after it throws this exception although the events are in the log. Look for them by id before recording the work again.

`stop` takes no contributor. It is called from outside the harness, which has nothing of its own to write there.

The contributed events are written as one append with the service's events, so the limits of the store apply to all of them together, the record size of the Kafka store for example.
An event the store refuses fails the transition and leaves the turn as it was: an id that is already in the log, a system message the service does not allow, or a batch that is too large.
A harness that cannot write the last events of a turn ends it without them, with `StopReason.ERROR`.

`resume` takes the contributor only in its longest form, after the answer: `resume(sessionId, runId, questionEventId, answer, contributor)`.

## Appending within a turn

Between `start` and `end`, a harness appends what its turn produces.
A plain append through the `SessionService` knows nothing of the turn.
When a stop ends the turn while the harness works on a step, and another turn starts, such an append lands in the log of that other turn, and the messages of two turns mix.

Checking `stillRuns` before the append does not close the gap: the turn can end between the check and the append.
`append` does both in one version-checked write, like a transition:

```java
TurnStatus turn = turns.start(sessionId, runId);
try {
    for (Step step : steps) {
        turns.append(sessionId, turn, eventsOf(step));   // messages and events of your own
    }
    turns.end(sessionId, turn, StopReason.END_TURN);
}
catch (TurnNoLongerRunsException ex) {
    // the turn was ended from outside: this call wrote nothing, stop here
}
catch (RuntimeException ex) {
    // a failed step ends the turn, as in "Using it"
    try {
        turns.end(sessionId, turn, StopReason.ERROR);
    }
    catch (TurnNoLongerRunsException ended) {
        // as above
    }
    throw ex;
}
```

`Step` and `eventsOf` stand for what your harness does.

- **It writes only while the caller's turn runs.** Otherwise it writes nothing and throws `TurnNoLongerRunsException`, also when a later turn runs under the same run id.
- **It writes no status event.** The turn goes on.
- **It tells the harness of a stop, at the next write.** Every append reads the status. The harness learns of a stop only then, after the work of that step is done, and the step is dropped. Before a step with side effects or a long model call, check `turns.status(sessionId).stillRuns(turn)` first.
- **A reply and its tool results belong in one append.** A reply with tool calls that is written alone can be left without results when the next append is refused, and the next prompt then carries unanswered tool calls.
- **It takes any events but the turn's own**, all of the same session, like a contributor.
- **It is optional.** A plain append still works and still needs no turn. `append` costs two reads and one write, where a plain append costs one write.
- **A repeat never writes twice, and does not report success.** A call that failed without a known outcome, a store timeout for example, may have written its events. While the turn runs, the store refuses the known ids and the repeat fails with an `IllegalArgumentException`. Once the turn was ended, the repeat throws `TurnNoLongerRunsException`. Neither says that the step is missing: a harness that must know looks for the ids of its events in the log.
- **Parallel steps append together.** Every append on the session competes for the same version, and a write that loses is repeated five times in all. More than five appends at the same moment can make one fail although the turn runs, so collect the events of parallel steps and append them in one call.

## Starting a run again

A harness can die during a turn.
Nothing ends the turn then, so the session stays `RUNNING`.

Often the caller retries the run: a queue redelivers the job, or a workflow engine repeats the activity.
The retry comes with the same run id.
`start` refuses it with `TurnInProgressException`, because the dead turn still holds the session.

Use `restart` for such a retry:

```java
TurnStatus turn = turns.restart(sessionId, runId);
```

`restart` works like `start`, with one difference: a turn that runs under the same run id is replaced by the new turn.

| The session | `start` | `restart` |
|---|---|---|
| No turn runs | Starts a turn. | Starts a turn. |
| A turn runs under the same run id | Throws `TurnInProgressException`. | Replaces the turn. |
| A turn runs under another run id | Throws `TurnInProgressException`. | Throws `TurnInProgressException`. |
| Parked | Throws `TurnParkedException`. | Throws `TurnParkedException`. |

To replace a turn, `restart` writes two status events in one append:

1. `IDLE` with `SUPERSEDED`, which ends the dead turn.
2. `RUNNING`, which starts the new turn.

No other writer can get between the two, so the session is never idle in between.
There is no `TURN.STOP` event, because nobody asked the turn to stop.

What to know before you use it:

- **You decide that the earlier attempt is dead.** The turn service cannot tell a dead harness from a slow one. If a second request under the same run id is a duplicate for you, call `start`, which refuses it.
- **An earlier attempt that is still alive learns of it at its next write.** Its `append`, `end` or `park` throws `TurnNoLongerRunsException`, because its turn was replaced. It stops there. It does not call `restart`, or the two attempts would keep replacing each other.
- **Only writes through the turn service are refused.** An earlier attempt that appends through the `SessionService` still writes to the log, as after a stop. See "No guard on the log" [below](#what-it-does-not-do).
- **Two restarts at the same moment both succeed.** The turn of the later one stays. The other caller learns of it at its next write.
- **The run id is required.** It tells `restart` which running turn it may replace.

### A run that already finished

`restart` does not look at how the last turn ended.
When no turn runs, it starts one, also when the last turn of the run ran to its end.

This matters when your caller may repeat a finished run, a queue that lost the acknowledgement for example.
Read the status first:

```java
TurnStatus last = turns.status(sessionId);
if (!last.isRunning() && runId.equals(last.runId()) && last.stopReason() == StopReason.END_TURN) {
    return;                                       // the run already finished: nothing to do again
}
TurnStatus turn = turns.restart(sessionId, runId);
```

### Going on with the work

`restart` gives the retry the turn, and no more.
How the work goes on is up to the harness: from the tail of the log, or from a position it recorded.

With a [contributor](#events-of-your-own-in-a-transition) the harness can record that it takes up the work of a dead attempt.
`current` is `RUNNING` when a turn is replaced:

```java
TurnStatus turn = turns.restart(sessionId, runId, (current, next) -> {
    boolean replaces = current.isRunning();
    return List.of(attemptEvent(sessionId, next.eventId(), replaces));   // an event of your own
});
```

## The types

```mermaid
classDiagram
    direction LR
    class TurnService {
        +TurnService(SessionService)
        +status(sessionId) TurnStatus
        +start(sessionId, runId) TurnStatus
        +restart(sessionId, runId) TurnStatus
        +end(sessionId, turn, StopReason) TurnStatus
        +stop(sessionId, reason) TurnStatus
        +append(sessionId, turn, events)
        +park(sessionId, turn, Question) TurnStatus
        +pendingQuestion(sessionId) SessionEvent
        +resume(sessionId, runId, answer) TurnStatus
        +resume(sessionId, runId, questionEventId, answer) TurnStatus
    }
    class TurnEventContributor {
        <<interface>>
        +contribute(current, next) List
    }
    class TurnStatus {
        <<record>>
        +status SessionStatus
        +runId String
        +stopReason StopReason
        +since Instant
        +eventId String
        +isRunning() boolean
        +stillRuns(turn) boolean
        +isParked() boolean
    }
    class SessionStatus {
        <<enumeration>>
        IDLE
        RUNNING
    }
    class StopReason {
        <<enumeration>>
        END_TURN
        ERROR
        STOPPED
        CANCELLED
        REQUIRES_ACTION
        SUPERSEDED
    }
    class Question {
        <<record>>
        +kind String
        +payload Object
    }
    class Answer {
        <<record>>
        +questionEventId String
        +value Object
    }
    class ToolConfirmationQuestion {
        <<record>>
        +replyEventId String
        +toolCalls List
        +toQuestion() Question
    }
    class SessionService {
        <<interface>>
        +getEventVersion(sessionId) long
        +appendEvents(sessionId, events, version) boolean
        +getEvents(sessionId, filter) List
    }
    TurnService --> SessionService : reads and writes through
    TurnService ..> TurnStatus : returns
    TurnService ..> Question : parks on
    TurnService ..> TurnEventContributor : calls inside a write
    TurnStatus --> SessionStatus
    TurnStatus --> StopReason
    Answer ..> Question : answers
    ToolConfirmationQuestion ..> Question : converts to
```

`SessionService` is Spring AI's interface. `start`, `restart`, `end`, `park` and `resume` each have a second form that takes a `TurnEventContributor` as its last argument; the diagram shows the short forms. `TurnEventTypes` holds the four event types, and `SessionStatusEvents` and `QuestionEvents` build and read the events. The diagram leaves those helpers out.

## A turn that waits for a person

A turn can pause to ask a person something and go on later with the answer, on any instance, after any delay.
The built-in kind of question is a tool confirmation: a tool call that needs a person's decision.
A harness can also park on a question of its own kind.

- **`park`** writes a `TURN.QUESTION` event and a `TURN.STATUS` event `IDLE` with `REQUIRES_ACTION`, in one append. The session is then parked. It holds no turn while the person thinks.
- **`pendingQuestion`** returns the open question: the newest `TURN.QUESTION` event when no `TURN.ANSWER` follows it.
- **`resume`** writes a `TURN.ANSWER` event that points at the question, and a `TURN.STATUS` event `RUNNING`, in one append. Only a parked session resumes, so the same answer sent twice resumes once.
- **`resume` with a question id** refuses when that question already has an answer. Pass the id of the question you read with `pendingQuestion`. Two callers that read the same question then cannot both resume: the second one fails, even when the turn has parked again on a new question in between.

`ToolConfirmationQuestion` is the shape of a tool confirmation.
It holds the event id of the stored reply and the reply's tool calls, each marked whether it waits for a decision.
The answer is Spring AI's `ToolCallDecisions`.

A harness parks a turn and a UI resumes it:

```mermaid
sequenceDiagram
    participant H as Harness
    participant U as UI
    participant T as TurnService
    participant S as SessionService

    H->>T: start(sessionId, "run-1")
    T->>S: getEventVersion, newest TURN.STATUS
    T->>S: appendEvents [TURN.STATUS RUNNING]
    Note over H: the model asks for a tool<br/>that needs a confirmation
    H->>T: park(sessionId, turn, question)
    T->>S: appendEvents [TURN.QUESTION,<br/>TURN.STATUS IDLE REQUIRES_ACTION]
    Note over H,S: the harness may stop here, even restart
    U->>T: pendingQuestion(sessionId)
    T->>S: newest TURN.QUESTION or TURN.ANSWER
    T-->>U: the question
    U->>T: resume(sessionId, "run-2", decisions)
    T->>S: appendEvents [TURN.ANSWER,<br/>TURN.STATUS RUNNING]
    Note over U,S: the harness runs the allowed tools<br/>and the turn goes on
```

## A harness that writes its own steps

The sections above describe one method each.
This section shows them together, for a harness that does its work in steps and writes each step to the log itself.
The [`ChatClient` binding](chat-client.md) works differently: there the advisors write the messages.

A step is what the harness writes in one append:

- **The messages of the step.** A reply of the model and the results of its tool calls, as ordinary message events.
- **An event of the harness's own type.** A checkpoint that says where the run stands, for example. After a pause or a restart the harness goes on from its newest checkpoint.

A checkpoint is an event like any other, with a type and a payload of your choice:

```java
static final EventType CHECKPOINT = EventType.of("HARNESS.CHECKPOINT");

SessionEvent checkpoint = SessionEvent.builder()
    .sessionId(sessionId)
    .type(CHECKPOINT)
    .payload("runId", runId)
    .payload("step", "2")
    .build();
```

### Which call for which moment

| The moment | The call | What lands in one append |
|---|---|---|
| The run starts | `start` with a contributor | The status `RUNNING`, then the user's message |
| A step is done | `append` | The messages of the step and its checkpoint |
| The run needs a person | `park` with a contributor | The last step, then the question and the status `IDLE` with `REQUIRES_ACTION` |
| The answer arrives | `resume` with a contributor | The answer and the status `RUNNING`, then the person's reply as a message |
| The run is done | `end` with a contributor | The last step, then the status `IDLE` with `END_TURN` |
| The run fails | `end` with `ERROR` | The status `IDLE` with `ERROR` |
| The harness died and the run is retried | `restart` | The status `IDLE` with `SUPERSEDED`, then the status `RUNNING` |

The rule behind the table: what must not be separated goes into one call.
A crash then never leaves a status without the step it belongs to, or a step without its status.

### The code

The harness has three ways in.
Each one gets a turn and hands it to the same loop:

```java
// A new run
void run(String sessionId, String runId, SessionEvent userMessage) {
    TurnStatus turn = turns.start(sessionId, runId, (current, next) -> List.of(userMessage));
    work(sessionId, turn, firstStep());
}

// The person answered. The run id is the one the run parked under
void answer(String sessionId, String runId, String answer) {
    SessionEvent question = turns.pendingQuestion(sessionId);
    if (question == null) {
        return;                                              // no question is open
    }
    SessionEvent reply = SessionEvent.builder().sessionId(sessionId).message(new UserMessage(answer)).build();
    TurnStatus turn = turns.resume(sessionId, runId, question.getId(), answer,
            (current, next) -> List.of(reply));
    work(sessionId, turn, stepAfter(newestCheckpoint(sessionId, runId)));
}

// The harness died during the run, and the run is retried
void retry(String sessionId, String runId) {
    TurnStatus turn = turns.restart(sessionId, runId);
    work(sessionId, turn, stepAfter(newestCheckpoint(sessionId, runId)));
}
```

`answer` records the person's reply twice, and each record has its own reader.
The `TURN.ANSWER` event closes the question.
The message puts the reply into the conversation, where the model reads it in the next step.

A refused `start`, `resume` or `restart` throws, as the [state table](#what-each-method-does-in-each-state) says.

The loop runs the steps and picks the call for each:

```java
void work(String sessionId, TurnStatus turn, Step step) {
    try {
        while (true) {
            Outcome outcome = step.run();                    // call the model, run the tools
            List<SessionEvent> events = outcome.events();    // the messages and the checkpoint
            if (outcome.needsAPerson()) {
                turns.park(sessionId, turn, outcome.question(), (current, next) -> events);
                return;
            }
            if (outcome.isLast()) {
                turns.end(sessionId, turn, StopReason.END_TURN, (current, next) -> events);
                return;
            }
            turns.append(sessionId, turn, events);
            step = outcome.nextStep();
        }
    }
    catch (TurnNoLongerRunsException ex) {
        // the turn was ended from outside, or a restart replaced it: stop here.
        // The step that was refused is not in the log
    }
    catch (RuntimeException ex) {
        try {
            turns.end(sessionId, turn, StopReason.ERROR);
        }
        catch (TurnNoLongerRunsException ended) {
            // as above
        }
        throw ex;
    }
}
```

The newest checkpoint is one indexed read.
A session can hold many runs, so the harness takes the checkpoint only when it belongs to its run:

```java
SessionEvent newestCheckpoint(String sessionId, String runId) {
    List<SessionEvent> newest = sessionService.getEvents(sessionId,
            EventFilter.builder().eventTypes(Set.of(CHECKPOINT)).lastN(1).build());
    boolean ofThisRun = !newest.isEmpty() && runId.equals(newest.get(0).getPayload().get("runId"));
    return ofThisRun ? newest.get(0) : null;
}
```

`Step`, `Outcome`, `firstStep` and `stepAfter` stand for what your harness does.
`stepAfter` returns the first step when the run has no checkpoint yet.

### What the log holds

A run with three steps.
The second step asks the person a question, and the third step runs after the answer.
Each block is one append:

```text
TURN.STATUS         RUNNING run-1                          start
MESSAGE             user: Book me a flight to Sofia

MESSAGE             assistant: calls searchFlights         append, step 1
MESSAGE             tool: three flights
HARNESS.CHECKPOINT  step 1

MESSAGE             assistant: Book LH1702 for 240 EUR?    park, step 2
HARNESS.CHECKPOINT  step 2
TURN.QUESTION       approval
TURN.STATUS         IDLE run-1 REQUIRES_ACTION

TURN.ANSWER         yes                                    resume
TURN.STATUS         RUNNING run-1
MESSAGE             user: yes

MESSAGE             assistant: calls bookFlight            end, step 3
MESSAGE             tool: booked
MESSAGE             assistant: Your flight is booked.
HARNESS.CHECKPOINT  step 3
TURN.STATUS         IDLE run-1 END_TURN
```

Everything a turn wrote sits between the status event that started it and the one that ended it.
Only the message events reach the next prompt.

### Rules to follow

- **One step, one call.** A reply with tool calls and the results of those calls go into the same `append`. Written apart, a refused second call leaves tool calls without results in the conversation.
- **The checkpoint travels with its messages.** Do not write it in an append of its own.
- **Name the run in the checkpoint.** A session can hold many runs. With the run id in the payload, a retry does not go on from the checkpoint of another run.
- **A step that was not written runs again.** A retry goes on after the newest checkpoint. A step that the dead attempt started but did not write is done a second time, with its tool calls. Make such tools safe to repeat.
- **Stop on `TurnNoLongerRunsException`.** Someone ended the turn, or a restart replaced it. The refused step is not in the log, and the harness does not write it another way.
- **Check before a costly step.** `append` tells of a stop only after the work of the step is done. Before a long model call or a tool with side effects, ask `turns.status(sessionId).stillRuns(turn)`.
- **A retry of a parked run has nothing to do.** `restart` throws `TurnParkedException`: the run waits for a person, and `answer` goes on with it. Catch the exception and drop the retry.
- **A retry of a finished run starts it again.** See [a run that already finished](#a-run-that-already-finished).
- **Write the messages in one place.** A harness that writes its steps itself does not call the model through the Spring AI session advisors on the same session. They store the messages too, and every message would be in the log twice.

## What it does not do

- **No guard on the log.** An append through the `SessionService` never needs a running turn. A harness that does not call `start` still appends its messages, also while another turn runs. So the turn status protects a session only when every harness that writes to it runs its turns through the turn service. A harness that wants its own appends guarded uses [`append`](#appending-within-a-turn).
- **No lease.** A turn whose harness died stays `RUNNING` until someone calls `stop`, which ends it, or until its run is [started again](#starting-a-run-again). A later version can add a lease that lets another run take over a turn that ran too long.
- **One answer per question.** The answer decides every tool call of the question at once. An application that collects decisions one by one holds them until it has all.
- **The harness does not stop by itself.** `stop` changes the status. The harness that runs the turn learns of it when it reads the status, between two model calls for example, or when its own `append` or `end` throws `TurnNoLongerRunsException`. Check with `turns.status(sessionId).stillRuns(turn)`. The [`ChatClient` binding](chat-client.md#stopping-a-running-call) does this check for you.
- **No transaction around it.** Run the turn service outside a surrounding transaction. Inside one with repeatable read isolation, the version read does not see what another writer committed, and every attempt fails.

## Upgrading from 0.11.0

0.12.0 renames the stop from outside, which 0.11.0 called an interrupt:

| 0.11.0 | 0.12.0 |
|---|---|
| `TurnService#interrupt` | `TurnService#stop` |
| `StopReason.INTERRUPTED` | `StopReason.STOPPED` |
| `TurnEventTypes.INTERRUPT`, the `TURN.INTERRUPT` event | `TurnEventTypes.STOP`, the `TURN.STOP` event |
| `SessionStatusEvents#interrupt` | `SessionStatusEvents#stop` |
| `TurnInterruptAdvisor` | `TurnStopAdvisor` |
| `TurnInterruptedException` | `TurnStoppedException` |
| `TurnAdvisors.Builder#interruptible` | `TurnAdvisors.Builder#stoppable` |

The log stores these names, and neither version reads the other's.
0.12.0 fails on a session whose last turn 0.11.0 ended with `INTERRUPTED`, and 0.11.0 fails on one that 0.12.0 ended with `STOPPED`.
So do not run the two versions on the same sessions.
