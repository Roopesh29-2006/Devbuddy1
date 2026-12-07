package com.proofix.runner.polyglot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.detect.StackDetector;
import com.proofix.runner.detect.model.Detection;
import com.proofix.runner.detect.model.Role;
import com.proofix.runner.detect.model.Stack;
import com.proofix.runner.scan.Limits;
import com.proofix.runner.scan.Scanner;
import com.proofix.runner.scan.model.ScanResult;
import com.proofix.runner.scan.model.ScannedFile;
import com.proofix.runner.scan.model.Warning;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Universal multi-language repository analyzer.
 * Supports Java (Spring/Maven/Gradle), Python (FastAPI/Flask/Django/uvicorn),
 * Node.js (Express/Next.js/Fastify/NestJS), Go (net/http/Gin/Fiber/Echo),
 * Rust (Actix/Axum/Rocket), and generic HTTP applications.
 */
public final class PolyglotAnalyzer {
    private PolyglotAnalyzer() {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MAX_READ_BYTES = 256 * 1024;
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");

    private static final Pattern SERVER_PORT_YAML = Pattern.compile("(?m)^\\s*port\\s*:\\s*(\\d{2,5})\\b");
    private static final Pattern SERVER_PORT_PROPS = Pattern.compile("(?m)^\\s*server\\.port\\s*=\\s*(\\d{2,5})\\b");
    private static final Pattern FASTAPI_APP = Pattern.compile("(?m)^\\s*(\\w+)\\s*=\\s*FastAPI\\s*\\(");
    private static final Pattern FLASK_APP = Pattern.compile("(?m)^\\s*(\\w+)\\s*=\\s*Flask\\s*\\(");
    private static final Pattern PORT_NUMBER = Pattern.compile("(?:PORT|port|listen|ListenAndServe)\\D{0,12}(\\d{4,5})\\b");

    public static RepoAnalysis analyze(Path repoRoot) throws IOException {
        Path root = repoRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("Repository directory does not exist: " + root);
        }
        ScanResult scan = Scanner.forRepo(Limits.DEFAULTS).scan(root);
        Detection detection = new StackDetector(Limits.DEFAULTS.maxMarkerBytes()).detect(scan);
        return analyze(scan, detection);
    }

    public static RepoAnalysis analyze(ScanResult scan, Detection detection) {
        Path root = scan.root();
        String repoName = root.getFileName() != null ? root.getFileName().toString() : "repository";

        List<PolyglotEndpoint> endpoints = PolyglotEndpointScanner.scan(root, scan.files());
        List<PolyglotStack> stacks = new ArrayList<>();

        for (Stack s : detection.stacks()) {
            stacks.add(enrichStack(root, s, scan.files(), endpoints));
        }

        if (stacks.isEmpty()) {
            stacks.add(detectFallbackStack(root, scan.files(), endpoints));
        }

        PolyglotStack primary = pickPrimary(stacks, detection);
        String healthPath = pickHealthPath(primary.healthPath(), endpoints);
        boolean hasJava = stacks.stream().anyMatch(s -> "java".equals(s.language()));

        List<String> warnings = new ArrayList<>();
        for (Warning w : scan.warnings()) {
            warnings.add(w.code() + ": " + w.message());
        }
        for (Warning w : detection.warnings()) {
            warnings.add(w.code() + ": " + w.message());
        }

        return new RepoAnalysis(
                repoName,
                root,
                primary.language(),
                primary.framework(),
                primary.runtime(),
                primary.defaultPort(),
                "http://127.0.0.1:" + primary.defaultPort(),
                healthPath,
                primary.installCommand(),
                primary.startCommand(),
                primary.startCommandDisplay(),
                stacks,
                endpoints,
                scan.files().size(),
                hasJava,
                warnings
        );
    }

