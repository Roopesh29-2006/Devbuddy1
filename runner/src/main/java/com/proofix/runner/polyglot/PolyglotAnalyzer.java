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
    private static final Pattern FLASK_APP = Pattern.compile("(?m)^(\\w+)\\s*(?::\\s*\\w+\\s*)?=\\s*Flask\\s*\\(");
    private static final Pattern MADE_APP = Pattern.compile("(?m)^(?:app|application)\\s*=\\s*\\w*app\\w*\\s*\\(");
    private static final Pattern FLASK_RUN_PORT = Pattern.compile("\\.run\\s*\\([^)]*?\\bport\\s*=\\s*(\\d{4,5})\\b");
    private static final Pattern FLASKENV_PORT = Pattern.compile("(?m)^\\s*(?:export\\s+)?FLASK_RUN_PORT\\s*=\\s*[\"']?(\\d{4,5})\\b");
    private static final Pattern FLASKENV_APP = Pattern.compile("(?m)^\\s*(?:export\\s+)?FLASK_APP\\s*=\\s*[\"']?([\\w./:-]+)");
    private static final Pattern IMPORT_LINE = Pattern.compile("(?m)^\\s*(?:import|from)\\s+[\\w.]+.*$");
    /** Default ports of databases: a number after "port" in a connection setting is not the app's port. */
    private static final java.util.Set<String> DATABASE_PORTS = java.util.Set.of("5432", "3306", "6379", "27017", "1433");
    private static final int MAX_CODE_FILES = 300;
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
                warnings,
                primary.rootPath(),
                primary.database(),
                primary.testCommand(),
                RepoAnalysis.FROM_CODE
        );
    }

    private static final Pattern NODE_START = Pattern.compile("^node\\s+(?:\\./)?([\\w./-]+\\.[cm]?js)\\b");

    /**
     * Some projects keep a template of their package.json in a folder ("install/") and a setup step puts the real one, which
     * Git ignores, beside the code. The start script's file then exists only in the folder above: that is the app's folder.
     */
    static Stack nodeHome(Path repoRoot, Stack s) {
        if (!"node".equals(s.kind()) || ".".equals(s.path())) return s;
        try {
            Path here = repoRoot.resolve(s.path());
            JsonNode root = JSON.readTree(readTextSafe(here.resolve("package.json")));
            Matcher m = NODE_START.matcher(root == null ? "" : root.path("scripts").path("start").asText("").strip());
            if (!m.find() || m.group(1).contains("..") || Files.isRegularFile(here.resolve(m.group(1)))) return s;
            Path above = here.getParent();
            if (above == null || !above.startsWith(repoRoot) || !Files.isRegularFile(above.resolve("package.json")) || !Files.isRegularFile(above.resolve(m.group(1)))) return s;
            String path = above.equals(repoRoot) ? "." : repoRoot.relativize(above).toString().replace('\\', '/');
            return new Stack(Stack.id(s.kind(), path), s.kind(), path, s.role(), s.parent(), s.members(), s.evidence());
        } catch (IOException e) {
            return s;
        }
    }

    private static PolyglotStack enrichStack(Path repoRoot, Stack found, List<ScannedFile> files, List<PolyglotEndpoint> endpoints) {
        Stack s = nodeHome(repoRoot, found);
        Path stackDir = ".".equals(s.path()) ? repoRoot : repoRoot.resolve(s.path());
        List<String> evidence = new ArrayList<>();
        if (s.evidence() != null && s.evidence().confirmReason() != null) {
            evidence.add(s.evidence().confirmReason());
        }

        return switch (s.kind()) {
            case "java-maven" -> analyzeJavaMaven(repoRoot, stackDir, s, files, endpoints, evidence);
            case "java-gradle" -> analyzeJavaGradle(repoRoot, stackDir, s, files, endpoints, evidence);
            case "python" -> analyzePython(repoRoot, stackDir, s, files, endpoints, evidence);
            case "nextjs" -> analyzeNextJs(stackDir, s, evidence);
            case "node" -> analyzeNode(stackDir, s, files, endpoints, evidence);
            case "go" -> analyzeGo(stackDir, s, files, endpoints, evidence);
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

    private static PolyglotStack analyzePython(Path repoRoot, Path stackDir, Stack s, List<ScannedFile> files,
                                               List<PolyglotEndpoint> endpoints, List<String> evidence) {
        String reqs = (readTextSafe(stackDir.resolve("requirements.txt")) + "\n"
                + readTextSafe(stackDir.resolve("pyproject.toml")) + "\n"
                + readTextSafe(stackDir.resolve("Pipfile"))).toLowerCase(Locale.ROOT);

        String entryFile = findPythonEntry(stackDir);
        String entryText = entryFile != null ? readTextSafe(stackDir.resolve(entryFile)) : "";

        String framework = "python-http";
        int port = 8000;
        List<String> startCmd;
        String pyBin = pythonOf(repoRoot, stackDir);
        List<ScannedFile> own = under(files, s.path());
        String managePy = findManagePy(stackDir, s.path(), own);
        // Flask apps have a manage.py too (Flask-Script, FlaskGroup): Django's names Django
        boolean flaskManage = managePy != null && reqs.contains("flask")
                && !readTextSafe(stackDir.resolve(managePy)).toLowerCase(Locale.ROOT).contains("django");
        if (flaskManage) managePy = null;

        if (reqs.contains("fastapi") || entryText.contains("FastAPI(")) {
            framework = "fastapi";
            evidence.add("FastAPI detected");
            String mod = entryFile != null ? stripExt(entryFile) : "main";
            String appVar = extractVar(entryText, FASTAPI_APP, "app");
            port = detectPortInText(entryText, 8000);
            startCmd = List.of(pyBin, "-m", "uvicorn", mod + ":" + appVar, "--host", "127.0.0.1", "--port", String.valueOf(port));
        } else if (managePy != null || !flaskManage && reqs.contains("django")) {
            framework = "django";
            evidence.add("Django detected");
            port = 8000;
            // --noreload: the reloader runs the app in a child process, where its traces would be lost
            startCmd = List.of(pyBin, managePy == null ? "manage.py" : managePy, "runserver", "127.0.0.1:" + port, "--noreload");
        } else if (reqs.contains("flask") || entryText.contains("Flask(")
                || own.stream().anyMatch(f -> f.fileName().equals("__init__.py")
                        && readTextSafe(repoRoot.resolve(f.path())).contains("Flask("))) {
            framework = "flask";
            evidence.add("Flask detected");
            Matcher runPort = FLASK_RUN_PORT.matcher(entryText);
            Matcher envPort = FLASKENV_PORT.matcher(readTextSafe(stackDir.resolve(".flaskenv")));
            port = runPort.find() ? parsePort(runPort.group(1), 5000) : envPort.find() ? parsePort(envPort.group(1), 5000) : 5000;
            List<String> cmd = new ArrayList<>(List.of(pyBin, "-m", "flask"));
            String app = findFlaskApp(repoRoot, stackDir, s.path(), own);
            if (app != null) cmd.addAll(List.of("--app", app));
            cmd.addAll(List.of("run", "--host", "127.0.0.1", "--port", String.valueOf(port), "--no-reload", "--no-debugger"));
            startCmd = cmd;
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
        boolean django = framework.equals("django");
        DatabaseUse database = DatabaseUse.python(reqs, pythonDatabaseHints(repoRoot, own, django), django);
        return new PolyglotStack("python", framework, "Python 3", s.path(), s.role(), port, healthPath,
                installCmd, startCmd, display(startCmd), evidence, database, pythonTests(pyBin, managePy, reqs, own, django));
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

    private static PolyglotStack analyzeNode(Path stackDir, Stack s, List<ScannedFile> files, List<PolyglotEndpoint> endpoints, List<String> evidence) {
        boolean isTs = Files.isRegularFile(stackDir.resolve("tsconfig.json"));
        String language = isTs ? "typescript" : "javascript";
        String pkgText = readTextSafe(stackDir.resolve("package.json"));
        String framework = "node-http";
        String npm = IS_WINDOWS ? "npm.cmd" : "npm";
        List<String> startCmd = List.of(npm, "start");
        String startDisplay = "npm start";
        int port = 3000;
        String testCmd = "";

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
                String test = scripts == null ? "" : scripts.path("test").asText("");
                if (!test.isBlank() && !test.contains("no test specified")) testCmd = "npm test";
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
                installCmd, startCmd, startDisplay, evidence, DatabaseUse.node(pkgText, prismaSchema(stackDir, pkgText)), testCmd);
    }

    private static PolyglotStack analyzeGo(Path stackDir, Stack s, List<ScannedFile> files, List<PolyglotEndpoint> endpoints, List<String> evidence) {
        String goMod = readTextSafe(stackDir.resolve("go.mod"));
        String framework = "go-http";
        if (goMod.contains("github.com/gin-gonic/gin")) framework = "gin";
        else if (goMod.contains("github.com/gofiber/fiber")) framework = "fiber";
        else if (goMod.contains("github.com/labstack/echo")) framework = "echo";
        else if (goMod.contains("github.com/go-chi/chi")) framework = "chi";
        evidence.add("Go module (" + framework + ")");

        List<ScannedFile> own = under(files, s.path());
        String goTarget = goMainPackage(stackDir, s.path(), own);
        String mainGo = readTextSafe(stackDir.resolve(goTarget).resolve("main.go"));
        int port = detectPortInText(mainGo, 8080);
        String testCmd = own.stream().anyMatch(f -> f.fileName().endsWith("_test.go")) ? "go test ./..." : "";

        List<String> installCmd = List.of("go", "mod", "download");
        List<String> startCmd = List.of("go", "run", goTarget);
        return new PolyglotStack("go", framework, "Go", s.path(), s.role(), port, pickHealthPath("/", endpoints),
                installCmd, startCmd, String.join(" ", startCmd), evidence, DatabaseUse.go(goMod), testCmd);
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
            Stack here = new Stack(Stack.id("python", "."), "python", ".", Role.BACKEND, null, List.of(), null);
            PolyglotStack python = analyzePython(repoRoot, repoRoot, here, files, endpoints, new ArrayList<>());
            // a Django or Flask app without a requirements file is still one
            if (python.framework().equals("django") || python.framework().equals("flask")) return python;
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
            if ("GET".equals(ep.method()) && !ep.path().contains("{") && !ep.path().contains(":") && !ep.path().contains("<")) {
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

    /** The app's own virtual environment when it has one (its packages are there), else the Python on the PATH. */
    private static String pythonOf(Path repoRoot, Path stackDir) {
        String exe = IS_WINDOWS ? "Scripts/python.exe" : "bin/python";
        for (Path dir : stackDir.equals(repoRoot) ? List.of(stackDir) : List.of(stackDir, repoRoot)) {
            for (String venv : List.of(".venv", "venv", "env")) {
                Path home = dir.resolve(venv);
                if (Files.isRegularFile(home.resolve("pyvenv.cfg")) && Files.isRegularFile(home.resolve(exe))) {
                    return stackDir.relativize(home.resolve(exe)).toString().replace('\\', '/');
                }
            }
        }
        return IS_WINDOWS ? "python" : "python3";
    }

    private static List<ScannedFile> under(List<ScannedFile> files, String stackPath) {
        return ".".equals(stackPath) ? files : files.stream().filter(f -> f.path().startsWith(stackPath + "/")).toList();
    }

    /** {@code path} (from the repo's root) as seen from the stack's own folder. */
    private static String fromStack(String path, String stackPath) {
        return ".".equals(stackPath) ? path : path.substring(stackPath.length() + 1);
    }

    private static String findManagePy(Path stackDir, String stackPath, List<ScannedFile> own) {
        if (Files.isRegularFile(stackDir.resolve("manage.py"))) return "manage.py";
        List<String> found = own.stream().filter(f -> f.fileName().equals("manage.py"))
                .map(f -> fromStack(f.path(), stackPath)).toList();
        return found.size() == 1 ? found.get(0) : null; // more than one: the person has to say which
    }

    /** What {@code flask --app} should load, or null to let Flask look for it. */
    private static String findFlaskApp(Path repoRoot, Path stackDir, String stackPath, List<ScannedFile> own) {
        Matcher env = FLASKENV_APP.matcher(readTextSafe(stackDir.resolve(".flaskenv")));
        if (env.find()) return env.group(1);
        for (String name : List.of("wsgi.py", "app.py", "main.py", "server.py", "api.py", "run.py", "application.py")) {
            String text = readTextSafe(stackDir.resolve(name));
            if (text.contains("Flask(") || text.contains("create_app(")) return flaskTarget(name, text);
        }
        List<ScannedFile> py = own.stream().filter(f -> f.fileName().endsWith(".py"))
                .filter(f -> !isPythonTest(f)).sorted(java.util.Comparator
                        .comparingLong((ScannedFile f) -> f.path().chars().filter(c -> c == '/').count())
                        .thenComparing(ScannedFile::path)).limit(MAX_CODE_FILES).toList();
        for (ScannedFile f : py) { // "app = init_app(...)" beside the code: made to be started, unlike the module with the factory
            String file = fromStack(f.path(), stackPath);
            if (!file.contains("/") && MADE_APP.matcher(readTextSafe(repoRoot.resolve(f.path()))).find()) return flaskTarget(file, "");
        }
        for (ScannedFile f : py) {
            String text = readTextSafe(repoRoot.resolve(f.path()));
            if (text.contains("Flask(")) return flaskTarget(fromStack(f.path(), stackPath), text);
        }
        return null;
    }

    private static String flaskTarget(String file, String text) {
        String module = file.endsWith("/__init__.py")
                ? file.substring(0, file.length() - "/__init__.py".length())
                : file.substring(0, file.length() - ".py".length());
        Matcher m = FLASK_APP.matcher(text);
        // Flask finds "app", "application" and create_app() by itself
        if (m.find() && !m.group(1).equals("app") && !m.group(1).equals("application")) return module + ":" + m.group(1);
        return module;
    }

    /** Import lines, and for Django the settings files: enough to name the database, no more. */
    private static String pythonDatabaseHints(Path repoRoot, List<ScannedFile> own, boolean django) {
        StringBuilder sb = new StringBuilder();
        own.stream().filter(f -> f.fileName().endsWith(".py") && !isPythonTest(f)).limit(MAX_CODE_FILES).forEach(f -> {
            String text = readTextSafe(repoRoot.resolve(f.path()));
            if (django && (f.fileName().contains("settings") || f.path().contains("settings/"))) sb.append(text).append('\n');
            if (text.contains("\"sqlite:///") || text.contains("'sqlite:///")) sb.append(DatabaseUse.SQLITE_ADDRESS).append('\n');
            Matcher m = IMPORT_LINE.matcher(text);
            while (m.find()) sb.append(m.group()).append('\n');
        });
        return sb.toString();
    }

    private static boolean isPythonTest(ScannedFile f) {
        String n = f.fileName();
        return n.endsWith(".py") && (n.startsWith("test_") || n.endsWith("_test.py") || n.equals("tests.py"));
    }

    private static String pythonTests(String pyBin, String managePy, String reqs, List<ScannedFile> own, boolean django) {
        if (own.stream().noneMatch(PolyglotAnalyzer::isPythonTest)) return "";
        return django && managePy != null && !reqs.contains("pytest-django")
                ? display(List.of(pyBin, managePy, "test"))
                : display(List.of(pyBin, "-m", "pytest"));
    }

    /** Prisma's file: the one package.json names (only inside the app's folder), else the usual places. */
    static String prismaSchema(Path stackDir, String packageJson) {
        try {
            JsonNode root = JSON.readTree(packageJson);
            String named = root == null ? "" : root.path("prisma").path("schema").asText("");
            if (!named.isBlank()) {
                Path top = stackDir.toRealPath();
                Path at = top.resolve(named).normalize();
                if (at.toString().endsWith(".prisma") && at.startsWith(top) && Files.isRegularFile(at) && at.toRealPath().startsWith(top)) return readTextSafe(at);
            }
        } catch (IOException | java.nio.file.InvalidPathException e) {
            // the usual places
        }
        String text = readTextSafe(stackDir.resolve("prisma/schema.prisma"));
        return text.isEmpty() ? readTextSafe(stackDir.resolve("schema.prisma")) : text;
    }

    /** "." or, when the only main package is a folder deeper, that folder ("./cmd/api"). */
    private static String goMainPackage(Path stackDir, String stackPath, List<ScannedFile> own) {
        if (Files.isRegularFile(stackDir.resolve("main.go"))) return ".";
        List<String> mains = own.stream().filter(f -> f.fileName().equals("main.go"))
                .map(f -> fromStack(f.path(), stackPath)).toList();
        return mains.size() == 1 ? "./" + mains.get(0).substring(0, mains.get(0).length() - "/main.go".length()) : ".";
    }

    /** The command as one line that splits back into the same words. */
    private static String display(List<String> words) {
        return String.join(" ", words.stream().map(w -> w.contains(" ") ? "\"" + w + "\"" : w).toList());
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
        while (m.find()) {
            if (!DATABASE_PORTS.contains(m.group(1))) return parsePort(m.group(1), fallback);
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
