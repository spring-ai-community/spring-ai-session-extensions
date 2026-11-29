/*
 * Copyright 2023-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springaicommunity.session.turn;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/**
 * The turns of a session: starts, ends, interrupts, parks and resumes them, and reads
 * their status. Every harness runs its turns through the same methods, so a turn started
 * on one instance can be interrupted from another, and two harnesses never run one
 * session at once.
 * <p>
 * The service keeps no state of its own, so one instance may be kept or a new one created
 * for every call. The status is a projection of the session's log, the newest
 * {@link TurnEventTypes#STATUS} event, and every transition is a version-checked append
 * through the {@link SessionService}: the version and the newest status are read, the
 * events are written against that version, and a write another append overtook is
 * re-evaluated after a fresh read, five times in all, and then given up with an
 * {@link IllegalStateException}. A decorated service, an authorizing one for example,
 * guards these reads and writes like any other. <pre>{@code
 * TurnService turns = new TurnService(sessionService);
 * TurnStatus turn = turns.start(sessionId, runId);
 * // ... run the turn
 * turns.end(sessionId, turn, StopReason.END_TURN);
 * }</pre>
 * <p>
 * A turn is identified by the status that {@link #start}, {@link #restart} or
 * {@link #resume} returned for it, not by its run id: {@link #end} and {@link #park} take
 * that status. A run id may repeat, a run may hold successive turns of a session, so only
 * the status tells one turn from a later one under the same run id.
 * <p>
 * A harness that records its own work in the log, the last messages of a turn or a
 * checkpoint to resume from, hands {@link #start}, {@link #restart}, {@link #end},
 * {@link #park} and {@link #resume} a {@link TurnEventContributor}. Its events are
 * written in the same append as the status events, so a crash never leaves the status
 * without the work it goes with, or the work without its status. <pre>{@code
 * turns.end(sessionId, turn, StopReason.END_TURN,
 *         (current, next) -> List.of(lastReply, checkpoint));
 * }</pre>
 * <p>
 * Between the start and the end of a turn, {@link #append} writes the events of a step
 * only while the turn still runs, so a harness whose turn was ended from outside never
 * writes into the log of a later turn.
 * <p>
 * A run that is retried after its harness died during a turn calls {@link #restart}. It
 * replaces the dead turn with a new one, where {@link #start} would refuse the retry.
 *
 * @author Christian Tzolov
 * @since 0.11.0
 * @see TurnStatus
 * @see TurnEventContributor
 */
public final class TurnService {

	private static final int ATTEMPTS = 5;

	/**
	 * The prefix of the types only the service writes, those of {@link TurnEventTypes}
	 * and the ones it may gain: a harness must not hand them in, through a contributor or
	 * through {@link #append}.
	 */
	private static final String TURN_EVENT_TYPE_PREFIX = "TURN.";

	private final SessionService sessionService;

	/**
	 * Creates the turn service on the session service, whose log holds the status.
	 * @param sessionService the session service the turns run on
	 */
	public TurnService(SessionService sessionService) {
		Assert.notNull(sessionService, "sessionService must not be null");
		this.sessionService = sessionService;
	}

	/**
	 * Returns the turn status of the session: whether a turn runs on it, under which run
	 * id, and why the last one ended. A session without a {@link TurnEventTypes#STATUS}
	 * event, because no harness has run a turn on it yet or because it does not exist, is
	 * {@link TurnStatus#idle()}. One indexed read.
	 */
	public TurnStatus status(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		List<SessionEvent> newest = this.sessionService.getEvents(sessionId, SessionStatusEvents.NEWEST_STATUS);
		return newest.isEmpty() ? TurnStatus.idle() : TurnStatus.from(newest.get(newest.size() - 1));
	}

	/**
	 * Starts a turn on the session and returns the new status, {@code RUNNING} under the
	 * run id. The write is version-checked, so when two harnesses start a turn at the
	 * same time exactly one of them succeeds.
	 * <p>
	 * A session on which a turn already runs is busy. The call throws
	 * {@link TurnInProgressException} with the run id of that turn; nothing is written
	 * and nothing is queued. The caller decides what a busy session means for it: fail,
	 * retry later, or {@link #interrupt} the running turn and start again. <pre>{@code
	 * try {
	 *     TurnStatus turn = turns.start(sessionId, runId);
	 * }
	 * catch (TurnInProgressException ex) {
	 *     // a turn runs under ex.getRunId()
	 * }
	 * }</pre>
	 * <p>
	 * The turn runs until {@link #end} or {@link #interrupt} ends it, however long that
	 * takes. A harness that dies in between leaves the session busy until someone
	 * interrupts it, or until its run is started again with {@link #restart}.
	 * <p>
	 * Starting a turn is optional. A harness that never calls this method leaves the
	 * session idle and appends events freely: an append never requires a running turn.
	 * @param sessionId the session
	 * @param runId the harness's run, recorded with the turn. The session does not
	 * interpret it: one run may hold a turn in each of several sessions, and successive
	 * turns in one. When {@code null} or blank a random UUID is generated; the returned
	 * status carries it.
	 * @return the new status, {@code RUNNING} under the effective run id
	 * @throws TurnInProgressException if a turn runs on the session
	 * @throws TurnParkedException if the session is parked on a question; {@link #resume}
	 * answers it and starts the turn
	 * @throws IllegalStateException if the write kept losing to other appends; the
	 * session is left as it was and the call can be retried
	 * @throws IllegalArgumentException if the session does not exist
	 */
	public TurnStatus start(String sessionId, @Nullable String runId) {
		return start(sessionId, runId, TurnEventContributor.none());
	}

