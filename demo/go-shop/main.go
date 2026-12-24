// A small shop for DevBuddy to practise on. One page is slow on purpose: see "SLOW" in shop.go.
package main

import (
	"database/sql"
	"log"
	"net/http"
	"os"
	"strconv"

	_ "github.com/jackc/pgx/v5/stdlib"
	_ "modernc.org/sqlite"
)

func openDB() (*sql.DB, error) {
	url := os.Getenv("DATABASE_URL")
	if url == "" {
		return sql.Open("sqlite", "shop.db")
	}
	db, err := sql.Open("pgx", url)
	if err != nil {
		return nil, err
	}
	size, err := strconv.Atoi(os.Getenv("DB_POOL_SIZE"))
	if err != nil || size < 1 {
		size = 10
	}
	db.SetMaxOpenConns(size)
	db.SetMaxIdleConns(size)
	return db, nil
}

func main() {
	db, err := openDB()
	if err != nil {
		log.Fatal("the database address is not valid") // the error may hold the address
	}
	defer db.Close()
	if len(os.Args) > 1 && os.Args[1] == "seed" {
		if err := seed(db); err != nil {
			log.Fatal(err)
		}
		log.Print("demo data: 200 products, 20 carts with 50 items each")
		return
	}
	log.Print("go-shop is ready on http://127.0.0.1:8080")
	log.Fatal(http.ListenAndServe("127.0.0.1:8080", routes(db)))
}
