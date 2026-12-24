"""Runs "manage.py test ..." unchanged and also writes each test's result to a JUnit file for DevBuddy.

Usage: python devbuddy_django_tests.py <report file> <manage.py> test ...
"""
import os
import runpy
import sys
import unittest
from xml.sax.saxutils import quoteattr

report, script = sys.argv[1], sys.argv[2]
sys.argv = sys.argv[2:]
sys.path[0] = os.path.dirname(os.path.abspath(script))
results = []
started_in = os.getpid()


def watch(method, tag):
    original = getattr(unittest.TextTestResult, method)

    def watched(self, test, *args):
        results.append((test.id(), tag))
        return original(self, test, *args)

    setattr(unittest.TextTestResult, method, watched)


for method, tag in (("addSuccess", ""), ("addExpectedFailure", ""), ("addFailure", "failure"), ("addError", "error"),
                    ("addUnexpectedSuccess", "failure"), ("addSkip", "skipped")):
    watch(method, tag)
original_sub_test = unittest.TextTestResult.addSubTest


def add_sub_test(self, test, subtest, err):
    if err is not None:
        results.append((test.id(), "failure"))
    return original_sub_test(self, test, subtest, err)


unittest.TextTestResult.addSubTest = add_sub_test


def attribute(text):
    return quoteattr("".join(c if c.isprintable() else "?" for c in text))


try:
    runpy.run_path(script, run_name="__main__")
finally:
    if os.getpid() == started_in:
        with open(report, "w", encoding="utf-8") as out:
            out.write("<testsuite>\n")
            for name, tag in results:
                group, _, test = name.rpartition(".")
                out.write("<testcase classname=%s name=%s>%s</testcase>\n" % (attribute(group), attribute(test), "<%s/>" % tag if tag else ""))
            out.write("</testsuite>\n")