    private static PolyglotStack enrichStack(Path repoRoot, Stack s, List<ScannedFile> files, List<PolyglotEndpoint> endpoints) {
        Path stackDir = ".".equals(s.path()) ? repoRoot : repoRoot.resolve(s.path());
        List<String> evidence = new ArrayList<>();
        if (s.evidence() != null && s.evidence().confirmReason() != null) {
            evidence.add(s.evidence().confirmReason());
        }

        return switch (s.kind()) {
            case "java-maven" -> analyzeJavaMaven(repoRoot, stackDir, s, files, endpoints, evidence);
            case "java-gradle" -> analyzeJavaGradle(repoRoot, stackDir, s, files, endpoints, evidence);
            case "python" -> analyzePython(stackDir, s, files, endpoints, evidence);
            case "nextjs" -> analyzeNextJs(stackDir, s, evidence);
            case "node" -> analyzeNode(stackDir, s, endpoints, evidence);
            case "go" -> analyzeGo(stackDir, s, endpoints, evidence);
            case "rust" -> analyzeRust(stackDir, s, endpoints, evidence);
            case "ruby" -> new PolyglotStack("ruby", "rails/ruby", "Ruby", s.path(), s.role(), 3000, "/",
                    List.of("bundle", "install"), List.of("bundle", "exec", "rails", "server"),
                    "bundle exec rails server", evidence);
            case "php" -> new PolyglotStack("php", "php", "PHP", s.path(), s.role(), 8000, "/",
                    List.of("composer", "install"), List.of("php", "-S", "127.0.0.1:8000"),
                    "php -S 127.0.0.1:8000", evidence);
            case "dotnet" -> new PolyglotStack("dotnet", "aspnet", ".NET", s.path(), s.role(), 5000, "/",
                    List.of("dotnet", "restore"), List.of("dotnet", "run"),
                    "dotnet run", evidence);
            default -> new PolyglotStack("generic", s.kind(), "HTTP", s.path(), s.role(), 8080, "/",
                    List.of(), List.of(), "", evidence);
        };
    }

    private static PolyglotStack analyzeJavaMaven(Path repoRoot, Path stackDir, Stack s,
                                                  List<ScannedFile> files, List<PolyglotEndpoint> endpoints,
                                                  List<String> evidence) {
        String pomText = readTextSafe(stackDir.resolve("pom.xml"));
        boolean isSpring = pomText.contains("spring-boot");
        boolean hasActuator = pomText.contains("spring-boot-starter-actuator");
        String framework = isSpring ? "spring-boot" : "java-maven";
        if (isSpring) evidence.add("spring-boot in pom.xml");

        int port = detectSpringPort(repoRoot, s.path(), files);
        String healthPath = hasActuator ? "/actuator/health" : pickHealthPath("/", endpoints);

        String mvnCmd = resolveMavenWrapper(repoRoot, stackDir);
        List<String> startCmd = isSpring
                ? List.of(mvnCmd, "spring-boot:run")
                : List.of(mvnCmd, "test-compile");
        List<String> installCmd = List.of(mvnCmd, "package", "-DskipTests");

        return new PolyglotStack("java", framework, "Java (Maven)", s.path(), s.role(), port, healthPath,
                installCmd, startCmd, String.join(" ", startCmd), evidence);
    }

    private static PolyglotStack analyzeJavaGradle(Path repoRoot, Path stackDir, Stack s,
                                                   List<ScannedFile> files, List<PolyglotEndpoint> endpoints,
                                                   List<String> evidence) {
        String buildText = readTextSafe(stackDir.resolve("build.gradle"))
                + readTextSafe(stackDir.resolve("build.gradle.kts"));
        boolean isSpring = buildText.contains("spring-boot");
        boolean hasActuator = buildText.contains("spring-boot-starter-actuator");
        String framework = isSpring ? "spring-boot" : "java-gradle";
        if (isSpring) evidence.add("spring-boot in build.gradle");

        int port = detectSpringPort(repoRoot, s.path(), files);
        String healthPath = hasActuator ? "/actuator/health" : pickHealthPath("/", endpoints);

        String gradleCmd = resolveGradleWrapper(repoRoot, stackDir);
        List<String> startCmd = isSpring ? List.of(gradleCmd, "bootRun") : List.of(gradleCmd, "run");
        List<String> installCmd = List.of(gradleCmd, "build", "-x", "test");

        return new PolyglotStack("java", framework, "Java (Gradle)", s.path(), s.role(), port, healthPath,
                installCmd, startCmd, String.join(" ", startCmd), evidence);
    }

