package com.paymentgateway.provider;

final class ProviderRequests {

    private ProviderRequests() {}

    static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
