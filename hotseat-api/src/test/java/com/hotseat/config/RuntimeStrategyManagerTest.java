package com.hotseat.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeStrategyManagerTest {

    @Test
    void updatesValidStrategiesAndRejectsUnknownOnes() {
        HotSeatProperties props = new HotSeatProperties(
                new HotSeatProperties.Catalog("redis-singleflight", 10, 30, true),
                new HotSeatProperties.Booking("jdbc-atomic-update", "split-tx-with-hold", 300, 5000),
                new HotSeatProperties.Threads(false),
                new HotSeatProperties.Payment("http://localhost:8081", 2000, 5000),
                new HotSeatProperties.Lab("phase-2", "grafana/k6:0.54.0", "", "", "", "")
        );

        RuntimeStrategyManager manager = new RuntimeStrategyManager(props);
        assertThat(manager.catalogReadMode()).isEqualTo("redis-singleflight");
        assertThat(manager.cacheTtlSeconds()).isEqualTo(10L);
        assertThat(manager.negativeCacheEnabled()).isTrue();
        assertThat(manager.bookingStrategy()).isEqualTo("jdbc-atomic-update");
        assertThat(manager.txBoundary()).isEqualTo("split-tx-with-hold");

        manager.update("redis-aside", "jpa-optimistic", "hold-tx-during-payment", 15L, 25L, 45L, false);
        assertThat(manager.catalogReadMode()).isEqualTo("redis-aside");
        assertThat(manager.cacheTtlSeconds()).isEqualTo(25L);
        assertThat(manager.negativeTtlSeconds()).isEqualTo(45L);
        assertThat(manager.negativeCacheEnabled()).isFalse();
        assertThat(manager.bookingStrategy()).isEqualTo("jpa-optimistic");
        assertThat(manager.txBoundary()).isEqualTo("hold-tx-during-payment");
        assertThat(manager.holdTtlSeconds()).isEqualTo(15L);

        assertThatThrownBy(() -> manager.update("bogus-mode", null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
