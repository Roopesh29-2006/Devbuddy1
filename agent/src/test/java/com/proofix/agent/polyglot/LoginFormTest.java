package com.proofix.agent.polyglot;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The form a browser would send to log in, and never another one of the same page. */
class LoginFormTest {

    private static final URI PAGE = URI.create("http://127.0.0.1:5000/accounts/login/?next=/orders");

    private static LoginForm.Found find(String html) {
        return LoginForm.find(html, PAGE);
    }

    private static String sent(String html) {
        LoginForm.Found f = find(html);
        assertNull(f.why(), String.valueOf(f.why()));
        return f.form().body("ann@x.test", "a&b c");
    }

    @Test
    void hiddenFieldsAndTheNamedButtonAreSentInOrder() {
        String html = "<form method=post><input type=hidden name=csrf value='t&amp;1'><input name=login><input type=password name=pw>"
                + "<input type=checkbox name=remember value=y><input type=checkbox name=ticked checked><button name=login_submit value='Log In'>Log in</button></form>";
        assertEquals("csrf=t%261&login=ann%40x.test&pw=a%26b+c&ticked=on&login_submit=Log+In", sent(html));
        assertEquals(PAGE, find(html).form().action());
    }

    @Test
    void anotherFormOfThePageIsNeverSent() {
        String search = "<form action=/search><input name=q></form><form method=post action=/lang><select name=l><option value=en selected></select></form>";
        String login = "<form method=post action=/do-login><input type=hidden name=t value=1><input type=email name=mail><input type=password name=p><button>Log in</button></form>";
        String twoPasswords = "<form method=post action=/do-login><input name=mail><input type=password name=p1><input type=password name=p2><button name=registration_submit>Register</button></form>";
        String onePassword = "<form method=post action=/users/sign_up><input type=email name=mail><input type=password name=p><button>Go</button></form>";
        LoginForm.Found f = find(search + twoPasswords + onePassword + login);
        assertEquals("http://127.0.0.1:5000/do-login", f.form().action().toString());
        assertTrue(sent(search + twoPasswords + onePassword + login).startsWith("t=1&mail=ann"));
        assertTrue(find(search + onePassword).why().startsWith("DevBuddy found no login form"), "making an account is not logging in");
    }

    @Test
    void theSameLoginTwiceIsOneLoginButTwoDifferentOnesAreADoubt() {
        String a = "<form method=post action=/login><input name=u><input type=password name=p></form>";
        String again = "<form method=post action='/login?next=/x'><input name=u><input type=password name=p></form>";
        String other = "<form method=post action=/partner/login><input name=u><input type=password name=p></form>";
        assertNull(find(a + again).why());
        assertTrue(find(a + other).why().contains("more than one login form"));
    }

    @Test
    void theNameGoesIntoTheBoxForTheName() {
        assertTrue(sent("<form method=post><input name=company value=acme><input name=user_name><input type=password name=p><input name=code></form>")
                .startsWith("company=acme&user_name=ann%40x.test&p=a%26b+c&code="));
        assertTrue(sent("<form method=post><input type=email name=e><input type=password name=p></form>").startsWith("e=ann"));
    }

    @Test
    void fieldsOutsideTheFormThatBelongToItCountToo() {
        assertEquals("u=ann%40x.test&p=a%26b+c&t=7", sent("<form id=f method=post><input name=u><input type=password name=p><input name=off value=1 disabled></form><input type=hidden form=f name=t value=7>"));
    }

    @Test
    void aFormThatWouldPutThePasswordInTheAddressIsNotUsed() {
        assertTrue(find("<form><input name=u><input type=password name=p></form>").why().startsWith("DevBuddy found no login form"));
        assertTrue(find("<div id=root></div>").why().contains("JavaScript"));
        assertTrue(find("<form method=post><input name=u><button>Next</button></form>").why().contains("second page"));
    }

    @Test
    void aCaptchaIsNamedAndNeverPassed() {
        String fields = "<input name=u><input type=password name=p>";
        for (String c : new String[] {"<div class=g-recaptcha data-sitekey=x></div>", "<div class='cf-turnstile'></div>", "<input name=captcha_1>", "<div class=h-captcha></div>"}) {
            assertEquals(LoginForm.CAPTCHA, find("<form method=post>" + fields + c + "</form>").why(), c);
        }
        assertEquals(LoginForm.CAPTCHA, find("<script src='https://www.google.com/recaptcha/api.js?render=k'></script><form method=post>" + fields + "</form>").why());
        assertNull(find("<form method=post action=/contact><textarea name=m></textarea><div class=g-recaptcha></div></form><form method=post>" + fields + "</form>").why(),
                "the captcha of another form");
    }

    @Test
    void thePasswordIsInNoText() {
        LoginForm f = find("<form method=post><input name=u><input type=hidden name=t value=geheim><input type=password name=p></form>").form();
        assertEquals("LoginForm", f.toString());
    }
}
