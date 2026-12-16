package com.samwan.kibetipay.search.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.search.internal.TransferSearch.TransferDoc;
import com.samwan.kibetipay.transfer.TransferStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TransferSearchStatusTest {

    private static TransferDoc doc(String status) {
        return new TransferDoc("t-1", "alice", "bob", 10_000L, "KES", null, 5, status, null, 0L);
    }

    @ParameterizedTest
    @CsvSource({"HELD_FOR_REVIEW, IN_REVIEW", "COMPLETED, COMPLETED", "REJECTED, REJECTED", "FAILED, FAILED"})
    void mapsTheIndexVocabulary(String indexed, TransferStatus expected) {
        assertThat(TransferSearch.toTransferStatus(doc(indexed))).isEqualTo(expected);
    }

    @Test
    void unknownOrMissingStatusLeavesTheHitWithoutAMessageInsteadOfFailingThePage() {
        assertThat(TransferSearch.toTransferStatus(doc("SETTLING"))).isNull();
        assertThat(TransferSearch.toTransferStatus(doc(null))).isNull();
    }
}
