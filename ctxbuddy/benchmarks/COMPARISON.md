# CTXbuddy next to rtk and ccusage

Measured on 2026-12-22 on one Windows 11 PC (Node 22.16.0), with rtk 1.4.0 and ccusage 20.1.4 from their official releases.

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
