"""The shop's own tests. On purpose, no test has the same product twice in a cart (see demo/SHOPS.md)."""
import pytest

from app import Cart, CartItem, Product, create_app, db


@pytest.fixture
def client(tmp_path):
    app = create_app("sqlite:///" + str(tmp_path / "test.db"))
    with app.app_context():
        db.create_all()
        db.session.add_all([Product(id=1, name="Pen", price_cents=150), Product(id=2, name="Book", price_cents=1200)])
        db.session.add(Cart(id=1, customer="ada"))
        db.session.flush()
        db.session.add_all([CartItem(id=1, cart_id=1, product_id=1, quantity=3), CartItem(id=2, cart_id=1, product_id=2, quantity=1)])
        db.session.commit()
        yield app.test_client()
        db.session.remove()
        db.engine.dispose()


def test_health(client):
    assert client.get("/health").json == {"status": "ok"}


def test_products(client):
    assert [p["name"] for p in client.get("/products").json["products"]] == ["Pen", "Book"]


def test_summary_adds_up_the_cart(client):
    body = client.get("/carts/1/summary").json
    assert body["itemCount"] == 2
    assert body["totalCents"] == 3 * 150 + 1200


def test_unknown_cart(client):
    assert client.get("/carts/99/summary").status_code == 404
