package your.mod.targetfilter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import game.boosting.BOOSTABLES;
import game.boosting.BoostSpec;
import game.boosting.Boostable;
import game.boosting.Booster;
import init.race.RACES;
import init.race.Race;
import init.tech.TECH;
import init.tech.TECHS;
import init.type.HCLASS;
import init.type.HCLASSES;

/**
 * For each tech the registry flagged with {@code TARGET_RACE} and/or
 * {@code TARGET_CLASS}:
 * <ul>
 *   <li>Removes every {@link BoostSpec} from {@code tech.boosters} so PTech's
 *       BoostCompound aggregator won't include it in the player's global tech
 *       bonus (which would otherwise apply the boost to <em>all</em> subjects
 *       regardless of race/class).</li>
 *   <li>Installs a {@link TargetFilteredBooster} directly on each affected
 *       {@link Boostable} (via {@code Boostable.addFactor}). That booster returns
 *       identity for any target that doesn't pass the tech's {@link SubjectFilter},
 *       so only the matching subjects see the boost.</li>
 *   <li><b>Except</b> for boostables the filter can provably never reach — see
 *       {@link #isUnfilterable}. Those BoostSpecs are left untouched on the vanilla
 *       tech path, so they apply unfiltered rather than vanishing.</li>
 * </ul>
 *
 * <p>Run from a {@code BOOSTING.waiting} action queued during
 * {@code initBeforeGameInited()}: {@code tech.boosters.all()} is only populated
 * once the BoostSpecs' PromiseList resolves at the start of
 * {@code BOOSTING.finishSetup()}, and BoostCompound's connecter that aggregates
 * from it runs immediately after. The waiting/connecter split gives us a window
 * where the BoostSpecs are live but not yet folded into the player's Boo.
 *
 * <p>Generalized from the standalone target-race-tech mod's
 * {@code TargetRaceApplier} to resolve a {@link SubjectFilter} (race and/or class)
 * per tech instead of a single race.
 */
final class TargetFilterApplier {

    /** (TECH, original BoostSpec) pairs pulled from tech.boosters during applyAll. */
    private static final List<Saved> saved = new ArrayList<>();

    /**
     * Extra boostables registered as unfilterable by the host script — see
     * {@link TargetFilters#markUnfilterable(Boostable)}. Identity-keyed: {@code Boostable}
     * inherits {@code Object}'s equals/hashCode (its base {@code util.info.INFO} overrides
     * neither), which is exactly what we want.
     */
    private static final Set<Boostable> extraUnfilterable = new HashSet<>();

    /**
     * Boostables that ignore a tech's {@code TARGET_CLASS} but keep its {@code TARGET_RACE} — see
     * {@link TargetFilters#markClassUnfilterable(Boostable)}. Identity-keyed, like the set above.
     */
    private static final Set<Boostable> classUnfilterable = new HashSet<>();

    private static final class Saved {
        final TECH tech;
        final BoostSpec original;
        Saved(TECH t, BoostSpec s) { this.tech = t; this.original = s; }
    }

    private TargetFilterApplier() {}

    /**
     * Set when {@link #applyAll()} actually runs for the game being built; cleared by {@link #arm()}.
     * Lets {@link #reAddOriginalsForUI()} tell "the applier ran and found nothing" from "the applier
     * never ran" — the second means every flagged tech is applying UNFILTERED to all subjects.
     */
    private static boolean applierRan = false;

    /** Per-game reset, from {@code TargetFilters.install()} (initBeforeGameInited). */
    static void arm() {
        applierRan = false;
        saved.clear(); // never re-add a previous game's specs if this game's applier doesn't run
    }

