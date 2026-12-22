package com.bmscomp.kates.quorum;

import java.time.Duration;
import java.time.Instant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import io.quarkus.scheduler.Scheduled;
import org.jboss.logging.Logger;

/**
 * A member that follows a leader with an empty log, as one rebuilt on a new volume does, asks that
 * leader to step down: Ratis 3.3.1's leader trusts the index the member matched before it lost its
 * disk and sends it heartbeats only, while the next leader sends it the whole log
 * ({@link QuorumMember#askLeaderToStepDown}). After 15 s, since a member that just started gets
 * the log within a heartbeat; at most once a minute, should the next leader not help either.
 *
 * <p>Such a member knows no leader for a second or two every few seconds: heartbeats it cannot match
 * reach it too rarely, so it keeps trying an election, which the others refuse. Those gaps do not
 * start the 15 s over.
 */
@ApplicationScoped
public class EmptyLogCatchUp {

    private static final Logger LOG = Logger.getLogger(EmptyLogCatchUp.class);
    static final Duration AFTER = Duration.ofSeconds(15);
    static final Duration AGAIN_AFTER = Duration.ofMinutes(1);
    private static final Duration STEP_DOWN_TIMEOUT = Duration.ofSeconds(10);

    @Inject
    Quorum quorum;

    private Instant emptySince;
    private Instant askedAt;

    @Scheduled(
            every = "5s",
            identity = "quorum-empty-log-catch-up",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void check() {
        QuorumMember current = quorum.member();
        boolean empty = current != null && current.serving() && !current.isLeader() && current.appliedIndex() < 0;
        String leader = empty ? current.leaderId() : null;
        if (!decide(Instant.now(), empty, leader != null)) {
            return;
        }
        try {
            current.askLeaderToStepDown(STEP_DOWN_TIMEOUT);
            LOG.warnf(
                    "Empty log under %s since %s: it stepped down, so the next leader sends the log",
                    leader, emptySince);
        } catch (java.io.IOException | RuntimeException e) {
            LOG.warnf("Empty log under %s since %s, and asking it to step down failed: %s", leader, emptySince, e);
        }
    }

    /** Whether to ask the leader to step down now, given whether this member's log is empty and it knows a leader. */
    boolean decide(Instant now, boolean empty, boolean leaderKnown) {
        if (!empty) {
            emptySince = null;
            return false;
        }
        if (!leaderKnown) {
            return false;
        }
        if (emptySince == null) {
            emptySince = now;
        }
        boolean due = Duration.between(emptySince, now).compareTo(AFTER) >= 0;
        boolean rested = askedAt == null || Duration.between(askedAt, now).compareTo(AGAIN_AFTER) >= 0;
        if (due && rested) {
            askedAt = now;
            return true;
        }
        return false;
    }
}
