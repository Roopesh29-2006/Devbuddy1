package com.proofix.runner.graph.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.UnaryOperator;

/**
 * [SEC] Verifies the Relate native library before Relate loads it.
 *
 * <p>Relate 1.2.0 extracts its bundled native to {@code <cache>/<version>/<key>-<sha16>/<lib>} and
 * loads any regular file already at that path without hashing it, so a replaced file would be
 * loaded. This class points {@code relate.native.cache} at a runner-owned directory, checks the
 * bundled bytes against SHA-256 values pinned here, writes them to exactly that path (temp file +
 * atomic move) unless a file with the pinned hash is already there, and hashes the final file
 * before the first {@code Database.open}. {@code RELATE_LIB} (Relate's override) is refused.
 *
 * <p>Residual risk (security backlog): a process running as the same user could swap the file
 * between this check and Relate's load.
 */
public final class RelateNative {
    private RelateNative() {}

    /** The Relate version the pins below belong to; must match the jar's relate.properties. */
    public static final String RELATE_VERSION = "1.2.0";

    /** Tests (and packagers) may set the runner-owned directory with this system property. */
    public static final String DIR_PROPERTY = "devbuddy.native.dir";
    static final String RELATE_CACHE_PROPERTY = "relate.native.cache";
    static final String RELATE_OVERRIDE_ENV = "RELATE_LIB";

    /** A bundled native: its platform key, file name and pinned SHA-256 (hex). */
    public record Pin(String key, String fileName, String sha256) {
        String resource() {
            return "native/" + key + "/" + fileName;
        }
    }

    /** DATA: SHA-256 of each native bundled in ai.relatedb:relate:1.2.0 (RelateNativeTest re-checks). */
    public static final Map<String, Pin> PINS = Map.of(
            "darwin-arm64", new Pin("darwin-arm64", "librelate_ffi.dylib",
                    "010d538320266a9640343e28a555e872b3dab3c8fea3319b385c603a4987225f"),
            "darwin-x64", new Pin("darwin-x64", "librelate_ffi.dylib",
                    "35c8adaa65d345da37dcdb9d4e6028be17a53159b72fbfe564199919e3d519a4"),
            "linux-arm64", new Pin("linux-arm64", "librelate_ffi.so",
                    "dd8c90e1698e3ccb7d5065a087168b4b62377c462c5dcac85235ca03d0232752"),
            "linux-x64", new Pin("linux-x64", "librelate_ffi.so",
                    "77cc208d384bb809134b3f1cdcf2fd489c4150592618f0d461eb718b620c645b"),
            "win32-x64", new Pin("win32-x64", "relate_ffi.dll",
                    "c46d931ded650412f84b5c9fe941b0d776dd812346bbccce3495628b05669835"));

    /** Fixed-text failure; never carries file contents or library messages. */
    public static final class NativeException extends Exception {
        public NativeException(String message) {
            super(message);
        }
    }

    private static volatile Path verified;

    /**
     * Verifies (once per JVM) and returns the native Relate will load. Call before any Relate use;
     * {@link GraphStore} does.
     */
    public static synchronized Path ensureVerified() throws NativeException {
        if (verified != null) return verified;
        refuseOverride(System::getenv);
        if (!RELATE_VERSION.equals(bundledVersion())) {
            throw new NativeException("Relate version differs from the pinned native hashes");
        }
        Pin pin = PINS.get(platformKey(System.getProperty("os.name"), System.getProperty("os.arch")));
        if (pin == null) throw new NativeException("no verified Relate native for this platform");
        Path dir = runnerDir(System::getenv, System.getProperty(DIR_PROPERTY), System.getProperty("user.home"),
                System.getProperty("os.name"));
        Path lib = verifyInto(dir, pin);
        System.setProperty(RELATE_CACHE_PROPERTY, dir.toString());
        verified = lib;
        return lib;
    }

    static void refuseOverride(UnaryOperator<String> env) throws NativeException {
        String v = env.apply(RELATE_OVERRIDE_ENV);
        if (v != null && !v.isEmpty()) {
            throw new NativeException("RELATE_LIB is set; the runner only loads its verified Relate native");
        }
    }