    static void applyAll() {
        applierRan = true;
        saved.clear();
        DivAggregate.reset();
        if (TargetFilterRegistry.flags.isEmpty()) {
            TargetFilterRegistry.announce("apply: nothing flagged, nothing to do");
            return;
        }

        Map<String, Race> raceByName = new HashMap<>();
        for (Race r : RACES.all()) raceByName.put(r.key, r);
        Map<String, TECH> techByKey = new HashMap<>();
        for (TECH t : TECHS.ALL()) techByKey.put(t.key, t);

        int rewroteSpecs = 0;
        int exemptSpecs = 0;
        int unmatchedTechs = 0;
        int unresolvedFilters = 0;
        int techsWithNoBoosts = 0;

        for (Map.Entry<String, TargetFilterRegistry.Spec> e : TargetFilterRegistry.flags.entrySet()) {
            String techKey = e.getKey();
            TargetFilterRegistry.Spec spec = e.getValue();

            TECH tech = techByKey.get(techKey);
            if (tech == null) {
                unmatchedTechs++;
                TargetFilterRegistry.announce("  ! TECH key not loaded: " + techKey
                        + " (file scan vs. TECHS.ALL() mismatch — ignored)");
                continue;
            }

            SubjectFilter filter = resolve(spec, raceByName, techKey);
            if (filter == null) { unresolvedFilters++; continue; }
            // Same filter minus the class constraint, for class-exempt boostables. Null when the tech
            // names no race, i.e. nothing is left to filter on once TARGET_CLASS is dropped.
            SubjectFilter raceOnly = filter.withoutClass();

            // Snapshot before we mutate — tech.boosters.all() is a live view.
            List<BoostSpec> snapshot = new ArrayList<>();
            for (BoostSpec s : tech.boosters.all()) snapshot.add(s);
            TargetFilterRegistry.announce("  * tech=" + techKey + " " + describe(spec)
                    + " -> snapshot size=" + snapshot.size() + " (tech.levelMax=" + tech.levelMax + ")");
            if (snapshot.isEmpty()) {
                techsWithNoBoosts++;
                TargetFilterRegistry.announce("    (no BOOST entries — no-op)");
                continue;
            }

            for (BoostSpec original : snapshot) {
                Boostable bo = original.boostable;
                Booster src = original.booster;

                if (isUnfilterable(bo)) {
                    // Leave it in tech.boosters: PTech's BoostCompound will aggregate it in the
                    // connecter that runs right after us, exactly as for an unflagged tech. Not
                    // added to `saved` either — it was never removed, so re-adding would duplicate.
                    exemptSpecs++;
                    TargetFilterRegistry.announce("    - EXEMPT boostable=" + bo.key
                            + " (no subject-scoped read-point; applies unfiltered via the vanilla tech path)");
                    continue;
                }

                SubjectFilter use = filter;
                if (spec.classToken != null && classUnfilterable.contains(bo)) {
                    if (raceOnly == null) {
                        // TARGET_CLASS was the tech's only constraint: leave the spec on the vanilla
                        // tech path so it applies unfiltered, exactly as for the fully-exempt keys.
                        exemptSpecs++;
                        TargetFilterRegistry.announce("    - EXEMPT boostable=" + bo.key
                                + " (ignores TARGET_CLASS, and the tech names no TARGET_RACE)");
                        continue;
                    }
                    use = raceOnly;
                    TargetFilterRegistry.announce("    - boostable=" + bo.key
                            + " ignores TARGET_CLASS; filtering by race only");
                }

                boolean removed = removeBoostSpec(tech, original);

                TargetFilteredBooster filt = new TargetFilteredBooster(
                        tech.boosters.info,
                        src.isMul,
                        src.from(),
                        src.to(),
                        use,
                        tech);
                BoostSpec wrapped = new BoostSpec(filt, bo, null);
                bo.addFactor(wrapped);
                // Subject- and division-target reads go through the booster above (Boostable.all).
                // The settlement regiments panel, army power and formation weighting do not read
                // Boostable.all at all — they read Boostable.fGlobal. Register the booster so
                // DivAggregate can give it that second channel, race- and faction-scoped.
                DivAggregate.record(bo, filt);
                saved.add(new Saved(tech, original));
                rewroteSpecs++;
                TargetFilterRegistry.announce("    - rewrote boostable=" + bo.key
                        + " isMul=" + src.isMul + " from=" + src.from() + " to=" + src.to()
                        + " (removedFromTechBoosters=" + removed + ")");
            }
        }

        TargetFilterRegistry.announce("apply: rewrote " + rewroteSpecs + " BoostSpec(s), exempted "
                + exemptSpecs + " across " + TargetFilterRegistry.flags.size()
                + " flagged tech(s); unmatchedTechs=" + unmatchedTechs
                + ", unresolvedFilters=" + unresolvedFilters
                + ", techsWithNoBoosts=" + techsWithNoBoosts);

        DivAggregate.install();
    }

    /** Register a boostable as unfilterable. See {@link TargetFilters#markUnfilterable(Boostable)}. */
    static void markUnfilterable(Boostable bo) {
        if (bo != null) extraUnfilterable.add(bo);
    }

    /**
     * Drop the registrations from the previous game. {@code new INIT()} runs inside the GAME
     * constructor, so every {@code Boostable} — engine and mod alike — is a fresh instance per game
     * and the old entries could never match again; without this they would accumulate and keep the
     * previous game's boostable graph alive. Called from {@code initBeforeGameCreated}, which the
     * engine invokes per game start/load, before the marks come in at {@code initBeforeGameInited}.
     */
    static void resetUnfilterable() {
        extraUnfilterable.clear();
        classUnfilterable.clear();
    }

    /** Register a boostable as class-exempt. See {@link TargetFilters#markClassUnfilterable(Boostable)}. */
    static void markClassUnfilterable(Boostable bo) {
        if (bo != null) classUnfilterable.add(bo);
    }

