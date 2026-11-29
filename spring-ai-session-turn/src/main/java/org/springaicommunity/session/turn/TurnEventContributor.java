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

import java.util.List;

import org.springframework.ai.session.SessionEvent;

/**
 * Contributes a harness's own events to a turn transition, so that they are written in
 * the same version-checked append as the status events of {@link TurnService#start},
 * {@link TurnService#restart}, {@link TurnService#end}, {@link TurnService#park} or
 * {@link TurnService#resume}: either all of them are in the log or none. A harness that
 * records its work in the log, the last messages of a turn or a checkpoint to resume
 * from, writes it with the transition it belongs to: <pre>{@code
 * turns.end(sessionId, turn, StopReason.END_TURN,
 *         (current, next) -> List.of(lastReply, checkpoint));
 * }</pre>
 * <p>
 * The service calls the contributor inside its write, after it read the log's version and
 * the status and found that the transition applies:
 * <ul>
 * <li>It is called once per attempt. An append another writer overtook is repeated after
 * a fresh read, and the contributor is called again with the fresh status, so it must
 * have no side effects.</li>
 * <li>What it reads from the log is safe to decide on. An append that lands after the
 * version read makes the store refuse the write, and the attempt is repeated.</li>
 * <li>It is not called when the transition writes nothing. A {@code start}, a
 * {@code restart} or a {@code resume} that is refused throws as it does without a
 * contributor. An {@code end} or a {@code park} of a turn that no longer runs throws
 * {@link TurnNoLongerRunsException}, as it does without a contributor, so the caller
 * learns that its events were not written.</li>
 * <li>An exception it throws leaves the log as it was and reaches the caller. A harness
 * refuses a transition this way for rules of its own.</li>
 * <li>Events the store refuses fail the transition in the same way: an id that is already
 * in the log, a system message the service does not allow, a batch over the store's size
 * limit. The turn then still runs. A harness that cannot write the last events of a turn
 * ends it without them, with {@link StopReason#ERROR}.</li>
 * <li>A {@code start} on a session that does not exist calls it once before the append
 * fails.</li>
 * </ul>
 * <p>
 * The contributed events may be of any type except the turn's own, the {@code TURN.}
 * types ({@link TurnEventTypes}), message events included, and must belong to the
 * session. When a turn starts or resumes they follow the status event; when it ends or
 * parks they come before it. Everything a turn wrote therefore sits between the status
 * event that started it and the one that ended it. That order is the order of the log,
 * not of the timestamps: the status event is created before the contributor is called, so
 * an event the contributor creates may carry a later timestamp than a status event that
 * follows it.
 *
 * @author Christian Tzolov
 * @since 0.12.0
 * @see TurnService
 */
@FunctionalInterface
public interface TurnEventContributor {

	/**
	 * Returns the events to append with the transition.
	 * @param current the status as read in this attempt: what the turn starts from, or
	 * the running turn that ends
	 * @param next the status this attempt is about to write. Its
	 * {@link TurnStatus#eventId() event id} is the id of the status event, which
	 * identifies the turn when it is {@code RUNNING}, so the contributed events can name
	 * the turn they belong to. It differs from one attempt to the next.
	 * @return the events, oldest first; empty for none
	 */
	List<SessionEvent> contribute(TurnStatus current, TurnStatus next);

	/**
	 * Returns a contributor of no events: the transition writes its own events only.
	 */
	static TurnEventContributor none() {
		return (current, next) -> List.of();
	}

}
