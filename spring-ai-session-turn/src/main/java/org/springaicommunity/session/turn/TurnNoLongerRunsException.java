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

import java.util.Objects;

import org.springframework.util.Assert;

/**
 * Thrown by {@link TurnService#end}, {@link TurnService#park} and
 * {@link TurnService#append} when the turn no longer runs: another writer ended it first,
 * an {@link TurnService#interrupt interrupt} for example, or a {@link TurnService#restart
 * restart} of the run replaced it. The call writes nothing and does not call a
 * {@link TurnEventContributor}, so it did not record the events the harness wanted to
 * write.
 * <p>
 * Returning the status as it stands would not be enough to tell: a later turn may have
 * ended with the same stop reason, and the caller would take another turn's end for its
 * own.
 * <p>
 * {@link #getStatus()} says how the session stands now. The harness decides what to do
 * with the work it could not record: drop it, since the turn was ended from outside, or
 * keep it for a turn of its own that it starts later.
 * <p>
 * Two things to know when handling it:
 * <ul>
 * <li>It is an {@link IllegalStateException}, like the exception for a write that kept
 * losing to other appends, which a harness retries. A retry cannot cure this one, so
 * catch it first.</li>
 * <li>It speaks for this call only. A harness that calls again after an earlier call
 * failed without a known outcome, a store timeout for example, gets this exception when
 * that earlier call did end the turn, or when it did append its events and the turn was
 * ended since. The events are then in the log: look for them by id before recording the
 * work again.</li>
 * </ul>
 *
 * @author Christian Tzolov
 * @since 0.12.0
 * @see TurnStatus#stillRuns(TurnStatus)
 */
public class TurnNoLongerRunsException extends IllegalStateException {

	private final String sessionId;

	private final TurnStatus turn;

	private final TurnStatus status;

	/**
	 * Creates the exception for a turn that no longer runs.
	 * @param sessionId the session
	 * @param turn the turn the caller wanted to write for
	 * @param status the status of the session as it stands
	 */
	public TurnNoLongerRunsException(String sessionId, TurnStatus turn, TurnStatus status) {
		super("The turn of session '" + sessionId + "' under run '" + turn.runId()
				+ "' no longer runs, so this call wrote nothing; the session is " + describe(turn, status));
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		this.sessionId = sessionId;
		this.turn = turn;
		this.status = status;
	}

	/** Returns the id of the session. */
	public String getSessionId() {
		return this.sessionId;
	}

	/**
	 * Returns the turn the caller wanted to append to, end or park: the status that
	 * {@link TurnService#start}, {@link TurnService#restart} or
	 * {@link TurnService#resume} returned for it.
	 */
	public TurnStatus getTurn() {
		return this.turn;
	}

	/**
	 * Returns the status of the session as it stood when the call was refused: idle with
	 * the reason the turn ended for, or running a later turn.
	 */
	public TurnStatus getStatus() {
		return this.status;
	}

	private static String describe(TurnStatus turn, TurnStatus status) {
		StringBuilder text = new StringBuilder(status.status().name());
		if (status.stopReason() != null) {
			text.append(" with ").append(status.stopReason());
		}
		if (status.isRunning()) {
			// The run id alone would read as if the caller's turn still ran
			text.append(Objects.equals(status.runId(), turn.runId()) ? ", a later turn of the same run"
					: " under run '" + status.runId() + "'");
		}
		return text.toString();
	}

}
