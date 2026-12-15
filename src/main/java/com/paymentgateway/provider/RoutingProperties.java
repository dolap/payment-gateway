package com.paymentgateway.provider;

import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Provider routing, entirely configuration:
 *
 * <pre>
 * gateway.routing.default-provider: stripe
 * gateway.routing.rules:
 *   - currencies: [EUR, GBP]
 *     provider: fake-bank
 * </pre>
 *
 * @param defaultProvider used when no rule matches; if absent, an unmatched payment cannot be routed
 */
@ConfigurationProperties("gateway.routing")
public record RoutingProperties(String defaultProvider, List<Rule> rules) {

    public RoutingProperties {
        rules = rules == null ? List.of() : List.copyOf(rules);
    }

    /** @param currencies ISO 4217 codes this rule applies to */
    public record Rule(Set<String> currencies, String provider) {}
}
