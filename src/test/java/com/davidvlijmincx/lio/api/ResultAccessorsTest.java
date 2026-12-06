package com.davidvlijmincx.lio.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ResultAccessorsTest {

    private static Result result(long value) {
        return new Result(1L, value, OperationType.READ_FIXED, 0L, null, 0, null);
    }

    @Test
    void reportsFailure() {
        Result failed = result(-12); // -ENOMEM

        assertThat(failed.isSuccess()).isFalse();
        assertThat(failed.isError()).isTrue();
        assertThat(failed.bytesTransferred()).isZero();
        assertThat(failed.isShortTransfer(4096)).isFalse();
    }

    @Test
    void reportsTransferredBytes() {
        Result read = result(4096);

        assertThat(read.isError()).isFalse();
        assertThat(read.bytesTransferred()).isEqualTo(4096);
        assertThat(read.isShortTransfer(4096)).isFalse();
        assertThat(read.isShortTransfer(8192)).isTrue();
    }
}
