package com.hotseat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "hotseat")
public record HotSeatProperties(
        Catalog catalog,
        Booking booking,
        Threads threads,
        Payment payment
) {
    public record Catalog(String readMode) {
    }

    public record Booking(
            String strategy,
            String txBoundary,
            long holdTtlSeconds
    ) {
    }

    public record Threads(boolean virtual) {
    }

    public record Payment(
            String baseUrl,
            int connectTimeoutMs,
            int readTimeoutMs
    ) {
    }
}
