package com.proofix.agent.polyglot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which loaded modules count as the app's own code from another folder. The real thing: {@link OwnCodeProofTest}. */
class OwnCodeTest {

    @TempDir
    Path dir;
    private Path copy;

    @BeforeEach
    void copy() throws Exception {
        copy = dir.resolve("worktrees/repo-1-before");
        for (String f : List.of("manage.py", "src/shop/__init__.py", "src/shop/work.py", "backend/lib/tools.py", "vendor/__init__.py",
                "vendor/requests/__init__.py", "src/shop/types.py")) file(copy, f);
    }

    private static Path file(Path root, String name) throws Exception {
        Path f = root.resolve(name);
        Files.createDirectories(f.getParent());
        return Files.exists(f) ? f : Files.writeString(f, "");
    }

    private String module(String name, Path root, String file) throws Exception {
        return name + "\t" + file(root, file);
    }

    private OwnCode.Seen look(String... lines) {
        return OwnCode.look(List.of("library\t" + dir.resolve("Python/Lib") + "\n" + String.join("\n", lines) + "\nend\t"), copy, copy);
    }

    private List<String> strangers(String... lines) {
        return look(lines).strangers().stream().map(OwnCode.Stranger::module).toList();
    }

    @Test
    void theCopysCodeAndLibrariesAreFine() throws Exception {
        Path site = dir.resolve("env/Lib/site-packages");
        OwnCode.Seen s = look(module("__main__", copy, "manage.py"), module("shop", copy, "src/shop/__init__.py"), module("shop.work", copy, "src/shop/work.py"),
                module("requests", site, "requests/__init__.py"), module("flask.app", site, "flask/app.py"), module("types", dir.resolve("Python/Lib"), "types.py"),
                module("common", dir.resolve("company/libs"), "common/__init__.py"));
        assertTrue(s.own());
        assertEquals(List.of(), s.strangers(), "a vendored library, Python itself and a library of another folder are no code of this app");
    }

    @Test
    void theSameCodeFromAnotherFolderIsSeen() throws Exception {
        String main = module("__main__", copy, "manage.py");
        assertEquals(List.of("shop", "shop.work"), strangers(main, module("shop", dir.resolve("old/src"), "shop/__init__.py"), module("shop.work", dir.resolve("old/src"), "shop/work.py")));
        assertEquals(List.of("shop"), strangers(main, module("shop", dir.resolve("env/Lib/site-packages"), "shop/__init__.py")), "installed as a normal package");
        assertEquals(List.of("tools"), strangers(main, module("tools", dir.resolve("old/backend/lib"), "tools.py")), "a folder deeper in another checkout");
        assertEquals(List.of("shop"), strangers(main, module("shop", dir.resolve("worktrees/repo-1-before-2/src"), "shop/__init__.py")), "a folder whose name only begins the same");
    }

    @Test
    void anAppWithoutAnyCodeFromTheCopyIsSeen() throws Exception {
        assertFalse(look(module("__main__", dir.resolve("old"), "manage.py")).own());
    }

    /** gunicorn: the first process has none of the app's code, its workers do. */
    @Test
    void allProcessesCountTogether() throws Exception {
        String master = module("gunicorn", dir.resolve("env/Lib/site-packages"), "gunicorn/__init__.py");
        OwnCode.Seen s = OwnCode.look(List.of(master, module("shop", copy, "src/shop/__init__.py")), copy, copy);
        assertTrue(s.own() && s.strangers().isEmpty());
        assertEquals(1, OwnCode.look(List.of(master, module("shop", copy, "src/shop/__init__.py"), module("shop", dir.resolve("old/src"), "shop/__init__.py")), copy, copy).strangers().size());
    }
}
