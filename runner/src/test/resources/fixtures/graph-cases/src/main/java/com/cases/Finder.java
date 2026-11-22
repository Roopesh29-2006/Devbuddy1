package com.cases;

import org.springframework.web.client.RestTemplate;

public class Finder {

    private final RestTemplate http;

    public Finder(RestTemplate http) {
        this.http = http;
    }

    public Object find(Long id) {
        return null;
    }

    public Object find(String name) {
        return http.getForObject("https://example.invalid/find", Object.class);
    }
}
