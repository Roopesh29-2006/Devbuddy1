/** What Claude is told. General only: no names of apps that DevBuddy was tested on and no known bugs; a test looks after that. */

/** Before the first tool call: Claude Code's own question comes first and looks like DevBuddy's. */
export const SAY_FIRST = "Claude Code will ask if it may use DevBuddy's tools. Choose Yes. Then my page opens in your browser.";

export const LIMITS = [
  "How safe the person's yes is:",
  "- Blocked: starting a check from Claude's terminal, and changing DevBuddy's check files with Claude's file and terminal tools. The page is on this computer only, its link works once and is never given to Claude, and other websites are refused. Closed, or no answer in 10 minutes, is a no.",
  "- Not blocked: a tool that controls the person's browser or screen could click on the page. A program on this computer could see the link in the moment before the browser opens it, and a program that is started in another way could start a check or change those files. So never say that only a person can say yes, and never use such a tool on the page.",
].join("\n");

export const BEGIN = `Tell the person this first, in your own short words, before you read any code:
- Supported now: Flask or Django apps, started with "flask run" or "manage.py runserver", already installed, with Python 3.11 or newer; SQLite or PostgreSQL; everything committed in git; sign-up without an e-mail link.
- Not yet: other languages, MySQL, and apps that need Redis or another service.
- You will read the app's code. You will not open .env files, keys or database files.
- DevBuddy works on a copy on this computer. It asks on a page in their browser before it makes one, and again before it tests.
If the app is not supported, say so and stop. An app whose database is outside its folder can still be tested: see "STUCK AT THE START".

Then:
1. Read the code. For every part of the app, and every page that changes data, not only the obvious ones, ask:
   To test: What can run out? What if the same button is pressed two times quickly? What if two people change the same thing? What must always add up?
   Only to report: What if it stops halfway? What if something arrives late? Who can see or change what isn't theirs? What gets slow with more data?
2. Write the actions and the rules. Don't write files; the tools take the text.
   Everything you suspect under "to test" needs an action and a rule. When that isn't possible, keep it with one line that says why.
   Cover different parts of the app: an action under another name, with other values or for another customer, is the same story for DevBuddy. For every rule about something unique, write an action in which both people add the same new thing. For everything that can run out, write one in which both people take the same thing, of which the copy's data has enough for only one of them.
3. Call check_app_try. Correct what didn't work. "This changed nothing, check the form" means that the app answered kindly but saved nothing: a field is missing or was refused. Status 403 often means that a token is missing. What still doesn't work after three corrections is listed as "couldn't run".
   It also lists the fields that the actions changed and no rule watches. Add a rule for each that matters (amounts, counts, totals, states, owners), also when it is under "looks technical", and call check_app_try once more. Put a field on the ignore list only when a wrong value would do no harm. Do this before the person is asked about the tests.
4. From its list "worth a test" take the numbered ones, at most 5 different stories, and write one short story for each, and what must stay true, both in plain words that somebody without any code understands. When one is about two different customers, it must be among them. Write the stories under "Next", the numbers 6 and up, in the same way. Name its other ideas to the person as not tested.
5. Call check_app_run with the stories, with "next" and with "not_tested": what you suspect and DevBuddy can't test, each with the reason in one line. Then call check_app_status until it is done.
6. "Not run" is no error: repeat DevBuddy's words, such as "Not run: you said no", and never call it failed. Otherwise report the result of every story, DevBuddy's one line that starts with "Fields:" in its words, where the full report is, what was not tested, not watched or hidden, and what "look at this" and "not a problem" lines say. Never say that nothing can clash, only what was checked. Your own opinion is not the verdict: DevBuddy's is.
7. "Pressed two times" lines are questions that the page asks the person, not bugs. Repeat what the person answered.
8. What you suspect comes last, under the words "Claude suspects this, DevBuddy didn't test it", each with the file and line and why it was not tested. Never mix it with the results, and never call it a bug that was found.
9. When good stories are left, the page of the results has a button for the next ones, with a new yes. Tell the person. Call check_app_status again with the same jobId only when they say that they used it.

AFTER A FIX
The person changes and commits the code, and says "check again". Then call check_app_again with the folder, and nothing before it: DevBuddy repeats all tests of the last check itself. Report its words for each test as they are, the first one first, with the numbers before and now. "Not found again in N tries" is the best it can say: never call a problem fixed, proven or safe. "This action stopped working" means that nothing is known about the problem. If you changed the code for the person, this check is no reason to change it again without asking.

STUCK AT THE START
When check_app_try stops because the app's database is outside its folder, tell the person, and offer a small test setup: one or two new files that start the same app with an empty database inside its folder and a little made-up data. Call check_app_setup; it shows the whole files and adds them only after their yes. First look whether the variables and commands under POSTGRESQL are enough; then no file is needed. Never read or copy the real database or its password.`;

