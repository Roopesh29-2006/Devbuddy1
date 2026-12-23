package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"strconv"
)

type product struct {
	ID         int    `json:"id"`
	Name       string `json:"name"`
	PriceCents int    `json:"priceCents"`
}

type line struct {
	Product    string `json:"product"`
	Quantity   int    `json:"quantity"`
	PriceCents int    `json:"priceCents"`
}

type cartItem struct {
	productID, quantity int
}

// cartItems lists the cart's items in the order they were added.
func cartItems(ctx context.Context, db *sql.DB, cartID int) ([]cartItem, error) {
	rows, err := db.QueryContext(ctx, "SELECT product_id, quantity FROM cart_items WHERE cart_id = $1 ORDER BY id", cartID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var items []cartItem
	for rows.Next() {
		var it cartItem
		if err := rows.Scan(&it.productID, &it.quantity); err != nil {
			return nil, err
		}
		items = append(items, it)
	}
	return items, rows.Err()
}

// cartLines returns every item of the cart with its product.
func cartLines(ctx context.Context, db *sql.DB, cartID int) ([]line, error) {
	items, err := cartItems(ctx, db, cartID)
	if err != nil {
		return nil, err
	}
	lines := []line{}
	for _, it := range items { // SLOW (N+1): one database call per item
		l := line{Quantity: it.quantity}
		if err := db.QueryRowContext(ctx, "SELECT name, price_cents FROM products WHERE id = $1", it.productID).
			Scan(&l.Product, &l.PriceCents); err != nil {
			return nil, err
		}
		lines = append(lines, l)
	}
	return lines, nil
}

func routes(db *sql.DB) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		answer(w, map[string]string{"status": "ok"})
	})
	mux.HandleFunc("GET /products", func(w http.ResponseWriter, r *http.Request) {
		rows, err := db.QueryContext(r.Context(), "SELECT id, name, price_cents FROM products ORDER BY id LIMIT 50")
		if err != nil {
			fail(w, err)
			return
		}
		defer rows.Close()
		products := []product{}
		for rows.Next() {
			var p product
			if err := rows.Scan(&p.ID, &p.Name, &p.PriceCents); err != nil {
				fail(w, err)
				return
			}
			products = append(products, p)
		}
		if err := rows.Err(); err != nil {
			fail(w, err)
			return
		}
		answer(w, map[string]any{"products": products})
	})
	mux.HandleFunc("GET /carts/{id}/summary", func(w http.ResponseWriter, r *http.Request) {
		id, err := strconv.Atoi(r.PathValue("id"))
		if err != nil {
			http.NotFound(w, r)
			return
		}
		var found int
		err = db.QueryRowContext(r.Context(), "SELECT id FROM carts WHERE id = $1", id).Scan(&found)
		if errors.Is(err, sql.ErrNoRows) {
			http.NotFound(w, r)
			return
		}
		if err != nil {
			fail(w, err)
			return
		}
		lines, err := cartLines(r.Context(), db, id)
		if err != nil {
			fail(w, err)
			return
		}
		total := 0
		for _, l := range lines {
			total += l.Quantity * l.PriceCents
		}
		answer(w, map[string]any{"cartId": id, "itemCount": len(lines), "totalCents": total, "lines": lines})
	})
	return mux
}

func answer(w http.ResponseWriter, body any) {
	w.Header().Set("Content-Type", "application/json")
	if err := json.NewEncoder(w).Encode(body); err != nil {
		log.Print(err)
	}
}

func fail(w http.ResponseWriter, err error) {
	log.Print(err)
	http.Error(w, "internal error", http.StatusInternalServerError)
}
