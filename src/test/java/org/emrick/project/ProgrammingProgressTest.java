package org.emrick.project;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgrammingProgressTest {
    private static final long TOKEN = 50041;

    private ProgrammingProgress progress(Set<Integer> confirmed, Set<Integer> previous) {
        return new ProgrammingProgress(TOKEN, List.of(1, 2, 3), confirmed, previous);
    }

    @Test
    void beingServedIsNotBeingProgrammed() {
        Set<Integer> confirmed = new HashSet<>();
        ProgrammingProgress p = progress(confirmed, Set.of());
        assertTrue(p.served(1));
        assertFalse(p.served(1));

        assertEquals(Set.of(1), p.waiting());
        assertTrue(confirmed.isEmpty());
        assertFalse(p.allDone());
    }

    @Test
    void doneOnlyWhenEveryUnitConfirms() {
        Set<Integer> confirmed = new HashSet<>();
        ProgrammingProgress p = progress(confirmed, Set.of());
        for (int id : List.of(1, 2, 3)) {
            p.served(id);
        }
        assertEquals(ProgrammingProgress.Report.CONFIRMED, p.report(1, TOKEN, true));
        assertEquals(ProgrammingProgress.Report.CONFIRMED, p.report(2, TOKEN, true));
        assertFalse(p.allDone());
        assertEquals(Set.of(3), p.waiting());

        assertEquals(ProgrammingProgress.Report.CONFIRMED, p.report(3, TOKEN, true));
        assertTrue(p.allDone());
        assertEquals(Set.of(1, 2, 3), confirmed);
        assertEquals(Set.of(), p.waiting());
    }

    @Test
    void anIncompleteDownloadIsShownUntilTheRetryConfirms() {
        ProgrammingProgress p = progress(new HashSet<>(), Set.of());
        p.served(2);
        assertEquals(ProgrammingProgress.Report.INCOMPLETE, p.report(2, TOKEN, false));
        assertEquals(Set.of(2), p.incomplete());
        assertEquals(Set.of(), p.waiting());

        p.served(2);   // the resend
        assertEquals(ProgrammingProgress.Report.CONFIRMED, p.report(2, TOKEN, true));
        assertEquals(Set.of(), p.incomplete());
        assertEquals(1, p.confirmedCount());
    }

    @Test
    void reportsWithAnotherTokenOrUnknownUnitDoNotCount() {
        ProgrammingProgress p = progress(new HashSet<>(), Set.of());
        assertEquals(ProgrammingProgress.Report.WRONG_TOKEN, p.report(1, TOKEN + 1, true));
        assertEquals(ProgrammingProgress.Report.UNKNOWN_UNIT, p.report(99, TOKEN, true));
        assertEquals(0, p.confirmedCount());
    }

    @Test
    void aLateIncompleteReportDoesNotUndoAConfirmation() {
        ProgrammingProgress p = progress(new HashSet<>(), Set.of());
        p.report(1, TOKEN, true);
        assertEquals(ProgrammingProgress.Report.ALREADY_CONFIRMED, p.report(1, TOKEN, false));
        assertEquals(Set.of(), p.incomplete());
        assertEquals(ProgrammingProgress.Report.ALREADY_CONFIRMED, p.report(1, TOKEN, true));
    }

    @Test
    void unitsProgrammedEarlierWithThisTokenCountAsDone() {
        // They ignore broadcasts with a token they already have, so they never download again
        ProgrammingProgress p = progress(new HashSet<>(), Set.of(1, 2));
        assertFalse(p.allDone());
        p.report(3, TOKEN, true);
        assertTrue(p.allDone());
    }
}
