package com.proofix.agent.approval;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Asks through the program that started DevBuddy, which shows the question to the person: one line of JSON out, one line
 * back. Only "yes" with this question's number is a yes; anything else, or the end of the input, is a no.
 */
public final class LineApprover implements Approver {

    public static final String MARK = "DEVBUDDY ASKS ";
    private final BufferedReader in;
    private final PrintStream out;
    private final List<String> covers;
    private final String checksum;
    private int asked;

    /** {@code covers}: what the yes is for, shown with every question; {@code checksum}: of exactly that. */
    public LineApprover(BufferedReader in, PrintStream out, List<String> covers, String checksum) {
        this.in = in;
        this.out = out;
        this.covers = List.copyOf(covers);
        this.checksum = checksum;
    }

    @Override
    public boolean approve(Ask ask) {
        int number = ++asked;
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("number", number);
        q.put("question", ask.question().replaceFirst("\\s*\\[y/n]\\s*$", ""));
        q.put("yes", ask.yes());
        q.put("covers", covers);
        q.put("checksum", checksum);
        if (!ask.about().isEmpty()) q.put("about", new java.util.TreeMap<>(ask.about()));
        try {
            out.println(MARK + new ObjectMapper().writeValueAsString(q));
            out.flush();
            String line = in.readLine();
            return line != null && line.strip().equals("yes " + number + " " + checksum);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } catch (IOException e) {
            return false;
        }
    }
}
