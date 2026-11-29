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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.tool.ToolCallDecision;
import org.springframework.ai.model.tool.ToolCallDecisions;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs the {@link TurnService} on a store. The turn status is read by event type with a
 * window of one, and written with the version-checked append, so a store that passes
 * Spring AI's repository contract tests is expected to pass these too. A subclass returns
 * the repository under test.
 *
 * @author Christian Tzolov
 */
abstract class AbstractTurnServiceContractTests {

	private SessionRepository repository;

	private SessionService sessionService;

	private TurnService turns;

	/**
	 * Returns the repository under test, empty or holding other sessions only.
	 * @return the repository
	 */
	protected abstract SessionRepository createRepository();

	@BeforeEach
	void setUpService() {
		this.repository = createRepository();
		this.sessionService = DefaultSessionService.builder().sessionRepository(this.repository).build();
		this.turns = new TurnService(this.sessionService);
	}

	@Test
	void turnStartsEndsAndIsInterruptedThroughTheStore() {
		String id = newSession();

		TurnStatus started = this.turns.start(id, "run-1");
		append(id, new UserMessage("u1"), new AssistantMessage("a1"));

		TurnStatus running = this.turns.status(id);
		assertThat(running.isRunning("run-1")).isTrue();
		assertThat(running.eventId()).isEqualTo(started.eventId());
		assertThatThrownBy(() -> this.turns.start(id, "run-2")).isInstanceOfSatisfying(TurnInProgressException.class,
				ex -> assertThat(ex.getRunId()).isEqualTo("run-1"));

		this.turns.end(id, turn(id, "run-1"), StopReason.END_TURN);
		TurnStatus ended = this.turns.status(id);
		assertThat(ended.status()).isEqualTo(SessionStatus.IDLE);
		assertThat(ended.runId()).isEqualTo("run-1");
		assertThat(ended.stopReason()).isEqualTo(StopReason.END_TURN);

		this.turns.start(id, "run-2");
		append(id, new UserMessage("u2"));
		assertThat(this.turns.interrupt(id, "user pressed stop").stopReason()).isEqualTo(StopReason.INTERRUPTED);
		// The interrupted run's own end is refused: the interrupt stands
		assertThatThrownBy(() -> this.turns.end(id, turn(id, "run-2"), StopReason.END_TURN)).isInstanceOfSatisfying(
				TurnNoLongerRunsException.class,
				ex -> assertThat(ex.getStatus().stopReason()).isEqualTo(StopReason.INTERRUPTED));
		assertThat(this.turns.status(id).runId()).isEqualTo("run-2");
		assertThat(this.repository.findEvents(id, ofType(TurnEventTypes.INTERRUPT))).singleElement()
			.satisfies(event -> assertThat(SessionStatusEvents.reason(event)).isEqualTo("user pressed stop"));
		// The status never reaches the view
		assertThat(this.sessionService.getActiveMessages(id)).extracting(message -> message.getText())
			.containsExactly("u1", "a1", "u2");
	}

