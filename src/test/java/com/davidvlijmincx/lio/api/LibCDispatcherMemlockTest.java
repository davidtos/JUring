package com.davidvlijmincx.lio.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LibCDispatcherMemlockTest {

    @Test
    void readsTheProcessMemlockLimit() {
        long[] limit = LibCDispatcher.memlockLimit();

        assertThat(limit).isNotNull();
        assertThat(limit).hasSize(2);
        assertThat(limit[0]).isGreaterThanOrEqualTo(0L);
        assertThat(limit[1]).isGreaterThanOrEqualTo(limit[0]);
    }
}