    private static PolyglotStack analyzePython(Path stackDir, Stack s, List<ScannedFile> files,
                                               List<PolyglotEndpoint> endpoints, List<String> evidence) {
        String reqs = (readTextSafe(stackDir.resolve("requirements.txt")) + "\n"
                + readTextSafe(stackDir.resolve("pyproject.toml")) + "\n"
                + readTextSafe(stackDir.resolve("Pipfile"))).toLowerCase(Locale.ROOT);

        String entryFile = findPythonEntry(stackDir);
        String entryText = entryFile != null ? readTextSafe(stackDir.resolve(entryFile)) : "";

        String framework = "python-http";
        int port = 8000;
        List<String> startCmd;
        String pyBin = IS_WINDOWS ? "python" : "python3";

        if (reqs.contains("fastapi") || entryText.contains("FastAPI(")) {
            framework = "fastapi";
            evidence.add("FastAPI detected");
            String mod = entryFile != null ? stripExt(entryFile) : "main";
            String appVar = extractVar(entryText, FASTAPI_APP, "app");
            port = detectPortInText(entryText, 8000);
            startCmd = List.of(pyBin, "-m", "uvicorn", mod + ":" + appVar, "--host", "127.0.0.1", "--port", String.valueOf(port));
        } else if (reqs.contains("django") || Files.isRegularFile(stackDir.resolve("manage.py"))) {
            framework = "django";
            evidence.add("Django detected");
            port = 8000;
            startCmd = List.of(pyBin, "manage.py", "runserver", "127.0.0.1:" + port);
        } else if (reqs.contains("flask") || entryText.contains("Flask(")) {
            framework = "flask";
            evidence.add("Flask detected");
            port = detectPortInText(entryText, 5000);
            if (entryFile != null) {
                startCmd = List.of(pyBin, entryFile);
            } else {
                startCmd = List.of(pyBin, "-m", "flask", "run", "--host", "127.0.0.1", "--port", String.valueOf(port));
            }
        } else if (reqs.contains("uvicorn") || reqs.contains("starlette")) {
            framework = "starlette/uvicorn";
            evidence.add("ASGI/uvicorn detected");
            String mod = entryFile != null ? stripExt(entryFile) : "main";
            startCmd = List.of(pyBin, "-m", "uvicorn", mod + ":app", "--host", "127.0.0.1", "--port", "8000");
        } else {
            port = detectPortInText(entryText, 8000);
            startCmd = entryFile != null
                    ? List.of(pyBin, entryFile)
                    : List.of(pyBin, "-m", "http.server", String.valueOf(port));
        }

        List<String> installCmd = Files.isRegularFile(stackDir.resolve("requirements.txt"))
                ? List.of(pyBin, "-m", "pip", "install", "-r", "requirements.txt")
                : List.of();

        String healthPath = pickHealthPath("/", endpoints);
        return new PolyglotStack("python", framework, "Python 3", s.path(), s.role(), port, healthPath,
                installCmd, startCmd, String.join(" ", startCmd), evidence);
    }

    private static PolyglotStack analyzeNextJs(Path stackDir, Stack s, List<String> evidence) {
        String language = Files.isRegularFile(stackDir.resolve("tsconfig.json")) ? "typescript" : "javascript";
        String npm = IS_WINDOWS ? "npm.cmd" : "npm";
        evidence.add("Next.js config detected");
        List<String> installCmd = List.of(npm, "install");
        List<String> startCmd = List.of(npm, "run", "dev");
        return new PolyglotStack(language, "nextjs", "Node.js (Next.js)", s.path(), "fullstack", 3000, "/",
                installCmd, startCmd, "npm run dev", evidence);
    }

