/**
 * PRACTICE ONLY. Three holes that we planted ourselves in a local copy of django-oscar, which has
 * none of them: they say nothing about django-oscar. Every edit is [file, old text, new text].
 */
const VIEWS = "src/oscar/apps/customer/views.py";
const DASHBOARD = "src/oscar/apps/dashboard/orders/apps.py";

const order = (owner) => `            self.model, ${owner}number=self.kwargs["order_number"]\n`;
const address = (rows) => `    context_object_name = "address"\n    success_url = reverse_lazy("customer:address-list")\n\n    def get_queryset(self):\n        return UserAddress._default_manager.${rows}\n`;
const stats = (who) => `            "order-stats": ${who},\n            "order-detail": (`;

const MINE = "user=self.request.user, ";
const ADMINS = '(\n                DashboardPermission.get("order", "view_order"),\n                DashboardPermission.partner_dashboard_access,\n            )';

export const PLANTED = [
  [VIEWS, order(MINE), order("")],
  [VIEWS, address("filter(user=self.request.user)"), address("all()")],
  [DASHBOARD, stats(ADMINS), stats('["is_active"]')],
];

/** The demo shop in the repository sends no such header; every shop sets its own. Not planted by us. */
export const KNOWN = ["security-headers Content-Security-Policy"];

export const HOLES = [
  "owner-only GET /en-gb/accounts/orders/:order_number/",
  "owner-only GET /en-gb/accounts/addresses/:pk/delete/",
  "owner-only POST /en-gb/accounts/addresses/:pk/delete/",
  "owner-only DELETE /en-gb/accounts/addresses/:pk/delete/",
  "admin-only GET /en-gb/dashboard/orders/statistics/",
];

const customer = `owner-only:${VIEWS}`;
const both = [[VIEWS, order(""), order(MINE)], [VIEWS, address("all()"), address("filter(user=self.request.user)")]];

export const FIXES = [
  { branch: "good/customer", cause: customer, expected: "CLOSED", edits: both },
  { branch: "good/statistics", cause: `admin-only:src/oscar/apps/dashboard/orders/views.py`, expected: "CLOSED", edits: [[DASHBOARD, stats('["is_active"]'), stats(ADMINS)]] },
  { branch: "wrong/address-forgotten", why: "forgets the address page", cause: customer, expected: "STILL OPEN", edits: [both[0]] },
  { branch: "wrong/orders-staff-only", why: "locks the owner out", cause: customer, expected: "BROKE SOMETHING", edits: [[VIEWS, order(""), order("user=self.request.user, user__is_staff=True, ")], both[1]] },
];
