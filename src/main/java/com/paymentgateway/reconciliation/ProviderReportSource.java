package com.paymentgateway.reconciliation;

import java.time.Instant;
import java.util.List;

/**
 * A provider's report of the payments it holds: a settlement file, a list API, FakeBank's ledger.
 * One implementation per provider; the reconciler only needs this shape.
 */
public interface ProviderReportSource {

    String provider();

    /**
     * @return every payment the provider created at or after {@code from}
     * @throws RuntimeException if the report cannot be had. The run is then skipped: a missing report must
     *     never be read as "the provider has nothing", which would flag every payment as missing.
     */
    List<ReportedPayment> fetch(Instant from);
}