	/**
	 * Starts a turn on the session and appends the contributor's events with it. Works as
	 * {@link #start(String, String)}; the status event and the contributed events land in
	 * one append, the status event first.
	 * <p>
	 * The contributor sees the status the turn starts from, so a harness decides inside
	 * the write what the turn is, new work or the continuation of a turn that failed, and
	 * records it: <pre>{@code
	 * TurnStatus turn = turns.start(sessionId, runId, (current, next) -> {
	 *     // next carries the effective run id, also when the caller passed none
	 *     boolean continues = current.stopReason() == StopReason.ERROR
	 *             && Objects.equals(current.runId(), next.runId());
	 *     return List.of(attemptEvent(sessionId, next.eventId(), continues));
	 * });
	 * }</pre>
	 * @param sessionId the session
	 * @param runId the harness's run; {@code null} or blank for a fresh one
	 * @param contributor contributes the events to append with the status event
	 * @return the new status, {@code RUNNING} under the effective run id
	 * @throws TurnInProgressException if a turn runs on the session
	 * @throws TurnParkedException if the session is parked on a question
	 * @throws IllegalStateException if the write kept losing to other appends
	 * @throws IllegalArgumentException if the session does not exist, or a contributed
	 * event is one of the turn's own types or belongs to another session
	 * @since 0.12.0
	 */
	public TurnStatus start(String sessionId, @Nullable String runId, TurnEventContributor contributor) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.notNull(contributor, "contributor must not be null");
		String requestRunId = StringUtils.hasText(runId) ? runId : UUID.randomUUID().toString();
		return writeStatus(sessionId, (version, current) -> {
			String runningRunId = current.runningRunId();
			if (runningRunId != null) {
				throw new TurnInProgressException(sessionId, runningRunId);
			}
			if (current.isParked()) {
				// A new turn would leave the question open: the caller resumes instead
				throw new TurnParkedException(sessionId);
			}
			SessionEvent running = SessionStatusEvents.running(sessionId, requestRunId);
			TurnStatus next = TurnStatus.from(running);
			List<SessionEvent> events = opening(sessionId, contributor, current, next, running);
			return this.sessionService.appendEvents(sessionId, events, version) ? next : null;
		}, () -> "A turn could not be started on session '" + sessionId + "': the log kept changing");
	}

	/**
	 * Starts a turn for a run that is started again. Works as
	 * {@link #start(String, String)}, with one difference: a turn that already runs under
	 * the same run id does not refuse the call. The new turn replaces it.
	 * <p>
	 * Use it when a run is retried after its harness died during a turn: a queue
	 * redelivers the job, or a workflow engine repeats the activity. The dead turn is
	 * still recorded as {@code RUNNING}, so {@code start} refuses the retry with
	 * {@link TurnInProgressException}. <pre>{@code
	 * TurnStatus turn = turns.restart(sessionId, runId);
	 * }</pre>
	 * <p>
	 * What the call does depends on the session:
	 * <ul>
	 * <li>No turn runs: it starts a turn, as {@code start} does.</li>
	 * <li>A turn runs under the same run id: it ends that turn with
	 * {@link StopReason#SUPERSEDED} and starts the new one. Both status events land in
	 * one append, so no other writer gets between them.</li>
	 * <li>A turn runs under another run id: it throws
	 * {@link TurnInProgressException}.</li>
	 * <li>The session is parked on a question: it throws
	 * {@link TurnParkedException}.</li>
	 * </ul>
	 * <p>
	 * Three things to know:
	 * <ul>
	 * <li>The caller decides that the earlier attempt is dead. The service cannot tell a
	 * dead harness from a slow one. When a second request under the same run id is a
	 * duplicate that must be refused, call {@code start}.</li>
	 * <li>An earlier attempt that is still alive learns of it at its next write. Its
	 * {@link #append}, {@link #end} or {@link #park} throws
	 * {@link TurnNoLongerRunsException}, because its turn was replaced. It stops its work
	 * there and does not restart the run, or the two attempts would keep replacing each
	 * other. When two callers restart a run at the same moment, both calls succeed and
	 * the turn of the later one stays.</li>
	 * <li>The call does not look at how the last turn ended. A run whose turn already ran
	 * to its end is started again. A harness that must not repeat a finished run reads
	 * {@link #status} first.</li>
	 * </ul>
	 * @param sessionId the session
	 * @param runId the run that is started again; required
	 * @return the new status, {@code RUNNING} under the run id
	 * @throws TurnInProgressException if a turn runs on the session under another run id
	 * @throws TurnParkedException if the session is parked on a question; {@link #resume}
	 * answers it and starts the turn
	 * @throws IllegalStateException if the write kept losing to other appends; the
	 * session is left as it was and the call can be retried
	 * @throws IllegalArgumentException if the session does not exist
	 * @since 0.12.0
	 */
	public TurnStatus restart(String sessionId, String runId) {
		return restart(sessionId, runId, TurnEventContributor.none());
	}

	/**
	 * Starts a turn for a run that is started again and appends the contributor's events
	 * with it. Works as {@link #restart(String, String)}; the contributed events land in
	 * the same append, after the status events.
	 * <p>
	 * The contributor can tell whether a turn is replaced: {@code current} is
	 * {@code RUNNING} then, and idle otherwise. A harness can record this way that the
	 * new turn takes up the work of an attempt that died: <pre>{@code
	 * TurnStatus turn = turns.restart(sessionId, runId, (current, next) -> {
	 *     boolean replaces = current.isRunning();
	 *     return List.of(attemptEvent(sessionId, next.eventId(), replaces));
	 * });
	 * }</pre>
	 * @param sessionId the session
	 * @param runId the run that is started again; required
	 * @param contributor contributes the events to append after the status events
	 * @return the new status, {@code RUNNING} under the run id
	 * @throws TurnInProgressException if a turn runs on the session under another run id
	 * @throws TurnParkedException if the session is parked on a question
	 * @throws IllegalStateException if the write kept losing to other appends
	 * @throws IllegalArgumentException if the session does not exist, or a contributed
	 * event is one of the turn's own types or belongs to another session
	 * @since 0.12.0
	 */
	public TurnStatus restart(String sessionId, String runId, TurnEventContributor contributor) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.hasText(runId, "runId must not be null or empty: it names the turn a restart replaces");
		Assert.notNull(contributor, "contributor must not be null");
		return writeStatus(sessionId, (version, current) -> {
			String runningRunId = current.runningRunId();
			if (runningRunId != null && !runningRunId.equals(runId)) {
				throw new TurnInProgressException(sessionId, runningRunId);
			}
			if (current.isParked()) {
				// A parked session holds no turn to replace: the caller resumes instead
				throw new TurnParkedException(sessionId);
			}
			// The turn that is replaced gets its end, right before the new start. Built
			// first, so that the timestamps of the two events follow their order
			SessionEvent superseded = (runningRunId != null)
					? SessionStatusEvents.idle(sessionId, runId, StopReason.SUPERSEDED) : null;
			SessionEvent running = SessionStatusEvents.running(sessionId, runId);
			TurnStatus next = TurnStatus.from(running);
			List<SessionEvent> events = (superseded != null)
					? opening(sessionId, contributor, current, next, superseded, running)
					: opening(sessionId, contributor, current, next, running);
			return this.sessionService.appendEvents(sessionId, events, version) ? next : null;
		}, () -> "The run '" + runId + "' could not be restarted on session '" + sessionId
				+ "': the log kept changing");
	}

	/**
	 * Appends the events to the session, but only while the turn still runs. A harness
	 * that records its work step by step, the messages of a model round or a checkpoint
	 * for example, writes each step with this method: <pre>{@code
	 * TurnStatus turn = turns.start(sessionId, runId);
	 * try {
	 *     for (Step step : steps) {
	 *         turns.append(sessionId, turn, eventsOf(step));
	 *     }
	 *     turns.end(sessionId, turn, StopReason.END_TURN);
	 * }
	 * catch (TurnNoLongerRunsException ex) {
	 *     // the turn was ended from outside: stop the work
	 * }
	 * }</pre>
	 * <p>
	 * A turn can be ended from outside at any time, by an {@link #interrupt} for example,
	 * and a new turn can start on the session. A plain append through the
	 * {@link SessionService} does not notice this and writes the step into the new turn.
	 * Reading the status first does not help: the turn can end between the read and the
	 * append. This method checks the status and writes the events in one version-checked
	 * write, like {@link #end}.
	 * <p>
	 * When the turn no longer runs, nothing is written and the call throws
	 * {@link TurnNoLongerRunsException}. This holds also when a later turn runs under the
	 * same run id. The harness stops its work there. It learns of an interrupt at its
	 * next append, not during the step, so before a costly step it can read
	 * {@link #status} and ask {@link TurnStatus#stillRuns}.
	 * <p>
	 * The events of one call land together or not at all. Events that belong together, a
	 * model reply and the results of its tool calls for example, go in one call.
	 * <p>
	 * Calling this method is optional. A harness that does not need the check appends
	 * through the {@link SessionService} as before: an append never requires a running
	 * turn. The check costs two reads on top of the write.
	 * <p>
	 * Two things to know:
	 * <ul>
	 * <li>Repeating a call. After a failure with an unknown outcome, a store timeout for
	 * example, the events may already be in the log. A repeated call never writes them
	 * twice, but it fails: with an {@link IllegalArgumentException} while the turn runs,
	 * because the store refuses an id it already has, or with a
	 * {@link TurnNoLongerRunsException} when the turn was ended since. Neither failure
	 * says that the events are missing. A harness that must know looks for their ids in
	 * the log.</li>
	 * <li>Appends at the same time. All appends on a session compete for the same
	 * version. A write that loses is repeated, five times in all. With more than five
	 * appends at the same moment one of them can fail although the turn still runs. A
	 * harness with parallel steps collects their events and appends them in one
	 * call.</li>
	 * </ul>
	 * @param sessionId the session
	 * @param turn the turn: the status that {@link #start}, {@link #restart} or
	 * {@link #resume} returned
	 * @param events the events to append, oldest first. At least one, all of this
	 * session, and none of the turn service's own {@code TURN.*} types
	 * @throws TurnNoLongerRunsException if the turn no longer runs; nothing was written.
	 * It is an {@link IllegalStateException} that a retry cannot cure, so catch it first
	 * @throws IllegalStateException if the write kept losing to other appends; nothing
	 * was written and the call can be repeated
	 * @throws IllegalArgumentException if the list is empty, or an event belongs to
	 * another session or has a {@code TURN.*} type. Also when the store refuses an event:
	 * an id that is already in the log or twice in the list, or a system message the
	 * service does not allow
	 * @since 0.12.0
	 */
	public void append(String sessionId, TurnStatus turn, List<SessionEvent> events) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		String runId = runIdOf(turn);
		Assert.notEmpty(events, "events must not be null or empty");
		// A copy first, so that what was checked is what is written
		List<SessionEvent> checked = checkHarnessEvents(sessionId, new ArrayList<>(events), "Event");
		writeStatus(sessionId, (version, current) -> {
			if (!current.stillRuns(turn)) {
				throw new TurnNoLongerRunsException(sessionId, turn, current);
			}
			return this.sessionService.appendEvents(sessionId, checked, version) ? current : null;
		}, () -> "The events of the turn of session '" + sessionId + "' under run '" + runId
				+ "' could not be appended: the log kept changing");
	}

	/**
	 * Ends the turn with the given reason and returns the new status.
	 * <p>
	 * Only the holder of the turn can end it. When the turn no longer runs, nothing is
	 * written and {@link TurnNoLongerRunsException} is thrown: another writer ended the
	 * turn first, an {@link #interrupt} for example, and that end stands. This holds also
	 * when a later turn runs under the same run id: a late end never ends a later turn. A
	 * harness calls this method when its turn is over, and catches the exception to learn
	 * that the turn was ended from outside: <pre>{@code
	 * try {
	 *     turns.end(sessionId, turn, StopReason.END_TURN);
	 * }
	 * catch (TurnNoLongerRunsException ex) {
	 *     // another writer ended the turn first; ex.getStatus() says how it stands now
	 * }
	 * }</pre>
	 * @param sessionId the session
	 * @param turn the turn: the status that {@link #start}, {@link #restart} or
	 * {@link #resume} returned
	 * @param stopReason why the turn ends: {@link StopReason#END_TURN} when the model
	 * answered, {@link StopReason#ERROR} when the call failed,
	 * {@link StopReason#CANCELLED} when the client stopped listening. Not
	 * {@link StopReason#REQUIRES_ACTION}, {@link StopReason#INTERRUPTED} or
	 * {@link StopReason#SUPERSEDED}: those are written by {@link #park},
	 * {@link #interrupt} and {@link #restart}, with the event that goes with them
	 * @return the new status: {@code IDLE} with this reason
	 * @throws TurnNoLongerRunsException if the turn no longer runs; this call writes
	 * nothing. It is an {@link IllegalStateException} that a retry cannot cure, so catch
	 * it before that type
	 * @throws IllegalStateException if the write kept losing to other appends; the turn
	 * still runs, so the harness retries the call or leaves the turn to an
	 * {@link #interrupt}
	 * @throws IllegalArgumentException if the stop reason is one that {@link #park},
	 * {@link #interrupt} or {@link #restart} writes, whether the turn still runs or not;
	 * nothing is written
	 */
	public TurnStatus end(String sessionId, TurnStatus turn, StopReason stopReason) {
		return end(sessionId, turn, stopReason, TurnEventContributor.none());
	}

	/**
	 * Ends the turn and appends the contributor's events with its end. Works as
	 * {@link #end(String, TurnStatus, StopReason)}; the contributed events and the status
	 * event land in one append, the status event last. A harness writes the last messages
	 * of the turn and the result of its run this way, so the turn never ends without
	 * them, and they are never in the log of a turn that still runs.
	 * <p>
	 * When the turn no longer runs, the contributor is not called and
	 * {@link TurnNoLongerRunsException} is thrown, as without a contributor: the work of
	 * a turn that another writer ended is not recorded, and the caller learns of it.
	 * <pre>{@code
	 * try {
	 *     turns.end(sessionId, turn, StopReason.END_TURN, (current, next) -> List.of(lastReply, checkpoint));
	 * }
	 * catch (TurnNoLongerRunsException ex) {
	 *     // the turn was ended from outside: lastReply and checkpoint are not in the log
	 * }
	 * }</pre>
	 * @param sessionId the session
	 * @param turn the turn: the status that {@link #start}, {@link #restart} or
	 * {@link #resume} returned
	 * @param stopReason why the turn ends
	 * @param contributor contributes the events to append before the status event
	 * @return the new status: {@code IDLE} with this reason
	 * @throws TurnNoLongerRunsException if the turn no longer runs; this call writes
	 * nothing
	 * @throws IllegalStateException if the write kept losing to other appends
	 * @throws IllegalArgumentException if the stop reason is one that {@link #park},
	 * {@link #interrupt} or {@link #restart} writes, or if a contributed event is one of
	 * the turn's own types or belongs to another session
	 * @since 0.12.0
	 */
	public TurnStatus end(String sessionId, TurnStatus turn, StopReason stopReason, TurnEventContributor contributor) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		String runId = runIdOf(turn);
		Assert.notNull(stopReason, "stopReason must not be null");
		Assert.notNull(contributor, "contributor must not be null");
		// Each of these reasons promises an event that only its own method writes
		Assert.isTrue(stopReason != StopReason.REQUIRES_ACTION,
				"A turn does not end with REQUIRES_ACTION: park it instead, which records the question it waits on. "
						+ "Without the question the session could neither start nor resume");
		Assert.isTrue(stopReason != StopReason.INTERRUPTED,
				"A turn does not end with INTERRUPTED: interrupt it instead, which records the request");
		Assert.isTrue(stopReason != StopReason.SUPERSEDED,
				"A turn does not end with SUPERSEDED: restart its run instead, which starts the turn that replaces it");
		return writeStatus(sessionId, (version, current) -> {
			if (!current.stillRuns(turn)) {
				throw new TurnNoLongerRunsException(sessionId, turn, current);
			}
			SessionEvent idle = SessionStatusEvents.idle(sessionId, runId, stopReason);
			TurnStatus next = TurnStatus.from(idle);
			List<SessionEvent> events = closing(sessionId, contributor, current, next, idle);
			return this.sessionService.appendEvents(sessionId, events, version) ? next : null;
		}, () -> "The turn of session '" + sessionId + "' under run '" + runId
				+ "' could not be ended: the log kept changing");
	}

	/**
	 * Asks the turn that runs on the session to stop, and ends it. Appends an
	 * {@link TurnEventTypes#INTERRUPT} event that records the request and, when a turn
	 * runs, a {@link TurnEventTypes#STATUS} event that ends it with
	 * {@link StopReason#INTERRUPTED}, both in one append so that the request and the
	 * transition land together. When no turn runs only the request is recorded.
	 * <p>
	 * Callable from anywhere: a UI's stop button, another instance, a scheduler. The
	 * status moves to {@code IDLE} at once, so the next {@link #start} on the session
	 * succeeds. This is also how a session is freed whose harness died during a turn. The
	 * harness that runs the turn does not stop by itself, though: it learns of the
	 * interrupt when it reads the status inside its loop, or when its own {@link #end}
	 * throws {@link TurnNoLongerRunsException}, because the interrupt stands.
	 * <p>
	 * A parked session has no turn to stop. The request is recorded and the pause stays
	 * as it is: the question remains open, and the session resumes with an answer, not
	 * with a start. A harness that wants the question closed resumes it with an answer
	 * that says the person moved on.
	 * @param sessionId the session
	 * @param reason why the turn is to stop, recorded with the request; may be
	 * {@code null}
	 * @return the status after the call: {@code IDLE} with {@link StopReason#INTERRUPTED}
	 * when a turn was ended, otherwise the status as it stands
	 * @throws IllegalStateException if the write kept losing to other appends; nothing
	 * was written and the call can be retried
	 * @throws IllegalArgumentException if the session does not exist
	 */
	public TurnStatus interrupt(String sessionId, @Nullable String reason) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		return writeStatus(sessionId, (version, current) -> {
			List<SessionEvent> events = new ArrayList<>(2);
			events.add(SessionStatusEvents.interrupt(sessionId, reason));
			SessionEvent idle = null;
			String runningRunId = current.runningRunId();
			if (runningRunId != null) {
				idle = SessionStatusEvents.idle(sessionId, runningRunId, StopReason.INTERRUPTED);
				events.add(idle);
			}
			if (!this.sessionService.appendEvents(sessionId, events, version)) {
				return null;
			}
			return (idle != null) ? TurnStatus.from(idle) : current;
		}, () -> "Session '" + sessionId + "' could not be interrupted: the log kept changing");
	}

	/**
	 * Parks the turn on a question and returns the new status, {@code IDLE} with
	 * {@link StopReason#REQUIRES_ACTION}. The turn stops to wait for an answer from
	 * outside: a person's decision on a tool call, for example. Two events land in one
	 * append: a {@link TurnEventTypes#QUESTION} event with the question, and the status
	 * event that ends the turn. The status says only that the session is parked; the
	 * question says what it is about, the reply with the tool calls for example, in its
	 * payload. A parked session holds no turn while the answer takes its time;
	 * {@link #resume} starts the turn again.
	 * <p>
	 * Keyed by the turn, like {@link #end}: when the turn no longer runs, nothing is
	 * written and {@link TurnNoLongerRunsException} is thrown, so the caller learns that
	 * the question was not recorded.
	 * @param sessionId the session
	 * @param turn the turn: the status that {@link #start}, {@link #restart} or
	 * {@link #resume} returned
	 * @param question what the turn waits on
	 * @return the new status: parked
	 * @throws TurnNoLongerRunsException if the turn no longer runs; this call writes
	 * nothing. It is an {@link IllegalStateException} that a retry cannot cure, so catch
	 * it before that type
	 * @throws IllegalStateException if the write kept losing to other appends; the turn
	 * still runs
	 */
	public TurnStatus park(String sessionId, TurnStatus turn, Question question) {
		return park(sessionId, turn, question, TurnEventContributor.none());
	}

	/**
	 * Parks the turn on a question and appends the contributor's events with it. Works as
	 * {@link #park(String, TurnStatus, Question)}; the contributed events, the question
	 * event and the status event land in one append, in that order. A harness writes the
	 * state it resumes from this way, so a question is never in the log without it.
	 * <p>
	 * When the turn no longer runs, the contributor is not called and
	 * {@link TurnNoLongerRunsException} is thrown, as without a contributor.
	 * @param sessionId the session
	 * @param turn the turn: the status that {@link #start}, {@link #restart} or
	 * {@link #resume} returned
	 * @param question what the turn waits on
	 * @param contributor contributes the events to append before the question event
	 * @return the new status: parked
	 * @throws TurnNoLongerRunsException if the turn no longer runs; this call writes
	 * nothing
	 * @throws IllegalStateException if the write kept losing to other appends
	 * @throws IllegalArgumentException if a contributed event is one of the turn's own
	 * types or belongs to another session
	 * @since 0.12.0
	 */
	public TurnStatus park(String sessionId, TurnStatus turn, Question question, TurnEventContributor contributor) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		String runId = runIdOf(turn);
		Assert.notNull(question, "question must not be null");
		Assert.notNull(contributor, "contributor must not be null");
		return writeStatus(sessionId, (version, current) -> {
			if (!current.stillRuns(turn)) {
				throw new TurnNoLongerRunsException(sessionId, turn, current);
			}
			SessionEvent asked = QuestionEvents.ask(sessionId, question);
			SessionEvent idle = SessionStatusEvents.idle(sessionId, runId, StopReason.REQUIRES_ACTION);
			TurnStatus next = TurnStatus.from(idle);
			List<SessionEvent> events = closing(sessionId, contributor, current, next, asked, idle);
			return this.sessionService.appendEvents(sessionId, events, version) ? next : null;
		}, () -> "The turn of session '" + sessionId + "' under run '" + runId
				+ "' could not be parked: the log kept changing");
	}

	/**
	 * Returns the question the session waits on: the newest
	 * {@link TurnEventTypes#QUESTION} event when no {@link TurnEventTypes#ANSWER} event
	 * follows it, or {@code null} when every question has its answer. Read it with
	 * {@link Question#from}. A parked session ({@link TurnStatus#isParked()}) has one,
	 * and {@link #resume} answers it. One indexed read.
	 */
	public @Nullable SessionEvent pendingQuestion(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		return QuestionEvents.pending(this.sessionService.getEvents(sessionId, QuestionEvents.QUESTIONS_AND_ANSWERS));
	}

	/**
	 * Resumes a parked session with the answer to its question and returns the new
	 * status, {@code RUNNING} under the run id. Two events land in one append: an
	 * {@link TurnEventTypes#ANSWER} event that points at the pending question and carries
	 * the answer, and the status event that starts the turn again. The run id follows the
	 * rule of {@link #start}: the caller's, or a fresh one. A run spans the pause when it
	 * passes the id it parked under.
	 * <p>
	 * Only a parked session resumes. A session that runs a turn, because another resume
	 * landed first, is busy: {@link TurnInProgressException}, since the question already
	 * has its answer and there is nothing left to resume. A session that is idle for
	 * another reason, or parked without an open question, cannot resume:
	 * {@link IllegalStateException}. Nothing is written in either case, so the same
	 * answer sent twice resumes once, and the tools it allows run once.
	 * @param sessionId the session
	 * @param runId the run the resumed turn runs under; {@code null} for a fresh one
	 * @param answer the answer, stored as JSON; {@code null} for an acknowledgement
	 * @return the status after the call: {@code RUNNING} under the effective run id
	 * @throws TurnInProgressException if a turn runs on the session
	 * @throws IllegalStateException if the session is not parked or has no open question,
	 * or if the write kept losing to other appends
	 */
	public TurnStatus resume(String sessionId, @Nullable String runId, @Nullable Object answer) {
		return resume(sessionId, runId, null, answer);
	}

	/**
	 * Resumes a parked session with the answer to the question the caller read, and
	 * returns the new status. Works as {@link #resume(String, String, Object)}, and
	 * refuses when the pending question is no longer the one the caller read: another
	 * caller answered it, and the turn parked again on a new question. The check runs
	 * inside the version-checked write, so an answer meant for one question never answers
	 * another.
	 * @param sessionId the session
	 * @param runId the run the resumed turn runs under; {@code null} for a fresh one
	 * @param questionEventId the event id of the question the answer is for; {@code null}
	 * for whatever question is pending
	 * @param answer the answer, stored as JSON; {@code null} for an acknowledgement
	 * @return the status after the call: {@code RUNNING} under the effective run id
	 * @throws TurnInProgressException if a turn runs on the session
	 * @throws IllegalStateException if the session is not parked, has no open question,
	 * or its open question is not the given one, or if the write kept losing to other
	 * appends
	 */
	public TurnStatus resume(String sessionId, @Nullable String runId, @Nullable String questionEventId,
			@Nullable Object answer) {
		return resume(sessionId, runId, questionEventId, answer, TurnEventContributor.none());
	}

	/**
	 * Resumes a parked session and appends the contributor's events with it. Works as
	 * {@link #resume(String, String, String, Object)}; the answer event, the status event
	 * and the contributed events land in one append, in that order.
	 * <p>
	 * The contributor is called only when the session is parked on the question, and an
	 * exception it throws refuses the resume before anything is written. A harness
	 * enforces rules of its own this way, that only the run that parked may resume for
	 * example.
	 * @param sessionId the session
	 * @param runId the run the resumed turn runs under; {@code null} for a fresh one
	 * @param questionEventId the event id of the question the answer is for; {@code null}
	 * for whatever question is pending
	 * @param answer the answer, stored as JSON; {@code null} for an acknowledgement
	 * @param contributor contributes the events to append after the status event
	 * @return the status after the call: {@code RUNNING} under the effective run id
	 * @throws TurnInProgressException if a turn runs on the session
	 * @throws IllegalStateException if the session is not parked, has no open question,
	 * or its open question is not the given one, or if the write kept losing to other
	 * appends
	 * @throws IllegalArgumentException if a contributed event is one of the turn's own
	 * types or belongs to another session, or if the answer is a contributor, which
	 * belongs in the last argument
	 * @since 0.12.0
	 */
	public TurnStatus resume(String sessionId, @Nullable String runId, @Nullable String questionEventId,
			@Nullable Object answer, TurnEventContributor contributor) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.notNull(contributor, "contributor must not be null");
		// The shorter forms end in the answer, an Object, so they accept a contributor
		// held in a variable without complaint
		Assert.isTrue(!(answer instanceof TurnEventContributor),
				"answer is a TurnEventContributor: only resume(sessionId, runId, questionEventId, answer, "
						+ "contributor) takes one, with a null questionEventId for whatever question is pending");
		String requestRunId = StringUtils.hasText(runId) ? runId : UUID.randomUUID().toString();
		return writeStatus(sessionId, (version, current) -> {
			String runningRunId = current.runningRunId();
			if (runningRunId != null) {
				throw new TurnInProgressException(sessionId, runningRunId);
			}
			if (!current.isParked()) {
				throw new IllegalStateException("Session '" + sessionId + "' is not parked on a question; it is "
						+ current.status() + ((current.stopReason() != null) ? " with " + current.stopReason() : ""));
			}
			SessionEvent pending = pendingQuestion(sessionId);
			if (pending == null) {
				throw new IllegalStateException(
						"Session '" + sessionId + "' is parked but has no open question to answer");
			}
			if (questionEventId != null && !questionEventId.equals(pending.getId())) {
				throw new IllegalStateException("The question '" + questionEventId + "' of session '" + sessionId
						+ "' already has an answer; the open question is '" + pending.getId() + "'");
			}
			SessionEvent answered = QuestionEvents.answer(sessionId, pending.getId(), answer);
			SessionEvent running = SessionStatusEvents.running(sessionId, requestRunId);
			TurnStatus next = TurnStatus.from(running);
			List<SessionEvent> events = opening(sessionId, contributor, current, next, answered, running);
			return this.sessionService.appendEvents(sessionId, events, version) ? next : null;
		}, () -> "Session '" + sessionId + "' could not be resumed: the log kept changing");
	}

	/**
	 * The run id of a turn handed to {@link #append}, {@link #end} or {@link #park}.
	 * @throws IllegalArgumentException if the status is not one that {@link #start},
	 * {@link #restart} or {@link #resume} returned
	 */
	private static String runIdOf(TurnStatus turn) {
		Assert.notNull(turn, "turn must not be null");
		String runId = turn.runId();
		Assert.isTrue(turn.isRunning() && turn.eventId() != null && runId != null,
				"turn must be the RUNNING status that start, restart or resume returned");
		return runId;
	}

	/**
	 * The events of a transition that starts a turn: the service's own first, then the
	 * contributed ones.
	 */
	private static List<SessionEvent> opening(String sessionId, TurnEventContributor contributor, TurnStatus current,
			TurnStatus next, SessionEvent... own) {
		List<SessionEvent> events = new ArrayList<>(List.of(own));
		events.addAll(contributed(sessionId, contributor, current, next));
		return events;
	}

	/**
	 * The events of a transition that ends a turn: the contributed ones first, then the
	 * service's own, so the status event is the last event of the turn.
	 */
	private static List<SessionEvent> closing(String sessionId, TurnEventContributor contributor, TurnStatus current,
			TurnStatus next, SessionEvent... own) {
		List<SessionEvent> events = new ArrayList<>(contributed(sessionId, contributor, current, next));
		events.addAll(List.of(own));
		return events;
	}

	/**
	 * Calls the contributor for one attempt and checks what it returns, before anything
	 * is written.
	 * @throws IllegalArgumentException if an event is one of the turn's own types or
	 * belongs to another session
	 */
	private static List<SessionEvent> contributed(String sessionId, TurnEventContributor contributor,
			TurnStatus current, TurnStatus next) {
		List<SessionEvent> events = contributor.contribute(current, next);
		Assert.notNull(events, "the contributor must not return null");
		return checkHarnessEvents(sessionId, events, "Contributed event");
	}

	/**
	 * Checks the events a harness hands in for a write, before anything is written.
	 * @param what how the messages name an event: where it came from
	 * @throws IllegalArgumentException if an event is one of the turn's own types or
	 * belongs to another session
	 */
	private static List<SessionEvent> checkHarnessEvents(String sessionId, List<SessionEvent> events, String what) {
		for (SessionEvent event : events) {
			Assert.notNull(event, () -> what + "s must not be null");
			Assert.isTrue(sessionId.equals(event.getSessionId()), () -> what + " '" + event.getId()
					+ "' belongs to session '" + event.getSessionId() + "', not to session '" + sessionId + "'");
			Assert.isTrue(!event.getType().name().startsWith(TURN_EVENT_TYPE_PREFIX),
					() -> what + " '" + event.getId() + "' is a " + event.getType().name()
							+ " event: only the turn service writes " + TURN_EVENT_TYPE_PREFIX + "* events");
		}
		return events;
	}

	/**
	 * Runs one write of a turn as the class description says: reads the log's version,
	 * then the status, and hands both to the attempt, which decides and writes against
	 * that version. An attempt that returns {@code null} lost the write to another append
	 * and is repeated after a fresh read. Every attempt costs two reads and one write, so
	 * the retries are spaced by the store's latency without a pause of their own.
	 * @param attempt given the version and the status as read; returns the status after
	 * the attempt, the one it wrote or, for a write that leaves the status as it is, the
	 * one it read, or {@code null} when its write was refused
	 * @param failure the message of the exception thrown when every attempt lost
	 */
	private TurnStatus writeStatus(String sessionId, BiFunction<Long, TurnStatus, @Nullable TurnStatus> attempt,
			Supplier<String> failure) {
		for (int i = 1;; i++) {
			long version = this.sessionService.getEventVersion(sessionId);
			TurnStatus current = status(sessionId);
			TurnStatus result = attempt.apply(version, current);
			if (result != null) {
				return result;
			}
			if (i == ATTEMPTS) {
				throw new IllegalStateException(failure.get());
			}
		}
	}

}
