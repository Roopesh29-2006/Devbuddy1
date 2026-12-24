package main

// The shop's own tests. On purpose, no test has the same product twice in a cart (see demo/SHOPS.md).

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
)

func shop(t *testing.T) http.Handler {
	t.Helper()
	db, err := sql.Open("sqlite", filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	for _, q := range append(append([]string{}, tables...),
		"INSERT INTO products VALUES (1, 'Pen', 150), (2, 'Book', 1200)",
		"INSERT INTO carts VALUES (1, 'ada')",
		"INSERT INTO cart_items VALUES (1, 1, 1, 3), (2, 1, 2, 1)") {
		if _, err := db.Exec(q); err != nil {
			t.Fatal(err)
		}
	}
	return routes(db)
}

func get(t *testing.T, h http.Handler, path string) (int, map[string]any) {
	t.Helper()
	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("GET", path, nil))
	body := map[string]any{}
	if w.Code == 200 {
		if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil {
			t.Fatal(err)
		}
	}
	return w.Code, body
}

func TestHealth(t *testing.T) {
	if code, body := get(t, shop(t), "/health"); code != 200 || body["status"] != "ok" {
		t.Fatalf("%d %v", code, body)
	}
}

func TestProducts(t *testing.T) {
	if _, body := get(t, shop(t), "/products"); len(body["products"].([]any)) != 2 {
		t.Fatalf("%v", body)
	}
}

func TestSummaryAddsUpTheCart(t *testing.T) {
	_, body := get(t, shop(t), "/carts/1/summary")
	if body["itemCount"] != 2.0 || body["totalCents"] != 3*150.0+1200 {
		t.Fatalf("%v", body)
	}
}

func TestUnknownCart(t *testing.T) {
	if code, _ := get(t, shop(t), "/carts/99/summary"); code != 404 {
		t.Fatal(code)
	}
}
