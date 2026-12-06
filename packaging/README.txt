DevBuddy
========

DevBuddy answers one question about your Spring Boot app: "Can it handle the load I expect?"
It starts your app, sends a growing number of requests per second to its pages, measures how fast
they answer, and writes a report (report.html) that says Yes, No or Not sure, and why.

What is in this folder
  devbuddy-agent.jar                 DevBuddy itself
  devbuddy.cmd / devbuddy            launchers (Windows / Mac and Linux)
  lib/opentelemetry-javaagent.jar    the OpenTelemetry Java agent (Apache License 2.0), used in local mode
                                     to count database calls per request. DevBuddy checks its size and
                                     SHA-256 before use; traces go to a local file only, never sent out.
  SHA256SUMS.txt                     checksums of the files above

You need
  Java 21 or newer on the PATH (a full JDK, so the flight recording can be saved).
  Your app's source folder, and a test database (never production).

Steps (Windows; on Mac or Linux type "sh devbuddy" instead of "devbuddy")
  1. devbuddy doctor
       Checks this machine. Fix any FAIL line.
  2. devbuddy init <path-to-your-app> --out devbuddy.yml
       Reads your code and writes devbuddy.yml with a comment on every field.
  3. Open devbuddy.yml and check it, mainly:
       load.targetUsers and load.secondsBetweenClicks   how many people, how often each clicks
       load.targetP95Ms                                 your response-time goal
       pages.exclude                                    pages to leave out
       auth                                             if pages need a login (names of environment
                                                        variables only; never put a password in the file)
  4. devbuddy doctor --config devbuddy.yml
       Checks the config too.
  5. devbuddy test --config devbuddy.yml
       Runs the test (at most load.maxTotalMinutes) and prints where the report is.

Good to know
  - Local mode runs your app and DevBuddy on the same machine. Close other heavy programs first.
    If the report says the result is not conclusive because the test machine was busy, close
    other programs and run again, or use remote mode (the app on another machine).
  - DevBuddy only sends GET requests unless you list a page under pages.allowWrite.
  - DevBuddy never creates, changes or migrates your database itself.
  - Remote mode tests only a host you proved you own: devbuddy verify-host <https-url>.
  - Nothing is uploaded: the test and the report stay on this machine.
