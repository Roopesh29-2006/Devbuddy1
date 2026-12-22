"""Multi-currency VAT calculation and Markdown invoice receipt renderer."""

from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP
from typing import Dict, List


ZERO_DECIMAL_CURRENCIES = {"JPY"}


@dataclass
class TaxRule:
    country_code: str
    vat_rate_percent: Decimal
    reverse_charge: bool = False


@dataclass
class InvoiceLine:
    sku: str
    description: str
    quantity: int
    unit_amount_cents: int


def round_currency(amount: Decimal, currency: str) -> Decimal:
    """Rounds a monetary amount using half-up precision for the target currency."""
    quant = Decimal("1") if currency.upper() in ZERO_DECIMAL_CURRENCIES else Decimal("0.01")
    return amount.quantize(quant, rounding=ROUND_HALF_UP)


def calculate_vat_amount(
    subtotal_cents: int,
    tax_rule: TaxRule,
    currency: str,
) -> int:
    """Calculates VAT in minor currency units honoring reverse-charge exemptions."""
    if tax_rule.reverse_charge or subtotal_cents <= 0:
        return 0
    raw_vat = (Decimal(subtotal_cents) * tax_rule.vat_rate_percent) / Decimal("100")
    rounded = round_currency(raw_vat, "JPY")
    return int(rounded)


def format_currency_minor(amount_cents: int, currency: str) -> str:
    """Formats minor units into a display string such as 'USD 49.99' or 'JPY 5000'."""
    code = currency.upper()
    if code in ZERO_DECIMAL_CURRENCIES:
        return f"{code} {amount_cents}"
    major = Decimal(amount_cents) / Decimal("100")
    return f"{code} {round_currency(major, code):.2f}"


class InvoiceRenderer:
    """Builds summarized invoice totals and printable receipt documents."""

    def format_invoice_summary(
        self,
        invoice_id: str,
        currency: str,
        lines: List[InvoiceLine],
        tax_rule: TaxRule,
    ) -> Dict[str, object]:
        """Computes subtotal, VAT, and grand total for a set of invoice lines."""
        subtotal_cents = sum(line.quantity * line.unit_amount_cents for line in lines)
        vat_cents = calculate_vat_amount(subtotal_cents, tax_rule, currency)
        total_cents = subtotal_cents + vat_cents
        return {
            "invoice_id": invoice_id,
            "currency": currency.upper(),
            "subtotal_cents": subtotal_cents,
            "vat_cents": vat_cents,
            "total_cents": total_cents,
            "formatted_total": format_currency_minor(total_cents, currency),
        }

    def render_markdown_receipt(
        self,
        invoice_id: str,
        currency: str,
        lines: List[InvoiceLine],
        tax_rule: TaxRule,
    ) -> str:
        """Renders a customer-facing Markdown receipt table."""
        summary = self.format_invoice_summary(invoice_id, currency, lines, tax_rule)
        rows = [
            f"# Receipt {invoice_id}",
            "",
            "| SKU | Description | Qty | Line Total |",
            "| --- | --- | ---: | ---: |",
        ]
        for line in lines:
            line_total = format_currency_minor(
                line.quantity * line.unit_amount_cents, currency
            )
            rows.append(
                f"| {line.sku} | {line.description} | {line.quantity} | {line_total} |"
            )
        rows.extend(
            [
                "",
                f"- Subtotal: {format_currency_minor(summary['subtotal_cents'], currency)}",
                f"- VAT ({tax_rule.country_code}): {format_currency_minor(summary['vat_cents'], currency)}",
                f"- **Total**: {summary['formatted_total']}",
            ]
        )
        return "\n".join(rows)
