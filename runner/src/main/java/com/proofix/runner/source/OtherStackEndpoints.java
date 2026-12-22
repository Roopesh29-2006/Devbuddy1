package com.proofix.runner.source;

import com.proofix.runner.config.ConfigContext;
import com.proofix.runner.facts.model.Endpoint;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.PolyglotEndpointScanner;
import com.proofix.runner.scan.model.ScannedFile;
import com.proofix.runner.secrets.SecretFiles;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pages of backends that are not Java (Express, FastAPI, Gin, ...), found by pattern in their source, so a
 * fix to them can be load-tested and proven. Only the page and where it is declared are known: the calls
 * behind it are not mapped, and a prefix added where a router is mounted is not seen.
 */
final class OtherStackEndpoints {
    private OtherStackEndpoints() {}

    static final String RULE = "route-pattern";
    static final String REASON = "found by pattern; the calls behind it are not mapped";

    private static final Pattern VARIABLE = Pattern.compile("[:{<]([A-Za-z_]\\w*)");

    static List<Endpoint> find(ConfigContext ctx, List<String> stackPaths) {
        List<ScannedFile> files = ctx.scan().files().stream()
                .filter(f -> !SecretFiles.isSecretName(f.fileName()))
                .filter(f -> !f.path().endsWith(".java") && !f.path().endsWith(".kt"))
                .filter(f -> stackPaths.stream().anyMatch(s -> s.equals(".") || f.path().startsWith(s + "/")))
                .toList();
        List<Endpoint> out = new ArrayList<>();
        for (PolyglotEndpoint p : PolyglotEndpointScanner.scan(ctx.scan().root(), files)) {
            FactEvidence at = new FactEvidence(RULE, p.file(), p.line(), ctx.scan().git().commitSha(), null);
            List<String> variables = new ArrayList<>();
            Matcher m = VARIABLE.matcher(p.path());
            while (m.find()) variables.add(m.group(1));
            out.add(new Endpoint(p.method(), p.path(), variables, p.handler().isEmpty() ? p.file() + ":" + p.line() : p.handler(),
                    ".", FactStatus.KNOWN, REASON, null, List.of(at)));
        }
        return out;
    }
}