    private static PolyglotStack analyzeNode(Path stackDir, Stack s, List<PolyglotEndpoint> endpoints, List<String> evidence) {
        boolean isTs = Files.isRegularFile(stackDir.resolve("tsconfig.json"));
        String language = isTs ? "typescript" : "javascript";
        String pkgText = readTextSafe(stackDir.resolve("package.json"));
        String framework = "node-http";
        String npm = IS_WINDOWS ? "npm.cmd" : "npm";
        List<String> startCmd = List.of(npm, "start");
        String startDisplay = "npm start";
        int port = 3000;

        try {
            JsonNode root = JSON.readTree(pkgText);
            if (root != null && root.isObject()) {
                if (hasDep(root, "@nestjs/core")) framework = "nestjs";
                else if (hasDep(root, "fastify")) framework = "fastify";
                else if (hasDep(root, "express")) framework = "express";
                else if (hasDep(root, "hono")) framework = "hono";
                else if (hasDep(root, "koa")) framework = "koa";
                else if (hasDep(root, "next")) framework = "nextjs";
                else if (hasDep(root, "vite")) {
                    framework = "vite";
                    port = 5173;
                }
                evidence.add("framework " + framework + " from package.json");

                JsonNode scripts = root.get("scripts");
                if (scripts != null && scripts.hasNonNull("start")) {
                    startCmd = List.of(npm, "start");
                    startDisplay = "npm start";
                } else if (scripts != null && scripts.hasNonNull("dev")) {
                    startCmd = List.of(npm, "run", "dev");
                    startDisplay = "npm run dev";
                } else if (root.hasNonNull("main")) {
                    String mainFile = root.get("main").asText();
                    startCmd = List.of("node", mainFile);
                    startDisplay = "node " + mainFile;
                }
            }
        } catch (IOException ignored) {
            // keep defaults
        }

        // Check common entry files for explicit port
        for (String candidate : List.of("index.js", "server.js", "app.js", "src/index.js", "src/server.js", "src/index.ts", "src/main.ts")) {
            Path p = stackDir.resolve(candidate);
            if (Files.isRegularFile(p)) {
                port = detectPortInText(readTextSafe(p), port);
                break;
            }
        }

        List<String> installCmd = List.of(npm, "install");
        String healthPath = pickHealthPath("/", endpoints);
        return new PolyglotStack(language, framework, "Node.js", s.path(), s.role(), port, healthPath,
                installCmd, startCmd, startDisplay, evidence);
    }

    private static PolyglotStack analyzeGo(Path stackDir, Stack s, List<PolyglotEndpoint> endpoints, List<String> evidence) {
        String goMod = readTextSafe(stackDir.resolve("go.mod"));
        String framework = "go-http";
        if (goMod.contains("github.com/gin-gonic/gin")) framework = "gin";
        else if (goMod.contains("github.com/gofiber/fiber")) framework = "fiber";
        else if (goMod.contains("github.com/labstack/echo")) framework = "echo";
        else if (goMod.contains("github.com/go-chi/chi")) framework = "chi";
        evidence.add("Go module (" + framework + ")");

        String mainGo = readTextSafe(stackDir.resolve("main.go"));
        int port = detectPortInText(mainGo, 8080);

        List<String> installCmd = List.of("go", "mod", "download");
        List<String> startCmd = List.of("go", "run", ".");
        return new PolyglotStack("go", framework, "Go", s.path(), s.role(), port, pickHealthPath("/", endpoints),
                installCmd, startCmd, "go run .", evidence);
    }