    /** The path Relate 1.2.0 loads from for this cache directory and pin. */
    static Path expectedPath(Path dir, Pin pin) {
        return dir.resolve(RELATE_VERSION).resolve(pin.key() + "-" + pin.sha256().substring(0, 16))
                .resolve(pin.fileName());
    }

    /** Ensures a file with the pinned hash is at the expected path under {@code dir}; returns it. */
    static Path verifyInto(Path dir, Pin pin) throws NativeException {
        Path lib = expectedPath(dir.toAbsolutePath().normalize(), pin);
        try {
            if (Files.isRegularFile(lib, LinkOption.NOFOLLOW_LINKS) && pin.sha256().equals(sha256(lib))) return lib;
            if (Files.isDirectory(lib, LinkOption.NOFOLLOW_LINKS)) {
                throw new NativeException("Relate native path is a directory");
            }
            byte[] bytes = bundled(pin);
            if (!pin.sha256().equals(sha256(bytes))) {
                throw new NativeException("bundled Relate native does not match its pinned hash");
            }
            Files.createDirectories(lib.getParent());
            Path tmp = Files.createTempFile(lib.getParent(), ".devbuddy-native-", ".tmp");
            try {
                Files.write(tmp, bytes);
                try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                    ch.force(true);
                }
                Files.move(tmp, lib, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
            if (!Files.isRegularFile(lib, LinkOption.NOFOLLOW_LINKS) || !pin.sha256().equals(sha256(lib))) {
                throw new NativeException("Relate native could not be verified after writing");
            }
            return lib;
        } catch (IOException e) {
            throw new NativeException("Relate native could not be prepared");
        }
    }

    /** Relate's platform key for os.name/os.arch, or null when Relate bundles no native for it. */
    static String platformKey(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        boolean arm64 = arch.equals("aarch64") || arch.equals("arm64");
        if (os.startsWith("windows")) return x64 ? "win32-x64" : null;
        if (os.startsWith("mac") || os.startsWith("darwin")) return x64 ? "darwin-x64" : arm64 ? "darwin-arm64" : null;
        if (os.startsWith("linux")) return x64 ? "linux-x64" : arm64 ? "linux-arm64" : null;
        return null;
    }

    /** The runner-owned directory: the property, else the user cache dir + DevBuddy/relate-native. */
    static Path runnerDir(UnaryOperator<String> env, String property, String userHome, String osName)
            throws NativeException {
        if (property != null && !property.isEmpty()) return Path.of(property);
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        Path base;
        if (os.startsWith("windows")) {
            String local = env.apply("LOCALAPPDATA");
            if (local == null || local.isEmpty()) throw new NativeException("LOCALAPPDATA is not set");
            base = Path.of(local);
        } else if (os.startsWith("mac") || os.startsWith("darwin")) {
            base = home(userHome).resolve("Library").resolve("Caches");
        } else {
            String xdg = env.apply("XDG_CACHE_HOME");
            base = xdg != null && !xdg.isEmpty() && Path.of(xdg).isAbsolute() ? Path.of(xdg) : home(userHome).resolve(".cache");
        }
        return base.resolve("DevBuddy").resolve("relate-native");
    }

    private static Path home(String userHome) throws NativeException {
        if (userHome == null || userHome.isEmpty() || userHome.equals("?")) {
            throw new NativeException("user home is not set; set -D" + DIR_PROPERTY);
        }
        return Path.of(userHome);
    }

    static byte[] bundled(Pin pin) throws IOException, NativeException {
        try (InputStream in = RelateNative.class.getClassLoader().getResourceAsStream(pin.resource())) {
            if (in == null) throw new NativeException("the Relate native for this platform is not bundled");
            return in.readAllBytes();
        }
    }

    static String bundledVersion() throws NativeException {
        try (InputStream in = RelateNative.class.getClassLoader().getResourceAsStream("ai/relatedb/relate.properties")) {
            if (in == null) throw new NativeException("Relate version stamp is missing");
            Properties p = new Properties();
            p.load(in);
            return p.getProperty("version");
        } catch (IOException e) {
            throw new NativeException("Relate version stamp is unreadable");
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest md = digest();
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
