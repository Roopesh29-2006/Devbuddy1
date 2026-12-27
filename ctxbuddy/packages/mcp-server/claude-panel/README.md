# ctx-panel

A mod for Claude Code. It shows how full the chat is, what CTXbuddy saved in it, and how much of your Claude limits is used.

One slim line above the message box:

- **Tokens of this chat:** used, saved by CTX, and left, with one bar for all three. "Left" counts to the window that this chat can use, as Claude's own meter does.
- **Claude's limits:** how much of your plan's 5-hour and weekly limit is used, as in Claude's own usage box. A ring turns amber at 75% and red at 90%. The desktop app is asked for its live numbers, which count all your chats. In a terminal or an editor they are the numbers that came with this chat's last answer.
- **Claude's memory of this chat:** Claude keeps a chat in memory for an hour after each message (five minutes with some accounts). After that, the next message sends the whole chat again at the full price. For a chat above 50k tokens, the line shows the last 15 minutes, and then how much the next message sends again, so that you can start a new chat for a new topic. The times are Claude Code's own.
- **Point at a number** (desktop app) for its details: the last code packet, the reset time, whether the limit lasts at this pace.
- ***Details*, or `/ctx`,** unfolds the card: reset times, the cost of the chat, each piece of the last code packet with the reason for it, and the files Claude opened afterwards and whether CTX had sent them.

The numbers change after every answer, every minute, and in a long answer after a tool call (at most every 15 seconds). The limits need a Claude subscription. "Saved" compares with sending the same files whole and the command output in full, over the whole chat. The cost is an estimate at API prices, not a bill.

The mod only reads: it changes nothing that Claude sees or does. It reads `~/.ctx-compile/savings.jsonl` for the command output that CTXbuddy shortened, and sends nothing anywhere.

`ctx-compile setup <project>` puts it in the project's `.claude/skills/ctx-panel`. Without it: `ctx-compile setup <project> --no-panel`.