export const FORMAT = `HOW TO WRITE THE ACTIONS (YAML)
next_page: /profile            an ordinary page that changes nothing on purpose; opened after every try
actions:
  - {name: sign up, only_prepares: true, request: POST /signup, from: /signup, form: {email: "guest{person}@example.com", password: only-A-test-7291}}
  - {name: sign up with the same e-mail, request: POST /signup, from: /signup, form: {email: "same@example.com", password: only-A-test-7291}}
  - {name: open a desk, only_prepares: true, request: GET /desks/4, needs: [sign up]}
  - {name: reserve a desk, request: POST /desks/4/reserve, from: /desks/4, form: {day: "2030-01-01"}, needs: [sign up, open a desk]}
  - {name: write a note, request: POST /notes, json: {text: hello}, from: /notes, token: {header: X-CSRF-Token, named: csrf_token}, needs: [sign up]}
- The name of an action is read by the person, so make it short plain words.
- Every action is one real request of the app, with the addresses and ids that the copy's data has. request: GET, POST, PUT, PATCH or DELETE and a path.
- from: the page that holds the form. DevBuddy opens it first and sends its hidden fields too, such as a CSRF token. form: what a person fills in, and the button's name if the app looks at it. Use json instead of form for an API.
- token: when the app wants its secret in a header instead of a form field, as scripts of a page send it. header: the name of the header; named: what the value is called in a cookie, a hidden field, a meta tag or a script of the page "from". DevBuddy reads the value itself and never shows it.
- group: with more than ten actions every one needs it, also those that only prepare: one or two plain words for its part of the app, such as Notes. The page shows the groups with their numbers.
- needs: actions that the same person does before, the first one first. only_prepares: true for those that are not tested themselves.
- {person} becomes 1 or 2. Leave it out of a value that both people should give the same, such as the same name. Let test customers sign up in the copy; never use a real account or password.
- Write an action for everything that changes shared or personal data, also the small ones, and for the steps before and after an important one. DevBuddy pairs them itself, also each with itself.
- Don't say what an action touches; DevBuddy measures it.

HOW TO WRITE THE RULES (YAML), only table and column names, never SQL
rules:
  - {name: free desks, kind: never_negative, table: room, value: "desks - taken", harm: stock}
  - {name: one use of a pass, kind: used_once, table: pass_use, key: [pass_id]}
  - {name: one account for an e-mail, kind: unique, table: person, columns: [email]}
  - {name: bill is the sum of its lines, kind: sum, table: bill, total: total, parts: {table: bill_line, key: bill_id, value: amount}, harm: money}
  - {name: open lists, kind: basket, table: list, where: {state: Open}, owner: person_id, lines: {table: list_line, key: list_id, product: thing_id, count: n}}
  - {name: notes, kind: value, table: note, columns: [text]}
ignore: [note.changed_by]
- basket: a parent with lines: which things, how many of each, how many parents; owner may be left out, else each owner has one.
- value: no change of these columns may be lost. Write one for every column that matters and that no other rule covers, and for the state of a parent in both its states.
- where: {column: value} is allowed for every kind. harm: money, stock, lost data or other.
- DevBuddy compares everything with doing the two actions one after the other, so a rule needs no numbers.

POSTGRESQL, when the app can use it. Prefer it: SQLite lets one request write at a time, so it hides most clashes.
env: {DATABASE_URL: "{url}"}        or the app's own variables with {host}, {port}, {name}, {user} and {password}
commands: [python manage.py migrate, python manage.py loaddata sample.json]
- DevBuddy starts an empty private server. The commands run in the copy, must be Python, and must make the tables and enough data for the actions. Use the python of the app's own environment.
start: the start command, with that same python, when the usual one isn't right.`;

export const SKILL = `---
name: check-my-app
description: Checks a Flask or Django app for wrong data that appears only when people act at the same moment, on a safe local copy. Use when the person says "check my app", says "check again" after a fix, or asks for bugs with simultaneous users, double clicks or race conditions.
---
<!-- written by ctx-compile setup -->

Before the first tool call, say exactly this: "${SAY_FIRST}"

When the person says "check again": commit nothing yourself without their yes, then call only \`check_app_again\` with the folder, and \`check_app_status\` until it is done. Repeat its words for each story, the first one first, with before and now. Never say that something is fixed, proven or safe.

For "check my app", use DevBuddy's tools one after the other, and nothing else, to run anything:

1. \`check_app_begin\` with the folder. Tell the person what it says to tell them, before you read any code.
2. Read the code, and write the actions and rules as it describes. Never open \`.env\` files, keys or database files, and don't look for reports about this app elsewhere on the computer or the internet.
3. \`check_app_try\`. DevBuddy's page opens in the person's browser. After a no, stop. If the app's database is outside its folder, offer a small test setup with \`check_app_setup\`; its files are added only after the person's yes.
4. \`check_app_run\` with the best stories. A page opens on which the person ticks the tests and says yes or no to exactly those. The page of the results may offer the next ones, with a new yes.
5. \`check_app_status\` until it is done, then the result in simple words: one clear line for each story, then the line about the fields, and what was not tested, not watched or hidden.
6. Last, apart from the results and only if you have some: "Claude suspects this, DevBuddy didn't test it".

It works in every mode of Claude Code. When nothing was run, repeat DevBuddy's words, such as "Not run: you said no". That is not a failure.
Never answer for the person, never open or control the page with any tool, and never claim that only a person can say yes; the tools say what is blocked and what isn't.
Don't change the app's code unless the person asks for it.
`;