    private static PolyglotStack analyzeRust(Path stackDir, Stack s, List<PolyglotEndpoint> endpoints, List<String> evidence) {
        String cargo = readTextSafe(stackDir.resolve("Cargo.toml"));
        String framework = "rust-http";
        int port = 8080;
        if (cargo.contains("actix-web")) framework = "actix-web";
        else if (cargo.contains("axum")) {
            framework = "axum";
            port = 3000;
        } else if (cargo.contains("rocket")) {
            framework = "rocket";
            port = 8000;
        } else if (cargo.contains("warp")) {
            framework = "warp";
            port = 3030;
        }
        evidence.add("Cargo.toml (" + framework + ")");

        List<String> installCmd = List.of("cargo", "build");
        List<String> startCmd = List.of("cargo", "run");
        return new PolyglotStack("rust", framework, "Rust (Cargo)", s.path(), s.role(), port, pickHealthPath("/", endpoints),
                installCmd, startCmd, "cargo run", evidence);
    }

    private static PolyglotStack detectFallbackStack(Path repoRoot, List<ScannedFile> files, List<PolyglotEndpoint> endpoints) {
        Map<String, Integer> extCounts = new LinkedHashMap<>();
        for (ScannedFile f : files) {
            int dot = f.fileName().lastIndexOf('.');
            if (dot > 0) {
                String ext = f.fileName().substring(dot + 1).toLowerCase(Locale.ROOT);
                extCounts.merge(ext, 1, Integer::sum);
            }
        }
        String pyBin = IS_WINDOWS ? "python" : "python3";
        if (extCounts.getOrDefault("py", 0) > 0) {
            String entry = findPythonEntry(repoRoot);
            List<String> start = entry != null ? List.of(pyBin, entry) : List.of();
            return new PolyglotStack("python", "python-script", "Python 3", ".", Role.BACKEND, 8000,
                    pickHealthPath("/", endpoints), List.of(), start, String.join(" ", start),
                    List.of("Python source files detected"));
        }
        if (extCounts.getOrDefault("js", 0) > 0 || extCounts.getOrDefault("ts", 0) > 0) {
            return new PolyglotStack("javascript", "node-http", "Node.js", ".", Role.BACKEND, 3000,
                    pickHealthPath("/", endpoints), List.of(), List.of("node", "index.js"), "node index.js",
                    List.of("JavaScript/TypeScript source files detected"));
        }
        if (extCounts.getOrDefault("go", 0) > 0) {
            return new PolyglotStack("go", "go-http", "Go", ".", Role.BACKEND, 8080,
                    pickHealthPath("/", endpoints), List.of(), List.of("go", "run", "."), "go run .",
                    List.of("Go source files detected"));
        }
        if (extCounts.getOrDefault("rs", 0) > 0) {
            return new PolyglotStack("rust", "rust-http", "Rust", ".", Role.BACKEND, 8080,
                    pickHealthPath("/", endpoints), List.of(), List.of("cargo", "run"), "cargo run",
                    List.of("Rust source files detected"));
        }
        return new PolyglotStack("generic", "generic-http", "HTTP", ".", "generic", 8080,
                pickHealthPath("/", endpoints), List.of(), List.of(), "",
                List.of("Generic HTTP application (attach to running URL)"));
    }

    private static PolyglotStack pickPrimary(List<PolyglotStack> stacks, Detection detection) {
        if (stacks.size() == 1) return stacks.get(0);
        // Prefer confirmed backend stacks, root first
        for (PolyglotStack s : stacks) {
            if (Role.BACKEND.equals(s.role()) && ".".equals(s.rootPath())) return s;
        }
        for (PolyglotStack s : stacks) {
            if (Role.BACKEND.equals(s.role())) return s;
        }
        for (PolyglotStack s : stacks) {
            if ("fullstack".equals(s.role())) return s;
        }
        return stacks.get(0);
    }

    private static String pickHealthPath(String preferred, List<PolyglotEndpoint> endpoints) {
        if (preferred != null && !preferred.equals("/") && !preferred.isBlank()) {
            return preferred;
        }
        List<String> healthCandidates = List.of("/actuator/health", "/health", "/healthz", "/api/health", "/ping", "/status");
        for (String candidate : healthCandidates) {
            for (PolyglotEndpoint ep : endpoints) {
                if ("GET".equals(ep.method()) && candidate.equalsIgnoreCase(ep.path())) {
                    return ep.path();
                }
            }
        }
        for (PolyglotEndpoint ep : endpoints) {
            if ("GET".equals(ep.method()) && !ep.path().contains("{") && !ep.path().contains(":")) {
                return ep.path();
            }
        }
        return "/";
    }

