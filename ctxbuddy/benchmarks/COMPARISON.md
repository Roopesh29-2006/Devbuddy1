# CTXbuddy next to rtk, ccusage, and Claude Code alone

The parts about single commands and ccusage were measured on 2026-12-22 on one Windows 11 PC (Node 22.16.0), with rtk 1.4.0 and ccusage 20.1.4 from their official releases.

## Whole chats: where the tokens go

Measured on 2026-12-27 with `ctx-compile audit` on every Claude Code chat of the last 30 days in six projects of one person: 34 chats and helper agents, 3,328 requests, 870 million tokens sent. An agent sends its whole chat again with every request, so these are shares of everything that was sent.

| Project | Requests | Start-up text | Skills and tools loaded on the way | Results of commands and files | Talk, code written, thinking |
|---|---:|---:|---:|---:|---:|
| A, short chat | 27 | 87% | 2% | 4% | 6% |
| B, short chats | 44 | 86% | 3% | 3% | 8% |
| C | 176 | 39% | 1% | 12% | 47% |
| D | 161 | 39% | 2% | 19% | 40% |
| E, one long chat | 804 | 39% | 0% | 15% | 46% |
| F, very long chats | 2,116 | 35% | 16% | 14% | 36% |

**A tool that only shortens command output can touch at most the fourth column: 3 to 19% of what is sent.** The start-up text is the biggest part that nobody looks at. This person has 13 connectors and 8 plugins; Vercel's 330 tools were there twice.

What CTXbuddy would have taken out of the same chats, had Claude made the same steps:

| Project | Connectors and plugins never used (`slim`) | Claude's own extras never used (`slim --more`) | Noise in output | Text already shown | Together |
|---|---:|---:|---:|---:|---:|
| A | 31.1% | 32.2% | 0.0% | 0.0% | 63% |
| B | 27.5% | 20.1% | 0.3% | 0.0% | 48% |
| C | 14.1% | 11.7% | 0.1% | 0.0% | 26% |
| D | 13.1% | 11.5% | 0.5% | 0.0% | 25% |
| E | 13.3% | 12.7% | 0.6% | 0.1% | 27% |
| F | 6.7% | 7.8% | 0.7% | 0.1% | 15% |

