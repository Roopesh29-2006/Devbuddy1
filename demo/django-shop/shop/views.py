"""A small shop for DevBuddy to practise on. One page is slow on purpose: see "SLOW" below."""
from django.http import Http404, JsonResponse
from django.views.decorators.http import require_GET

from shop.models import Cart, CartItem, Product


def cart_lines(cart_id):
    """(quantity, product) of every item of the cart, in the order they were added."""
    items = CartItem.objects.filter(cart_id=cart_id).order_by("id")
    lines = []
    for item in items:  # SLOW (N+1): item.product is one database call per item
        lines.append((item.quantity, item.product))
    return lines


@require_GET
def health(request):
    return JsonResponse({"status": "ok"})


@require_GET
def products(request):
    rows = Product.objects.order_by("id")[:50]
    return JsonResponse({"products": [{"id": p.id, "name": p.name, "priceCents": p.price_cents} for p in rows]})


@require_GET
def cart_summary(request, cart_id):
    if not Cart.objects.filter(id=cart_id).exists():
        raise Http404
    lines = cart_lines(cart_id)
    return JsonResponse({
        "cartId": cart_id,
        "itemCount": len(lines),
        "totalCents": sum(quantity * p.price_cents for quantity, p in lines),
        "lines": [{"product": p.name, "quantity": quantity, "priceCents": p.price_cents} for quantity, p in lines],
    })
