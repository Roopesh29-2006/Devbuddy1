/** What each check is called for people: `topic` for any result, `hole` for a proven one. */
export const CHECK_NAMES: Record<string, { topic: string; hole: string }> = {
  "login-required": { topic: "Login", hole: "A page opens without logging in" },
  "owner-only": { topic: "Owner", hole: "Users can reach another user's items" },
  "admin-only": { topic: "Admin", hole: "Normal users can use admin pages" },
  "own-role": { topic: "Own role", hole: "Users can change their own role" },
  "order-price": { topic: "Prices", hole: "Visitors can change what an order costs" },
  "paid-status": { topic: "Paid", hole: "An order can claim to be paid" },
  "webhook-signature": { topic: "Payment messages", hole: "Payment messages without the right signature count" },
  "webhook-repeat": { topic: "Repeated messages", hole: "A payment message counts more than once" },
  "plain-data": { topic: "Stored data", hole: "Private data can be read in the database" },
  "database-rights": { topic: "Database rights", hole: "The app is an administrator of its database" },
  "connection-settings": { topic: "Connections", hole: "A connection is not protected" },
  "leaked-key": { topic: "Keys", hole: "A key or password is in the code" },
  "key-before-commit": { topic: "Before a commit", hole: "A key is about to be committed" },
  "key-in-history": { topic: "Git history", hole: "A key is in the Git history" },
  "old-library": { topic: "Libraries", hole: "A library has a known problem" },
  "security-headers": { topic: "Headers", hole: "A protecting header is missing" },
  "cookie-settings": { topic: "Cookies", hole: "The login cookie is not protected" },
  "cross-site-reading": { topic: "Other websites", hole: "Other websites can read private answers" },
  "exposed-files": { topic: "Files", hole: "The app gives out its own files" },
  "secrets-in-logs": { topic: "Logs", hole: "Passwords or logins are written to the log" },
  encryption: { topic: "Encryption", hole: "The site is not encrypted" },
};

export const holeName = (check: string): string => CHECK_NAMES[check]?.hole ?? check;
export const topicName = (check: string): string => CHECK_NAMES[check]?.topic ?? check;