- The size of each request is exact, from Claude Code's log. How it splits up is counted with cl100k_base and scaled to the exact size of each chat's first request. That factor was 1.23 to 1.30 in all six projects.
- This is a replay: it assumes that Claude would have made the same steps. In money the share is smaller, because repeated text is cheaper: 8 to 51% at API list prices.
- **Shortening output and leaving out repeats bring little in real chats: under 1%.** Percentages for single commands, like the ones below, say nothing about a whole chat.
- **Breaks cost too.** Claude keeps a chat in its memory for an hour after each message in these chats. After 32 of the 35 breaks longer than that in chats above 50,000 tokens, the next message sent the chat again at the full price: 7.4 million tokens. `audit` puts such messages, two changes of model included, at about 12% of what all six projects cost at API list prices, far more than all noise in output. The line above the message box now shows this before it happens, and how much the next message would send. We have not measured what that saves: it depends on what the person does.
- **Tried and left out: shortening long chats earlier.** Claude Code shortened these chats at about 370,000 tokens, to about 155,000. A replay of projects E and F with an earlier limit (same steps, Opus list prices) sends fewer tokens, but fewer tokens are not always less money, and Claude would forget details far more often:

  | Shorten at | Tokens | Money | Times in project F (38 with today's limit) |
  |---|---:|---:|---:|
  | 300,000 | −13% | −2% | 58 |
  | 250,000 | −21% | +2% | 93 |
  | 200,000 | −27% | +29% | 212 |

- One person's chats are not everyone's. Someone without connectors saves far less with `slim`. Run `audit` on your own.

### Checked with the real Claude Code

A program on this computer stood in for the API and saved the requests that Claude Code 2.1.358 sent.

**Start-up text.** With stand-ins for the connectors, plugins and skills of project A (same names, tool names and texts), the first request had 45,231 tokens before `slim`, 14,646 after it (68% less), and 9,803 after `slim --more`. `slim` had predicted 31,989 fewer; it was 30,585. The Claude desktop app adds about 40,000 tokens of its own that were not part of this test.

**Connectors that an app adds itself.** The desktop app adds its connectors through Claude Code's programming interface and not through a file. `node benchmarks/connectors.mjs` does the same, with two made-up connectors of 40 tools each, one of them switched off with `slim`:

| The app passes the connector on as | Tool names of the unused one | Its instructions | Tool names of the used one |
|---|---|---|---|
| a program of its own | 40 before, 0 after | stay | 40 before, 40 after |
| a web address | 40 before, 0 after | gone | 40 before, 40 after |

So the tool names go in both cases. In the first case the connector's instructions stay; in the six projects above they are 14 to 23% of what `slim` would take out, so 77 to 86% of its saving would remain. We do not know which way the desktop app uses, and have not yet seen a real chat of it after `slim`: run `slim` again after your next chat, and it shows the measured size.

**A whole task.** `node benchmarks/requests.mjs` gives Claude Code the same 15 steps in this repository each time, without any connector:

| Tokens | Claude Code alone | CTXbuddy | CTXbuddy and `slim --more` | rtk 1.4.0 |
|---|---:|---:|---:|---:|
| First request | 14,907 | 15,448 (+3.6%) | 12,048 (−19.2%) | 14,896 (−0.1%) |
| Results of the 15 steps | 14,140 | 12,606 (−10.8%) | 12,608 (−10.8%) | 14,063 (−0.5%) |
| All 16 requests | 395,508 | 387,635 (−2.0%) | **333,317 (−15.7%)** | 395,141 (−0.1%) |

- Repeated runs gave the same shares within 0.2 percentage points. `--keep <folder>` saves what was sent, to look at it yourself.
- **CTXbuddy itself adds about 540 tokens to every request**: its rules, helper agents and tool names. In a very small task it costs more than it saves. `prove` said so in our own test: COSTS MORE, 4%, for a one-line fix.
- We chose the steps: mostly reading code, with one test run. rtk is made for noisy commands, and the table below has a list of those. The steps are the same for all, so this does not show what a compiled packet changes in Claude's choice of steps; the A/B test further down does.

### Cursor and Claude Code themselves

Not measured by us; from their own pages. Both already load the full description of a connector's tools only when needed. [Cursor](https://cursor.com/blog/dynamic-context-discovery) reports 46.9% fewer tokens for runs that used such tools, varying a lot with the number of servers, and [Claude Code](https://code.claude.com/docs/en/agent-sdk/tool-search) does the same with its tool search. The numbers above are **after** that: Claude Code's tool search was on in all of these chats. What stays are the names, the instructions and the skills of everything connected.

`slim` is not the only tool for this. Claude Code's `/context` and `/mcp` show sizes and switch servers by hand, and [token-optimizer](https://alexgreensh.github.io/token-optimizer/features/manage-tab/) has an audit and switches as well; we have not run it. What we add is the link from use to advice for each project, the measured size afterwards, and `prove`, which tests the whole on your own code with your own check.

## Command output: rtk

Each command ran as it is, through rtk's Claude Code hook, and through CTXbuddy's hooks. Tokens are counted with one tokenizer (cl100k_base). "Kept" is how many facts chosen beforehand (failing tests, error positions, matches, file names, changed lines) can still be read in the result.

| Command | Plain | rtk | CTXbuddy | Kept: rtk | Kept: CTXbuddy |
|---|---:|---:|---:|---:|---:|
| `git status` | 134 | **38** | 49 | 4/4 | 4/4 |
| `git log -15` | 1,940 | 878 (start of each message) | **418** (subject only) | 11/11 | 11/11 |
| `git diff`, small | 608 | 577 | **544** | 11/11 | 11/11 |
| `git show`, large commit | 17,555 | **10,224** | 17,555 | 470/823 | 823/823 |
| `ls -la` | 359 | 120 | **94** | 11/11 | 11/11 |
| `ls -R` | 274 | **184** | 216 | 42/54 | 54/54 |
| `find -name` | 328 | 150 | **144** | 43/43 | 43/43 |
| `grep -rn`, 71 matches | 1,490 | 1,490 | **1,161** | 71/71 | 71/71 |
| `grep -rn … \| head -40; sed -n 1,30p <file>` | 1,041 | 1,041 | **874** | 67/67 | 67/67 |
| `cat` a source file | 3,997 | 3,997 | 3,997 | 446/446 | 446/446 |
| `cat` a log file | 9,593 | 9,593 | **119** | 3/3 | 3/3 |
| `npm test` (node:test), all pass | 2,465 | 2,464 | **50** | 1/1 | 1/1 |
| `npm test` (node:test), 2 of 60 fail | 2,982 | 2,978 | **343** | 6/6 | 6/6 |
| `npm test 2>&1 \| tail -80; cat package.json` | 645 | 649 | **378** | 1/5 | 5/5 |
| `npx tsc --noEmit`, 40 errors | 1,280 | 1,251 | **1,059** | 40/40 | 40/40 |
| `pytest -v`, all pass | 853 | **13** | 36 | 1/1 | 1/1 |
| `pytest`, 2 of 40 fail | 319 | **121** | 188 | 5/5 | 5/5 |
| `cargo test`, all pass | 770 | **16** | 47 | 1/1 | 1/1 |
| `cargo test`, 2 of 60 fail | 882 | **173** | 181 | 7/7 | 7/7 |
| `pip list` | 2,272 | 2,289 | 2,272 | 213/213 | 213/213 |

- CTXbuddy was shorter in 11 rows, rtk in 7, and 2 were not shortened by either.
- In the two rows where rtk left facts out, it says so and offers a way to the full output. In the `tail` row, the plain command had already cut off one of the failures.
- In some runs rtk leaves out its line about the full output. The rows with failing pytest and cargo tests then have 104 and 154 tokens.
- rtk's hook does not rewrite `npm test`. Typed by hand as `rtk test npm test`, it printed 41 tokens for this test runner, without the names of the failing tests.
- **CTXbuddy makes each command wait longer.** Added time for `git status`, hooks included (median of 11): rtk 241 ms, CTXbuddy 384 ms. Three more runs gave 205 to 258 ms and 333 to 395 ms. Most of it is the start of Node, once before and once after the command.
- rtk covers many more commands than these.
- Both let you add filters of your own, for one project or for all, and use a project's file only after you have trusted its text. rtk asks this for your own file too.

**Read this with care.** We chose the commands, and CTXbuddy was improved after a first run on the same list (`git status`, `git diff`, `ls -R`, pytest, cargo, node:test, and the note about the full output). The script with a search and a file view was added later, because an agent runs that kind of command far more often than a plain `grep`. The table shows where each tool stands on these commands. It does not show that one is better in general.

Repeat it with:

```
node benchmarks/compare-tools.mjs --rtk <path to rtk> --out result.json
```

## Usage and cost: ccusage

`ctx-compile report` and `ccusage claude session --offline --mode calculate` read the same Claude Code logs (three projects, three models). New input, cached input and output tokens were identical for every project and model, and so was the cost to four decimals.

- ccusage needed 0.1 s in one run and 1.4 s in another, CTXbuddy 3.3 s and later 2.5 s. CTXbuddy also counts the tokens of large tool results to list missed savings.
- Both group use by day, week, month, chat and 5-hour window (`ctx-compile report --by week`, `--by window`) and print JSON.
- Both have a status line for Claude Code. With the same input at the same moment they showed the same cost for today and for the current 5-hour window, to the cent, and the same end of the window. Each took about a quarter of a second through Git Bash (ccusage with its cache switched off).
- ccusage's status line shows how fast the current window is spending, and its colours can be set. CTXbuddy's shows the cost of the last hour, how much of a Claude plan's 5-hour and weekly limits is used, and when the 5-hour limit runs out at this pace.
- ccusage reads the logs of many other coding agents. CTXbuddy reads Claude Code only.
- CTXbuddy also shows what was saved, what could have been saved, and chats and helper agents separately.

## The same agent with and without CTXbuddy

Measured on 2026-12-24. Three real past fixes from DevBuddy (Java, 299 to 608 files) were each given to two agents of the same model (Claude Opus 5.6): one worked as usual, one had CTXbuddy's rules, prompt hint and tools. Task text and starting code were the same, the later history was removed, and tests that the agents never saw decided. These tests fail without the fix and pass with the original one.

| Task | Hidden tests: usual / CTXbuddy | Tokens: usual | Tokens: CTXbuddy | Tool calls | Minutes |
|---|---:|---:|---:|---:|---:|
| Add a feature across several files | 10/10, 10/10 | 202,229 | **187,149** (7% less) | 19, **14** | 4.4, **4.1** |
| Find a bug from a user's description | 9/9, 9/9 | 154,235 | **136,507** (11% less) | 11, **10** | 5.5, **3.6** |
| Fix a bug across two modules | 13/13, 13/13 | 209,431 | **196,289** (6% less) | 20, **14** | **6.8**, 10.6 |

- **Same correctness.** All six results also pass the module's whole test suite. Two timing tests failed in both or one of the third task's results while the laptop was asleep, and passed when run again.
- **8% fewer tokens in total**, far less than the token counts of a code packet against whole files suggest. About 75,000 tokens per agent are its fixed start-up text, and with CTXbuddy the agent still read most of the files it changed in full.
- **The usual agent was slightly more thorough twice.** In the second task it also tested the proof step. In the third it also stopped a report from showing a good prediction next to a measured "No"; the other agent only mentioned that.
- In the second task the packet did not contain the file with the bug, and the agent found it by searching. In the third it began with test files, because the request said "load test". Both causes were fixed afterwards, and these numbers are from before that.
- Three tasks are few: a difference of this size can be chance. The tools were called through a script, not through a connected MCP server.

## Not compared

serena was not run, so nothing here is measured against it. From its documentation: it uses language servers, which know the types and cover over 40 languages. CTXbuddy matches names and imports without installing anything, in 13 languages, and can be wrong where two things share a name.
