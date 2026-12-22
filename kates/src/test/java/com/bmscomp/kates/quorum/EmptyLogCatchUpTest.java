package com.bmscomp.kates.quorum;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class EmptyLogCatchUpTest {

    private final EmptyLogCatchUp catchUp = new EmptyLogCatchUp();

    private static Instant at(long seconds) {
        return Instant.EPOCH.plusSeconds(seconds);
    }

    @Test
    void asksAfterFifteenSecondsWithAnEmptyLog() {
        assertFalse(catchUp.decide(at(0), true, true));
        assertFalse(catchUp.decide(at(10), true, true));
        assertTrue(catchUp.decide(at(15), true, true));
    }

    @Test
    void asksAgainOnlyAMinuteLater() {
        catchUp.decide(at(0), true, true);
        assertTrue(catchUp.decide(at(15), true, true));
        assertFalse(catchUp.decide(at(20), true, true));
        assertFalse(catchUp.decide(at(70), true, true));
        assertTrue(catchUp.decide(at(75), true, true));
    }

    @Test
    void aLogThatFillsStartsTheClockOver() {
        catchUp.decide(at(0), true, true);
        assertFalse(catchUp.decide(at(10), false, true));
        assertFalse(catchUp.decide(at(15), true, true));
        assertTrue(catchUp.decide(at(30), true, true));
    }

    @Test
    void aMomentWithoutALeaderDoesNotStartTheClockOver() {
        assertFalse(catchUp.decide(at(0), true, true));
        assertFalse(catchUp.decide(at(5), true, false));
        assertFalse(catchUp.decide(at(10), true, true));
        assertFalse(catchUp.decide(at(15), true, false));
        assertTrue(catchUp.decide(at(20), true, true));
    }

    @Test
    void theClockStartsOnlyOnceALeaderIsKnown() {
        assertFalse(catchUp.decide(at(0), true, false));
        assertFalse(catchUp.decide(at(30), true, true));
        assertTrue(catchUp.decide(at(45), true, true));
    }
}
