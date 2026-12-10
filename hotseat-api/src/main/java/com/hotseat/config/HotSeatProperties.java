package com.hotseat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "hotseat")
public record HotSeatProperties(
        Catalog catalog,
        Booking booking,
        Threads threads,
        Payment payment,
        Lab lab
) {
    public record Catalog(
            String readMode,
            long cacheTtlSeconds,
            long negativeTtlSeconds,
            boolean negativeCacheEnabled
    ) {
    }

    public record Booking(
            String strategy,
            String txBoundary,
            long holdTtlSeconds,
            long sweeperIntervalMs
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

    public record Lab(
            String phaseTag,
            String k6Image,
            String k6ScriptsDir,
            String benchmarksDir,
            String baseUrlFromDocker,
            String paymentUrlFromDocker
    ) {
    }
}
