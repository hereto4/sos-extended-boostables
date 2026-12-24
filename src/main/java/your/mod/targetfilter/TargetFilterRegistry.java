package your.mod.targetfilter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import init.paths.PATHS;
import snake2d.LOG;
import snake2d.util.file.Json;

/**
 * Pre-scans {@code assets/init/tech/*.txt} across every enabled mod (in load
 * order) and records which TECH nodes declare a {@code TARGET_RACE} and/or a
 * {@code TARGET_CLASS}.
 *
 * <ul>
 *   <li>Valid race names are enumerated dynamically by listing
 *       {@code assets/init/race/*.txt}, so race mods picked up by the engine are
 *       accepted here too.</li>
 *   <li>Valid class tokens are a fixed set ({@link #KNOWN_CLASSES}) — the engine's
 *       {@code HCLASSES} isn't constructed yet at {@code initBeforeGameCreated}
 *       time, and the player-facing classes never change. Tokens are resolved to
 *       live {@code HCLASS} instances later, in {@link TargetFilterApplier}.</li>
 * </ul>
 *
 * <p>Must run in {@code initBeforeGameCreated()} so the recorded flags are
 * available when {@link TargetFilterApplier} reaches in during
 * {@code initBeforeGameInited()}.
 *
 * <p>Generalized from the standalone target-race-tech mod's
 * {@code TargetRaceRegistry} to also carry the class token.
 */
final class TargetFilterRegistry {

    static final String KEY_RACE = "TARGET_RACE";
    static final String KEY_CLASS = "TARGET_CLASS";

    /**
     * Accepted {@code TARGET_CLASS} tokens. {@code CITIZEN/NOBLE/SLAVE/OTHER} map
     * to the engine {@code HCLASS} of the same key; {@code EXSLAVE} is synthetic
     * (arrival cause == EMANCIPATED — see {@link SubjectFilter}). Fixed set,
     * because the engine's {@code HCLASSES} is not yet constructed when the scan
     * runs (GAME ctor, before {@code new INIT()}).
     */
    static final Set<String> KNOWN_CLASSES = new LinkedHashSet<>(
            Arrays.asList("CITIZEN", "NOBLE", "SLAVE", "OTHER", "EXSLAVE"));

    /** TECH.key (== "${treeFileKey}_${nodeName}") -> the target spec for that tech. */
    static final Map<String, Spec> flags = new HashMap<>();

    /** Race names found in {@code assets/init/race/*.txt} (no extension), raw case. */
    static final Set<String> knownRaces = new HashSet<>();

    /** What a single tech wants to target. At least one of the two is non-null. */
    static final class Spec {
        /**
         * Nullable; never empty when set. Raw race keys, e.g. {@code [CRETONIAN, HUMAN]}, in file
         * order with duplicates dropped. A subject matches when its race is <em>any</em> of them.
         */
        List<String> raceNames;
        String classToken; // nullable — uppercased, one of KNOWN_CLASSES
    }

    private TargetFilterRegistry() {}

    static void scanTechFiles() {
        flags.clear();
        knownRaces.clear();
        announce("scan starting");

        scanRaceNames();
        if (knownRaces.isEmpty())
            announce("WARNING: no race files under assets/init/race; TARGET_RACE validation will reject everything");
        else
            announce("known races (" + knownRaces.size() + "): " + knownRaces);
        announce("known classes: " + KNOWN_CLASSES);

        PATHS.ResFolder techDir;
        try {
            techDir = new PATHS.ResFolder("tech", false);
        } catch (Throwable t) {
            announce("ABORT: PATHS not initialized: " + t);
            return;
        }

        String[] files = techDir.init.getFiles();
        int raceFlags = 0, classFlags = 0;
        for (String fileKey : files) {
            Path path = techDir.init.get(fileKey);
            Json fileJson = new Json(path);
            if (!fileJson.has("TECHS")) continue;
            Json techs = fileJson.json("TECHS");
            for (String nodeName : techs.keys()) {
                Json node = techs.json(nodeName);
                // Before the TARGET_* check: a malformed list can swallow TARGET_RACE itself.
                warnMalformedKeys(path, nodeName, node);
                boolean hasRace = node.has(KEY_RACE);
                boolean hasClass = node.has(KEY_CLASS);
                if (!hasRace && !hasClass) continue;

                Spec spec = new Spec();

                if (hasRace) {
                    List<String> races = readRaces(node, path, nodeName);
                    if (!races.isEmpty()) spec.raceNames = races;
                }

                if (hasClass) {
                    String raw = node.value(KEY_CLASS);
                    String cl = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
                    if (cl.isEmpty()) {
                        announce("  ! " + path + " tech=" + nodeName + ": empty TARGET_CLASS (ignored)");
                    } else if (!KNOWN_CLASSES.contains(cl)) {
                        announce("  ! " + path + " tech=" + nodeName + ": TARGET_CLASS='" + cl
                                + "' not one of " + KNOWN_CLASSES + " (ignored)");
                    } else {
                        spec.classToken = cl;
                    }
                }

                if (spec.raceNames == null && spec.classToken == null) continue; // all constraints invalid

                String techKey = fileKey + "_" + nodeName;
                flags.put(techKey, spec);
                if (spec.raceNames != null) raceFlags++;
                if (spec.classToken != null) classFlags++;
                announce("  + flagged tech=" + techKey
                        + (spec.raceNames != null ? " TARGET_RACE=" + spec.raceNames : "")
                        + (spec.classToken != null ? " TARGET_CLASS=" + spec.classToken : ""));
            }
        }
        announce("scan complete; " + flags.size() + " tech(s) flagged (race=" + raceFlags
                + ", class=" + classFlags + ") across " + files.length + " file(s)");

        if (!flags.isEmpty()) {
            // Runs in initBeforeGameCreated (GAME-ctor), before new TECHS() parses
            // tech files — so the engine's checkUnused() never emits an
            // "unknown key: TARGET_*" line to stderr. Only suppress when we
            // actually flagged a tech, to leave other mods' warnings intact when
            // neither key is in use.
            ParseWarningSuppressor.suppressUnknownKeyWarnings();
        }
    }

