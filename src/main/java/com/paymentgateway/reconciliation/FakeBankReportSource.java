package com.paymentgateway.reconciliation;

import com.paymentgateway.provider.fakebank.FakeBankLedger;
import com.paymentgateway.provider.fakebank.FakeBankProvider;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
class FakeBankReportSource implements ProviderReportSource {

    private final FakeBankLedger ledger;

    FakeBankReportSource(FakeBankLedger ledger) {
        this.ledger = ledger;
    }

    @Override
    public String provider() {
        return FakeBankProvider.NAME;
    }

    @Override
    public List<ReportedPayment> fetch(Instant from) {
        return ledger.since(from).stream()
                .map(e -> new ReportedPayment(e.reference(), ReportedPayment.Status.valueOf(e.status().name()),
                        e.amountMinor(), e.currency(), e.refundedMinor(), e.createdAt(), e.updatedAt()))
                .toList();
    }
}