    /**
     * True when no read-point of {@code bo} ever hands the engine a subject the filter could test,
     * so a {@link TargetFilteredBooster} on it could only ever return identity — the boost would
     * silently do nothing at every tech level, and would also be dropped from the effect tooltip
     * (BHoverer skips MUL entries equal to 1 / ADD entries equal to 0 unless {@code keepNops}).
     *
     * <p>The two engine cases are the {@code SuperBoostable<Royalty>}-backed keys. Their value is
     * read only through {@code SuperBoostable.get(Royalty)}, and the {@code SuperSpec.Wrap} that
     * pulls plain Boosters into that pipeline <em>discards the royalty</em> and evaluates at
     * {@code HCLASS_RACE.clP()} — the all-races/all-classes bucket, which no race or class filter
     * can match. {@code CIVIC_TRUST} has a second faction-scoped read-point on top of that
     * ({@code DipWarPlayer} reads it with a raw {@code Faction}). Compared by identity against the
     * live engine objects rather than by key string; {@code BOOSTABLES} is INIT-scoped, so these
     * are the same instances for the whole process.
     *
     * <p>Mod-registered keys with the same shape are added via {@link #markUnfilterable(Boostable)}
     * by whoever owns them — the host script knows its own read-points.
     */
    private static boolean isUnfilterable(Boostable bo) {
        if (bo == BOOSTABLES.CIVICS().bOpinion) return true; // CIVIC_OPINION
        if (bo == BOOSTABLES.CIVICS().TRUST) return true;    // CIVIC_TRUST
        return extraUnfilterable.contains(bo);
    }

    /** Resolve a scan {@link TargetFilterRegistry.Spec} into a live {@link SubjectFilter}; null if unsatisfiable. */
    private static SubjectFilter resolve(TargetFilterRegistry.Spec spec, Map<String, Race> raceByName, String techKey) {
        Race[] races = null;
        if (spec.raceNames != null) {
            // Same rule as the file scan: a race that didn't load is dropped, the rest still filter.
            // Only when none resolve is the whole filter abandoned.
            List<Race> found = new ArrayList<>(spec.raceNames.size());
            for (String name : spec.raceNames) {
                Race r = raceByName.get(name);
                if (r == null) {
                    TargetFilterRegistry.announce("  ! Race not in RACES.all(): " + name
                            + " for tech " + techKey + " (ignored)");
                } else {
                    found.add(r);
                }
            }
            if (found.isEmpty()) return null;
            races = found.toArray(new Race[0]);
        }

        HCLASS hclass = null;
        boolean exslave = false;
        if (spec.classToken != null) {
            if ("EXSLAVE".equals(spec.classToken)) {
                exslave = true;
            } else {
                hclass = classFor(spec.classToken);
                if (hclass == null) {
                    TargetFilterRegistry.announce("  ! Unknown TARGET_CLASS token: " + spec.classToken
                            + " for tech " + techKey + " (ignored)");
                    return null;
                }
            }
        }

        return new SubjectFilter(races, hclass, exslave);
    }

    private static HCLASS classFor(String token) {
        switch (token) {
            case "CITIZEN": return HCLASSES.CITIZEN();
            case "NOBLE":   return HCLASSES.NOBLE();
            case "SLAVE":   return HCLASSES.SLAVE();
            case "OTHER":   return HCLASSES.OTHER();
            default:        return null;
        }
    }

    private static String describe(TargetFilterRegistry.Spec spec) {
        StringBuilder sb = new StringBuilder();
        if (spec.raceNames != null) sb.append("race=").append(String.join("|", spec.raceNames));
        if (spec.classToken != null) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("class=").append(spec.classToken);
        }
        return sb.toString();
    }

    /** BoostSpecs.remove returns void; we check via size delta. */
    private static boolean removeBoostSpec(TECH tech, BoostSpec spec) {
        int before = tech.boosters.all().size();
        tech.boosters.remove(spec);
        return tech.boosters.all().size() < before;
    }

    /**
     * After PTech's BoostCompound has aggregated, the per-Boostable Boos are
     * built and cached — they don't re-read tech.boosters again. So we can safely
     * put the originals back into tech.boosters at that point: the tech-tree UI
     * iterates tech.boosters to render the effect list, but the runtime boost
     * pipeline no longer cares.
     */
    static void reAddOriginalsForUI() {
        if (!applierRan && !TargetFilterRegistry.flags.isEmpty()) {
            String m = "[sos-extended-boostables] [target-filter] ERROR: the TARGET_RACE/TARGET_CLASS applier"
                    + " never ran (it was queued on BOOSTING.waiting but the queue did not reach it). "
                    + TargetFilterRegistry.flags.size() + " flagged tech(s) will apply their boosts UNFILTERED"
                    + " to every subject, shown in tooltips as \"Technology\". Flagged: "
                    + new java.util.TreeSet<>(TargetFilterRegistry.flags.keySet());
            System.out.println(m);
            System.err.println(m);
            try {
                game.GAME.Warn(m); // pops up only with developer/debug on; harmless otherwise
            } catch (Throwable ignored) {
                // never let the diagnostic itself break game creation
            }
        }
        if (saved.isEmpty()) {
            TargetFilterRegistry.announce("re-add: nothing to do");
            return;
        }
        for (Saved s : saved) s.tech.boosters.push(s.original);
        TargetFilterRegistry.announce("re-added " + saved.size()
                + " BoostSpec(s) to tech.boosters for tech-tree UI display");
    }
}
