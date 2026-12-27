package com.proofix.agent.proof;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Where a running Java app's own classes come from, by its class path. With real programs: {@link JavaCodeProofTest}. */
class JavaCodeTest {

    @TempDir
    Path dir;
    private Path copy;

    @BeforeEach
    void copy() throws Exception {
        copy = dir.resolve("worktrees/x-before");
        source("app/src/main/java/com/acme/App.java", "package com.acme;\nclass App { static class In { } }");
        source("core/src/main/java/com/acme/core/Prices.java", "/* prices */\npackage com.acme.core;\npublic class Prices { }");
        source("app/src/main/kotlin/Tools.kt", "package com.acme.tools\nfun x() = 1\nclass Hammer");
        source("app/src/test/java/org/lib/Library.java", "package org.lib;\nclass Library { }");
        write(copy.resolve("app/target/classes/com/acme/App.class"), "app");
        write(copy.resolve("app/target/classes/com/acme/App$In.class"), "in");
    }

    private void source(String file, String text) throws Exception {
        write(copy.resolve(file), text);
    }

    private static void write(Path f, String text) throws Exception {
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }

    private static byte[] zip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(all)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                ZipEntry n = new ZipEntry(e.getKey());
                if (e.getKey().endsWith(".jar")) { // as Spring Boot stores them
                    CRC32 c = new CRC32();
                    c.update(e.getValue());
                    n.setMethod(ZipEntry.STORED);
                    n.setSize(e.getValue().length);
                    n.setCrc(c.getValue());
                }
                z.putNextEntry(n);
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return all.toByteArray();
    }

    private static byte[] jar(String... nameAndText) throws Exception {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < nameAndText.length; i += 2) m.put(nameAndText[i], nameAndText[i + 1].getBytes(StandardCharsets.UTF_8));
        return zip(m);
    }

    private static Path put(Path at, byte[] jar) throws Exception {
        Files.createDirectories(at.getParent());
        try (OutputStream o = Files.newOutputStream(at)) {
            o.write(jar);
        }
        return at;
    }

    private Path boot(byte[] core) throws Exception {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put("org/springframework/boot/loader/launch/JarLauncher.class", "x".getBytes());
        m.put("BOOT-INF/classes/com/acme/App.class", "app".getBytes());
        m.put("BOOT-INF/lib/library-1.0.jar", jar("org/lib/Library.class", "lib"));
        if (core != null) m.put("BOOT-INF/lib/core-1.0.jar", core);
        return put(copy.resolve("app/target/app.jar"), zip(m));
    }

    private JavaCode.Seen look(Set<Path> committed, Object... classPath) throws Exception {
        Properties p = new Properties();
        p.setProperty("user.dir", copy.toString());
        p.setProperty("java.class.path", String.join(File.pathSeparator, java.util.Arrays.stream(classPath).map(Object::toString).toList()));
        return JavaCode.look(p, copy, committed);
    }

    private JavaCode.Seen look(Object... classPath) throws Exception {
        return look(Set.of(), classPath);
    }

    private static final String JAR = "This copy is running classes from another folder, so DevBuddy can't compare. "
            + "Start the jar that each copy builds itself, with a path inside your project, for example \"java -jar target/app.jar\".";

    private static String part(String name) {
        return "This copy uses a part of your project that it didn't build itself (" + name + "), so DevBuddy can't compare. "
                + "Build all parts together from the top folder of your project, for example with \"mvnw package\", so that none comes from the local Maven store.";
    }

    @Test
    void theCopysOwnJarIsFine() throws Exception {
        assertNull(look(boot(null)).why());
        assertNull(look("app/target/app.jar").why(), "a path inside the copy's folder");
        assertNull(look("app/target/classes", put(dir.resolve("m2/repository/org/lib/library/1.0/library-1.0.jar"), jar("org/lib/Library.class", "lib"))).why(),
                "a library of the store, with the name of a test class");
        write(copy.resolve("core/target/classes/com/acme/core/Prices.class"), "new prices");
        assertNull(look(boot(jar("com/acme/core/Prices.class", "new prices"))).why(), "a module built in the copy");
    }

    @Test
    void aJarInAnotherFolderIsSeen() throws Exception {
        JavaCode.Seen s = look(put(dir.resolve("old/app.jar"), jar("com/acme/App.class", "app")));
        assertEquals(JAR, s.why());
        assertEquals("com.acme.App in " + dir.resolve("old/app.jar").toRealPath(), s.from());
        assertEquals(JAR, look(put(dir.resolve("worktrees/x-before-2/app.jar"), jar("com/acme/App.class", "app"))).why(), "a folder whose name only begins the same");
        assertEquals(JAR, look(put(dir.resolve("old/tools.jar"), jar("com/acme/tools/ToolsKt.class", "k"))).why(), "Kotlin");
    }

    @Test
    void aModuleOfTheLocalMavenStoreIsSeen() throws Exception {
        assertEquals(part("core-1.0.jar"), look(boot(jar("com/acme/core/Prices.class", "old prices"))).why(), "packed into the copy's jar, not built in the copy");
        write(copy.resolve("core/target/classes/com/acme/core/Prices.class"), "new prices");
        assertEquals(part("core-1.0.jar"), look(boot(jar("com/acme/core/Prices.class", "old prices"))).why(), "built in the copy, but the packed one is older");
        assertEquals(part("core-1.0.jar"), look("app/target/classes",
                put(dir.resolve(".m2/repository/com/acme/core/1.0/core-1.0.jar"), jar("com/acme/core/Prices.class", "new prices"))).why());
        assertNull(look("app/target/classes", "core/target/classes", dir.resolve(".m2/repository/com/acme/core/1.0/core-1.0.jar")).why(), "Java takes the first one");
    }

    @Test
    void aJarThatNamesOtherJarsIsFollowed() throws Exception {
        String old = put(dir.resolve("old/app.jar"), jar("com/acme/App.class", "app")).toUri().toString();
        assertEquals(JAR, look(put(copy.resolve("app/target/start.jar"), jar("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nClass-Path: " + old.substring(0, 40) + "\r\n " + old.substring(40) + "\r\n\r\n"))).why());
        put(copy.resolve("app/target/lib/app.jar"), jar("com/acme/App.class", "app"));
        assertNull(look(put(copy.resolve("app/target/thin.jar"), jar("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nClass-Path: lib/app.jar\r\n\r\n"))).why());
    }

    @Test
    void aJarThatIsInGitIsNotBuiltFromTheCode() throws Exception {
        Path jar = put(copy.resolve("app.jar"), jar("com/acme/App.class", "app"));
        assertEquals(Set.of(jar.toRealPath()), JavaCode.committed(copy).stream().filter(f -> f.toString().endsWith(".jar")).collect(java.util.stream.Collectors.toSet()));
        assertEquals(part("app.jar"), look(Set.of(jar.toRealPath()), jar).why());
    }

    @Test
    void whatCantBeKnownGetsNoVerdict() throws Exception {
        assertEquals(JavaCode.NOT_KNOWN, look(put(copy.resolve("server.jar"), jar("org/lib/Server.class", "x"))).why(), "a server that loads the app in its own way");
        assertEquals(List.of(), JavaCode.sources(Files.createDirectories(dir.resolve("a node app"))).stream().toList());
    }
}
