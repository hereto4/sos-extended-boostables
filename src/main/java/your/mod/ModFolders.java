package your.mod;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import game.VERSION;
import init.paths.ModInfo;

/**
 * Resolves files inside a loaded mod's active version folder ({@code V71}, {@code V71_92}, ...).
 *
 * <p>Since game v71.92 a mod may ship minor-version folders ({@code V<major>_<minor>}) alongside
 * plain {@code V<major>} ones, and {@link ModInfo} exposes the chosen folder only as an encoded
 * {@code gameVersion} (the old {@code majorVersion} field is gone). The engine's own resolver,
 * {@code ModInfo.getModFolder()}, is package-private, so this mirrors it exactly: use
 * {@code V<major>_<minor>} if that folder exists, otherwise {@code V<major>}. Keep it in step with
 * {@code init/paths/ModInfo.java} if the engine changes the rule again.
 */
public final class ModFolders {

    private ModFolders() {}

    /** The folder the engine loads for {@code m}, e.g. {@code <mod>/V71} or {@code <mod>/V71_92}. */
    public static Path versionFolder(ModInfo m) {
        int major = VERSION.versionMajor(m.gameVersion);
        int minor = VERSION.versionMinor(m.gameVersion);
        Path withMinor = Paths.get(m.absolutePath, "V" + major + "_" + minor);
        if (Files.isDirectory(withMinor))
            return withMinor;
        return Paths.get(m.absolutePath, "V" + major);
    }

    /** {@code file} inside {@link #versionFolder(ModInfo)}; it may not exist. */
    public static Path versionFile(ModInfo m, String file) {
        return versionFolder(m).resolve(file);
    }
}
