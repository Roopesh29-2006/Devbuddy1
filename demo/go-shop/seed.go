package main

import (
	"database/sql"
	"fmt"
)

var tables = []string{
	"DROP TABLE IF EXISTS cart_items",
	"DROP TABLE IF EXISTS carts",
	"DROP TABLE IF EXISTS products",
	"CREATE TABLE products (id INTEGER PRIMARY KEY, name VARCHAR(100) NOT NULL, price_cents INTEGER NOT NULL)",
	"CREATE TABLE carts (id INTEGER PRIMARY KEY, customer VARCHAR(100) NOT NULL)",
	`CREATE TABLE cart_items (id INTEGER PRIMARY KEY, cart_id INTEGER NOT NULL REFERENCES carts (id),
		product_id INTEGER NOT NULL REFERENCES products (id), quantity INTEGER NOT NULL)`,
	"CREATE INDEX cart_items_cart ON cart_items (cart_id)",
}

// seed makes the shop's own tables again and fills them with the same data every time.
func seed(db *sql.DB) error {
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	run := func(query string, args ...any) {
		if err == nil {
			_, err = tx.Exec(query, args...)
		}
	}
	for _, t := range tables {
		run(t)
	}
	for i := 1; i <= 200; i++ {
		run("INSERT INTO products (id, name, price_cents) VALUES ($1, $2, $3)", i, fmt.Sprintf("Product %d", i), 100+i*7919%9900)
	}
	for c := 1; c <= 20; c++ {
		run("INSERT INTO carts (id, customer) VALUES ($1, $2)", c, fmt.Sprintf("customer-%d", c))
		for k := 0; k < 50; k++ {
			// the last item is the first product again: a cart may hold a product twice
			run("INSERT INTO cart_items (id, cart_id, product_id, quantity) VALUES ($1, $2, $3, $4)",
				(c-1)*50+k+1, c, (c*31+k%49*17)%200+1, 1+(c+k)%3)
		}
	}
	if err != nil {
		return err
	}
	return tx.Commit()
}
