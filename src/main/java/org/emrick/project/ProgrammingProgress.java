package org.emrick.project;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which units are programmed during one Wi-Fi programming session (D6).
 * <p>
 * A unit counts as programmed only when it reports that it saved its whole show under this session's
 * token (firmware F11: "/done"). Before, a unit counted as soon as the server had sent its reply, even
 * if the unit then failed to read or save it. Units that were served but have not reported are
 * "waiting"; units that reported a cut-off download are "incomplete" until they report done.
 */
final class ProgrammingProgress {

    enum Report { CONFIRMED, INCOMPLETE, WRONG_TOKEN, UNKNOWN_UNIT, ALREADY_CONFIRMED }

    private final long token;
    private final Set<Integer> allUnits;
    private final Set<Integer> previouslyProgrammed;
    private final Set<Integer> served = new HashSet<>();
    private final Set<Integer> confirmed;
    private final Set<Integer> incomplete = new HashSet<>();

    /**
     * @param confirmed            the set to record confirmed units in (Designer's existing requestIDs)
     * @param previouslyProgrammed units confirmed earlier with the same token (programmedBoards.txt);
     *                             they ignore this token's broadcasts, so they count as done
     */
    ProgrammingProgress(long token, Collection<Integer> allUnits, Set<Integer> confirmed, Set<Integer> previouslyProgrammed) {
        this.token = token;
        this.allUnits = new HashSet<>(allUnits);
        this.confirmed = confirmed;
        this.previouslyProgrammed = new HashSet<>(previouslyProgrammed);
    }

    /** The server sent unit id its show. True the first time. */
    synchronized boolean served(int id) {
        return served.add(id);
    }

    /** A unit's report after its download. */
    synchronized Report report(int id, long reportedToken, boolean complete) {
        if (reportedToken != token) {
            return Report.WRONG_TOKEN;          // from an earlier session, or another laptop's
        }
        if (!allUnits.contains(id)) {
            return Report.UNKNOWN_UNIT;
        }
        served.add(id);
        if (complete) {
            incomplete.remove(id);
            return confirmed.add(id) ? Report.CONFIRMED : Report.ALREADY_CONFIRMED;
        }
        if (confirmed.contains(id)) {
            return Report.ALREADY_CONFIRMED;   // an older attempt's report arriving late
        }
        incomplete.add(id);
        return Report.INCOMPLETE;
    }

    /** True when every unit has confirmed, in this session or earlier with the same token. */
    synchronized boolean allDone() {
        for (int id : allUnits) {
            if (!confirmed.contains(id) && !previouslyProgrammed.contains(id)) {
                return false;
            }
        }
        return true;
    }

    /** Served but not (yet) confirmed and not reported incomplete: downloading, saving, or old firmware. */
    synchronized Set<Integer> waiting() {
        Set<Integer> w = new TreeSet<>(served);
        w.removeAll(confirmed);
        w.removeAll(incomplete);
        return w;
    }

    synchronized Set<Integer> incomplete() {
        return new TreeSet<>(incomplete);
    }

    synchronized int confirmedCount() {
        return confirmed.size();
    }
}
