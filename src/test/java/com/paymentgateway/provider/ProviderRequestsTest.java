package com.paymentgateway.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.payment.Money;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProviderRequestsTest {

    private static final UUID ID = UUID.randomUUID();
    private static final Money TEN = Money.of(10, "USD");

    @Test
    void authorizeMasksTheTokenInToString() {
        var request = new AuthorizeRequest(ID, TEN, "pm_card_visa", "key-1");

        assertThat(request.toString()).doesNotContain("pm_card_visa").contains("key-1").contains(ID.toString());
    }

    @Test
    void authorizeRequiresATokenAnAmountAndAKey() {
        assertThatThrownBy(() -> new AuthorizeRequest(ID, TEN, " ", "k")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorizeRequest(ID, TEN, "pm", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorizeRequest(ID, Money.of(0, "USD"), "pm", "k"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorizeRequest(null, TEN, "pm", "k")).isInstanceOf(NullPointerException.class);
    }

    @Test
    void captureAndCancelRequireAReferenceAndAKey() {
        assertThatThrownBy(() -> new CaptureRequest(ID, null, "k")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CaptureRequest(ID, "pi_1", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CancelRequest(ID, "", "k")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CancelRequest(ID, "pi_1", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refundRequiresAPositiveAmountAReferenceAndAKey() {
        assertThatThrownBy(() -> new RefundRequest(ID, "pi_1", Money.of(0, "USD"), "k"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundRequest(ID, "", TEN, "k")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundRequest(ID, "pi_1", TEN, " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void technicalFailuresDeclareWhetherARetryCanHelp() {
        assertThat(new ProviderUnavailableException("p", "m").retryable()).isTrue();
        assertThat(new ProviderRejectedException("p", "m", 400, "x").retryable()).isFalse();
    }
}
