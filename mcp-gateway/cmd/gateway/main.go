package main

import (
	"log"
	"net/http"
	"os"
)

func health(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write([]byte(`{"status": "ok"}`))
}

func main() {
	// 1. read the listen address from the environment, with a default
	port := os.Getenv("PORT")
	if port == "" {
		port = "8090"
	}
	addr := ":" + port

	// 2. build a router and register GET /health
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", health)

	// 3. start the server, and stop the program if it fails
	log.Fatal(http.ListenAndServe(addr, mux))
}
