package com.proofix.agent.text;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * The chat's console streams: every character printed passes {@link ForPeople#ascii} first, so
 * what DevBuddy writes and what it shows of the model's text both reach the console as plain
 * ASCII. Only the text-printing methods are wrapped; raw {@code write(byte[])} is left alone.
 */
public final class AsciiPrintStream extends PrintStream {

    public AsciiPrintStream(OutputStream out) {
        super(out, true, StandardCharsets.US_ASCII);
    }

    @Override
    public void print(String s) {
        super.print(ForPeople.ascii(String.valueOf(s)));
    }

    @Override
    public void print(Object o) {
        print(String.valueOf(o));
    }

    @Override
    public void print(char c) {
        print(String.valueOf(c));
    }

    @Override
    public void print(char[] s) {
        print(new String(s));
    }

    @Override
    public void println(String s) {
        synchronized (this) {
            print(s);
            println();
        }
    }

    @Override
    public void println(Object o) {
        println(String.valueOf(o));
    }

    @Override
    public void println(char c) {
        println(String.valueOf(c));
    }

    @Override
    public void println(char[] s) {
        println(new String(s));
    }

    @Override
    public PrintStream append(CharSequence csq) {
        print(String.valueOf(csq));
        return this;
    }

    @Override
    public PrintStream append(CharSequence csq, int start, int end) {
        print(String.valueOf(csq == null ? "null" : csq).substring(start, end));
        return this;
    }

    @Override
    public PrintStream append(char c) {
        print(c);
        return this;
    }
}
