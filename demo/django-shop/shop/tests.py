"""The shop's own tests. On purpose, no test has the same product twice in a cart (see demo/SHOPS.md)."""
from django.test import TestCase

from shop.models import Cart, CartItem, Product


class ShopTest(TestCase):
    @classmethod
    def setUpTestData(cls):
        pen = Product.objects.create(id=1, name="Pen", price_cents=150)
        book = Product.objects.create(id=2, name="Book", price_cents=1200)
        cart = Cart.objects.create(id=1, customer="ada")
        CartItem.objects.create(cart=cart, product=pen, quantity=3)
        CartItem.objects.create(cart=cart, product=book, quantity=1)

    def test_health(self):
        self.assertEqual(self.client.get("/health").json(), {"status": "ok"})

    def test_products(self):
        self.assertEqual([p["name"] for p in self.client.get("/products").json()["products"]], ["Pen", "Book"])

    def test_summary_adds_up_the_cart(self):
        body = self.client.get("/carts/1/summary").json()
        self.assertEqual(body["itemCount"], 2)
        self.assertEqual(body["totalCents"], 3 * 150 + 1200)

    def test_unknown_cart(self):
        self.assertEqual(self.client.get("/carts/99/summary").status_code, 404)
