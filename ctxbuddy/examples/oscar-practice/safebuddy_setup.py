"""Test data for SafeBuddy's practice copy of django-oscar: a small shop, two customers and one admin."""
import os
import sys

import django

os.environ.setdefault("DJANGO_SETTINGS_MODULE", "settings")
sys.path.insert(0, os.getcwd())
django.setup()

from django.core.management import call_command  # noqa: E402

call_command("migrate", verbosity=0)
call_command("loaddata", "fixtures/child_products.json", verbosity=0)
call_command("oscar_populate_countries", "--initial-only", verbosity=0)

from django.contrib.auth import get_user_model  # noqa: E402
from oscar.core.loading import get_model  # noqa: E402
from oscar.test import factories  # noqa: E402
from oscar.test.factories import create_order, create_product  # noqa: E402

User = get_user_model()
Country = get_model("address", "Country")
country = Country.objects.first()
Country.objects.filter(pk=country.pk).update(is_shipping_country=True)

for name in ("asha", "bilal"):
    user = User.objects.create_user(name, f"{name}@shop.test", f"{name}-test-pass", first_name=name.title(), last_name="Tester")
    for n in (1, 2, 3):
        get_model("address", "UserAddress").objects.create(
            user=user, first_name=name.title(), last_name="Tester", line1=f"{n} {name} street", line4="Guwahati", postcode="781039", country=country
        )
        product = create_product(title=f"Gift {n} for {name}", price=10 * n, num_in_stock=50)
        order = create_order(number=f"{name}-{n}00{n}", user=user)
        order.lines.update(title=f"Gift {n} for {name}", product=product)
        wishlist = get_model("wishlists", "WishList").objects.create(owner=user, name=f"{name} wish list {n}")
        wishlist.add(product)
        get_model("customer", "ProductAlert").objects.create(user=user, product=product, status="Active", key=f"{name}alertkey{n}")
        get_model("communication", "Email").objects.create(user=user, email=user.email, subject=f"News {n} for {name}", body_text=f"Letter {n} to {name}")
        get_model("communication", "Notification").objects.create(recipient=user, subject=f"Notice {n} for {name}", body=f"Message {n} to {name}")
        get_model("reviews", "ProductReview").objects.create(product=product, user=user, score=4, title=f"Review {n}", body="Good", status=1)

# Things for the admin's pages.
for n in (1, 2, 3):
    some = factories.RangeFactory(name=f"Range {n}", slug=f"range-{n}", is_public=True)
    factories.ConditionalOfferFactory(
        name=f"Offer {n}", slug=f"offer-{n}", benefit=factories.BenefitFactory(range=some), condition=factories.ConditionFactory(range=some)
    )
    factories.VoucherFactory(name=f"Voucher {n}", code=f"VOUCHER{n}")
    factories.OptionFactory(name=f"Option {n}", code=f"option-{n}")
    get_model("flatpages", "FlatPage").objects.create(url=f"/page-{n}/", title=f"Page {n}", content="Text")
    method = get_model("shipping", "WeightBased").objects.create(code=f"weight-{n}", name=f"Weight {n}")
    method.bands.create(upper_limit=n, charge=n)
    get_model("communication", "CommunicationEventType").objects.create(code=f"EVENT{n}", name=f"Event {n}")
User.objects.create_superuser("root", "root@shop.test", "root-test-pass")
print("ready")
