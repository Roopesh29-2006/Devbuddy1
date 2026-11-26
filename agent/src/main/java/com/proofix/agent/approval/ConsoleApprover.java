package com.proofix.agent.approval;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Locale;

/**
 * y/n on the console. Anything but y/yes or n/no asks again (at most three times, then it is a
 * no); end of input is a no. Only an explicit yes runs a test.
 */
public final class ConsoleApprover implements Approver {

    private final BufferedReader in;
    private final PrintStream out;

    public ConsoleApprover(BufferedReader in, PrintStream out) {
        this.in = in;
        this.out = out;
    }

    @Override
    public boolean approve(Proposal proposal) {
        for (int attempt = 0; attempt < 3; attempt++) {
            out.print(attempt == 0 ? proposal.question() : "Please answer y or n: ");
            out.flush();
            String line;
            try {
                line = in.readLine();
            } catch (IOException e) {
                return false;
            }
            if (line == null) return false;
            String a = line.strip().toLowerCase(Locale.ROOT);
            if (a.equals("y") || a.equals("yes")) return true;
            if (a.equals("n") || a.equals("no")) return false;
        }
        out.println("No clear answer, so the test is not run.");
        return false;
    }
}
