from django.urls import path

from shop import views

urlpatterns = [
    path("health", views.health),
    path("products", views.products),
    path("carts/<int:cart_id>/summary", views.cart_summary),
]