	@Test
	void parkedTurnRoundTripsItsQuestionAndAnswerThroughTheStore() {
		String id = newSession();
		this.turns.start(id, "run-1");
		append(id, new UserMessage("Book flight VX205 and pay"));
		AssistantMessage reply = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "bookFlight", "{\"flight\":\"VX205\"}"),
					new AssistantMessage.ToolCall("c2", "function", "pay", "{\"amount\":120.5,\"currency\":\"EUR\"}")))
			.build();
		SessionEvent replyEvent = SessionEvent.builder().sessionId(id).message(reply).build();
		this.repository.appendEvent(replyEvent);
		ToolConfirmationQuestion asked = ToolConfirmationQuestion.of(replyEvent.getId(), reply, List.of("c1", "c2"));

		assertThat(this.turns.park(id, turn(id, "run-1"), asked.toQuestion()).isParked()).isTrue();

		assertThat(this.turns.status(id).isParked()).isTrue();
		assertThatThrownBy(() -> this.turns.start(id, "run-2")).isInstanceOf(TurnParkedException.class);
		SessionEvent pending = Objects.requireNonNull(this.turns.pendingQuestion(id));
		assertThat(ToolConfirmationQuestion.from(pending)).isEqualTo(asked);

		ToolCallDecisions decisions = ToolCallDecisions.of(ToolCallDecision.allow("c1"),
				ToolCallDecision.deny("c2", "Too expensive"));
		TurnStatus resumed = this.turns.resume(id, "run-1", ToolConfirmationQuestion.answer(decisions));

		assertThat(resumed.isRunning("run-1")).isTrue();
		assertThat(this.turns.status(id).isRunning("run-1")).isTrue();
		assertThat(this.turns.pendingQuestion(id)).isNull();
		Answer answer = Answer.from(this.repository.findEvents(id, ofType(TurnEventTypes.ANSWER)).get(0));
		assertThat(answer.questionEventId()).isEqualTo(pending.getId());
		assertThat(ToolConfirmationQuestion.decisions(answer)).isEqualTo(decisions);
		// The same answer sent twice resumes once
		assertThatThrownBy(() -> this.turns.resume(id, null, ToolConfirmationQuestion.answer(decisions)))
			.isInstanceOf(TurnInProgressException.class);

		this.turns.end(id, turn(id, "run-1"), StopReason.END_TURN);
		assertThat(labels(this.repository.findEvents(id, EventFilter.all()))).containsExactly("RUNNING",
				"Book flight VX205 and pay", "A[bookFlight, pay]", "TURN.QUESTION", "IDLE", "TURN.ANSWER", "RUNNING",
				"IDLE");
		assertThat(this.repository.findEvents(id, EventFilter.active())).hasSize(2);
	}

	@Test
	void transitionsCarryAHarnesssOwnEventsThroughTheStore() {
		String id = newSession();
		EventType checkpoint = EventType.of("HARNESS.CHECKPOINT");

		TurnStatus started = this.turns.start(id, "run-1",
				(current, next) -> List.of(message(id, new UserMessage("u1"))));
		TurnStatus parked = this.turns.park(id, started, new Question("approval", "Ship it?"),
				(current, next) -> List.of(message(id, new AssistantMessage("a1")), own(id, checkpoint, "1")));
		assertThat(parked.isParked()).isTrue();
		TurnStatus resumed = this.turns.resume(id, "run-1", null, "yes",
				(current, next) -> List.of(own(id, checkpoint, "2")));
		TurnStatus ended = this.turns.end(id, resumed, StopReason.END_TURN,
				(current, next) -> List.of(message(id, new AssistantMessage("a2")), own(id, checkpoint, "3")));
		assertThat(ended.stopReason()).isEqualTo(StopReason.END_TURN);
		// Not the whole status: a store may keep the timestamp with less precision
		assertThat(this.turns.status(id).eventId()).isEqualTo(ended.eventId());

		// Each transition and the events contributed to it, in the order they were given
		assertThat(labels(this.repository.findEvents(id, EventFilter.all()))).containsExactly("RUNNING", "u1", "a1",
				"HARNESS.CHECKPOINT", "TURN.QUESTION", "IDLE", "TURN.ANSWER", "RUNNING", "HARNESS.CHECKPOINT", "a2",
				"HARNESS.CHECKPOINT", "IDLE");
		assertThat(this.sessionService.getActiveMessages(id)).extracting(message -> message.getText())
			.containsExactly("u1", "a1", "a2");
		assertThat(this.repository.findEvents(id, ofType(checkpoint)))
			.extracting(event -> event.getPayload().get("step"))
			.containsExactly("1", "2", "3");
	}

	@Test
	void stepsAreAppendedOnlyWhileTheirTurnRunsThroughTheStore() {
		String sessionId = newSession();
		EventType checkpointEventType = EventType.of("HARNESS.CHECKPOINT");
		TurnStatus turn = this.turns.start(sessionId, "run-1");

		this.turns.append(sessionId, turn,
				List.of(message(sessionId, new UserMessage("u1")), own(sessionId, checkpointEventType, "1")));
		List<SessionEvent> second = List.of(message(sessionId, new AssistantMessage("a1")),
				own(sessionId, checkpointEventType, "2"));
		this.turns.append(sessionId, turn, second);
		assertThat(this.turns.status(sessionId).stillRuns(turn)).isTrue();
		// A repeated step, after a call without a known outcome: the store knows the ids
		assertThatThrownBy(() -> this.turns.append(sessionId, turn, second))
			.isInstanceOf(IllegalArgumentException.class);

		this.turns.interrupt(sessionId, "user pressed stop");
		assertThatThrownBy(
				() -> this.turns.append(sessionId, turn, List.of(message(sessionId, new AssistantMessage("late")))))
			.isInstanceOfSatisfying(TurnNoLongerRunsException.class,
					ex -> assertThat(ex.getStatus().stopReason()).isEqualTo(StopReason.INTERRUPTED));
		// The same repeat once the turn was ended: refused for the turn, although the
		// step is in the log
		assertThatThrownBy(() -> this.turns.append(sessionId, turn, second))
			.isInstanceOf(TurnNoLongerRunsException.class);

		assertThat(labels(this.repository.findEvents(sessionId, EventFilter.all()))).containsExactly("RUNNING", "u1",
				"HARNESS.CHECKPOINT", "a1", "HARNESS.CHECKPOINT", "TURN.INTERRUPT", "IDLE");
		assertThat(this.sessionService.getActiveMessages(sessionId)).extracting(message -> message.getText())
			.containsExactly("u1", "a1");
	}

	@Test
	void concurrentAppendsOfOneTurnAllLand() throws Exception {
		String id = newSession();
		TurnStatus turn = this.turns.start(id, "run-1");
		// Each append can lose to each of the others once, which stays under the five
		// attempts of a write
		int numberOfThreads = 4;
		ExecutorService executor = Executors.newFixedThreadPool(numberOfThreads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<?>> results = new ArrayList<>();
			for (int i = 0; i < numberOfThreads; i++) {
				SessionEvent event = message(id, new AssistantMessage("a" + i));
				results.add(executor.submit(() -> {
					start.await();
					this.turns.append(id, turn, List.of(event));
					return null;
				}));
			}
			start.countDown();
			for (Future<?> result : results) {
				result.get(30, TimeUnit.SECONDS);
			}
			assertThat(this.sessionService.getActiveMessages(id)).extracting(message -> message.getText())
				.containsExactlyInAnyOrder("a0", "a1", "a2", "a3");
			assertThat(this.turns.status(id).stillRuns(turn)).isTrue();
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void restartReplacesTheTurnOfItsRunThroughTheStore() {
		String sessionId = newSession();
		TurnStatus dead = this.turns.start(sessionId, "run-1");
		this.turns.append(sessionId, dead, List.of(message(sessionId, new UserMessage("u1"))));

		TurnStatus restarted = this.turns.restart(sessionId, "run-1");

		// The two status events of the restart are read back in the order of the append
		TurnStatus now = this.turns.status(sessionId);
		assertThat(now.eventId()).isEqualTo(restarted.eventId());
		assertThat(now.stillRuns(dead)).isFalse();

		// The turn that replaced it goes on and ends as usual
		this.turns.append(sessionId, restarted, List.of(message(sessionId, new AssistantMessage("a1"))));
		this.turns.end(sessionId, restarted, StopReason.END_TURN);
		assertThat(labels(this.repository.findEvents(sessionId, EventFilter.all()))).containsExactly("RUNNING", "u1",
				"IDLE", "RUNNING", "a1", "IDLE");
		assertThat(this.sessionService.getEvents(sessionId, ofType(TurnEventTypes.STATUS)))
			.extracting(event -> TurnStatus.from(event).stopReason())
			.containsExactly(null, StopReason.SUPERSEDED, null, StopReason.END_TURN);
	}

	@Test
	void concurrentRestartsOfOneRunLeaveExactlyOneTurn() throws Exception {
		String id = newSession();
		this.turns.start(id, "run-1");
		// Each restart can lose to each of the others once, which stays under the five
		// attempts of a write
		int numberOfThreads = 4;
		ExecutorService executor = Executors.newFixedThreadPool(numberOfThreads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<TurnStatus>> results = new ArrayList<>();
			for (int i = 0; i < numberOfThreads; i++) {
				results.add(executor.submit(() -> {
					start.await();
					return this.turns.restart(id, "run-1");
				}));
			}
			start.countDown();
			List<TurnStatus> restarted = new ArrayList<>();
			for (Future<TurnStatus> result : results) {
				restarted.add(result.get(30, TimeUnit.SECONDS));
			}
			// Every restart succeeded, and the turn of the last one is the one that runs
			TurnStatus now = this.turns.status(id);
			assertThat(restarted).filteredOn(now::stillRuns).hasSize(1);
			assertThat(this.sessionService.getEvents(id, ofType(TurnEventTypes.STATUS)))
				.hasSize(1 + 2 * numberOfThreads);
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void concurrentStartsOnOneSessionLeaveExactlyOneTurn() throws Exception {
		String id = newSession();
		int threads = 8;
		ExecutorService executor = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<Boolean>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				String runId = "run-" + i;
				results.add(executor.submit(() -> {
					start.await();
					try {
						this.turns.start(id, runId);
						return true;
					}
					catch (TurnInProgressException ex) {
						return false;
					}
				}));
			}
			start.countDown();
			int winners = 0;
			for (Future<Boolean> result : results) {
				if (result.get(30, TimeUnit.SECONDS)) {
					winners++;
				}
			}
			assertThat(winners).isEqualTo(1);
			assertThat(this.turns.status(id).isRunning()).isTrue();
			assertThat(this.repository.findEvents(id, ofType(TurnEventTypes.STATUS))).hasSize(1);
		}
		finally {
			executor.shutdownNow();
		}
	}

	private String newSession() {
		return this.sessionService.create(CreateSessionRequest.builder().id(UUID.randomUUID().toString()).build()).id();
	}

	private void append(String sessionId, Message... messages) {
		for (Message message : messages) {
			this.sessionService.appendMessage(sessionId, message);
		}
	}

	private static SessionEvent message(String sessionId, Message message) {
		return SessionEvent.builder().sessionId(sessionId).message(message).build();
	}

	/** A harness's own event, of a type the turn service does not know. */
	private static SessionEvent own(String sessionId, EventType type, String step) {
		return SessionEvent.builder().sessionId(sessionId).type(type).payload("step", step).build();
	}

	private static EventFilter ofType(EventType type) {
		return EventFilter.builder().eventTypes(Set.of(type)).build();
	}

	/**
	 * One label per event: the status of a status event, the text of a message, the tool
	 * names of a reply with tool calls, the type name otherwise.
	 */
	private static List<String> labels(List<SessionEvent> events) {
		return events.stream().map(event -> {
			if (TurnEventTypes.STATUS.equals(event.getType())) {
				return TurnStatus.from(event).status().name();
			}
			if (event.hasMessage()) {
				if (event.getMessage() instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
					return "A" + assistant.getToolCalls().stream().map(AssistantMessage.ToolCall::name).toList();
				}
				return event.getMessage().getText();
			}
			return event.getType().name();
		}).toList();
	}

	/** The turn that started last under the run id, whether it still runs or not. */
	private TurnStatus turn(String sessionId, String runId) {
		List<SessionEvent> events = this.sessionService.getEvents(sessionId,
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
