"""A small shop for DevBuddy to practise on. One page is slow on purpose: see "SLOW" below."""
import os

from flask import Flask, abort, jsonify
from flask_sqlalchemy import SQLAlchemy
from sqlalchemy import select

db = SQLAlchemy()


class Product(db.Model):
    __tablename__ = "products"
    id = db.Column(db.Integer, primary_key=True)
    name = db.Column(db.String(100), nullable=False)
    price_cents = db.Column(db.Integer, nullable=False)


class Cart(db.Model):
    __tablename__ = "carts"
    id = db.Column(db.Integer, primary_key=True)
    customer = db.Column(db.String(100), nullable=False)


class CartItem(db.Model):
    __tablename__ = "cart_items"
    id = db.Column(db.Integer, primary_key=True)
    cart_id = db.Column(db.Integer, db.ForeignKey("carts.id"), nullable=False, index=True)
    product_id = db.Column(db.Integer, db.ForeignKey("products.id"), nullable=False)
    quantity = db.Column(db.Integer, nullable=False)


def cart_lines(cart_id):
    """(quantity, product) of every item of the cart, in the order they were added."""
    items = db.session.scalars(select(CartItem).where(CartItem.cart_id == cart_id).order_by(CartItem.id)).all()
    lines = []
    for item in items:  # SLOW (N+1): one database call per item
        product = db.session.scalars(select(Product).where(Product.id == item.product_id)).one()
        lines.append((item.quantity, product))
    return lines


def database_url():
    url = os.environ.get("DATABASE_URL", "")
    if not url:
        return "sqlite:///" + os.path.join(os.path.dirname(os.path.abspath(__file__)), "shop.db")
    return "postgresql+psycopg://" + url.split("://", 1)[1]


def create_app(url=None):
    app = Flask(__name__)
    url = url or database_url()
    app.config["SQLALCHEMY_DATABASE_URI"] = url
    if url.startswith("postgresql"):
        app.config["SQLALCHEMY_ENGINE_OPTIONS"] = {"pool_size": int(os.environ.get("DB_POOL_SIZE", "10")), "max_overflow": 0}
    db.init_app(app)

    @app.get("/health")
    def health():
        return jsonify(status="ok")

    @app.get("/products")
    def products():
        rows = db.session.scalars(select(Product).order_by(Product.id).limit(50)).all()
        return jsonify(products=[{"id": p.id, "name": p.name, "priceCents": p.price_cents} for p in rows])

    @app.get("/carts/<int:cart_id>/summary")
    def cart_summary(cart_id):
        if db.session.scalar(select(Cart.id).where(Cart.id == cart_id)) is None:
            abort(404)
        lines = cart_lines(cart_id)
        return jsonify(
            cartId=cart_id,
            itemCount=len(lines),
            totalCents=sum(quantity * p.price_cents for quantity, p in lines),
            lines=[{"product": p.name, "quantity": quantity, "priceCents": p.price_cents} for quantity, p in lines],
        )

    @app.cli.command("seed")
    def seed_command():
        """Empties the shop's own tables and fills them with the same data every time."""
        seed()

    return app


def seed():
    db.drop_all()
    db.create_all()
    db.session.add_all(Product(id=i, name=f"Product {i}", price_cents=100 + i * 7919 % 9900) for i in range(1, 201))
    db.session.add_all(Cart(id=c, customer=f"customer-{c}") for c in range(1, 21))
    db.session.flush()
    for c in range(1, 21):
        for k in range(50):
            # the last item is the first product again: a cart may hold a product twice
            product = (c * 31 + k % 49 * 17) % 200 + 1
            db.session.add(CartItem(id=(c - 1) * 50 + k + 1, cart_id=c, product_id=product, quantity=1 + (c + k) % 3))
    db.session.commit()
    print("demo data: 200 products, 20 carts with 50 items each")