    /**
     * Reads {@code TARGET_RACE} in either form: a single value ({@code TARGET_RACE: CRETONIAN,}) or a
     * bracketed list ({@code TARGET_RACE: [CRETONIAN, HUMAN,],}). Returns the known races in file
     * order, duplicates dropped; unknown and empty entries are reported and skipped, so a list
     * naming a race whose mod isn't installed still filters on the races that are. Empty result =
     * no usable race constraint.
     *
     * <p>The unbracketed {@code TARGET_RACE: A, B,} can't be supported: the engine's parser ends a
     * bare value at the first comma, so this only ever sees {@code A}. {@link #warnMalformedKeys}
     * reports what happened to the rest.
     */
    private static List<String> readRaces(Json node, Path path, String nodeName) {
        String[] raw = node.arrayIs(KEY_RACE)
                ? node.values(KEY_RACE)
                : new String[] { node.value(KEY_RACE) };

        Set<String> races = new LinkedHashSet<>();
        for (String r : raw) {
            String race = r == null ? "" : r.trim();
            if (race.isEmpty()) continue;
            if (!knownRaces.contains(race)) {
                announce("  ! " + path + " tech=" + nodeName + ": TARGET_RACE entry '" + race
                        + "' not a known race (ignored)");
            } else {
                races.add(race);
            }
        }
        if (races.isEmpty())
            announce("  ! " + path + " tech=" + nodeName + ": TARGET_RACE names no known race (ignored)");
        return new ArrayList<>(races);
    }

    /**
     * Reports keys that can only come from a list written without brackets. The engine's parser
     * ends a bare value at the first comma, then reads the leftovers <em>and the next line</em> as
     * one key, up to the next ':'. So
     * <pre>
     *     TARGET_RACE: CRETONIAN, HUMAN,
     *     BOOST: { ... },
     * </pre>
     * yields {@code TARGET_RACE = CRETONIAN} plus a key {@code "HUMAN,\n BOOST"}, and the tech
     * silently loses its BOOST block. The engine's own "unknown key" warning would normally flag it,
     * but {@link ParseWarningSuppressor} turns those warnings off, so this check replaces it. A
     * real key never contains a comma or a line break, so this never fires on a valid file.
     */
    private static void warnMalformedKeys(Path path, String nodeName, Json node) {
        for (String key : node.keys()) {
            if (key.indexOf(',') < 0 && key.indexOf('\n') < 0 && key.indexOf('\r') < 0) continue;
            String[] lines = key.split("[\\r\\n]+");
            String swallowed = lines[lines.length - 1].trim();
            String m = "[sos-extended-boostables] [target-filter] ERROR: " + path + " tech=" + nodeName
                    + ": malformed key '" + key.replaceAll("\\s+", " ").trim() + "'. A value list was"
                    + " written without brackets (e.g. 'TARGET_RACE: A, B,'), so the key on the next line"
                    + (swallowed.isEmpty() ? "" : " ('" + swallowed + "')")
                    + " was swallowed and its value is lost. Write lists in brackets:"
                    + " 'TARGET_RACE: [A, B,],'.";
            System.out.println(m);
            System.err.println(m);
        }
    }

    /** Lists race files directly under assets/init/race/ (excludes subfolders like sprite/, home/, ...). */
    private static void scanRaceNames() {
        try {
            PATHS.ResFolder raceDir = new PATHS.ResFolder("race", false);
            for (String fileKey : raceDir.init.getFiles())
                knownRaces.add(fileKey);
        } catch (Throwable t) {
            announce("ABORT race scan: " + t);
        }
    }

    static void announce(String msg) {
        LOG.ln("[target-filter] " + msg);
    }
}
