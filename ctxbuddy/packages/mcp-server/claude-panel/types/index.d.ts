/** One piece of code in a packet. */
export type Piece = {
  /** `full`, `skeleton`, `outline`, `signature` or `stub`. */
  how: string
  file: string
  lines: string
  name: string
  why: string
  tokens: number
}

/** What one `compile_context` call gave Claude. */
export type Packet = {
  task: string
  used: number
  budget: number
  /** Tokens of the same files, whole. */
  whole: number
  pieces: Piece[]
  /** Files named in the packet whose code was not sent. */
  others: string[]
  isHelper: boolean
}

/** A file Claude opened after a packet. */
export type Opened = { file: string; had: 'full' | 'part' | 'named' | 'no' }

/** One limit of the Claude plan. */
export type Limit = {
  /** Whole percent that is used, as in Claude's own usage box. */
  used: number
  /** What was used before the last change. */
  was: number
  /** Milliseconds, or `null` when the reset time is unknown. */
  resetsAt: number | null
}

export type Totals = {
  packets: number
  /** Tokens of the code packets, and of the same files whole. */
  used: number
  whole: number
  /** Tokens of command output, before and after CTXbuddy shortened it. */
  outputBefore: number
  outputAfter: number
  usd: number | null
  /** Tokens in the chat's window, `null` before the first answer. */
  tokens: number | null
  /** The window that this chat can use: the model's, or the smaller one that Claude Code set. */
  window: number
  /** The model's own window: when it changes, `window` is read again. */
  modelWindow: number
  /** Tokens at which Claude shortens the chat by itself, `null` when it does not. */
  shortensAt: number | null
  fiveHour: Limit | null
  week: Limit | null
  /** Until when Claude keeps this chat in its memory, `null` when that is unknown. */
  keptUntil: number | null
  /** Tokens that the next message sends again at the full price once that time is over. */
  sentAgain: number
  /** When these numbers were read. */
  at: number
}

declare module 'claude-code' {
  interface PluginState {
    'ctx-panel': {
      packets: Shaped<Packet[]>
      opened: Shaped<Opened[]>
      totals: Shaped<Totals>
      /** The time the card counts from, moved every minute. */
      now: number
      /** Whether the details are unfolded in the card. */
      isOpen: boolean
    }
  }
}
