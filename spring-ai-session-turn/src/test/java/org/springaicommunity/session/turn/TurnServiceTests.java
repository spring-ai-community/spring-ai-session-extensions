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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.CompactionBoundary;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * The turn status of a session as {@link SessionService} projects it from the log:
 * {@link TurnService#status}, {@link TurnService#start}, {@link TurnService#end} and
 * {@link TurnService#interrupt}, on a {@link DefaultSessionService}.
 *
 * @author Christian Tzolov
 */
class TurnServiceTests {

	private final InMemorySessionRepository store = InMemorySessionRepository.builder().build();

	private final ContendedRepository repository = new ContendedRepository(this.store);

	private final SessionService service = DefaultSessionService.builder().sessionRepository(this.repository).build();

	private final TurnService turns = new TurnService(this.service);

	/** An event type of a harness, as a contributor returns it. */
	private static final EventType CHECKPOINT = EventType.of("HARNESS.CHECKPOINT");

	private String sessionId;

	@BeforeEach
	void createSession() {
		this.sessionId = this.service.create(CreateSessionRequest.builder().build()).id();
	}

	@Test
	void freshSessionIsIdleWithoutAnEvent() {
		assertThat(this.turns.status(this.sessionId)).isEqualTo(TurnStatus.idle());
		assertThat(this.turns.status("no-such-session")).isEqualTo(TurnStatus.idle());
		assertThat(this.service.getEvents(this.sessionId)).isEmpty();
	}

	@Test
	void startRecordsRunningStatus() {
		TurnStatus started = this.turns.start(this.sessionId, "run-1");

		assertThat(started.status()).isEqualTo(SessionStatus.RUNNING);
		assertThat(started.runId()).isEqualTo("run-1");
		assertThat(started.stopReason()).isNull();
		assertThat(started.since()).isNotNull();
		assertThat(started.eventId()).isNotNull();
		assertThat(this.turns.status(this.sessionId)).isEqualTo(started);
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).singleElement().satisfies(event -> {
			assertThat(event.getType()).isEqualTo(TurnEventTypes.STATUS);
			assertThat(event.getId()).isEqualTo(started.eventId());
			assertThat(event.getTimestamp()).isEqualTo(started.since());
		});
		assertThat(this.service.getEvents(this.sessionId, EventFilter.active())).isEmpty();
		assertThat(this.repository.casWrites).hasValue(1);
	}

	@Test
	void startGeneratesARunIdWhenNoneIsGiven() {
		TurnStatus started = this.turns.start(this.sessionId, null);

		assertThat(started.runId()).isNotBlank();
		assertThat(this.turns.start(this.service.create(CreateSessionRequest.builder().build()).id(), " ").runId())
			.isNotBlank();
	}

	@Test
	void startWhileATurnRunsThrowsWithItsRunId() {
		this.turns.start(this.sessionId, "run-1");

		assertThatExceptionOfType(TurnInProgressException.class)
			.isThrownBy(() -> this.turns.start(this.sessionId, "run-2"))
			.withMessageContaining(this.sessionId)
			.withMessageContaining("run-1")
			.satisfies(ex -> {
				assertThat(ex.getSessionId()).isEqualTo(this.sessionId);
				assertThat(ex.getRunId()).isEqualTo("run-1");
			});
		assertThat(this.turns.status(this.sessionId).runId()).isEqualTo("run-1");
		assertThat(this.service.getEvents(this.sessionId)).hasSize(1);
	}

	@Test
	void startOnAMissingSessionIsRejected() {
		assertThatIllegalArgumentException().isThrownBy(() -> this.turns.start("no-such-session", "run-1"));
		assertThatIllegalArgumentException().isThrownBy(() -> this.turns.restart("no-such-session", "run-1"));
	}

	@Test
	void endByItsOwnerRecordsTheStopReason() {
		this.turns.start(this.sessionId, "run-1");

		TurnStatus ended = this.turns.end(this.sessionId, turn(this.sessionId, "run-1"), StopReason.END_TURN);

		assertThat(ended.status()).isEqualTo(SessionStatus.IDLE);
		assertThat(ended.runId()).isEqualTo("run-1");
		assertThat(ended.stopReason()).isEqualTo(StopReason.END_TURN);
		assertThat(this.turns.status(this.sessionId)).isEqualTo(ended);
		assertThat(this.service.getEvents(this.sessionId)).hasSize(2)
			.allMatch(event -> TurnEventTypes.STATUS.equals(event.getType()));
		// The next turn starts
		assertThat(this.turns.start(this.sessionId, "run-2").isRunning("run-2")).isTrue();
	}

	@Test
	void endByAnotherRunIdIsRefusedAndWritesNothing() {
		TurnStatus running = this.turns.start(this.sessionId, "run-1");

		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, turn(this.sessionId, "run-2"), StopReason.END_TURN))
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(running));

		assertThat(this.turns.status(this.sessionId)).isEqualTo(running);
		assertThat(this.service.getEvents(this.sessionId)).hasSize(1);
		assertThat(this.repository.casWrites).hasValue(1);
	}

	@Test
	void endAfterAnInterruptIsRefusedAndTheInterruptStands() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		TurnStatus interrupted = this.turns.interrupt(this.sessionId, "stop");

		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, turn, StopReason.END_TURN))
			.satisfies(ex -> {
				assertThat(ex.getTurn()).isEqualTo(turn);
				assertThat(ex.getStatus()).isEqualTo(interrupted);
			});

		assertThat(this.turns.status(this.sessionId).stopReason()).isEqualTo(StopReason.INTERRUPTED);
		assertThat(this.service.getEvents(this.sessionId)).hasSize(3);
	}

	@Test
	void endOnAnIdleSessionIsRefusedAndWritesNothing() {
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, turn(this.sessionId, "run-1"), StopReason.ERROR))
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(TurnStatus.idle()));
		assertThat(this.service.getEvents(this.sessionId)).isEmpty();
	}

	@Test
	void interruptWhileATurnRunsRecordsBothEventsUnderOneVersion() {
		this.turns.start(this.sessionId, "run-1");
		long version = this.service.getEventVersion(this.sessionId);

		TurnStatus status = this.turns.interrupt(this.sessionId, "user pressed stop");

		assertThat(status.status()).isEqualTo(SessionStatus.IDLE);
		assertThat(status.runId()).isEqualTo("run-1");
		assertThat(status.stopReason()).isEqualTo(StopReason.INTERRUPTED);
		assertThat(this.service.getEventVersion(this.sessionId)).isEqualTo(version + 1);
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).hasSize(3);
		assertThat(log.get(1).getType()).isEqualTo(TurnEventTypes.INTERRUPT);
		assertThat(SessionStatusEvents.reason(log.get(1))).isEqualTo("user pressed stop");
		assertThat(log.get(2).getType()).isEqualTo(TurnEventTypes.STATUS);
		assertThat(log.get(2).getId()).isEqualTo(status.eventId());
		assertThat(this.turns.status(this.sessionId)).isEqualTo(status);
	}

	@Test
	void interruptWhileIdleRecordsTheRequestOnly() {
		this.turns.start(this.sessionId, "run-1");
		TurnStatus ended = this.turns.end(this.sessionId, turn(this.sessionId, "run-1"), StopReason.END_TURN);

		TurnStatus status = this.turns.interrupt(this.sessionId, null);

		assertThat(status).isEqualTo(ended);
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).hasSize(3);
		assertThat(log.get(2).getType()).isEqualTo(TurnEventTypes.INTERRUPT);
		assertThat(log.get(2).getPayload()).isEmpty();
		assertThat(this.turns.status(this.sessionId)).isEqualTo(ended);
	}

	@Test
	void startThatLosesTheRaceRetriesAndWins() {
		// A message lands between the version read and the write: the first write is
		// refused, the second, after a new read, lands
		this.repository.onVersionRead(1, () -> this.store
			.appendEvent(SessionEvent.builder().sessionId(this.sessionId).message(new UserMessage("late")).build()));

		TurnStatus started = this.turns.start(this.sessionId, "run-1");

		assertThat(started.isRunning("run-1")).isTrue();
		assertThat(this.repository.casWrites).hasValue(2);
		assertThat(this.service.getEvents(this.sessionId)).hasSize(2);
		assertThat(this.turns.status(this.sessionId)).isEqualTo(started);
	}

	@Test
	void startThatLosesTheRaceToAnotherStartThrows() {
		// The other harness starts its turn between the version read and the write: the
		// write is refused, the new read sees the running turn
		this.repository.onVersionRead(1,
				() -> this.store.appendEvent(SessionStatusEvents.running(this.sessionId, "other")));

		assertThatExceptionOfType(TurnInProgressException.class)
			.isThrownBy(() -> this.turns.start(this.sessionId, "run-1"))
			.satisfies(ex -> assertThat(ex.getRunId()).isEqualTo("other"));
		assertThat(this.turns.status(this.sessionId).runId()).isEqualTo("other");
	}

	@Test
	void startThatKeepsLosingThrows() {
		// Message appends keep overtaking the write, none of them a turn: the busy
		// exception would lie, so the plain state exception is thrown like end's
		this.repository.onVersionRead(Integer.MAX_VALUE, () -> this.store
			.appendEvent(SessionEvent.builder().sessionId(this.sessionId).message(new UserMessage("late")).build()));

		assertThatIllegalStateException().isThrownBy(() -> this.turns.start(this.sessionId, "run-1"))
			.isNotInstanceOf(TurnInProgressException.class)
			.withMessageContaining("kept changing");
		assertThat(this.repository.casWrites).hasValue(5);
		assertThat(this.turns.status(this.sessionId)).isEqualTo(TurnStatus.idle());
		assertThat(this.service.getEvents(this.sessionId)).hasSize(5)
			.allMatch(event -> EventType.MESSAGE.equals(event.getType()));
	}

	@Test
	void startThatLosesFourTimesWinsOnTheFifth() {
		this.repository.onVersionRead(4, () -> this.store
			.appendEvent(SessionEvent.builder().sessionId(this.sessionId).message(new UserMessage("late")).build()));

		assertThat(this.turns.start(this.sessionId, "run-1").isRunning("run-1")).isTrue();
		assertThat(this.repository.casWrites).hasValue(5);
		assertThat(this.turns.status(this.sessionId).isRunning("run-1")).isTrue();
	}

	@Test
	void endThatKeepsLosingThrows() {
		this.turns.start(this.sessionId, "run-1");
		this.repository.onVersionRead(Integer.MAX_VALUE, () -> this.store
			.appendEvent(SessionEvent.builder().sessionId(this.sessionId).message(new UserMessage("late")).build()));

		assertThatIllegalStateException()
			.isThrownBy(() -> this.turns.end(this.sessionId, turn(this.sessionId, "run-1"), StopReason.END_TURN))
			.withMessageContaining("kept changing");
		assertThat(this.turns.status(this.sessionId).isRunning("run-1")).isTrue();
	}

	@Test
	void interruptThatLosesTheRaceToTheTurnsEndRecordsTheRequestOnly() {
		// The turn ends between the interrupt's read and its write: re-evaluated, the
		// interrupt finds no running turn and records the request alone
		this.turns.start(this.sessionId, "run-1");
		this.repository.onVersionRead(1,
				() -> this.store.appendEvent(SessionStatusEvents.idle(this.sessionId, "run-1", StopReason.END_TURN)));

		TurnStatus status = this.turns.interrupt(this.sessionId, "stop");

		assertThat(status.stopReason()).isEqualTo(StopReason.END_TURN);
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).extracting(SessionEvent::getType)
			.containsExactly(TurnEventTypes.STATUS, TurnEventTypes.STATUS, TurnEventTypes.INTERRUPT);
	}

	@Test
	void statusEventsAreNeverInTheActiveViewAndNeverCovered() {
		this.turns.start(this.sessionId, "run-1");
		this.service.appendMessage(this.sessionId, new UserMessage("q1"));
		this.service.appendMessage(this.sessionId, new AssistantMessage("a1"));
		this.turns.end(this.sessionId, turn(this.sessionId, "run-1"), StopReason.END_TURN);
		this.turns.start(this.sessionId, "run-2");
		this.service.appendMessage(this.sessionId, new UserMessage("q2"));
		this.service.appendMessage(this.sessionId, new AssistantMessage("a2"));
		this.turns.interrupt(this.sessionId, null);

		this.service.compact(this.sessionId, request -> true, WindowCompactionStrategy.builder().lastTurns(1).build());

		assertThat(this.service.getActiveMessages(this.sessionId)).extracting(Message::getText)
			.containsExactly("q2", "a2");
		assertThat(this.service.getEvents(this.sessionId, EventFilter.active()))
			.allMatch(event -> EventType.MESSAGE.equals(event.getType()));
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).filteredOn(event -> TurnEventTypes.STATUS.equals(event.getType())).hasSize(4);
		assertThat(log).filteredOn(event -> TurnEventTypes.INTERRUPT.equals(event.getType())).hasSize(1);
		CompactionBoundary boundary = CompactionBoundary.newest(log);
		assertThat(boundary).isNotNull();
		assertThat(boundary.coveredEventCount()).isEqualTo(2);
		List<String> statusIds = log.stream()
			.filter(event -> !EventType.MESSAGE.equals(event.getType()))
			.map(SessionEvent::getId)
			.toList();
		assertThat(boundary.pinnedEventIds()).doesNotContainAnyElementsOf(statusIds);
		assertThat(boundary.preservedEventIds()).doesNotContainAnyElementsOf(statusIds);
		// The status still reads after the compaction
		assertThat(this.turns.status(this.sessionId).stopReason()).isEqualTo(StopReason.INTERRUPTED);
	}

	@Test
	void lateEndNeverEndsALaterTurnUnderTheSameRunId() {
		TurnStatus first = this.turns.start(this.sessionId, "run-1");
		this.turns.interrupt(this.sessionId, "stop");
		TurnStatus second = this.turns.start(this.sessionId, "run-1");

		// The interrupted turn's harness ends its turn late
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, first, StopReason.END_TURN))
			.withMessageContaining("RUNNING, a later turn of the same run")
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(second));

		assertThat(this.turns.status(this.sessionId).stillRuns(second)).isTrue();
		assertThat(this.turns.status(this.sessionId).stillRuns(first)).isFalse();
		assertThat(this.turns.end(this.sessionId, second, StopReason.END_TURN).stopReason())
			.isEqualTo(StopReason.END_TURN);
	}

	@Test
	void lateParkNeverParksALaterTurnUnderTheSameRunId() {
		TurnStatus first = this.turns.start(this.sessionId, "run-1");
		this.turns.interrupt(this.sessionId, "stop");
		TurnStatus second = this.turns.start(this.sessionId, "run-1");

		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.park(this.sessionId, first, new Question("approval", "Ship it?")))
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(second));

		assertThat(this.turns.pendingQuestion(this.sessionId)).isNull();
		assertThat(this.turns.status(this.sessionId).stillRuns(second)).isTrue();
	}

	@Test
	void endTakesOnlyTheStatusOfAStartedTurn() {
		TurnStatus started = this.turns.start(this.sessionId, "run-1");
		TurnStatus ended = this.turns.end(this.sessionId, started, StopReason.END_TURN);

		// An idle status is not a turn
		assertThatThrownBy(() -> this.turns.end(this.sessionId, ended, StopReason.END_TURN))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> this.turns.end(this.sessionId, TurnStatus.idle(), StopReason.END_TURN))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void endRefusesTheReasonsThatParkAndInterruptWrite() {
		TurnStatus started = this.turns.start(this.sessionId, "run-1");

		// Parked without a question, the session could neither start nor resume
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.end(this.sessionId, started, StopReason.REQUIRES_ACTION))
			.withMessageContaining("park");
		// Interrupted without a request, the log would not say who asked
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.end(this.sessionId, started, StopReason.INTERRUPTED))
			.withMessageContaining("interrupt");
		// Superseded without the turn that replaces it, the session would be idle
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.end(this.sessionId, started, StopReason.SUPERSEDED))
			.withMessageContaining("restart");

		// The same with a contributor, which is not called
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.end(this.sessionId, started, StopReason.REQUIRES_ACTION, (current, next) -> {
				throw new AssertionError("the contributor must not be called");
			}));

		// Nothing was written: the turn still runs and ends as usual
		assertThat(this.repository.casWrites).hasValue(1);
		assertThat(this.turns.status(this.sessionId)).isEqualTo(started);
		assertThat(this.turns.end(this.sessionId, started, StopReason.CANCELLED).stopReason())
			.isEqualTo(StopReason.CANCELLED);
	}

	@Test
	void restartOnAnIdleSessionStartsATurnLikeStart() {
		TurnStatus started = this.turns.restart(this.sessionId, "run-1");

		assertThat(started.isRunning("run-1")).isTrue();
		assertThat(this.turns.status(this.sessionId)).isEqualTo(started);
		assertThat(statuses()).containsExactly("RUNNING");

		// Also when the run's earlier turn has ended: there is no turn to replace
		this.turns.end(this.sessionId, started, StopReason.ERROR);
		TurnStatus again = this.turns.restart(this.sessionId, "run-1");
		assertThat(statuses()).containsExactly("RUNNING", "IDLE ERROR", "RUNNING");
		assertThat(this.turns.status(this.sessionId)).isEqualTo(again);
	}

	@Test
	void restartReplacesTheTurnOfTheSameRunInOneAppend() {
		TurnStatus dead = this.turns.start(this.sessionId, "run-1");
		int writes = this.repository.casWrites.get();

		TurnStatus restarted = this.turns.restart(this.sessionId, "run-1");

		assertThat(this.repository.casWrites).hasValue(writes + 1);
		assertThat(restarted.isRunning("run-1")).isTrue();
		assertThat(restarted.eventId()).isNotEqualTo(dead.eventId());
		// The replaced turn has its end in the log, right before the new start
		assertThat(statuses()).containsExactly("RUNNING", "IDLE SUPERSEDED", "RUNNING");
		TurnStatus now = this.turns.status(this.sessionId);
		assertThat(now).isEqualTo(restarted);
		assertThat(now.stillRuns(dead)).isFalse();
		// Nobody asked the turn to stop, so no request is recorded
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).extracting(SessionEvent::getType).containsOnly(TurnEventTypes.STATUS);
		// The timestamps follow the order of the log: the end is not after the new start.
		// Best effort: two events built within one tick of the clock pass in any order
		assertThat(log.get(1).getTimestamp()).isBeforeOrEqualTo(log.get(2).getTimestamp());
	}

	@Test
	void theHolderOfAReplacedTurnCanNoLongerWrite() {
		TurnStatus slow = this.turns.start(this.sessionId, "run-1");
		TurnStatus restarted = this.turns.restart(this.sessionId, "run-1");
		int writes = this.repository.casWrites.get();

		// The earlier attempt was only slow, not dead: each of its writes is refused
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.append(this.sessionId, slow, List.of(message("late"))))
			.withMessageContaining("a later turn of the same run")
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(restarted));
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, slow, StopReason.END_TURN));
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.park(this.sessionId, slow, new Question("approval", "Ship it?")));

		assertThat(this.repository.casWrites).hasValue(writes);
		assertThat(this.service.getActiveMessages(this.sessionId)).isEmpty();
		assertThat(this.turns.status(this.sessionId)).isEqualTo(restarted);
	}

	@Test
	void restartUnderAnotherRunIdIsRefusedAndWritesNothing() {
		TurnStatus running = this.turns.start(this.sessionId, "run-1");

		assertThatExceptionOfType(TurnInProgressException.class)
			.isThrownBy(() -> this.turns.restart(this.sessionId, "run-2"))
			.satisfies(ex -> assertThat(ex.getRunId()).isEqualTo("run-1"));

		assertThat(this.turns.status(this.sessionId)).isEqualTo(running);
		assertThat(this.service.getEvents(this.sessionId)).hasSize(1);
	}

	@Test
	void restartOfAParkedSessionIsRefused() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		TurnStatus parked = this.turns.park(this.sessionId, turn, new Question("approval", "Ship it?"));

		// A parked session holds no turn to replace, also for the run that parked it
		assertThatExceptionOfType(TurnParkedException.class)
			.isThrownBy(() -> this.turns.restart(this.sessionId, "run-1"));

		assertThat(this.turns.status(this.sessionId)).isEqualTo(parked);
		assertThat(this.turns.pendingQuestion(this.sessionId)).isNotNull();
	}

	@Test
	void restartNeedsTheRunIdOfTheTurnItReplaces() {
		assertThatIllegalArgumentException().isThrownBy(() -> this.turns.restart(this.sessionId, " "))
			.withMessageContaining("runId");
		assertThat(this.service.getEvents(this.sessionId)).isEmpty();
	}

	@Test
	void restartAppendsTheContributedEventsAfterBothStatusEvents() {
		TurnStatus dead = this.turns.start(this.sessionId, "run-1");
		List<TurnStatus> seen = new ArrayList<>();

		TurnStatus restarted = this.turns.restart(this.sessionId, "run-1", (current, next) -> {
			seen.add(current);
			seen.add(next);
			return List.of(checkpoint(next.eventId()));
		});

		// The contributor saw the turn that is replaced and the one that replaces it
		assertThat(seen).containsExactly(dead, restarted);
		assertThat(this.repository.casWrites).hasValue(2);
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).extracting(SessionEvent::getType)
			.containsExactly(TurnEventTypes.STATUS, TurnEventTypes.STATUS, TurnEventTypes.STATUS, CHECKPOINT);
		assertThat(log.get(3).getPayload()).containsEntry("turn", restarted.eventId());
	}

	@Test
	void restartThatLosesTheRaceToTheTurnsEndStartsWithoutReplacingATurn() {
		this.turns.start(this.sessionId, "run-1");
		// The earlier attempt ends its turn after the restart read the status and before
		// it writes: the write is refused, and the new read finds no turn to replace
		this.repository.onWrite(1,
				() -> this.store.appendEvent(SessionStatusEvents.idle(this.sessionId, "run-1", StopReason.END_TURN)));

		TurnStatus restarted = this.turns.restart(this.sessionId, "run-1");

		assertThat(statuses()).containsExactly("RUNNING", "IDLE END_TURN", "RUNNING");
		assertThat(this.turns.status(this.sessionId)).isEqualTo(restarted);
	}

	@Test
	void restartThatLosesTheRaceToAnotherRunIsRefusedAndReplacesNothing() {
		this.turns.start(this.sessionId, "run-1");
		// After the restart read the dead turn and before it writes, the turn is
		// interrupted and another run starts: the write is refused, and the new read
		// finds a turn that is not the run's own
		this.repository.onWrite(1, () -> {
			this.store.appendEvent(SessionStatusEvents.idle(this.sessionId, "run-1", StopReason.INTERRUPTED));
			this.store.appendEvent(SessionStatusEvents.running(this.sessionId, "run-2"));
		});

		assertThatExceptionOfType(TurnInProgressException.class)
			.isThrownBy(() -> this.turns.restart(this.sessionId, "run-1"))
			.satisfies(ex -> assertThat(ex.getRunId()).isEqualTo("run-2"));

		assertThat(statuses()).containsExactly("RUNNING", "IDLE INTERRUPTED", "RUNNING");
		assertThat(this.turns.status(this.sessionId).isRunning("run-2")).isTrue();
	}

	@Test
	void appendWritesTheEventsOfARunningTurnInOneAppend() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		int writes = this.repository.casWrites.get();

		this.turns.append(this.sessionId, turn, List.of(message("a1"), checkpoint(turn.eventId())));

		assertThat(this.repository.casWrites).hasValue(writes + 1);
		// No status event is written: the turn goes on
		assertThat(this.service.getEvents(this.sessionId)).extracting(SessionEvent::getType)
			.containsExactly(TurnEventTypes.STATUS, EventType.MESSAGE, CHECKPOINT);
		assertThat(this.turns.status(this.sessionId)).isEqualTo(turn);
		assertThat(this.service.getActiveMessages(this.sessionId)).extracting(Message::getText).containsExactly("a1");
	}

	@Test
	void appendAfterAnInterruptIsRefusedAndWritesNothing() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		TurnStatus interrupted = this.turns.interrupt(this.sessionId, "stop");
		int writes = this.repository.casWrites.get();

		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.append(this.sessionId, turn, List.of(message("a1"))))
			.satisfies(ex -> {
				assertThat(ex.getTurn()).isEqualTo(turn);
				assertThat(ex.getStatus()).isEqualTo(interrupted);
			});

		assertThat(this.repository.casWrites).hasValue(writes);
		assertThat(this.service.getActiveMessages(this.sessionId)).isEmpty();
	}

	@Test
	void appendNeverWritesIntoALaterTurnUnderTheSameRunId() {
		TurnStatus first = this.turns.start(this.sessionId, "run-1");
		this.turns.interrupt(this.sessionId, "stop");
		TurnStatus second = this.turns.start(this.sessionId, "run-1");

		// The interrupted turn's harness finishes its step late
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.append(this.sessionId, first, List.of(message("late"))))
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(second));

		this.turns.append(this.sessionId, second, List.of(message("a1")));
		assertThat(this.service.getActiveMessages(this.sessionId)).extracting(Message::getText).containsExactly("a1");
	}

	@Test
	void appendThatAnInterruptOvertakesIsRefusedAndWritesNothing() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		// The interrupt lands after the append read the status and before it writes: a
		// check before a plain append would have passed
		this.repository.onWrite(1, () -> {
			this.store.appendEvent(SessionStatusEvents.interrupt(this.sessionId, "stop"));
			this.store.appendEvent(SessionStatusEvents.idle(this.sessionId, "run-1", StopReason.INTERRUPTED));
		});
		int writes = this.repository.casWrites.get();

		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.append(this.sessionId, turn, List.of(message("a1"))))
			.satisfies(ex -> assertThat(ex.getStatus().stopReason()).isEqualTo(StopReason.INTERRUPTED));

		// One write was tried and refused; the fresh read then saw the interrupt
		assertThat(this.repository.casWrites).hasValue(writes + 1);
		assertThat(this.service.getActiveMessages(this.sessionId)).isEmpty();
	}

	@Test
	void appendThatLosesTheRaceToAnotherAppendRetriesAndWins() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		this.repository.onVersionRead(1, () -> this.store.appendEvent(message("other")));
		int writes = this.repository.casWrites.get();

		this.turns.append(this.sessionId, turn, List.of(message("a1")));

		assertThat(this.repository.casWrites).hasValue(writes + 2);
		assertThat(this.service.getActiveMessages(this.sessionId)).extracting(Message::getText)
			.containsExactly("other", "a1");
	}

	@Test
	void appendThatKeepsLosingThrowsAndTheTurnStillRuns() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		this.repository.onVersionRead(Integer.MAX_VALUE, () -> this.store.appendEvent(message("other")));
		int writes = this.repository.casWrites.get();

		assertThatIllegalStateException()
			.isThrownBy(() -> this.turns.append(this.sessionId, turn, List.of(message("a1"))))
			.isNotInstanceOf(TurnNoLongerRunsException.class)
			.withMessageContaining("kept changing");

		assertThat(this.repository.casWrites).hasValue(writes + 5);
		assertThat(this.turns.status(this.sessionId).stillRuns(turn)).isTrue();
		assertThat(this.service.getActiveMessages(this.sessionId)).extracting(Message::getText).doesNotContain("a1");
	}

	@Test
	void appendRefusesWhatIsNotAHarnesssEventOfTheTurn() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		String other = this.service.create(CreateSessionRequest.builder().build()).id();
		int writes = this.repository.casWrites.get();

		assertThatIllegalArgumentException().isThrownBy(() -> this.turns.append(this.sessionId, turn, List.of()));
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.append(this.sessionId, turn,
					List.of(SessionStatusEvents.idle(this.sessionId, "run-1", StopReason.END_TURN))))
			.withMessageContaining("TURN.STATUS");
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.append(this.sessionId, turn,
					List.of(SessionEvent.builder().sessionId(other).message(new UserMessage("u1")).build())))
			.withMessageContaining(other);
		// An idle status is not a turn
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.append(this.sessionId, TurnStatus.idle(), List.of(message("a1"))));

		assertThat(this.repository.casWrites).hasValue(writes);
		assertThat(this.turns.status(this.sessionId)).isEqualTo(turn);
	}

	@Test
	void startAppendsTheContributedEventsAfterItsStatusInOneAppend() {
		List<TurnStatus> seen = new ArrayList<>();

		TurnStatus started = this.turns.start(this.sessionId, "run-1", (current, next) -> {
			seen.add(current);
			seen.add(next);
			return List.of(checkpoint(next.eventId()), message("u1"));
		});

		assertThat(this.repository.casWrites).hasValue(1);
		// The contributor saw the status the turn starts from and the one being written
		assertThat(seen).containsExactly(TurnStatus.idle(), started);
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).extracting(SessionEvent::getType)
			.containsExactly(TurnEventTypes.STATUS, CHECKPOINT, EventType.MESSAGE);
		assertThat(log.get(0).getId()).isEqualTo(started.eventId());
		// The contributed event names its turn by the id of the status event
		assertThat(log.get(1).getPayload()).containsEntry("turn", started.eventId());
		assertThat(this.turns.status(this.sessionId)).isEqualTo(started);
	}

	@Test
	void endAppendsTheContributedEventsBeforeItsStatusInOneAppend() {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		this.service.appendMessage(this.sessionId, new UserMessage("u1"));
		int writes = this.repository.casWrites.get();
		List<TurnStatus> seen = new ArrayList<>();

		TurnStatus ended = this.turns.end(this.sessionId, turn, StopReason.END_TURN, (current, next) -> {
			seen.add(current);
			seen.add(next);
			return List.of(message("a1"), checkpoint(turn.eventId()));
		});

		assertThat(this.repository.casWrites).hasValue(writes + 1);
		assertThat(seen).containsExactly(turn, ended);
		assertThat(ended.stopReason()).isEqualTo(StopReason.END_TURN);
		// Everything the turn wrote sits between its two status events
		List<SessionEvent> log = this.service.getEvents(this.sessionId);
		assertThat(log).extracting(SessionEvent::getType)
			.containsExactly(TurnEventTypes.STATUS, EventType.MESSAGE, EventType.MESSAGE, CHECKPOINT,
					TurnEventTypes.STATUS);
		assertThat(log.get(4).getId()).isEqualTo(ended.eventId());
		assertThat(this.service.getActiveMessages(this.sessionId)).extracting(Message::getText)
			.containsExactly("u1", "a1");
	}

	@Test
	void contributorIsCalledAgainWithTheFreshStatusAfterARefusedAppend() {
		List<TurnStatus> startedFrom = new ArrayList<>();
		List<@Nullable String> turnIds = new ArrayList<>();

		TurnStatus started = this.turns.start(this.sessionId, "run-1", (current, next) -> {
			if (startedFrom.isEmpty()) {
				// Another turn runs and fails after this attempt read the log
				this.store.appendEvent(SessionStatusEvents.running(this.sessionId, "other"));
				this.store.appendEvent(SessionStatusEvents.idle(this.sessionId, "other", StopReason.ERROR));
			}
			startedFrom.add(current);
			turnIds.add(next.eventId());
			return List.of(checkpoint(next.eventId()));
		});

		assertThat(this.repository.casWrites).hasValue(2);
		assertThat(startedFrom).hasSize(2);
		assertThat(startedFrom.get(0)).isEqualTo(TurnStatus.idle());
		assertThat(startedFrom.get(1).runId()).isEqualTo("other");
		assertThat(startedFrom.get(1).stopReason()).isEqualTo(StopReason.ERROR);
		// Each attempt writes a status event of its own; only the last one is in the log
		assertThat(turnIds.get(0)).isNotEqualTo(started.eventId());
		assertThat(turnIds.get(1)).isEqualTo(started.eventId());
		assertThat(this.service.getEvents(this.sessionId, EventFilter.builder().eventTypes(Set.of(CHECKPOINT)).build()))
			.singleElement()
			.satisfies(event -> assertThat(event.getPayload()).containsEntry("turn", started.eventId()));
	}

	@Test
	void contributorThatThrowsRefusesTheTransitionAndWritesNothing() {
		assertThatIllegalStateException()
			.isThrownBy(() -> this.turns.start(this.sessionId, "run-1", (current, next) -> {
				throw new IllegalStateException("not this run");
			}))
			.withMessage("not this run");

		assertThat(this.repository.casWrites).hasValue(0);
		assertThat(this.service.getEvents(this.sessionId)).isEmpty();
		assertThat(this.turns.status(this.sessionId)).isEqualTo(TurnStatus.idle());
	}

	@Test
	void contributorIsNotCalledWhenTheTransitionWritesNothing() {
		AtomicInteger calls = new AtomicInteger();
		TurnEventContributor counting = (current, next) -> {
			calls.incrementAndGet();
			return List.of(message("late"));
		};
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");

		// A turn runs: another start is refused, and so is a restart of another run
		assertThatExceptionOfType(TurnInProgressException.class)
			.isThrownBy(() -> this.turns.start(this.sessionId, "run-2", counting));
		assertThatExceptionOfType(TurnInProgressException.class)
			.isThrownBy(() -> this.turns.restart(this.sessionId, "run-2", counting));
		// The turn was interrupted: its own end and park write nothing, and say so
		TurnStatus interrupted = this.turns.interrupt(this.sessionId, "stop");
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, turn, StopReason.END_TURN, counting))
			.satisfies(ex -> {
				assertThat(ex.getSessionId()).isEqualTo(this.sessionId);
				assertThat(ex.getTurn()).isEqualTo(turn);
				assertThat(ex.getStatus()).isEqualTo(interrupted);
			})
			.withMessageContaining("run-1")
			.withMessageContaining("IDLE with INTERRUPTED");
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.park(this.sessionId, turn, new Question("approval", "Ship it?"), counting));
		// The session is not parked: a resume is refused
		assertThatIllegalStateException()
			.isThrownBy(() -> this.turns.resume(this.sessionId, "run-1", null, "yes", counting));

		assertThat(calls).hasValue(0);
		assertThat(this.service.getActiveMessages(this.sessionId)).isEmpty();
	}

	@Test
	void lateEndIsNotTakenForTheEndOfALaterTurn() {
		TurnStatus first = this.turns.start(this.sessionId, "run-1");
		this.turns.interrupt(this.sessionId, "stop");
		// Another harness runs a turn of its own to the same end
		TurnStatus second = this.turns.start(this.sessionId, "run-2");
		TurnStatus secondEnded = this.turns.end(this.sessionId, second, StopReason.END_TURN);

		// The session is IDLE with END_TURN, as the late caller wants it, but through
		// another turn: the caller is told, with or without events of its own
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, first, StopReason.END_TURN))
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(secondEnded));
		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, first, StopReason.END_TURN,
					(current, next) -> List.of(message("a1"), checkpoint(first.eventId()))))
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(secondEnded));

		assertThat(this.service.getActiveMessages(this.sessionId)).isEmpty();
		assertThat(this.turns.status(this.sessionId)).isEqualTo(secondEnded);
	}

	@Test
	void lateEndWithAContributorNeverEndsALaterTurnUnderTheSameRunId() {
		TurnStatus first = this.turns.start(this.sessionId, "run-1");
		this.turns.interrupt(this.sessionId, "stop");
		TurnStatus second = this.turns.start(this.sessionId, "run-1");

		assertThatExceptionOfType(TurnNoLongerRunsException.class)
			.isThrownBy(() -> this.turns.end(this.sessionId, first, StopReason.END_TURN,
					(current, next) -> List.of(message("a1"))))
			.withMessageContaining("RUNNING, a later turn of the same run")
			.satisfies(ex -> assertThat(ex.getStatus()).isEqualTo(second));

		assertThat(this.turns.status(this.sessionId).stillRuns(second)).isTrue();
		assertThat(this.service.getActiveMessages(this.sessionId)).isEmpty();
	}

	@Test
	void turnNoLongerRunsExceptionIsSerializableWithItsStatuses() throws Exception {
		TurnStatus turn = this.turns.start(this.sessionId, "run-1");
		TurnStatus interrupted = this.turns.interrupt(this.sessionId, "stop");
		TurnNoLongerRunsException thrown = new TurnNoLongerRunsException(this.sessionId, turn, interrupted);

		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
			out.writeObject(thrown);
		}
		TurnNoLongerRunsException read;
		try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
			read = (TurnNoLongerRunsException) in.readObject();
		}

		assertThat(read).hasMessage(thrown.getMessage());
		assertThat(read.getSessionId()).isEqualTo(this.sessionId);
		assertThat(read.getTurn()).isEqualTo(turn);
		assertThat(read.getStatus()).isEqualTo(interrupted);
	}

	@Test
	void contributedEventsMustNotBeTheTurnsOwn() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.start(this.sessionId, "run-1",
					(current, next) -> List.of(SessionStatusEvents.running(this.sessionId, "other"))))
			.withMessageContaining("TURN.STATUS");
		// The whole TURN. namespace is the service's, also a type it does not have yet
		assertThatIllegalArgumentException().isThrownBy(() -> this.turns.start(this.sessionId, "run-1",
				(current,
						next) -> List.of(SessionEvent.builder()
							.sessionId(this.sessionId)
							.type(EventType.of("TURN.CHECKPOINT"))
							.payload("step", "1")
							.build())))
			.withMessageContaining("TURN.CHECKPOINT");

		assertThat(this.repository.casWrites).hasValue(0);
		assertThat(this.service.getEvents(this.sessionId)).isEmpty();
	}

	@Test
	void contributedEventsMustBelongToTheSession() {
		String other = this.service.create(CreateSessionRequest.builder().build()).id();

		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.turns.start(this.sessionId, "run-1",
					(current, next) -> List
						.of(SessionEvent.builder().sessionId(other).message(new UserMessage("u1")).build())))
			.withMessageContaining(other);

		assertThat(this.service.getEvents(this.sessionId)).isEmpty();
		assertThat(this.service.getEvents(other)).isEmpty();
	}

	@Test
	void aContributorOfNoEventsLeavesTheTransitionAsItIs() {
		TurnStatus started = this.turns.start(this.sessionId, "run-1", TurnEventContributor.none());
		this.turns.end(this.sessionId, started, StopReason.END_TURN, (current, next) -> List.of());

		assertThat(this.service.getEvents(this.sessionId)).extracting(SessionEvent::getType)
			.containsExactly(TurnEventTypes.STATUS, TurnEventTypes.STATUS);
		assertThat(this.repository.casWrites).hasValue(2);
	}

	private SessionEvent message(String text) {
		return SessionEvent.builder().sessionId(this.sessionId).message(new AssistantMessage(text)).build();
	}

	/** The status events of the log, oldest first: the status and, when idle, why. */
	private List<String> statuses() {
		return this.service
			.getEvents(this.sessionId, EventFilter.builder().eventTypes(Set.of(TurnEventTypes.STATUS)).build())
			.stream()
			.map(TurnStatus::from)
			.map(status -> status.isRunning() ? "RUNNING" : "IDLE " + status.stopReason())
			.toList();
	}

	/** A harness's own event that names the turn it belongs to. */
	private SessionEvent checkpoint(@Nullable String turnEventId) {
		return SessionEvent.builder()
			.sessionId(this.sessionId)
			.type(CHECKPOINT)
			.payload("turn", String.valueOf(turnEventId))
			.build();
	}

	/** The turn that started last under the run id, whether it still runs or not. */
	private TurnStatus turn(String sessionId, String runId) {
		List<SessionEvent> events = this.service.getEvents(sessionId,
				EventFilter.builder().eventTypes(Set.of(TurnEventTypes.STATUS)).build());
		for (int i = events.size() - 1; i >= 0; i--) {
			TurnStatus status = TurnStatus.from(events.get(i));
			if (status.isRunning(runId)) {
				return status;
			}
		}
		// A turn that never started
		return new TurnStatus(SessionStatus.RUNNING, runId, null, null, "never-started");
	}

}
