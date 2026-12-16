package com.paymentgateway.provider;

import com.paymentgateway.payment.Money;
import com.paymentgateway.provider.resilience.ProviderResilience;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Chooses which provider handles a <i>new</i> payment, from configured rules rather than code.
 *
 * <p>Two lookups, deliberately separate:
 * <ul>
 *   <li>{@link #select(Money)} applies the routing rules. Use it once, when a payment is created.</li>
 *   <li>{@link #byName(String)} resolves the provider recorded on an existing payment. Capture, cancel and
 *       refund must go to the provider that authorized it, even if the rules have changed since.</li>
 * </ul>
 *
 * <p>Configuration is validated at startup: unknown providers, bad currency codes, empty rules and a
 * currency claimed by two rules all fail fast instead of misrouting money at runtime.
 */
@Component
@EnableConfigurationProperties(RoutingProperties.class)
public class ProviderRouter {

    private final Map<String, PaymentProvider> providersByName = new HashMap<>();
    private final Map<Currency, PaymentProvider> byCurrency = new HashMap<>();
    private final PaymentProvider defaultProvider;

    /** The application's constructor: every provider is wrapped in time limit, circuit breaker and retry. */
    @Autowired
    public ProviderRouter(List<PaymentProvider> providers, RoutingProperties properties, ProviderResilience resilience) {
        this(providers.stream().map(resilience::protect).toList(), properties);
    }

    /** Providers used exactly as given, without resilience wrapping. */
    public ProviderRouter(List<PaymentProvider> providers, RoutingProperties properties) {
        for (PaymentProvider provider : providers) {
            if (providersByName.put(provider.name(), provider) != null) {
                throw new IllegalStateException("Two payment providers are named '" + provider.name() + "'");
            }
        }
        this.defaultProvider =
                properties.defaultProvider() == null ? null : lookup(properties.defaultProvider(), "default-provider");

        for (RoutingProperties.Rule rule : properties.rules()) {
            if (rule.currencies() == null || rule.currencies().isEmpty()) {
                throw new IllegalStateException("A routing rule for '" + rule.provider() + "' lists no currencies");
            }
            PaymentProvider provider = lookup(rule.provider(), "routing rule");
            for (String code : rule.currencies()) {
                Currency currency = parseCurrency(code);
                if (byCurrency.putIfAbsent(currency, provider) != null) {
                    throw new IllegalStateException("Currency " + code + " is routed by more than one rule");
                }
            }
        }
    }

    /** Applies the routing rules to a new payment. */
    public PaymentProvider select(Money amount) {
        PaymentProvider provider = byCurrency.getOrDefault(amount.currency(), defaultProvider);
        if (provider == null) {
            throw new NoProviderAvailableException(
                    "No payment provider is configured for currency " + amount.currency());
        }
        return provider;
    }

    /** Resolves the provider already chosen for an existing payment. */
    public PaymentProvider byName(String name) {
        PaymentProvider provider = providersByName.get(name);
        if (provider == null) {
            throw new NoProviderAvailableException("Unknown payment provider '" + name + "'");
        }
        return provider;
    }

    private PaymentProvider lookup(String name, String where) {
        PaymentProvider provider = providersByName.get(name);
        if (provider == null) {
            throw new IllegalStateException("The " + where + " refers to unknown provider '" + name
                    + "'. Known providers: " + new TreeSet<>(providersByName.keySet()));
        }
        return provider;
    }

    private static Currency parseCurrency(String code) {
        try {
            return Currency.getInstance(code);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Routing rule has an invalid currency code '" + code + "'", e);
        }
    }
}