    private static int detectSpringPort(Path repoRoot, String stackPath, List<ScannedFile> files) {
        for (ScannedFile f : files) {
            String rel = f.path();
            if (!".".equals(stackPath) && !rel.startsWith(stackPath + "/")) continue;
            if (f.fileName().equals("application.yml") || f.fileName().equals("application.yaml")) {
                String text = readTextSafe(repoRoot.resolve(rel));
                Matcher m = SERVER_PORT_YAML.matcher(text);
                if (m.find()) return parsePort(m.group(1), 8080);
            } else if (f.fileName().equals("application.properties")) {
                String text = readTextSafe(repoRoot.resolve(rel));
                Matcher m = SERVER_PORT_PROPS.matcher(text);
                if (m.find()) return parsePort(m.group(1), 8080);
            }
        }
        return 8080;
    }

    private static String resolveMavenWrapper(Path repoRoot, Path stackDir) {
        String wrapper = IS_WINDOWS ? "mvnw.cmd" : "./mvnw";
        if (Files.isRegularFile(stackDir.resolve(IS_WINDOWS ? "mvnw.cmd" : "mvnw"))) {
            return IS_WINDOWS ? "mvnw.cmd" : "./mvnw";
        }
        if (Files.isRegularFile(repoRoot.resolve(IS_WINDOWS ? "mvnw.cmd" : "mvnw"))) {
            return wrapper;
        }
        return IS_WINDOWS ? "mvn.cmd" : "mvn";
    }

    private static String resolveGradleWrapper(Path repoRoot, Path stackDir) {
        if (Files.isRegularFile(stackDir.resolve(IS_WINDOWS ? "gradlew.bat" : "gradlew"))) {
            return IS_WINDOWS ? "gradlew.bat" : "./gradlew";
        }
        if (Files.isRegularFile(repoRoot.resolve(IS_WINDOWS ? "gradlew.bat" : "gradlew"))) {
            return IS_WINDOWS ? "gradlew.bat" : "./gradlew";
        }
        return IS_WINDOWS ? "gradle.bat" : "gradle";
    }

    private static String findPythonEntry(Path dir) {
        for (String name : List.of("main.py", "app.py", "server.py", "api.py", "manage.py", "wsgi.py", "asgi.py")) {
            if (Files.isRegularFile(dir.resolve(name))) return name;
        }
        for (String sub : List.of("app/main.py", "src/main.py", "src/app.py")) {
            if (Files.isRegularFile(dir.resolve(sub))) return sub;
        }
        return null;
    }

    private static boolean hasDep(JsonNode root, String name) {
        for (String sec : List.of("dependencies", "devDependencies")) {
            JsonNode deps = root.get(sec);
            if (deps != null && deps.isObject() && deps.has(name)) return true;
        }
        return false;
    }

    private static String extractVar(String text, Pattern pattern, String fallback) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1) : fallback;
    }

    private static int detectPortInText(String text, int fallback) {
        if (text == null || text.isBlank()) return fallback;
        Matcher m = PORT_NUMBER.matcher(text);
        if (m.find()) {
            return parsePort(m.group(1), fallback);
        }
        return fallback;
    }

    private static int parsePort(String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw);
            return (p >= 80 && p <= 65535) ? p : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String stripExt(String file) {
        String normalized = file.replace('\\', '/').replace('/', '.');
        return normalized.endsWith(".py") ? normalized.substring(0, normalized.length() - 3) : normalized;
    }

    private static String readTextSafe(Path path) {
        try {
            if (!Files.isRegularFile(path)) return "";
            if (Files.size(path) > MAX_READ_BYTES) return "";
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}
