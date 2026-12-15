package com.paymentgateway.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ClockConfig {

    /** Injected wherever "now" is needed, so tests can substitute a fixed clock. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
