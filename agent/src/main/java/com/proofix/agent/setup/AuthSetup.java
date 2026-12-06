package com.proofix.agent.setup;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.Secrets;
import com.proofix.runner.angio.VerifiedTarget;

import java.net.http.HttpClient;
import java.util.function.UnaryOperator;

/** {@code auth.*} of devbuddy.yml as the runner's {@link RequestAuth}; values only from the environment. */
public final class AuthSetup {
    private AuthSetup() {}

    public static RequestAuth from(DevBuddyConfig.Auth a, UnaryOperator<String> env, Secrets secrets, HttpClient client,
                                   VerifiedTarget target) throws AngioException {
        return switch (a.type()) {
            case NONE -> RequestAuth.none();
            case HEADER -> RequestAuth.header(a.headerName(), a.headerPrefix(), a.headerValueEnv(), env, secrets);
            case LOGIN_REQUEST -> {
                DevBuddyConfig.Login l = a.login();
                yield RequestAuth.login(new RequestAuth.LoginSpec(l.method(), l.path(), l.contentType(), l.body(),
                        RequestAuth.TokenFrom.valueOf(l.tokenFrom().name()), l.tokenField(), l.sendHeader(), l.sendPrefix()),
                        env, secrets, client, target);
            }
        };
    }
}
