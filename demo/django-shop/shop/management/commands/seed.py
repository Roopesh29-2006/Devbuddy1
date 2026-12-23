from django.core.management import call_command
from django.core.management.base import BaseCommand
from django.db import transaction

from shop.models import Cart, CartItem, Product


class Command(BaseCommand):
    help = "Creates the shop's own tables, empties them and fills them with the same data every time."

    def handle(self, *args, **options):
        call_command("migrate", verbosity=0)
        with transaction.atomic():
            for model in (CartItem, Cart, Product):
                model.objects.all().delete()
            Product.objects.bulk_create(
                Product(id=i, name=f"Product {i}", price_cents=100 + i * 7919 % 9900) for i in range(1, 201))
            Cart.objects.bulk_create(Cart(id=c, customer=f"customer-{c}") for c in range(1, 21))
            # the last item is the first product again: a cart may hold a product twice
            CartItem.objects.bulk_create(
                CartItem(id=(c - 1) * 50 + k + 1, cart_id=c, product_id=(c * 31 + k % 49 * 17) % 200 + 1, quantity=1 + (c + k) % 3)
                for c in range(1, 21) for k in range(50))
        self.stdout.write("demo data: 200 products, 20 carts with 50 items each")
