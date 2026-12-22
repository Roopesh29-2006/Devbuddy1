"""Asynchronous transaction fraud scoring worker."""

from dataclasses import dataclass
from typing import Dict, List


@dataclass
class FraudFeatures:
    customer_id: str
    amount_cents: int
    currency: str
    card_country: str
    ip_country: str
    tx_count_last_hour: int
    failed_attempts_last_day: int
    account_age_days: int


def evaluate_velocity_risk(
    tx_count_last_hour: int,
    failed_attempts_last_day: int,
) -> float:
    """Computes velocity risk contribution in [0.0, 0.5] from recent bursts."""
    score = 0.0
    if tx_count_last_hour >= 10:
        score += 0.30
    elif tx_count_last_hour >= 5:
        score += 0.15

    if failed_attempts_last_day >= 4:
        score += 0.20
    elif failed_attempts_last_day >= 2:
        score += 0.10

    return min(0.50, round(score, 4))


def compute_geo_mismatch_score(
    card_country: str,
    ip_country: str,
    account_age_days: int,
) -> float:
    """Penalizes card/IP country mismatches more heavily on newly created accounts."""
    if card_country.upper() == ip_country.upper():
        return 0.0
    if account_age_days < 7:
        return 0.35
    if account_age_days < 30:
        return 0.20
    return 0.10


def classify_risk_band(score: float) -> str:
    """Maps a normalized 0..1 risk score into an actionable moderation band."""
    if score >= 0.75:
        return "block"
    if score >= 0.45:
        return "review"
    return "allow"


class FraudScorer:
    """Evaluates real-time payment risk features and records high-risk alerts."""

    def __init__(self, high_value_threshold_cents: int = 100_000) -> None:
        self.high_value_threshold_cents = high_value_threshold_cents
        self.alert_history: List[Dict[str, object]] = []

    def score_transaction(self, features: FraudFeatures) -> Dict[str, object]:
        """Produces a composite risk score, band, and signal breakdown."""
        velocity = evaluate_velocity_risk(
            features.tx_count_last_hour,
            features.failed_attempts_last_day,
        )
        geo = compute_geo_mismatch_score(
            features.card_country,
            features.ip_country,
            features.account_age_days,
        )
        amount_risk = (
            0.25 if features.amount_cents >= self.high_value_threshold_cents else 0.05
        )
        total_score = min(1.0, round(velocity + geo + amount_risk, 4))
        band = classify_risk_band(total_score)

        result = {
            "customer_id": features.customer_id,
            "score": total_score,
            "band": band,
            "signals": {
                "velocity": velocity,
                "geo": geo,
                "amount": amount_risk,
            },
        }
        if band != "allow":
            self.alert_history.append(result)
        return result
